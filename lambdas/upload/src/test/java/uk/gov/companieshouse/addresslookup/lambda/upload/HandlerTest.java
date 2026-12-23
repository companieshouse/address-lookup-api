package uk.gov.companieshouse.addresslookup.lambda.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.lambda.runtime.Context;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import uk.gov.companieshouse.addresslookup.lambda.upload.config.UploadApplication;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.ReasonCode;
import uk.gov.companieshouse.addresslookup.lambda.upload.service.UploadService;
import uk.gov.companieshouse.logging.StructuredLogger;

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

    @Test
    void logsTheReasonUnderTheDocumentedReasonCodeKey() {
        var logger = (Logger) LoggerFactory.getLogger(StructuredLogger.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        // The shared logback-test.xml sets root to ERROR, which would drop this INFO event.
        logger.setLevel(Level.INFO);
        logger.addAppender(appender);
        try {
            handle(UploadResult.needsAttention(0, ReasonCode.INVALID_COU, "add_gb_builtaddress", "row 3", 75));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(null);
        }

        var logData = assertInstanceOf(Map.class, appender.list.getFirst().getArgumentArray()[0]);
        var data = assertInstanceOf(Map.class, logData.get("data"));
        assertEquals("INVALID_COU", data.get("reason_code"));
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
