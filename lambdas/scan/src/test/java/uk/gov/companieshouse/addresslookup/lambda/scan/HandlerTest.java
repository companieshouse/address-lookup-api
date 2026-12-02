package uk.gov.companieshouse.addresslookup.lambda.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

class HandlerTest {
    @Test
    void retiredHandlerRejectsInvocations() {
        var failure =
                assertThrows(
                        UnsupportedOperationException.class,
                        () -> new Handler().handleRequest(Map.of(), null));
        assertEquals("Scan Lambda has been retired", failure.getMessage());
    }
}
