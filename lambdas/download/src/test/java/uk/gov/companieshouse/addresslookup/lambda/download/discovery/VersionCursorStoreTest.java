package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.shared.acquisition.AcquisitionProperties;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;

class VersionCursorStoreTest {
    private static final VersionCursor CURSOR = new VersionCursor("20780", "130989", "2026-12-01");

    private final S3Client s3 = mock(S3Client.class);
    private final AcquisitionProperties properties = mock(AcquisitionProperties.class);

    @Test
    void saveFailsTransientlyWhenS3RejectsThePut() {
        S3Exception rejected = (S3Exception) S3Exception.builder().message("denied").build();
        when(properties.controlBucket()).thenReturn("control-bucket");
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenThrow(rejected);

        TransientFailureException failure =
                assertThrows(
                        TransientFailureException.class,
                        () -> new VersionCursorStore(s3, properties, JSON).save(CURSOR));

        assertSame(rejected, failure.getCause());
    }

    @Test
    void saveFailsPermanentlyWhenTheCursorCannotBeWritten() throws Exception {
        ObjectMapper failingMapper = mock(ObjectMapper.class);
        when(failingMapper.writeValueAsString(any()))
                .thenThrow(new JsonParseException(null, "Error writing payload String"));

        PermanentFailureException failure =
                assertThrows(
                        PermanentFailureException.class,
                        () -> new VersionCursorStore(s3, properties, failingMapper).save(CURSOR));

        assertEquals(JsonParseException.class, failure.getCause().getClass());
    }
}
