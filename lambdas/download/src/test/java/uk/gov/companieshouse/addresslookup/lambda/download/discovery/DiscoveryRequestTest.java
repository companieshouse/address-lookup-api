package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import uk.gov.companieshouse.release.model.SupplyType;

class DiscoveryRequestTest {

    @Test
    void couRequestNeedsNoVersion() throws Exception {
        var request = DiscoveryRequest.from(JSON.readTree("{\"mode\":\"COU\"}"));

        assertEquals(new DiscoveryRequest(SupplyType.COU, null, null), request);
    }

    @Test
    void fullRequestCarriesItsPackageAndVersion() throws Exception {
        var request =
                DiscoveryRequest.from(
                        JSON.readTree("{\"mode\":\"FULL\",\"versions\":{\"data_package\":\"20780\",\"version_id\":\"130989\"}}"));

        assertEquals(new DiscoveryRequest(SupplyType.FULL, "20780", "130989"), request);
    }

    @ParameterizedTest
    @MethodSource("invalidDetailsAndExpectedMessages")
    void invalidDetailIsRejectedWithItsSpecificMessage(String detail, String expectedMessage) throws Exception {
        var request = JSON.readTree(detail);
        var failure =
                assertThrows(IllegalArgumentException.class, () -> DiscoveryRequest.from(request));

        assertEquals(expectedMessage, failure.getMessage());
    }

    private static Stream<Arguments> invalidDetailsAndExpectedMessages() {
        return Stream.of(
                Arguments.of("{\"mode\":\"WEEKLY\"}", "Unknown mode"),
                Arguments.of("{\"mode\":\"FULL\"}", "versions node missing from request for FULL mode"),
                Arguments.of("{\"mode\":\"FULL\",\"versions\":{}}", "Missing version_id"));
    }

    @Test
    void bestEffortOfANullEventIsEmpty() {
        assertEquals(new DiscoveryRequest(null, null, null), DiscoveryRequest.bestEffort(null));
    }

    @Test
    void bestEffortKeepsReadableFieldsAndDropsTheRest() {
        Map<String, Object> event =
                Map.of("mode", "FULL", "versions", Map.of("data_package", "20780", "version_id", 130989));

        assertEquals(new DiscoveryRequest(SupplyType.FULL, "20780", null), DiscoveryRequest.bestEffort(event));
    }

    @Test
    void bestEffortOfAnUnreadableDetailIsEmpty() {
        Map<String, Object> event = Map.of("detail", "{not json");

        assertEquals(new DiscoveryRequest(null, null, null), DiscoveryRequest.bestEffort(event));
    }
}
