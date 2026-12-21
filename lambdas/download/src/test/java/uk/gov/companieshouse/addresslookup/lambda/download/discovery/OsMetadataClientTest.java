package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import java.io.IOException;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsHttpStatusException;

class OsMetadataClientTest {
    private static final String URL = "https://api.os.uk/downloads/v1/dataPackages/20780/versions/130989";
    private static final String LISTED_FILE = "add_gb_royalmailaddress_orderSummary.json";

    private final OsClient os = mock(OsClient.class);
    private final OsMetadataClient client = new OsMetadataClient(os, JSON);

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    @Test
    void readsTheResponseAsTheRequestedType() throws Exception {
        when(os.json(URL))
                .thenReturn(JSON.readTree(
                        "{\"dataPackageId\":\"20780\",\"lastProcessedVersionId\":\"1\",\"lastProcessedDate\":\"2026-12-01\"}"));

        assertEquals(
                Optional.of(new VersionCursor("20780", "1", "2026-12-01")),
                client.read(URL, VersionCursor.class, null));
    }

    @Test
    void anEmptyResponseIsEmpty() throws Exception {
        when(os.json(URL)).thenReturn(JSON.createObjectNode());

        assertEquals(Optional.empty(), client.read(URL, VersionCursor.class, null));
    }

    @Test
    void anUnreadableResponseFailsPermanently() throws Exception {
        when(os.json(URL)).thenReturn(JSON.readTree("{\"dataPackageId\":{\"nested\":true}}"));

        assertThrows(PermanentFailureException.class, () -> client.read(URL, VersionCursor.class, null));
    }

    @Test
    void anInterruptFailsTransientlyAndKeepsTheInterruptFlag() throws Exception {
        when(os.json(URL)).thenThrow(new InterruptedException("stopping"));

        assertThrows(TransientFailureException.class, () -> client.read(URL, VersionCursor.class, null));
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    void anIoErrorFailsTransiently() throws Exception {
        IOException ioFailure = new IOException("reset");
        when(os.json(URL)).thenThrow(ioFailure);

        var failure =
                assertThrows(TransientFailureException.class, () -> client.read(URL, VersionCursor.class, null));

        assertSame(ioFailure, failure.getCause());
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403})
    void accessDeniedNeedsAttention(int status) throws Exception {
        when(os.json(URL)).thenThrow(new OsHttpStatusException(status));

        var failure =
                assertThrows(NeedsAttentionException.class, () -> client.read(URL, VersionCursor.class, null));

        assertEquals(NeedsAttentionException.OS_ACCESS_DENIED, failure.reasonCode());
    }

    @Test
    void aMissingListedFileNeedsAttention() throws Exception {
        when(os.json(URL)).thenThrow(new OsHttpStatusException(404));

        var failure =
                assertThrows(NeedsAttentionException.class, () -> client.read(URL, VersionCursor.class, LISTED_FILE));

        assertEquals(NeedsAttentionException.OS_FILE_NOT_FOUND, failure.reasonCode());
        assertEquals(LISTED_FILE, failure.fileName());
    }

    @Test
    void aMissingVersionListingFailsTransiently() throws Exception {
        when(os.json(URL)).thenThrow(new OsHttpStatusException(404));

        assertThrows(TransientFailureException.class, () -> client.read(URL, VersionCursor.class, null));
    }
}
