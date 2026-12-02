package uk.gov.companieshouse.addresslookup.lambda.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

class HandlerTest {
    @Test
    void retiredHandlerRejectsInvocations() {
        var handler = new Handler();
        var event = Map.<String, Object>of();
        var failure =
                assertThrows(
                        UnsupportedOperationException.class,
                        () -> handler.handleRequest(event, null));
        assertEquals("Scan Lambda has been retired", failure.getMessage());
    }
}
