package uk.gov.companieshouse.addresslookup.lambda.download.service;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.detail;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.sanitizeUrl;
import static uk.gov.companieshouse.release.model.SupplyType.FULL;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.TreeNode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.annotations.NotNull;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.download.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.download.model.OrderSummary;
import uk.gov.companieshouse.addresslookup.lambda.download.model.VersionCursor;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.Commands;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.Dataset;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.DetailType;
import uk.gov.companieshouse.release.model.Download;
import uk.gov.companieshouse.release.model.PackageVersionData;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

/**
 * Scheduled acquisition; the supply cursor is published acquisition descriptions, not the DB
 * watermark.
 */
@Component
public final class DiscoveryService {

    private static final Logger LOG = LoggerFactory.getLogger(DiscoveryService.class.getName());

    private final S3Client s3Client;
    private final OsClient osClient;
    private final Commands commands;
    private final AcquisitionProperties properties;
    private final ObjectMapper objectMapper;

    private final List<DatasetDefault> datasets;

    private record DownloadDoublet(Download orderSummaryDownload, Download zipDownload) {}

    private static final String DATA_PACKAGE_FIELD = "data_package";
    private static final String VERSION_ID_FIELD = "version_id";
    private static final String RELEASE_ID_FIELD = "release_id";

    private static final String MISSING_CURSOR_FILE_MESSAGE =
            "The active.json Cursor file could not be found in the S3 bucket.";

    private static final Set<String> SUPPLY_TYPE_SET = Set.of(FULL.name(), SupplyType.COU.name());

    private static final String MONTHLY_FEED = "MONTHLY";
    private static final Set<String> FEED_SET = Set.of(MONTHLY_FEED, "COU");

    // FEED and OS_PACKAGE_ID are set by Terraform for each function. The payload never sets them.
    private final String configuredFeed;
    private final String osPackageId;

    @Autowired
    public DiscoveryService(
            S3Client s3Client,
            OsClient osClient,
            Commands commands,
            AcquisitionProperties properties,
            ObjectMapper objectMapper) {
        this.s3Client = s3Client;
        this.osClient = osClient;
        this.commands = commands;
        this.properties = properties;
        datasets = properties.datasets();
        if (datasets.isEmpty()) {
            throw new IllegalArgumentException("No datasets defined");
        }
        this.objectMapper = objectMapper;
        // Fail at start-up, before any request is handled.
        this.configuredFeed = AcquisitionProperties.required(properties.feed(), "FEED");
        check(FEED_SET.contains(configuredFeed), "Invalid FEED: expected MONTHLY or COU");
        this.osPackageId = AcquisitionProperties.required(properties.osPackageId(), "OS_PACKAGE_ID");
        check(osPackageId.matches("\\d+"), "Invalid OS_PACKAGE_ID: expected digits only");
    }

    public int datasetCount() {
        return datasets.size();
    }

    public ReleaseManifest discover(Map<String, Object> event) throws PermanentFailureException,
            TransientFailureException {
        return discover(detail(event));
    }

    public ReleaseManifest discover(String event) throws PermanentFailureException,
            TransientFailureException {
        JsonNode input;
        try {
            input = detail(event);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid event detail", e);
        }
        return discover(input);
    }

