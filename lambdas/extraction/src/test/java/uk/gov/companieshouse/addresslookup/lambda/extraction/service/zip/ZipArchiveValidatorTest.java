package uk.gov.companieshouse.addresslookup.lambda.extraction.service.zip;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipOutputStream;
import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ArchiveValidationException;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.ExtractionProperties.DatasetPolicy;
import uk.gov.companieshouse.addresslookup.lambda.shared.testsupport.FakeS3;

final class ZipArchiveValidatorTest {
    private static final String DATASET = "add_isl_royalmailaddress";
    private static final String KEY = "landing/a.zip";

    private final FakeS3 fake = new FakeS3();

    private static DatasetPolicy policy(long maxBytes, int maxEntries, int entryRatio, int archiveRatio) {
        return new DatasetPolicy(
                DATASET, List.of("_extra"), List.of("_skip"), maxBytes, maxEntries, entryRatio, archiveRatio);
    }

    private static byte[] zip(Map<String, byte[]> files) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new ZipOutputStream(bytes)) {
            for (var file : files.entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue());
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] zip64(int entries) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new ZipArchiveOutputStream(bytes)) {
            out.setUseZip64(Zip64Mode.Always);
            for (int i = 0; i < entries; i++) {
                out.putArchiveEntry(new ZipArchiveEntry(DATASET + "_skip" + i + ".csv"));
                out.write(new byte[]{1, 2, 3});
                out.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    private S3ZipChannel channel(byte[] content) throws IOException {
        fake.objects.put(KEY, content);
        return new S3ZipChannel(fake.client(), "b", KEY, "v1");
    }

    private static byte[] text(int length) {
        byte[] data = new byte[length];
        Arrays.fill(data, (byte) 'a');
        return data;
    }

    private void assertInvalid(
            Map<String, byte[]> files, DatasetPolicy policy, Class<? extends IOException> type)
            throws IOException {
        try (var channel = channel(zip(files));
                var zipFile = ZipArchiveValidator.open(channel, policy.maxEntries())) {
            var entries = ZipArchiveValidator.sortedEntries(zipFile, policy);
            assertThrows(
                    type, () -> ZipArchiveValidator.validate(channel, zipFile, entries, DATASET, policy));
        }
    }

    @Test
    void validatesAllowedMembersAndReturnsNames() throws Exception {
        var policy = policy(1000, 10, 1000, 1000);
        var content = Map.of(
                DATASET + ".csv", text(10), DATASET + "_extra.csv", text(10), DATASET + "_skip.csv", text(10));
        try (var channel = channel(zip(content));
                var zipFile = ZipArchiveValidator.open(channel, 10)) {
            var entries = ZipArchiveValidator.sortedEntries(zipFile, policy);
            var names = ZipArchiveValidator.validate(channel, zipFile, entries, DATASET, policy);
            assertEquals(content.keySet(), names);
        }
    }

    @Test
    void rejectsFileTooSmallToHoldCentralDirectory() throws Exception {
        try (var channel = channel(new byte[10])) {
            var failure = assertThrows(ZipException.class, () -> ZipArchiveValidator.open(channel, 5));
            assertEquals("Missing ZIP central directory", failure.getMessage());
        }
    }

    @Test
    void rejectsFileWithoutEndOfCentralDirectory() throws Exception {
        try (var channel = channel(new byte[200])) {
            var failure = assertThrows(ZipException.class, () -> ZipArchiveValidator.open(channel, 5));
            assertEquals("Missing ZIP central directory", failure.getMessage());
        }
    }

    @Test
    void rejectsMoreEntriesThanLimit() throws Exception {
        try (var channel =
                channel(zip(Map.of(DATASET + ".csv", text(3), "a.csv", text(3), "b.csv", text(3))))) {
            assertThrows(ArchiveValidationException.class, () -> ZipArchiveValidator.open(channel, 2));
        }
    }

    @Test
    void rejectsMoreEntriesThanLimitInZip64Archive() throws Exception {
        try (var channel = channel(zip64(3))) {
            assertThrows(ArchiveValidationException.class, () -> ZipArchiveValidator.open(channel, 2));
        }
    }

    @Test
    void opensZip64ArchiveWithinLimit() throws Exception {
        try (var channel = channel(zip64(2));
                var zipFile = ZipArchiveValidator.open(channel, 5)) {
            assertEquals(2, ZipArchiveValidator.sortedEntries(zipFile, policy(1000, 5, 1000, 1000)).size());
        }
    }

    @Test
    void rejectsMemberNotAllowedByPolicy() throws Exception {
        assertInvalid(Map.of("other.csv", text(3)), policy(1000, 10, 1000, 1000), ArchiveValidationException.class);
    }

    @Test
    void rejectsNestedMemberPath() throws Exception {
        assertInvalid(
                Map.of("dir/" + DATASET + ".csv", text(3)),
                policy(1000, 10, 1000, 1000),
                ArchiveValidationException.class);
    }

    @Test
    void rejectsMemberOverEntryCompressionRatio() throws Exception {
        assertInvalid(
                Map.of(DATASET + ".csv", text(100_000)),
                policy(1_000_000, 10, 10, 1000),
                ZipException.class);
    }

    @Test
    void rejectsArchiveOverArchiveCompressionRatio() throws Exception {
        assertInvalid(
                Map.of(DATASET + ".csv", text(100_000)),
                policy(1_000_000, 10, 1_000_000, 10),
                ZipException.class);
    }

    @Test
    void rejectsArchiveExpandingBeyondLimit() throws Exception {
        assertInvalid(
                Map.of(DATASET + ".csv", text(50)), policy(10, 10, 1000, 1000), ZipException.class);
    }

    @Test
    void rejectsMoreEntriesThanPolicyAllowsAfterOpening() throws Exception {
        var policy = policy(1000, 1, 1000, 1000);
        try (var channel = channel(zip(Map.of(DATASET + ".csv", text(3), DATASET + "_skip.csv", text(3))));
                var zipFile = ZipArchiveValidator.open(channel, 5)) {
            assertThrows(
                    ArchiveValidationException.class, () -> ZipArchiveValidator.sortedEntries(zipFile, policy));
        }
    }

    @Test
    void rejectsCorruptLocalHeader() throws Exception {
        byte[] content = zip(Map.of(DATASET + ".csv", "hello".getBytes(StandardCharsets.UTF_8)));
        content[0] = 0;
        var policy = policy(1000, 10, 1000, 1000);
        try (var channel = channel(content);
                var zipFile = ZipArchiveValidator.open(channel, 10)) {
            var entries = ZipArchiveValidator.sortedEntries(zipFile, policy);
            assertThrows(
                    ZipException.class,
                    () -> ZipArchiveValidator.validate(channel, zipFile, entries, DATASET, policy));
        }
    }

    @Test
    void entryActionMatchesPolicySuffixes() {
        var policy = policy(1000, 10, 1000, 1000);
        assertEquals(EntryAction.LOAD, EntryAction.of(DATASET + ".csv", DATASET, policy));
        assertEquals(EntryAction.EXTRACT_ONLY, EntryAction.of(DATASET + "_extra.csv", DATASET, policy));
        assertEquals(EntryAction.SKIP, EntryAction.of(DATASET + "_skip.csv", DATASET, policy));
        assertTrue(EntryAction.of("x.csv", DATASET, policy) == null);
    }
}
