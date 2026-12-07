package uk.gov.companieshouse.addresslookup.lambda.extraction.service;

import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.ExtractionResult.Status.COMPLETE;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.ExtractionResult.Status.IN_PROGRESS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.FEATURE_TYPE;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.FILES;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.OUTPUT_KEYS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.PENDING;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.SKIPPED;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.STATUS;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.TYPE;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.UNPACKED;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields.VERSION_ID;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest.InputFile.DOWNLOADS_PREFIX;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest.InputFile.ORDER_SUMMARY_SUFFIX;
import static uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest.InputFile.ZIP;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.required;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.sha;

import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ArchiveValidationException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.CsvHeaderException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.MissingPrimaryCsvException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateFields;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.StateMemberCheckpoint;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.UnpackStateStore;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.UnpackStateStore.State;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest.FullManifest;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.manifest.InputFile;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip.ZipTask;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.ExtractionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.ReleaseStore;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/** FULL versions are resumed from Landing state; no extraction cursor or receipt is used. */
final class FullVersionExtraction {
    private static final Logger LOG = LoggerFactory.getLogger(FullVersionExtraction.class.getName());
    private static final long FILE_START_MARGIN_MILLIS = 120_000;
    private static final long MAX_SUMMARY_BYTES = 16L * 1024 * 1024;

    private final S3Client s3;
    private final AcquisitionProperties acquisition;
    private final ExtractionProperties extraction;
    private final ExtractionComponent zipExtractor;

    FullVersionExtraction(
            S3Client s3,
            AcquisitionProperties acquisition,
            ExtractionProperties extraction,
            ExtractionComponent zipExtractor) {
        this.s3 = s3;
        this.acquisition = acquisition;
        this.extraction = extraction;
        this.zipExtractor = zipExtractor;
    }

    ExtractionResult extract(FullExtractionRequest request, Context context)
            throws IOException,
            NoSuchAlgorithmException,
            StreamingS3.ChecksumMismatchException,
            StreamingS3.ExistingObjectVerificationException {
        var feed = extraction == null ? null : extraction.full();
        if (feed == null) {
            throw new IllegalArgumentException("Missing FULL feed configuration");
        }
        String packageId = AcquisitionProperties.required(feed.packageId(), "FULL_PACKAGE_ID");
        String control =
                prefix(AcquisitionProperties.required(feed.controlPrefix(), "FULL_CONTROL_PREFIX"));
        String landing = prefix(feed.landingPrefix());

        check(!control.equals(landing), "Control and Landing prefixes must differ");
        check(packageId.equals(request.packageId()), "Unexpected FULL package");

        var packageVersion =
                new KeyLayout.PackageVersion(
                        acquisition.feedForPackage(packageId), packageId, request.versionId());
        check(
                switch (packageVersion.feed()) {
                    case KeyLayout.Feed.INITIAL_FULL, KeyLayout.Feed.MONTHLY_FULL -> true;
                    default -> false;
                },
                "FULL package must be INITIAL_FULL or MONTHLY_FULL feed");

        String versionPrefix = KeyLayout.versionPrefix(packageVersion);
        String bucket = acquisition.landingBucket();
        var store = new ReleaseStore(s3);
        JsonNode manifest = FullManifest.load(store, bucket, versionPrefix, request.packageId(), request.versionId());
        if (manifest == null)
            return inProgress(request);

        var stateStore =
                new UnpackStateStore(s3, bucket, versionPrefix + "manifest/unpack_state.json");
        State state = loadOrInitialiseState(store, stateStore, bucket, versionPrefix, manifest);
        if (state == null)
            return inProgress(request);
        return extractFiles(request, context, store, stateStore, versionPrefix, state);
    }

    private static ExtractionResult inProgress(FullExtractionRequest request) {
        return new ExtractionResult(IN_PROGRESS, "FULL", request.versionId(), null, null, List.of());
    }

    private ExtractionResult extractFiles(
            FullExtractionRequest request,
            Context context,
            ReleaseStore store,
            UnpackStateStore stateStore,
            String versionPrefix,
            State state)
            throws IOException,
            NoSuchAlgorithmException,
            StreamingS3.ChecksumMismatchException,
            StreamingS3.ExistingObjectVerificationException {
        String bucket = acquisition.landingBucket();
        String version = request.versionId();
        List<InputFile> files = InputFile.fromState(state.value(), versionPrefix);
        var entries = state.value().path(FILES);

        if (state.value().path(StateFields.COMPLETE).asBoolean()) {
            LOG.info("FULL version already unpacked", Map.of("version", version));
            return ExtractionResults.of(COMPLETE, version, entries, null);
        }

        for (InputFile file : files) {
            if (alreadyUnpacked(file, entries))
                continue;
            if (context.getRemainingTimeInMillis() <= FILE_START_MARGIN_MILLIS) {
                return ExtractionResults.of(IN_PROGRESS, version, entries, null);
            }

            String scan = store.scan(bucket, file.key(), file.versionId());
            if (PENDING.equals(scan)) {
                return ExtractionResults.of(IN_PROGRESS, version, entries, null);
            }
            if (!ReleaseStore.CLEAN.equals(scan)) {
                return ExtractionResults.scanRejected(version, entries, file.key(), scan);
            }

            try {
                state = unpackAndMarkFile(file, context, store, stateStore, bucket, versionPrefix, state);
            } catch (CsvHeaderException
                    | MissingPrimaryCsvException
                    | ArchiveValidationException
                    | ZipException e) {
                return ExtractionResults.rejected(version, entries, file.key(), e);
            }

            state = stateStore.save(state);
            entries = state.value().path(FILES);
        }
        state.value().put(StateFields.COMPLETE, true);
        stateStore.save(state);
        return ExtractionResults.of(COMPLETE, version, entries, null);
    }

