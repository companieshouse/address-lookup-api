package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;

import java.util.function.Consumer;

@ExtendWith(MockitoExtension.class)
final class OsApiKeySourceTest {
    private static final String PARAMETER = "/address-lookup/cidev/os-api-key";
    private static final String SECRET_ARN =
            "arn:aws:secretsmanager:eu-west-2:000000000000:secret:address-lookup-os-api-key";

    @Mock private SsmClient ssm;
    @Mock private SecretsManagerClient secrets;

    @Test
    @SuppressWarnings("unchecked")
    void readsTheSecretReferencedByTheParameter() {
        givenParameter(SECRET_ARN);
        when(secrets.getSecretValue(any(Consumer.class)))
                .thenReturn(GetSecretValueResponse.builder().secretString("os-key").build());

        assertEquals("os-key", new OsApiKeySource(ssm, secrets).read(PARAMETER));

        var parameterRequest = ArgumentCaptor.forClass(Consumer.class);
        verify(ssm).getParameter(parameterRequest.capture());
        var parameter = GetParameterRequest.builder();
        parameterRequest.getValue().accept(parameter);
        assertEquals(PARAMETER, parameter.build().name());

        var secretRequest = ArgumentCaptor.forClass(Consumer.class);
        verify(secrets).getSecretValue(secretRequest.capture());
        var secret = GetSecretValueRequest.builder();
        secretRequest.getValue().accept(secret);
        assertEquals(SECRET_ARN, secret.build().secretId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingParameterFailsWithoutReadingASecret() {
        when(ssm.getParameter(any(Consumer.class)))
                .thenThrow(ParameterNotFoundException.builder().build());
        var source = new OsApiKeySource(ssm, secrets);

        var failure = assertThrows(IllegalStateException.class, () -> source.read(PARAMETER));

        assertEquals("Parameter " + PARAMETER + " does not exist", failure.getMessage());
        verifyNoInteractions(secrets);
    }

    @Test
    @SuppressWarnings("unchecked")
    void emptySecretFailsWithoutExposingIt() {
        givenParameter(SECRET_ARN);
        when(secrets.getSecretValue(any(Consumer.class)))
                .thenReturn(GetSecretValueResponse.builder().secretString(" ").build());
        var source = new OsApiKeySource(ssm, secrets);

        var failure = assertThrows(IllegalArgumentException.class, () -> source.read(PARAMETER));

        assertEquals("Secret referenced by " + PARAMETER + " is empty", failure.getMessage());
        assertFalse(failure.getMessage().contains(SECRET_ARN));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " "})
    void emptyParameterFailsWithoutReadingASecret(String value) {
        givenParameter(value);
        var source = new OsApiKeySource(ssm, secrets);

        var failure = assertThrows(IllegalArgumentException.class, () -> source.read(PARAMETER));

        assertEquals("Parameter " + PARAMETER + " is empty", failure.getMessage());
        verifyNoInteractions(secrets);
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingSecretFailsWithoutExposingItsId() {
        givenParameter(SECRET_ARN);
        when(secrets.getSecretValue(any(Consumer.class)))
                .thenThrow(ResourceNotFoundException.builder().build());
        var source = new OsApiKeySource(ssm, secrets);

        var failure = assertThrows(IllegalStateException.class, () -> source.read(PARAMETER));

        assertEquals(
                "Secret referenced by " + PARAMETER + " does not exist", failure.getMessage());
        assertFalse(failure.getMessage().contains(SECRET_ARN));
    }

    @Test
    @SuppressWarnings("unchecked")
    void binarySecretWithoutAStringFails() {
        givenParameter(SECRET_ARN);
        when(secrets.getSecretValue(any(Consumer.class)))
                .thenReturn(GetSecretValueResponse.builder().build());
        var source = new OsApiKeySource(ssm, secrets);

        var failure = assertThrows(IllegalArgumentException.class, () -> source.read(PARAMETER));

        assertEquals("Secret referenced by " + PARAMETER + " is empty", failure.getMessage());
    }

    @SuppressWarnings("unchecked")
    private void givenParameter(String value) {
        when(ssm.getParameter(any(Consumer.class)))
                .thenReturn(
                        GetParameterResponse.builder()
                                .parameter(Parameter.builder().value(value).build())
                                .build());
    }
}
