package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.detail;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.sanitizeUrl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;
import uk.gov.companieshouse.release.model.DatasetDefault;
import uk.gov.companieshouse.release.model.Download;
import uk.gov.companieshouse.release.model.PackageVersionData;
import uk.gov.companieshouse.release.model.ReleaseManifest;
import uk.gov.companieshouse.release.model.SupplyType;

/**
 * Finds the version to download and builds its plan. FULL takes the version from the request; COU
 * takes the version after the cursor (published acquisition descriptions, not the DB watermark).
 */
@Component
public final class DiscoveryService {
    private static final Logger LOG = LoggerFactory.getLogger(DiscoveryService.class.getName());
    private static final String MODE_FIELD = "mode";
    private static final String MONTHLY_FEED = "MONTHLY";
    private static final Set<String> FEEDS = Set.of(MONTHLY_FEED, "COU");

    // FEED and OS_PACKAGE_ID are set by Terraform for each function. The payload never sets them.
    private final String configuredFeed;
    private final String osPackageId;
    private final AcquisitionProperties properties;
    private final VersionCursorStore cursors;
    private final OsMetadataClient osMetadata;
    private final PackageVersionValidator validator;
    private final ReleaseManifestFactory manifests;

    @Autowired
    public DiscoveryService(
            S3Client s3Client, OsClient osClient, AcquisitionProperties properties, ObjectMapper objectMapper) {
        check(!properties.datasets().isEmpty(), "No datasets defined");
        // Fail at start-up, before any request is handled.
        configuredFeed = AcquisitionProperties.required(properties.feed(), "FEED");
        check(FEEDS.contains(configuredFeed), "Invalid FEED: expected MONTHLY or COU");
        osPackageId = AcquisitionProperties.required(properties.osPackageId(), "OS_PACKAGE_ID");
        check(osPackageId.matches("\\d+"), "Invalid OS_PACKAGE_ID: expected digits only");
        this.properties = properties;
        cursors = new VersionCursorStore(s3Client, properties, objectMapper);
        osMetadata = new OsMetadataClient(osClient, objectMapper);
        validator = new PackageVersionValidator(properties.datasets());
        manifests = new ReleaseManifestFactory(objectMapper);
    }

    public String feed() {
        return configuredFeed;
    }

    public DownloadPlan discover(Map<String, Object> event)
            throws PermanentFailureException, TransientFailureException, NeedsAttentionException {
        return discover(DiscoveryRequest.from(detail(event)));
    }

    public DownloadPlan discover(String event)
            throws PermanentFailureException, TransientFailureException, NeedsAttentionException {
        JsonNode input;
        try {
            input = detail(event);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid event detail", e);
        }
        return discover(DiscoveryRequest.from(input));
    }

    private DownloadPlan discover(DiscoveryRequest request)
            throws PermanentFailureException, TransientFailureException, NeedsAttentionException {
        SupplyType mode = request.mode();
        LOG.debug("Starting discovery", Map.of(MODE_FIELD, mode.name()));

        String versionUrl =
                switch (mode) {
                    case FULL -> fullVersionUrl(request);
                    case COU -> nextCouVersionUrl();
                };
        PackageVersionData version = packageVersionData(versionUrl);
        LOG.debug("Retrieved package version data", Map.of("version_id", version.id()));

        Map<DatasetDefault, DatasetDownloads> downloads = validator.downloads(version);
        Map<String, OrderSummary> orderSummaries = readOrderSummaries(downloads);
        LocalDate targetDate = validator.commonTargetDate(orderSummaries);
        LOG.debug("Calculated target date", Map.of("target_date", targetDate.toString()));

        String packageId = mode == SupplyType.FULL ? request.dataPackage() : osPackageId;
        ReleaseManifest manifest = manifests.create(version, packageId, targetDate, downloads, orderSummaries);
        String releaseId = manifest.id().toString();
        LOG.debug("Generated release manifest", Map.of("release_id", releaseId));

        // The manifest is kept in memory. DownloadService writes it when every file is present.
        // FULL never reads or writes a cursor. The COU cursor is not changed here (ALS-153).
        if (mode == SupplyType.COU) {
            cursors.save(
                    new VersionCursor(packageId, version.id(), targetDate.format(DateTimeFormatter.ISO_LOCAL_DATE)));
        }
        LOG.info("Discovery completed successfully", Map.of("release_id", releaseId));
        return new DownloadPlan(manifest, orderSummaryDownloads(downloads));
    }