    private static boolean alreadyUnpacked(InputFile file, JsonNode entries) {
        JsonNode entry = entries.path(file.key());
        String status = required(entry, STATUS);
        if (UNPACKED.equals(status)) {
            check(
                    entry.path(OUTPUT_KEYS).isArray() && !entry.path(OUTPUT_KEYS).isEmpty(),
                    "Unpacked file has no output keys");
            return true;
        }
        check(PENDING.equals(status), "Unknown unpack status");
        return false;
    }

    private State unpackAndMarkFile(
            InputFile file,
            Context context,
            ReleaseStore store,
            UnpackStateStore stateStore,
            String bucket,
            String versionPrefix,
            State state)
            throws IOException,
            NoSuchAlgorithmException,
            StreamingS3.ChecksumMismatchException,
            StreamingS3.ExistingObjectVerificationException {
        String key = file.key();
        check(file.versionId().equals(store.version(bucket, key)), "FULL file changed after scan");
        var outputs = new ArrayList<String>();
        var skipped = new ArrayList<String>();
        var checkpoint = new StateMemberCheckpoint(stateStore, state, key);

        String outputPrefix = versionPrefix + DOWNLOADS_PREFIX;
        if (ZIP.equals(file.type())) {
            zipExtractor.extractFullZip(
                    new ZipTask(
                            key, file.versionId(), file.featureType(), outputPrefix, bucket),
                    context,
                    outputs,
                    skipped,
                    checkpoint);
        } else {
            outputs.add(copyOrderSummary(file, context, bucket, outputPrefix));
        }

        state = checkpoint.state();
        var entry = (ObjectNode) state.value().path(FILES).path(key);
        entry.put(STATUS, UNPACKED);
        var outputKeys = entry.putArray(OUTPUT_KEYS);
        outputs.forEach(outputKeys::add);
        var skippedEntries = entry.putArray(SKIPPED);
        skipped.forEach(skippedEntries::add);
        return state;
    }

    private String copyOrderSummary(
            InputFile file, Context context, String bucket, String outputPrefix)
            throws IOException,
            NoSuchAlgorithmException,
            StreamingS3.ChecksumMismatchException,
            StreamingS3.ExistingObjectVerificationException {
        try (var input =
                s3.getObject(
                        GetObjectRequest.builder()
                                .bucket(bucket)
                                .key(file.key())
                                .versionId(file.versionId())
                                .build())) {
            String output =
                    outputPrefix + file.featureType() + "/" + file.featureType() + ORDER_SUMMARY_SUFFIX;
            new StreamingS3(s3, context::getRemainingTimeInMillis)
                    .putIdempotent(input, bucket, output, MAX_SUMMARY_BYTES);
            return output;
        }
    }

    private State loadOrInitialiseState(
            ReleaseStore store,
            UnpackStateStore stateStore,
            String bucket,
            String versionPrefix,
            JsonNode manifest)
            throws IOException {
        String manifestSha = sha(manifest.toString().getBytes(StandardCharsets.UTF_8));
        Set<String> requiredFiles = FullManifest.requiredDownloadKeys(manifest, versionPrefix);
        State state = stateStore.read();

        if (state == null) {
            List<InputFile> files = InputFile.discover(store, bucket, versionPrefix, requiredFiles);
            if (files == null)
                return null;
            state = stateStore.create(initialState(manifestSha, files));
        }

        check(
                manifestSha.equals(required(state.value(), "manifestSha256")),
                "FULL unpack state does not match version manifest");
        check(state.value().path(StateFields.COMPLETE).isBoolean(), "Invalid FULL completion flag");
        JsonNode entries = state.value().path(FILES);
        check(
                entries.isObject()
                        && entries.properties().stream()
                                .map(Map.Entry::getKey)
                                .collect(Collectors.toSet())
                                .equals(requiredFiles),
                "FULL unpack state does not contain every manifest download");
        return state;
    }

    private static ObjectNode initialState(String manifestSha, List<InputFile> files) {
        var initial =
                JSON.createObjectNode()
                        .put("manifestSha256", manifestSha)
                        .put(StateFields.COMPLETE, false);
        var entries = initial.putObject(FILES);
        for (InputFile file : files) {
            entries
                    .putObject(file.key())
                    .put(VERSION_ID, file.versionId())
                    .put(FEATURE_TYPE, file.featureType())
                    .put(TYPE, file.type())
                    .put(STATUS, PENDING)
                    .putArray(OUTPUT_KEYS);
        }
        return initial;
    }

    private static String prefix(String configured) {
        check(configured != null, "Missing feed prefix");
        if (configured.isEmpty())
            return "";
        check(
                !configured.startsWith("/")
                        && !configured.contains("..")
                        && !configured.contains("//")
                        && configured.matches("[a-zA-Z0-9_/-]+"),
                "Invalid feed prefix");
        return configured.endsWith("/") ? configured : configured + "/";
    }
}
