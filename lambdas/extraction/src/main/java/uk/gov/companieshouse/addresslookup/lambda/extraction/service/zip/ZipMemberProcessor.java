package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.check;

import com.amazonaws.services.lambda.runtime.Context;
import java.io.IOException;
import java.io.PushbackInputStream;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import software.amazon.awssdk.services.s3.S3Client;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.Member;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.checkpoint.MemberCheckpoint;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.csv.CsvHeaderValidator;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip.PriorMemberResolver.PriorMember;
import uk.gov.companieshouse.addresslookup.lambda.shared.storage.StreamingS3;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/** Extracts, uploads and checkpoints the members of one open ZIP archive. */
final class ZipMemberProcessor {
    private static final Logger LOG = LoggerFactory.getLogger(ZipMemberProcessor.class.getName());
    private static final String ACTION_FIELD = "action";
    private static final String MEMBER_FIELD = "member";
    private static final String EXPANDED_BYTES_FIELD = "expanded_bytes";
    private static final String COMPRESSED_BYTES_FIELD = "compressed_bytes";
    private static final String REMAINING_MS_FIELD = "remaining_ms";

    private record ExtractedMember(StreamingS3.Uploaded uploaded, long bytes) {}

    private final S3Client s3;
    private final S3ZipChannel channel;
    private final ZipFile zip;
    private final String bucket;
    private final String prefix;
    private final String dataset;
    private final Context context;
    private final MemberCheckpoint checkpoint;
    private final long maxExtractedBytes;
    private final String expectedHeader;
    private final PriorMemberResolver priorResolver;

    ZipMemberProcessor(
            S3Client s3,
            S3ZipChannel channel,
            ZipFile zip,
            PriorMemberResolver priorResolver,
            ZipTask task,
            Context context,
            MemberCheckpoint checkpoint,
            long maxExtractedBytes,
            String expectedHeader) {
        this.s3 = s3;
        this.channel = channel;
        this.zip = zip;
        this.priorResolver = priorResolver;
        this.bucket = task.bucket();
        this.prefix = task.outputPrefix();
        this.dataset = task.dataset();
        this.context = context;
        this.checkpoint = checkpoint;
        this.maxExtractedBytes = maxExtractedBytes;
        this.expectedHeader = expectedHeader;
    }

    void process(
            ZipArchiveEntry entry, EntryAction action, List<String> outputs, List<String> skipped)
            throws IOException,
            NoSuchAlgorithmException,
            StreamingS3.ChecksumMismatchException,
            StreamingS3.ExistingObjectVerificationException {
        String name = entry.getName();
        String outputKey = prefix + (action == EntryAction.LOAD ? "" : dataset + "/") + name;
        PriorMember prior = priorResolver.resolve(name, outputKey, action);
        if (prior.member() != null && (action == EntryAction.SKIP || prior.checkpointed())) {
            check(
                    prior.member().bytes() == entry.getSize(),
                    "Completed ZIP member size changed: " + name);
        }
        long bytes = prior.member() != null ? prior.member().bytes() : entry.getSize();
        ExtractedMember extracted =
                action == EntryAction.SKIP || prior.checkpointed()
                        ? new ExtractedMember(null, bytes)
                        : extract(entry, action, prior, outputKey);
        if (!prior.checkpointed()) {
            checkpoint.save(name, completedMember(action, outputKey, prior, extracted));
        }
        if (action == EntryAction.SKIP)
            skipped.add(name);
        else
            outputs.add(outputKey);
        LOG.info(
                "FULL ZIP member complete",
                Map.of(
                        MEMBER_FIELD,
                        name,
                        ACTION_FIELD,
                        action.name(),
                        EXPANDED_BYTES_FIELD,
                        extracted.bytes(),
                        COMPRESSED_BYTES_FIELD,
                        entry.getCompressedSize(),
                        REMAINING_MS_FIELD,
                        context.getRemainingTimeInMillis()));
    }

    private static Member completedMember(
            EntryAction action, String outputKey, PriorMember prior, ExtractedMember extracted) {
        if (extracted.uploaded() != null) {
            return new Member(
                    action.name(),
                    extracted.bytes(),
                    outputKey,
                    extracted.uploaded().version(),
                    extracted.uploaded().sha256());
        }
        return prior.member() != null
                ? prior.member()
                : new Member(action.name(), extracted.bytes(), null, null, null);
    }

    private ExtractedMember extract(
            ZipArchiveEntry entry, EntryAction action, PriorMember prior, String outputKey)
            throws IOException,
            NoSuchAlgorithmException,
            StreamingS3.ChecksumMismatchException,
            StreamingS3.ExistingObjectVerificationException {
        String name = entry.getName();
        channel.readAheadThrough(entry.getDataOffset() + entry.getCompressedSize());
        try (var limited =
                new VerifiedEntryInputStream(
                        ZipEntryInputs.open(zip, entry), entry, maxExtractedBytes)) {
            var content = new PushbackInputStream(limited, CsvHeaderValidator.MAX_CSV_HEADER_BYTES);
            if (action == EntryAction.LOAD) {
                byte[] header = CsvHeaderValidator.readHeader(content);
                CsvHeaderValidator.validate(header, expectedHeader);
                content.unread(header);
            }
            var uploader = new StreamingS3(s3, context::getRemainingTimeInMillis);
            StreamingS3.Uploaded uploaded;
            if (prior.recovering()) {
                Member expected = prior.member();
                uploaded =
                        uploader.putRecoverMissingWithProgress(
                                content,
                                bucket,
                                outputKey,
                                maxExtractedBytes,
                                new StreamingS3.Recovery(
                                        expected.versionId(),
                                        expected.sha256(),
                                        expected.bytes(),
                                        prior.previouslyRecovering()),
                                progress -> logUploadProgress(name, "RECOVER", limited, progress));
            } else {
                uploaded =
                        uploader.putIdempotentWithProgress(
                                content,
                                bucket,
                                outputKey,
                                maxExtractedBytes,
                                progress -> logUploadProgress(name, action.name(), limited, progress));
            }
            return new ExtractedMember(uploaded, limited.expandedBytes());
        } finally {
            channel.stopReadAhead();
        }
    }

    private void logUploadProgress(
            String name,
            String action,
            VerifiedEntryInputStream limited,
            StreamingS3.PartProgress progress) {
        LOG.info(
                "FULL ZIP member progress",
                Map.of(
                        MEMBER_FIELD,
                        name,
                        ACTION_FIELD,
                        action,
                        "part",
                        progress.partNumber(),
                        EXPANDED_BYTES_FIELD,
                        progress.bytes(),
                        COMPRESSED_BYTES_FIELD,
                        limited.compressedBytes(),
                        "read_inflate_ms",
                        millis(progress.readNanos()),
                        "digest_ms",
                        millis(progress.digestNanos()),
                        "upload_ms",
                        millis(progress.uploadNanos()),
                        "elapsed_ms",
                        millis(progress.elapsedNanos()),
                        REMAINING_MS_FIELD,
                        context.getRemainingTimeInMillis()));
    }

    private static long millis(long nanos) {
        return TimeUnit.NANOSECONDS.toMillis(nanos);
    }
}