    private ReleaseManifest discover(JsonNode input) throws PermanentFailureException,
            TransientFailureException {
        SupplyType mode = deriveMode(input);

        LOG.debug("Starting discovery", Map.of("mode", mode.name()));

        String urlPackageVersionData;
        VersionCursor cursor = null;
        String packageId;
        KeyLayout.Feed feed;
        if (mode == FULL) {
            // Get version from input
            JsonNode versionsNode = input.get("versions");
            check(versionsNode != null, "versions node missing from request for FULL mode");
            String versionId = required(versionsNode, VERSION_ID_FIELD);
            packageId = required(versionsNode, DATA_PACKAGE_FIELD);
            // A FULL is valid only on the monthly function for its own package. Nothing is read
            // or written before this check.
            if (!MONTHLY_FEED.equals(configuredFeed) || !osPackageId.equals(packageId)) {
                throw new NeedsAttentionException(
                        NeedsAttentionException.FEED_MISMATCH,
                        null,
                        String.format(
                                "FULL for package [%s] is not valid on the function with FEED [%s] and"
                                        + " OS_PACKAGE_ID [%s]",
                                packageId, configuredFeed, osPackageId),
                        null);
            }
            feed = KeyLayout.Feed.MONTHLY_FULL;

            urlPackageVersionData =
                    properties
                            .osHttpURLTemplate()
                            .replace("{version}", versionId)
                            .replace("{dataPackage}", packageId);
        } else {
            packageId = osPackageId;
            cursor = getCurrentCursor(packageId);
            check(
                    packageId.equals(cursor.dataPackageId()), () ->
                    PermanentFailureException.builder()
                            .description("Cursor package ID does not match configured package")
                            .build());

            urlPackageVersionData = getNextVersionUrl(cursor);
            if (urlPackageVersionData == null) {
                LOG.error("Failed to get next version URL", Map.of("mode", mode.name()));
                throw PermanentFailureException.builder()
                        .description("No Next Version URL").build();
            }
            feed = KeyLayout.Feed.DAILY_COU;
        }

        PackageVersionData packageVersionData = getPackageVersionData(urlPackageVersionData);

        check(
                packageVersionData != null, () -> PermanentFailureException.builder()
                .description(String.format("No Package Version Data for [%s]", urlPackageVersionData))
                        .build());

        LOG.debug(
                "Retrieved package version data",
                Map.of(VERSION_ID_FIELD, packageVersionData.id()));

        Map<DatasetDefault, DownloadDoublet> datasetDownloadsMap =
                verifyPackageVersionDataAndReturnDownloads(packageVersionData);

        Map<String, OrderSummary> orderSummaries =
                retrieveAndValidateOrderSummaries(datasetDownloadsMap);
        var packageVersion = new KeyLayout.PackageVersion(feed, packageId, packageVersionData.id());

        LocalDate targetDate = calculateTargetDateIfThereIsAValidOne(orderSummaries);

        if (targetDate == null) {
            throw PermanentFailureException.builder()
                    .description("No common contiguous release")
                    .build();
        }
        LOG.debug("Calculated target date", Map.of("target_date", targetDate.toString()));
        saveOrderSummaries(orderSummaries, packageVersion);

        ReleaseManifest releaseManifest =
                generateReleaseManifest(
                        datasetDownloadsMap,
                        packageVersionData,
                        packageId,
                        orderSummaries,
                        targetDate,
                        cursor != null ? cursor.lastProcessedDate() : null);

        LOG.debug(
                "Generated release manifest",
                Map.of(RELEASE_ID_FIELD, releaseManifest.id().toString()));

        final String planKey = saveManifestReturnPlanKey(releaseManifest, packageVersion);

        for (DatasetDefault dataset : datasets) {
            publishDownloadCommands(planKey, dataset.name());
        }

        cursor =
                new VersionCursor(
                        packageId,
                        packageVersionData.id(),
                        targetDate.format(DateTimeFormatter.ISO_LOCAL_DATE));

        saveOrUpdateCursorToS3Bucket(cursor, packageId);

        LOG.info("Discovery completed successfully", Map.of(RELEASE_ID_FIELD, releaseManifest.id().toString()));

        return releaseManifest;
    }

    private SupplyType deriveMode(JsonNode input) {
        String mode = required(input, "mode");
        check(SUPPLY_TYPE_SET.contains(mode), "Unknown mode");
        return SupplyType.valueOf(mode);
    }

    private VersionCursor getCurrentCursor(String packageId) throws PermanentFailureException {
        String cursorKey = KeyLayout.downloadCursorKey(packageId);

        ResponseInputStream<GetObjectResponse> response =
                s3Client.getObject(
                        GetObjectRequest.builder()
                                .bucket(properties.controlBucket())
                                .key(cursorKey)
                                .build());

        check(response != null, () -> PermanentFailureException.builder()
                .description(MISSING_CURSOR_FILE_MESSAGE).build());
        VersionCursor versionCursor;
        try {
            versionCursor = objectMapper.readValue(response, VersionCursor.class);
        } catch (IOException e) {
            throw PermanentFailureException.builder()
                    .description("Failed to parse Version Cursor")
                    .cause(e)
                    .build();
        }
        return versionCursor;
    }

