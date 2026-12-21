package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import java.util.Map;
import org.junit.jupiter.api.Test;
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

    @Test
    void unknownModeIsRejected() throws Exception {
        var detail = JSON.readTree("{\"mode\":\"WEEKLY\"}");

        var failure = assertThrows(IllegalArgumentException.class, () -> DiscoveryRequest.from(detail));

        assertEquals("Unknown mode", failure.getMessage());
    }

    @Test
    void fullRequestWithoutVersionsIsRejected() throws Exception {
        var detail = JSON.readTree("{\"mode\":\"FULL\"}");

        var failure = assertThrows(IllegalArgumentException.class, () -> DiscoveryRequest.from(detail));

        assertEquals("versions node missing from request for FULL mode", failure.getMessage());
    }

    @Test
    void fullRequestReportsAMissingVersionIdBeforeAMissingPackage() throws Exception {
        var detail = JSON.readTree("{\"mode\":\"FULL\",\"versions\":{}}");

        var failure = assertThrows(IllegalArgumentException.class, () -> DiscoveryRequest.from(detail));

        assertEquals("Missing version_id", failure.getMessage());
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
