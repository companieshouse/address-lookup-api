package uk.gov.companieshouse.addresslookup.lambda.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.amazonaws.services.lambda.runtime.Context;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadApplication;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.UploadService;

/** The handler is the Lambda entry point: delegate, add the peak memory, log the outcome, return it. */
class HandlerTest {
    @Test
    void delegatesToTheServiceAndReturnsItsResult() {
        var result = UploadResult.applied(2, 900);

        var returned = handle(result);

        assertEquals(result, returned.withPeakHeapMb(result.peakHeapMb()));
    }

    @Test
    void passesANeedsAttentionResultThroughForTheMetricFilter() {
        var result = UploadResult.needsAttention(0, ReasonCode.INVALID_COU, "add_gb_builtaddress", "row 3", 75);

        var returned = handle(result);

        assertEquals(UploadResult.Status.NEEDS_ATTENTION, returned.status());
        assertEquals(ReasonCode.INVALID_COU, returned.reason());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyOutcome")
    void recordsThePeakMemoryOnEveryOutcome(UploadResult result) {
        var returned = handle(result);

        assertEquals(result.status(), returned.status());
        assertTrue(returned.peakHeapMb() > 0, "peak heap was not recorded: " + returned);
    }

    static Stream<UploadResult> everyOutcome() {
        return Stream.of(
                UploadResult.applied(1, 10),
                UploadResult.waiting(0, "unpack incomplete", 10),
                UploadResult.needsAttention(0, ReasonCode.COU_TOO_LARGE, null, "row limit", 10),
                UploadResult.nothingToDo(10));
    }

    private static UploadResult handle(UploadResult result) {
        var service = mock(UploadService.class);
        var context = mock(Context.class);
        when(service.run(context)).thenReturn(result);
        try (var application = mockStatic(UploadApplication.class)) {
            application.when(() -> UploadApplication.start(UploadService.class)).thenReturn(service);
            var returned = new Handler().handleRequest(Map.of(), context);
            verify(service).run(context);
            return returned;
        }
    }
}
