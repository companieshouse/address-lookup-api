package uk.gov.companieshouse.addresslookup.lambda.download;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.read.ListAppender;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.NeedsAttentionException;
import uk.gov.companieshouse.logging.StructuredLogger;

class StructuredLoggingTest {
    @Test
    void productionEncoderIncludesReasonCodeInErrorOutput() throws Exception {
        var productionConfiguration = Handler.class.getClassLoader().getResource("logback.xml");
        assertNotNull(productionConfiguration);
        var structuredLogger = (Logger) LoggerFactory.getLogger(StructuredLogger.class);
        var events = new ListAppender<ILoggingEvent>();
        events.setContext(structuredLogger.getLoggerContext());
        events.start();
        structuredLogger.addAppender(events);
        var productionContext = new LoggerContext();
        try {
            productionContext.putProperty("OTEL_LOG_ENABLED", "false");
            var configurator = new JoranConfigurator();
            configurator.setContext(productionContext);
            configurator.doConfigure(productionConfiguration);
            var consoleAppender =
                    (OutputStreamAppender<ILoggingEvent>) productionContext.getLogger("uk.gov").getAppender("ConsoleAppender");
            assertNotNull(consoleAppender);
            assertTrue(consoleAppender.isStarted());

            uk.gov.companieshouse.logging.LoggerFactory.getLogger(Handler.class.getName())
                    .error(FailedRunReporter.RUN_FAILED_MESSAGE,
                            Map.of("reason_code", NeedsAttentionException.SIZE_MISMATCH,
                                    "status", "NEEDS_ATTENTION"));

            ILoggingEvent event = events.list.getFirst();
            assertEquals(Level.ERROR, event.getLevel());
            String encodedOutput = new String(consoleAppender.getEncoder().encode(event),
                    StandardCharsets.UTF_8);
            var logJson = JSON.readTree(encodedOutput);
            assertTrue(logJson.isObject());
            assertEquals("error", logJson.path("event").asText());
            assertEquals(NeedsAttentionException.SIZE_MISMATCH,
                    logJson.path("data").path("reason_code").asText());
            assertEquals(FailedRunReporter.RUN_FAILED_MESSAGE,
                    logJson.path("data").path("message").asText());
        } finally {
            productionContext.stop();
            structuredLogger.detachAppender(events);
            events.stop();
        }
    }
}