    private void saveOrUpdateCursorToS3Bucket(Object payload, String packageId)
            throws PermanentFailureException, TransientFailureException {
        saveToS3Bucket(payload, properties.controlBucket(), KeyLayout.downloadCursorKey(packageId));
    }

    private void saveToS3Bucket(Object payload, String bucket, String key)
            throws PermanentFailureException, TransientFailureException {
        try {
            payload = payload instanceof ReleaseManifest manifest ? manifest.json() : payload;
            s3Client.putObject(
                    PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .contentType("application/json")
                            .build(),
                    RequestBody.fromString(objectMapper.writeValueAsString(payload)));
        } catch (S3Exception e) {
            LOG.error("Failed to save to S3", Map.of("bucket", bucket, "key", key));
            throw TransientFailureException.builder()
                    .description(String.format("Failed to save to S3, bucket [%s], key[%s]", bucket, key))
                    .cause(e)
                    .build();
        } catch (JsonProcessingException e) {
            LOG.error("Failed parse payload", Map.of("payload", payload));
            throw PermanentFailureException.builder()
                    .description(String.format("Failed parse payload [%s]", payload))
                    .cause(e)
                    .build();
        }
    }

    private String getNextVersionUrl(@NotNull VersionCursor cursor) throws PermanentFailureException, TransientFailureException {
        String urlForPrevious =
                generatePackageVersionDataOsUrl(
                        cursor.lastProcessedVersionId(), cursor.dataPackageId());

        PackageVersionData packageVersionData =
                retrieveOSData(urlForPrevious, PackageVersionData.class, null);
        if (packageVersionData == null) {
            return null;
        }
        return packageVersionData.nextVersionUrl();
    }

    private PackageVersionData getPackageVersionData(String url) throws PermanentFailureException, TransientFailureException {
        LOG.info("Retrieving package version data", Map.of("url", sanitizeUrl(url)));
        return retrieveOSData(url, PackageVersionData.class, null);
    }

    private Map<DatasetDefault, DownloadDoublet> verifyPackageVersionDataAndReturnDownloads(
            PackageVersionData packageVersionData) {

        Map<DatasetDefault, DownloadDoublet> datasetDownloadsMap = new HashMap<>();

        for (DatasetDefault dataset : datasets) {
            checkDatasets(dataset, packageVersionData, datasetDownloadsMap);
        }

        check(!datasetDownloadsMap.isEmpty(), "No Data to update");
        return datasetDownloadsMap;
    }

    private void checkDatasets(DatasetDefault dataset, PackageVersionData packageVersionData,
                               Map<DatasetDefault, DownloadDoublet> datasetDownloadsMap) {
        Download zipDownload =
                findMatchingDownload(
                        packageVersionData, dataset.name() + ".zip");
        Download orderSummaryDownload =
                findMatchingDownload(
                        packageVersionData,
                        dataset.name() + "_orderSummary.json");
        check(
                zipDownload.md5() != null,
                String.format(
                        "md5 value missing for %s ZIP download",
                        dataset.name()));
        check(zipDownload.size() > 0, "INVALID_ZIP_SIZE: expected a positive byte count");
        datasetDownloadsMap.put(
                dataset, new DownloadDoublet(orderSummaryDownload, zipDownload));
    }

    private Download findMatchingDownload(PackageVersionData packageVersionData, String filename) {
        return packageVersionData.downloads().stream()
                .filter(download -> matchDownloadToDataset(download, filename))
                .findFirst()
                .orElseThrow(
                        () ->
                                new NeedsAttentionException(
                                        NeedsAttentionException.DATASET_MISSING,
                                        filename,
                                        String.format("Failed to find entry for [%s]", filename),
                                        null));
    }

    private Map<String, OrderSummary> retrieveAndValidateOrderSummaries(
            Map<DatasetDefault, DownloadDoublet> downloads) throws PermanentFailureException, TransientFailureException {
        final Map<String, OrderSummary> orderSummaries = new HashMap<>();

        for (Map.Entry<DatasetDefault, DownloadDoublet> entry : downloads
                .entrySet()) {
            retrieveAndValidateOrderSummary(entry, orderSummaries);
        }

        return orderSummaries;
    }