    // A FULL is valid only on the monthly function for its own package. Nothing is read or
    // written before this check.
    private String fullVersionUrl(DiscoveryRequest request) throws NeedsAttentionException {
        String packageId = request.dataPackage();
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
        return versionUrl(request.versionId(), packageId);
    }

    // The next version is the one after the cursor's last processed version.
    private String nextCouVersionUrl()
            throws PermanentFailureException, TransientFailureException, NeedsAttentionException {
        VersionCursor cursor = cursors.read(osPackageId);
        check(
                osPackageId.equals(cursor.dataPackageId()),
                () -> PermanentFailureException.builder()
                        .description("Cursor package ID does not match configured package")
                        .build());
        String previousVersionUrl = versionUrl(cursor.lastProcessedVersionId(), cursor.dataPackageId());
        Optional<String> nextVersionUrl =
                osMetadata.read(previousVersionUrl, PackageVersionData.class, null)
                        .map(PackageVersionData::nextVersionUrl);
        if (nextVersionUrl.isEmpty()) {
            LOG.error("Failed to get next version URL", Map.of(MODE_FIELD, SupplyType.COU.name()));
            throw PermanentFailureException.builder().description("No Next Version URL").build();
        }
        return nextVersionUrl.get();
    }

    private PackageVersionData packageVersionData(String url)
            throws PermanentFailureException, TransientFailureException, NeedsAttentionException {
        LOG.info("Retrieving package version data", Map.of("url", sanitizeUrl(url)));
        return osMetadata.read(url, PackageVersionData.class, null)
                .orElseThrow(
                        () -> PermanentFailureException.builder()
                                .description(String.format("No Package Version Data for [%s]", url))
                                .build());
    }

    private Map<String, OrderSummary> readOrderSummaries(Map<DatasetDefault, DatasetDownloads> downloads)
            throws PermanentFailureException, TransientFailureException, NeedsAttentionException {
        Map<String, OrderSummary> orderSummaries = new HashMap<>();
        for (Map.Entry<DatasetDefault, DatasetDownloads> entry : downloads.entrySet()) {
            Download download = entry.getValue().orderSummary();
            Optional<OrderSummary> orderSummary =
                    osMetadata.read(download.url(), OrderSummary.class, download.fileName());
            if (orderSummary.isEmpty()) {
                // shortcut: a missing summary is only logged, so a later step fails without a clear
                // reason. Upgrade: throw a PermanentFailureException here (separate ticket).
                LOG.error("Failed to retrieve order summary", Map.of("url", sanitizeUrl(download.url())));
                continue;
            }
            validator.verify(orderSummary.get(), entry.getKey());
            orderSummaries.put(entry.getKey().name(), orderSummary.get());
        }
        return orderSummaries;
    }

    // Each *_orderSummary.json is a file to download, like a ZIP. Discovery writes none of them.
    private static Map<String, Download> orderSummaryDownloads(Map<DatasetDefault, DatasetDownloads> downloads) {
        Map<String, Download> orderSummaryDownloads = new HashMap<>();
        downloads.forEach((dataset, files) -> orderSummaryDownloads.put(dataset.name(), files.orderSummary()));
        return orderSummaryDownloads;
    }

    private String versionUrl(String versionId, String packageId) {
        return properties.osHttpURLTemplate().replace("{version}", versionId).replace("{dataPackage}", packageId);
    }
}
