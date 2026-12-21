package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;
import uk.gov.companieshouse.release.model.Download;

class ListedFileTest {
    private static final String DATASET = "add_gb_royalmailaddress";
    private static final String MD5 = "0123456789abcdef0123456789ABCDEF";
    private static final KeyLayout.PackageVersion VERSION =
            new KeyLayout.PackageVersion(KeyLayout.Feed.MONTHLY_FULL, "20780", "130989");

    @Test
    void zipWithoutSizeIsAHistoricalManifestEntry() throws Exception {
        ListedFile zip = ListedFile.zip(DATASET, manifest(""), VERSION);

        assertEquals(DATASET + ".zip", zip.fileName());
        assertEquals(MD5, zip.md5());
        assertEquals("https://api.os.uk/zip", zip.url());
        assertNull(zip.sizeBytes());
    }

    @Test
    void zipKeepsASuppliedSize() throws Exception {
        assertEquals(471L, ListedFile.zip(DATASET, manifest(",\"size\":471"), VERSION).sizeBytes());
    }

    @ParameterizedTest
    @ValueSource(strings = {",\"size\":0", ",\"size\":-1", ",\"size\":\"471\"", ",\"size\":1.5"})
    void zipRejectsAnInvalidSize(String size) throws Exception {
        JsonNode manifest = manifest(size);

        var failure = assertThrows(IllegalArgumentException.class, () -> ListedFile.zip(DATASET, manifest, VERSION));

        assertEquals("INVALID_ZIP_SIZE: expected a positive byte count", failure.getMessage());
    }

    @Test
    void zipRejectsADatasetMissingFromTheManifest() {
        JsonNode manifest = JSON.createObjectNode();

        var failure = assertThrows(IllegalArgumentException.class, () -> ListedFile.zip(DATASET, manifest, VERSION));

        assertEquals("Missing dataset in acquisition plan", failure.getMessage());
    }

    @Test
    void orderSummaryTakesItsDetailsFromTheVersionResponse() {
        var download = new Download(DATASET + "_orderSummary.json", "https://api.os.uk/summary", 128, MD5);

        ListedFile orderSummary = ListedFile.orderSummary(DATASET, download, VERSION);

        assertEquals(DATASET + "_orderSummary.json", orderSummary.fileName());
        assertEquals(128L, orderSummary.sizeBytes());
    }

    @Test
    void orderSummaryRejectsAnInvalidMd5() {
        var download = new Download(DATASET + "_orderSummary.json", "https://api.os.uk/summary", 128, "not-an-md5");

        var failure =
                assertThrows(IllegalArgumentException.class, () -> ListedFile.orderSummary(DATASET, download, VERSION));

        assertEquals("Invalid order summary MD5", failure.getMessage());
    }

    private static JsonNode manifest(String sizeField) throws Exception {
        return JSON.readTree(
                "{\"" + DATASET + "\":{\"zip\":{\"fileName\":\"" + DATASET + ".zip\",\"md5\":\"" + MD5
                        + "\",\"url\":\"https://api.os.uk/zip\"" + sizeField + "}}}");
    }
}
