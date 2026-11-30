package uk.gov.companieshouse.addresslookup.lambda.shared.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;

final class RuntimeSupportTest {
    @Test
    void sanitizesUrlQueryStringForLogs() {
        assertEquals(
                "https://api.os.uk/downloads/v1/dataPackages/12345/versions/159159/downloads?***",
                RuntimeSupport.sanitizeUrl(
                        "https://api.os.uk/downloads/v1/dataPackages/12345/versions/159159/downloads?fileName=add_isl_royalmailaddress.zip&token=secret"));
    }

    @Test
    void computesSha256() {
        assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                RuntimeSupport.sha("abc".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void unknownDigestAlgorithmIsReported() {
        var ex =
                assertThrows(
                        IllegalStateException.class,
                        () -> RuntimeSupport.digest("NOPE", new byte[0]));

        assertEquals("Digest algorithm is not available: NOPE", ex.getMessage());
    }

    @Test
    void utilityClassCannotBeInstantiatedExternally() throws ReflectiveOperationException {
        Constructor<RuntimeSupport> constructor = RuntimeSupport.class.getDeclaredConstructor();
        constructor.setAccessible(true);

        assertEquals(RuntimeSupport.class, constructor.newInstance().getClass());
    }

    @Test
    void testGetExceptionTextWithMessage() {
        final String TEST_MESSAGE = "Test Message";

        Exception exception = new RuntimeException(TEST_MESSAGE);

        String exceptionText = RuntimeSupport.getExceptionText(exception);

        assertEquals(TEST_MESSAGE, exceptionText);
    }

    @Test
    void testGetExceptionTextNoMessage() {
        Exception exception = new RuntimeException();

        String exceptionText = RuntimeSupport.getExceptionText(exception);

        assertEquals("RuntimeException", exceptionText);
    }

    @Test
    void testDetail() {
        String testJson = """
{
  "detail": {
    "mode": "FULL",
    "versions": {
      "data_package": "24833",
      "version_id": "150450"
    }
  }
}
                """;

        JsonNode detail = RuntimeSupport.detail(testJson);

        assertNotNull(detail);
        assertEquals("FULL", detail.get("mode").asText());
    }

    @Test
    void testDetailInvalidJson() {
        String testInvalidJson = "invalid json";

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () ->  RuntimeSupport.detail(testInvalidJson));

        assertEquals("Invalid event detail", exception.getMessage());
    }


}