    private void retrieveAndValidateOrderSummary (
            Map.Entry<DatasetDefault, DownloadDoublet> entry,
            Map<String, OrderSummary> orderSummaries) throws PermanentFailureException, TransientFailureException {

        String url = entry.getValue().orderSummaryDownload.url();
        String orderSummaryFileName = entry.getValue().orderSummaryDownload.fileName();
        OrderSummary orderSummary = retrieveOSData(url, OrderSummary.class, orderSummaryFileName);
        if (orderSummary == null) {
            LOG.error("Failed to retrieve order summary", Map.of("url", sanitizeUrl(url)));
            return;
        }
        verifyOrderSummary(orderSummary, entry.getKey());
        orderSummaries.put(entry.getKey().name(), orderSummary);
    }

    private boolean matchDownloadToDataset(Download download, String dataset) {
        if (download == null || StringUtils.isEmpty(download.fileName()))
            return false;

        return (dataset != null && dataset.equals(download.fileName()));
    }

    private void verifyOrderSummary(OrderSummary orderSummary, DatasetDefault datasetDefault) {
        check(
                !StringUtils.isEmpty(orderSummary.featureName()),
                String.format(
                        "featureName missing from Order Summary for [%s]", datasetDefault.name()));

        check(
                orderSummary.featureName().replace("-", "_").equals(datasetDefault.name()),
                String.format(
                        "featureName [%s] does not match expected value [%s] for the Order Summary",
                        orderSummary.featureName(), datasetDefault.name()));

        if (!datasetDefault.version().equals(orderSummary.schemaVersion())) {
            throw new NeedsAttentionException(
                    NeedsAttentionException.UNSUPPORTED_SCHEMA_VERSION,
                    datasetDefault.name() + "_orderSummary.json",
                    String.format(
                            "Order summary version wrong, expecting [%s], actual [%s], for dataset"
                                + " [%s]",
                            datasetDefault.version(),
                            orderSummary.schemaVersion(),
                            datasetDefault.name()),
                    null);
        }

        check(
                orderSummary.recordCount() > -1,
                String.format(
                        "Order summary record count invalid [%s], for dataset [%s]",
                        orderSummary.recordCount(), datasetDefault.name()));

        check(
                orderSummary.validFromDate() == null
                        || orderSummary.validFromDate().isBefore(orderSummary.validToDate()),
                String.format(
                        "To Date [%s] is not after From Date [%s] for dataset [%s]",
                        orderSummary.validToDate(),
                        orderSummary.validFromDate(),
                        datasetDefault.name()));
    }

    private String generatePackageVersionDataOsUrl(String versionId, String packageId) {
        return properties
                .osHttpURLTemplate()
                .replace("{version}", versionId)
                .replace("{dataPackage}", packageId);
    }

    private LocalDate calculateTargetDateIfThereIsAValidOne(
            Map<String, OrderSummary> orderSummaryMap) {
        final LocalDate targetDate = orderSummaryMap.get(datasets.getFirst().name()).validToDate();

        if (orderSummaryMap.values().stream()
                .map(OrderSummary::validToDate)
                .anyMatch(toDate -> toDate == null || !toDate.equals(targetDate))) {
            return null;
        }
        return targetDate;
    }

    private ReleaseManifest generateReleaseManifest(
            Map<DatasetDefault, DownloadDoublet> datasets,
            PackageVersionData packageVersionData,
            String dataPackageId,
            Map<String, OrderSummary> orderSummaries,
            LocalDate targetDate,
            String previousDate)
            throws PermanentFailureException {

        final ObjectNode rootNode = objectMapper.createObjectNode();
        String mode = packageVersionData.supplyType().name();
        rootNode.set("mode", new TextNode(mode));
        rootNode.set("target", new TextNode(targetDate.format(DateTimeFormatter.ISO_DATE)));
        if (previousDate != null) {
            rootNode.set("previous", new TextNode(previousDate));
        }
        rootNode.set("dataPackageId", new TextNode(dataPackageId));
        rootNode.set("versionId", new TextNode(packageVersionData.id()));

        datasets.forEach(
                (key, value) -> {
                    ObjectNode datasetNode = objectMapper.createObjectNode();

                    Download zipDownload = value.zipDownload();

                    ObjectNode zipNode = objectMapper.createObjectNode();
                    zipNode.put("fileName", zipDownload.fileName())
                            .put("url", zipDownload.url())
                            .put("md5", zipDownload.md5())
                            .put("size", zipDownload.size());

                    OrderSummary orderSummary = orderSummaries.get(key.name());
                    JsonNode summaryNode = objectMapper.valueToTree(orderSummary);

                    datasetNode.set("zip", zipNode);
                    datasetNode.set("summary", summaryNode);
                    rootNode.set(key.name(), datasetNode);
                });

        UUID releaseId = generateReleaseId(rootNode);

        ObjectNode manifestNode =
                objectMapper.createObjectNode().put("releaseId", releaseId.toString()).setAll(rootNode);
        return ReleaseManifest.read(manifestNode);
    }

