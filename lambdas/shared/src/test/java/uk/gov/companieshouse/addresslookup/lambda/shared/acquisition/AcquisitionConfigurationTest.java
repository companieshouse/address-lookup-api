package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;

@ExtendWith(MockitoExtension.class)
final class AcquisitionConfigurationTest {
    private final AcquisitionConfiguration configuration = new AcquisitionConfiguration();
    @Mock private S3Client s3;
    @Mock private EventBridgeClient events;
    @Mock private OsApiKeySource keys;
    @Mock private SsmClient ssm;
    @Mock private SecretsManagerClient secrets;

    @Test
    void createsEveryServiceFromValidProperties() {
        var properties = properties("/address-lookup/os-api-key", "event-bus");
        when(keys.read("/address-lookup/os-api-key")).thenReturn("os-key");

        var os = configuration.osClient(properties, keys);
        var commands = configuration.commands(events, properties);

        assertNotNull(os);
        assertNotNull(commands);
    }

    @Test
    @SuppressWarnings("unchecked")
    void osClientReadsTheKeyThroughTheConfiguredKeySource() {
        when(ssm.getParameter(any(Consumer.class)))
                .thenReturn(
                        GetParameterResponse.builder()
                                .parameter(Parameter.builder().value("secret-id").build())
                                .build());
        when(secrets.getSecretValue(any(Consumer.class)))
                .thenReturn(GetSecretValueResponse.builder().secretString("os-key").build());
        var source = configuration.osApiKeySource(ssm, secrets);

        assertNotNull(
                configuration.osClient(properties("/address-lookup/os-api-key", "event-bus"), source));
    }

    @Test
    void osClientRequiresAnApiKeyParameter() {
        var properties = properties(" ", "event-bus");

        var failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> configuration.osClient(properties, keys));

        assertEquals("Missing OS_API_KEY", failure.getMessage());
        verifyNoInteractions(keys);
    }

    @Test
    void commandsRequireAnEventBus() {
        var properties = properties("/address-lookup/os-api-key", null);

        var failure =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> configuration.commands(events, properties));

        assertEquals("Missing EVENT_BUS", failure.getMessage());
    }

    private static AcquisitionProperties properties(String osApiKeyParameter, String eventBus) {
        return new AcquisitionProperties(
                "control-bucket",
                "landing-bucket",
                eventBus,
                osApiKeyParameter,
                "{}",
                1024L,
                null,
                null,
                1024L,
                20,
                Duration.ofSeconds(20),
                Duration.ofSeconds(840));
    }
}
