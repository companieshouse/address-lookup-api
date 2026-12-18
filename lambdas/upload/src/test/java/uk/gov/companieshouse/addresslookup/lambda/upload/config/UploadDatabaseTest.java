package uk.gov.companieshouse.addresslookup.lambda.upload.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;

/** Credentials come from one decrypted SSM parameter per invocation; failures name the parameter, never the value. */
class UploadDatabaseTest {
    private static final String PARAMETER = "/address-lookup/upload/db";
    private static final String CREDENTIALS =
            "{\"host\":\"db.example\",\"dbname\":\"os_data\",\"username\":\"upload\",\"password\":\"s3cret\"}";

    private final SsmClient ssm = mock(SsmClient.class);

    @Test
    void opensFromTheDecryptedSsmParameter() {
        stubParameter(CREDENTIALS);

        // The pool itself is proved against a real database by UploadCouApplyIT; here only the
        // wiring matters, so the data source is intercepted before it can connect.
        try (var pools = mockConstruction(HikariDataSource.class)) {
            try (var database = UploadDatabase.open(ssm, PARAMETER)) {
                assertNotNull(database);
            }
            assertEquals(1, pools.constructed().size());
            verify(pools.constructed().get(0)).close();
        }

        verify(ssm).getParameter(ArgumentMatchers.<Consumer<GetParameterRequest.Builder>>any());
    }

    @Test
    void aMissingParameterFailsLoudlyNamingOnlyTheParameter() {
        var missing = mock(ParameterNotFoundException.class);
        when(ssm.getParameter(ArgumentMatchers.<Consumer<GetParameterRequest.Builder>>any()))
                .thenThrow(missing);

        var e = assertThrows(IllegalStateException.class, () -> UploadDatabase.open(ssm, PARAMETER));

        assertEquals("Parameter " + PARAMETER + " does not exist", e.getMessage());
        assertSame(missing, e.getCause());
    }

    @Test
    void invalidCredentialJsonPropagatesWithoutTheValue() {
        stubParameter("host=s3cret");

        var e = assertThrows(IllegalArgumentException.class, () -> UploadDatabase.open(ssm, PARAMETER));

        assertEquals("Database credentials are not valid JSON", e.getMessage());
    }

    private void stubParameter(String value) {
        when(ssm.getParameter(ArgumentMatchers.<Consumer<GetParameterRequest.Builder>>any()))
                .thenReturn(
                        GetParameterResponse.builder()
                                .parameter(Parameter.builder().name(PARAMETER).value(value).build())
                                .build());
    }
}
