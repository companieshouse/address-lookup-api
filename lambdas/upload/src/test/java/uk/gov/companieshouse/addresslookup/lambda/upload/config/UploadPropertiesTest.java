package uk.gov.companieshouse.addresslookup.lambda.upload.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.ResourcePropertySource;

/** Binds the real upload.properties, so a missing variable is proved to stop the cold start. */
class UploadPropertiesTest {
    private static final Map<String, Object> REQUIRED =
            Map.of(
                    "LANDING_BUCKET", "landing-bucket",
                    "OS_PACKAGE_ID", "26088",
                    "AWS_REGION", "eu-west-2",
                    "DB_CREDENTIALS_PARAMETER", "/address-lookup/upload/db");

    @Test
    void bindsTheRequiredVariablesAndTheDefaults() throws IOException {
        var expected =
                new UploadProperties(
                        "landing-bucket", "26088", "eu-west-2", "/address-lookup/upload/db", 500_000, 120, 500);

        assertEquals(expected, bind(REQUIRED));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "LANDING_BUCKET, Missing LANDING_BUCKET",
            "OS_PACKAGE_ID, OS_PACKAGE_ID must be a valid package ID",
            "AWS_REGION, Missing AWS_REGION",
            "DB_CREDENTIALS_PARAMETER, Missing DB_CREDENTIALS_PARAMETER"
    })
    void aMissingRequiredVariableFailsWithItsName(String variable, String message) {
        var variables = new HashMap<>(REQUIRED);
        variables.remove(variable);

        var e = assertThrows(BindException.class, () -> bind(variables));

        assertEquals(message, NestedExceptionUtils.getMostSpecificCause(e).getMessage());
    }

    /** Uses only the given variables, never the machine's own environment. */
    private static UploadProperties bind(Map<String, Object> variables) throws IOException {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.addLast(new MapPropertySource("variables", variables));
        sources.addLast(new ResourcePropertySource("classpath:upload.properties"));
        return Binder.get(environment).bind("upload", UploadProperties.class).get();
    }
}
