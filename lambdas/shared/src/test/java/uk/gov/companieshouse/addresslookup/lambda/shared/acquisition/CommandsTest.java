package uk.gov.companieshouse.addresslookup.lambda.shared.acquisition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.JSON;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequest;
import software.amazon.awssdk.services.eventbridge.model.PutEventsResponse;

import java.util.Map;
import java.util.function.Consumer;

@ExtendWith(MockitoExtension.class)
final class CommandsTest {
    @Mock private EventBridgeClient events;
    private Commands commands;

    @BeforeEach
    void setUp() {
        commands = new Commands(events, "test-bus", JSON);
    }

    @Test
    void sendsDownloadCommand() {
        when(events.putEvents(any(Consumer.class)))
                .thenAnswer(
                        invocation -> {
                            Consumer<PutEventsRequest.Builder> configure =
                                    invocation.getArgument(0);
                            var request = PutEventsRequest.builder();
                            configure.accept(request);
                            var entry = request.build().entries().getFirst();
                            assertEquals("test-bus", entry.eventBusName());
                            assertEquals("os.acquisition", entry.source());
                            assertEquals("DOWNLOAD", entry.detailType());
                                assertEquals(
                                        Map.of("planKey", "plan.json", "dataset", "dataset"),
                                        JSON.readValue(entry.detail(), Map.class));

                            return PutEventsResponse.builder().failedEntryCount(0).build();
                        });

        commands.send("DOWNLOAD", "plan.json", "dataset");

    }

    @Test
    void retiredIngestionCommandsCannotPublishEvents() {
        var payload = Map.<String, Object>of();
        var failure =
                assertThrows(
                        UnsupportedOperationException.class,
                        () -> commands.sendIngestion("ExtractRequested", payload));
        assertEquals("Scan ingestion events have been retired", failure.getMessage());
        verifyNoInteractions(events);
    }

    @Test
    void wrapsSerialisationFailure() throws Exception {
        var json = mock(ObjectMapper.class);
        var failure = new JsonProcessingException("serialisation failed") {};
        when(json.writeValueAsString(any())).thenThrow(failure);
        var failingCommands = new Commands(events, "test-bus", json);

        var thrown =
                assertThrows(
                        Commands.CommandDispatchException.class,
                        () -> failingCommands.send("DOWNLOAD", "plan.json", "dataset"));

        assertEquals(failure, thrown.getCause());
        verifyNoInteractions(events);
    }

    @Test
    void reportsRejectedEntries() {
        when(events.putEvents(any(Consumer.class)))
                .thenReturn(PutEventsResponse.builder().failedEntryCount(1).build());

        var thrown =
                assertThrows(
                        Commands.CommandDispatchException.class,
                        () -> commands.send("DOWNLOAD", "plan.json", "dataset"));

        assertTrue(thrown.getMessage().contains("EventBridge rejected command"));
    }

    @Test
    void wrapsSdkFailure() {
        var failure = EventBridgeException.builder().message("Service unavailable").build();
        when(events.putEvents(any(Consumer.class))).thenThrow(failure);

        var thrown =
                assertThrows(
                        Commands.CommandDispatchException.class,
                        () -> commands.send("DOWNLOAD", "plan.json", "dataset"));

        assertEquals(failure, thrown.getCause());
    }
}
