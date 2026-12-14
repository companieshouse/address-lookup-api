package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

final class CommandsTest {
    private final Commands commands = new Commands();

    @Test
    void retiredIngestionCommandsCannotPublishEvents() {
        var payload = Map.<String, Object>of();
        var failure =
                assertThrows(
                        UnsupportedOperationException.class,
                        () -> commands.sendIngestion("ExtractRequested", payload));
        assertEquals("Scan ingestion events have been retired", failure.getMessage());
    }
}