    private UUID generateReleaseId(JsonNode releaseManifest) throws PermanentFailureException {

        JsonNode copyOfReleaseManifest = releaseManifest.deepCopy();

        // Size is validation metadata. Exclude it to keep existing release IDs.
        copyOfReleaseManifest.findValues("zip")
                .forEach(zip -> ((ObjectNode) zip).remove(List.of("url", "size")));

        String json;
        try {
            json = objectMapper.writeValueAsString(copyOfReleaseManifest);
        } catch (JsonProcessingException e) {
            throw PermanentFailureException.builder().
            description("Failed to parse manifest to derive ReleaseId")
                    .cause(e).build();
        }
        return UUID.nameUUIDFromBytes(json.getBytes(StandardCharsets.UTF_8));
    }

    private String saveManifestReturnPlanKey(
            ReleaseManifest releaseManifest, KeyLayout.PackageVersion packageVersion)
            throws PermanentFailureException, TransientFailureException {
        String pathKey = KeyLayout.dataPackageManifestKey(packageVersion);
        saveToS3Bucket(releaseManifest, properties.landingBucket(), pathKey);
        return pathKey;
    }

    private void saveOrderSummaries(
            Map<String, OrderSummary> orderSummaries, KeyLayout.PackageVersion packageVersion)
            throws PermanentFailureException, TransientFailureException {
        for (var entry : orderSummaries.entrySet()) {
            saveToS3Bucket(
                    entry.getValue(),
                    properties.landingBucket(),
                    KeyLayout.orderSummaryKey(
                            packageVersion,
                            Dataset.named(entry.getKey())));
        }
    }

    private void publishDownloadCommands(String planKey, String dataset)
            throws TransientFailureException {
        try {
            commands.send(DetailType.DOWNLOAD.name(), planKey, dataset);
            LOG.info("Published download command", Map.of("dataset", dataset, "plan_key", planKey));
        } catch (Exception exception) {
            throw TransientFailureException.builder().description(
                    "An exception occurred whilst attempting to send a DOWNLOAD command to the"
                        + " EventBridge").cause(exception).build();
        }
    }

    private <T> T retrieveOSData(String url, Class<T> clazz, String listedFileName)
            throws PermanentFailureException, TransientFailureException {
        TreeNode treeNode;
        try {
            treeNode = osClient.json(url);
        } catch (Exception e) {
            NeedsAttentionException needsAttention =
                    NeedsAttentionException.fromOsStatus(e, listedFileName);
            if (needsAttention != null) {
                throw needsAttention;
            }
            LOG.error("Failed to get data from OS", e, Map.of("url", sanitizeUrl(url)));
            throw TransientFailureException.builder().description("Failed to get data from OS")
                    .cause(e).build();
        }
        if (treeNode == null || treeNode.size() == 0) {
            LOG.error("OS returned no data", Map.of("url", sanitizeUrl(url)));
            return null;
        }
        T t;

        try {
            t = objectMapper.treeToValue(treeNode, clazz);
        } catch (JsonProcessingException e) {
            LOG.error(
                    "Failed to parse OS response",
                    e,
                    Map.of("response_type", clazz.getName(), "url", sanitizeUrl(url)));
            throw PermanentFailureException.builder().description("Failed to parse OS response").cause(e).build();
        }

        return t;
    }
}
