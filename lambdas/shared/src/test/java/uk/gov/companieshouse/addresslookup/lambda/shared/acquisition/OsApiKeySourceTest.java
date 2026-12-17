package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;

@ExtendWith(MockitoExtension.class)
final class OsApiKeySourceTest {
    private static final String SECRET = "address-lookup/cidev/os-api-key";

    @Mock private SsmClient ssm;

    @Test
    @SuppressWarnings("unchecked")
    void readsTheSecretThroughTheSecretsManagerReferencePath() {
        givenSecret("os-key");

        assertEquals("os-key", new OsApiKeySource(ssm).read(SECRET));

        var captor = ArgumentCaptor.forClass(Consumer.class);
        verify(ssm).getParameter(captor.capture());
        var request = GetParameterRequest.builder();
        captor.getValue().accept(request);
        assertEquals("/aws/reference/secretsmanager/" + SECRET, request.build().name());
        assertTrue(request.build().withDecryption());
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingSecretFails() {
        when(ssm.getParameter(any(Consumer.class))).thenThrow(ParameterNotFoundException.builder().build());
        var source = new OsApiKeySource(ssm);

        var failure = assertThrows(IllegalStateException.class, () -> source.read(SECRET));

        assertEquals("Secret " + SECRET + " does not exist", failure.getMessage());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " "})
    void emptySecretFailsWithoutExposingIt(String value) {
        givenSecret(value);
        var source = new OsApiKeySource(ssm);

        var failure = assertThrows(IllegalArgumentException.class, () -> source.read(SECRET));

        assertEquals("Secret " + SECRET + " is empty", failure.getMessage());
    }

    @SuppressWarnings("unchecked")
    private void givenSecret(String value) {
        when(ssm.getParameter(any(Consumer.class)))
                .thenReturn(GetParameterResponse.builder().parameter(Parameter.builder().value(value).build()).build());
    }
}
