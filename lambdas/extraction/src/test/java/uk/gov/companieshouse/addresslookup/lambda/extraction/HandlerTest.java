package uk.gov.companieshouse.addresslookup.lambda.extraction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.amazonaws.services.lambda.runtime.Context;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.s3.model.S3Exception;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ArchiveValidationException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.CsvHeaderException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.ExtractionFailureException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.MissingPrimaryCsvException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.PermanentExtractionException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.exception.TransientExtractionException;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.ExtractionComponent;
import uk.gov.companieshouse.addresslookup.lambda.extraction.service.ExtractionResult;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.AcquisitionApplication;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport;

@ExtendWith(MockitoExtension.class)
class HandlerTest {
    @Mock private ExtractionComponent service;
    @Mock private Context context;

    private Handler handler;

    private static final Map<String, Object> TEST_EVENT =
            Map.of("mode", "FULL", "versions", Map.of("data_package", "24833", "version_id", "150450"));
    private static final ExtractionResult TEST_RESPONSE =
            new ExtractionResult(
                    ExtractionResult.Status.COMPLETE,
                    "FULL",
                    "MONTHLY",
                    null,
                    new ExtractionResult.Version("24833", "150450"),
                    2,
                    0,
                    List.of());

    @BeforeEach
    void setup() {
        try (MockedStatic<AcquisitionApplication> mockApp =
                Mockito.mockStatic(AcquisitionApplication.class)) {
            mockApp
                    .when(() -> AcquisitionApplication.start(ExtractionComponent.class))
                    .thenReturn(service);
            handler = new Handler();
        }
    }

    @Test
    void returnsFullExtractionResult() throws Exception {
        Mockito.when(service.extract(TEST_EVENT, context)).thenReturn(TEST_RESPONSE);

        assertEquals(
                RuntimeSupport.JSON.readTree(
                        """
                                {"status":"COMPLETE","mode":"FULL","feed":"MONTHLY","reason":null,
                                 "version":{"data_package":"24833","version_id":"150450"},
                                 "filesDone":2,"filesRemaining":0,"failed":[]}
                                """),
                RuntimeSupport.JSON.readTree(invoke()));
    }

    @Test
    void serializesNeedsAttentionResultAtResponseBoundary() throws Exception {
        Mockito.when(service.extract(TEST_EVENT, context))
                .thenReturn(new ExtractionResult(
                        ExtractionResult.Status.NEEDS_ATTENTION,
                        "FULL",
                        "MONTHLY",
                        "THREATS_FOUND",
                        new ExtractionResult.Version("24833", "150450"),
                        0,
                        1,
                        List.of(new ExtractionResult.Failure("file.zip", true, "THREATS_FOUND"))));

        assertEquals(
                RuntimeSupport.JSON.readTree(
                        """
                                {"status":"NEEDS_ATTENTION","mode":"FULL","feed":"MONTHLY",
                                 "reason":"THREATS_FOUND",
                                 "version":{"data_package":"24833","version_id":"150450"},
                                 "filesDone":0,"filesRemaining":1,
                                 "failed":[{"file":"file.zip","needsAttention":true,"lastError":"THREATS_FOUND"}]}
                                """),
                RuntimeSupport.JSON.readTree(invoke()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "[]", "true", "\"not an object\"", "{broken"})
    void rejectsMalformedOrNonObjectInputAsPermanent(String input) {
        var event = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
        var output = new ByteArrayOutputStream();
        var thrown =
                assertThrows(
                        PermanentExtractionException.class,
                        () -> handler.handleRequest(event, output, context));

        assertEquals("extraction failed {Invalid extraction request}", thrown.getMessage());
        Mockito.verifyNoInteractions(service);
    }

    @Test
    void rejectsNullInputAsPermanent() {
        var event = new ByteArrayInputStream("null".getBytes(StandardCharsets.UTF_8));
        var output = new ByteArrayOutputStream();
        var thrown =
                assertThrows(
                        PermanentExtractionException.class,
                        () -> handler.handleRequest(event, output, context));

        assertEquals("extraction failed {Invalid extraction request}", thrown.getMessage());
        Mockito.verifyNoInteractions(service);
    }

    @Test
    void leavesResponseWriteFailureAsIOException() throws Exception {
        Mockito.when(service.extract(TEST_EVENT, context)).thenReturn(TEST_RESPONSE);
        var writeFailure = new IOException("Response stream closed");
        OutputStream output =
                new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        throw writeFailure;
                    }
                };
        var input = new ByteArrayInputStream(RuntimeSupport.JSON.writeValueAsBytes(TEST_EVENT));

        var thrown =
                assertThrows(
                        IOException.class,
                        () -> handler.handleRequest(input, output, context));

        assertSame(writeFailure, thrown);
    }

    @Test
    void failsInvocationForExtractionError() throws Exception {
        var failure = new IllegalArgumentException("Invalid FULL request");
        Mockito.when(service.extract(TEST_EVENT, context)).thenThrow(failure);

        var thrown =
                assertThrows(
                        PermanentExtractionException.class,
                        this::invoke);
        assertSame(failure, thrown.getCause());
    }

    @Test
    void classifiesDeadlineAsTransient() throws Exception {
        var failure = new IOException("Multipart upload deadline approaching");
        Mockito.when(service.extract(TEST_EVENT, context)).thenThrow(failure);

        assertThrows(
                TransientExtractionException.class,
                this::invoke);
    }

    @Test
    void classifiesS3ServerErrorAsTransientAndNotFoundAsPermanent() throws Exception {
        Mockito.when(service.extract(TEST_EVENT, context))
                .thenThrow(S3Exception.builder().statusCode(503).build())
                .thenThrow(S3Exception.builder().statusCode(404).build());

        assertThrows(
                TransientExtractionException.class,
                this::invoke);
        assertThrows(
                PermanentExtractionException.class,
                this::invoke);
    }

    @ParameterizedTest
    @MethodSource("validationFailures")
    void classifiesValidationFailureAsPermanent(IOException failure) throws Exception {
        Mockito.when(service.extract(TEST_EVENT, context)).thenThrow(failure);

        var thrown =
                assertThrows(
                        PermanentExtractionException.class,
                        this::invoke);
        assertSame(failure, thrown.getCause());
    }

    static Stream<IOException> validationFailures() {
        return Stream.of(
                new ArchiveValidationException("Unexpected ZIP member path"),
                new CsvHeaderException("Header mismatch"),
                new MissingPrimaryCsvException("CSV_NOT_FOUND"),
                new ZipException("invalid CEN header"));
    }

    @Test
    void namesExceptionWhenMessageIsNull() throws Exception {
        Mockito.when(service.extract(TEST_EVENT, context)).thenThrow(new IllegalStateException());

        var thrown =
                assertThrows(
                        ExtractionFailureException.class,
                        this::invoke);
        assertEquals("extraction failed {IllegalStateException}", thrown.getMessage());
    }

    @Test
    void wrapsIOException() throws Exception {
        var failure = new IOException("Something went wrong!!");
        Mockito.when(service.extract(TEST_EVENT, context)).thenThrow(failure);

        var thrown =
                assertThrows(
                        TransientExtractionException.class,
                        this::invoke);
        assertEquals("extraction failed {Something went wrong!!}", thrown.getMessage());
        assertSame(failure, thrown.getCause());
    }

    private String invoke() throws IOException {
        var input =
                new ByteArrayInputStream(RuntimeSupport.JSON.writeValueAsBytes(TEST_EVENT));
        var output = new ByteArrayOutputStream();
        handler.handleRequest(input, output, context);
        return output.toString(StandardCharsets.UTF_8);
    }
}
