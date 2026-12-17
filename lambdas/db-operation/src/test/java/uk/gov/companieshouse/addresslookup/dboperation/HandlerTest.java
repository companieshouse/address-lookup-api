package uk.gov.companieshouse.addresslookup.dboperation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.amazonaws.services.lambda.runtime.Context;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import uk.gov.companieshouse.addresslookup.dboperation.bundle.SnapshotZipExtractor.ExtractedSnapshot;
import uk.gov.companieshouse.addresslookup.dboperation.flyway.Command;
import uk.gov.companieshouse.addresslookup.dboperation.flyway.FlywayRunner;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadCommand;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadOutcome;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadRequest;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadService;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadStatus;
import uk.gov.companieshouse.addresslookup.dboperation.migration.MigrationOutcome;
import uk.gov.companieshouse.addresslookup.dboperation.migration.MigrationRequest;
import uk.gov.companieshouse.addresslookup.dboperation.migration.MigrationService;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;

@ExtendWith(MockitoExtension.class)
class HandlerTest {

    private static final String SNAPSHOT_KEY =
            "address-lookup/db-schema-snapshots/address-lookup-db-1.4.0.zip";
    private static final String VERSION_ID = "v1";
    private static final String SHA256_HEX = "9f2c" + "0".repeat(60);

    @Mock private MigrationService migrationService;
    @Mock private Context lambdaContext;

    private Handler handler;

    @BeforeEach
    void setup() {
        handler = new Handler(
                migrationService,
                () -> {
                    throw new AssertionError("A Flyway command must not build the FULL load service");
                });
    }

    private static MigrationOutcome migrationOutcome(MigrationRequest request, List<String> pending) {
        return new MigrationOutcome(
                request,
                "snapshots",
                new ExtractedSnapshot(Path.of("work"), SHA256_HEX, 10, 1),
                new FlywayRunner.Outcome("2026.004", pending, null, null, null),
                5);
    }

    private static Map<String, Object> buildEventPayload(String command) {
        return Map.of(
                "command",
                command,
                "key",
                SNAPSHOT_KEY,
                "versionId",
                VERSION_ID,
                "sha256",
                SHA256_HEX);
    }

    @Test
    void fullLoadCommandsGoToTheFullLoadServiceAndFlywayCommandsNeverBuildIt() {
        var fullLoadService = org.mockito.Mockito.mock(FullLoadService.class);
        var request = new FullLoadRequest(FullLoadCommand.FULL_STATUS, "26094", "158437");
        var outcome = org.mockito.Mockito.mock(FullLoadOutcome.class);
        Map<String, Object> result = Map.of("status", "IN_PROGRESS");
        when(outcome.status()).thenReturn(FullLoadStatus.IN_PROGRESS);
        when(outcome.toMap()).thenReturn(result);
        when(fullLoadService.handle(org.mockito.ArgumentMatchers.eq(request), org.mockito.ArgumentMatchers.any()))
                .thenReturn(outcome);
        var built = new java.util.concurrent.atomic.AtomicInteger();
        var routed =
                new Handler(
                        migrationService,
                        () -> {
                            built.incrementAndGet();
                            return fullLoadService;
                        });

        var flyway =
                Map.<String, Object>of("command", "info", "key", SNAPSHOT_KEY, "versionId", VERSION_ID, "sha256", SHA256_HEX);
        var infoRequest = new MigrationRequest(Command.INFO, SNAPSHOT_KEY, VERSION_ID, SHA256_HEX);
        when(migrationService.handle(infoRequest)).thenReturn(migrationOutcome(infoRequest, List.of()));
        routed.handleRequest(flyway, lambdaContext);
        assertEquals(0, built.get());

        var full = Map.<String, Object>of("command", "full-status", "dataPackage", "26094", "versionId", "158437");
        assertSame(result, routed.handleRequest(full, lambdaContext));
        routed.handleRequest(full, lambdaContext);
        assertEquals(1, built.get());
    }

    @Test
    void fullLoadFailuresKeepTheirCodeAndUnexpectedOnesAreWrapped() {
        var fullLoadService = org.mockito.Mockito.mock(FullLoadService.class);
        var routed = new Handler(migrationService, () -> fullLoadService);
        var full = Map.<String, Object>of("command", "full-status", "dataPackage", "26094", "versionId", "158437");
        var coded = new MigrationException(MigrationException.Code.FULL_LOAD_FAILED, "unit failed");
        when(fullLoadService.handle(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenThrow(coded)
                .thenThrow(new IllegalArgumentException("boom"));

        assertSame(coded, assertThrows(MigrationException.class, () -> routed.handleRequest(full, lambdaContext)));
        var wrapped = assertThrows(IllegalStateException.class, () -> routed.handleRequest(full, lambdaContext));
        assertEquals("db-migration-lambda command=full-status failed unexpectedly", wrapped.getMessage());
    }

    @Test
    void statusWithoutIdsIsRoutedToTheFullLoadServiceWithNullIds() {
        // Regression: the log fields are built with Map.of, which rejects null values, so a
        // {"command":"full-status"} without IDs used to fail before reaching the service.
        var fullLoadService = org.mockito.Mockito.mock(FullLoadService.class);
        var routed = new Handler(migrationService, () -> fullLoadService);
        var request = new FullLoadRequest(FullLoadCommand.FULL_STATUS, null, null);
        var outcome = org.mockito.Mockito.mock(FullLoadOutcome.class);
        Map<String, Object> result = Map.of("status", "NEEDS_ATTENTION", "reason", "NO_FULL_LOADED");
        when(outcome.status()).thenReturn(FullLoadStatus.NEEDS_ATTENTION);
        when(outcome.toMap()).thenReturn(result);
        when(fullLoadService.handle(org.mockito.ArgumentMatchers.eq(request), org.mockito.ArgumentMatchers.any()))
                .thenReturn(outcome);

        assertSame(result, routed.handleRequest(Map.of("command", "full-status"), lambdaContext));
    }

    @Test
    void validEventIsParsedAndTheServiceResultIsReturned() {
        var expectedRequest =
                new MigrationRequest(Command.INFO, SNAPSHOT_KEY, VERSION_ID, SHA256_HEX);
        var serviceResult = migrationOutcome(expectedRequest, List.of("V2026.005__x.sql"));
        when(migrationService.handle(expectedRequest)).thenReturn(serviceResult);

        var result = handler.handleRequest(buildEventPayload("info"), lambdaContext);

        assertEquals(serviceResult.toMap(), result);
        assertEquals(List.of("V2026.005__x.sql"), result.get("pending"));
    }

    @Test
    void resultWithoutMigrationListsIsStillReturned() {
        var expectedRequest =
                new MigrationRequest(Command.MIGRATE, SNAPSHOT_KEY, VERSION_ID, SHA256_HEX);
        when(migrationService.handle(expectedRequest)).thenReturn(migrationOutcome(expectedRequest, null));

        var result = handler.handleRequest(buildEventPayload("migrate"), lambdaContext);

        assertEquals("SUCCESS", result.get("status"));
    }

    @Test
    void unknownCommandFailsAsInvalidInputWithoutCallingTheService() {
        var unknownCommandPayload = buildEventPayload("clean");
        var migrationException =
                assertThrows(
                        MigrationException.class,
                        () -> handler.handleRequest(unknownCommandPayload, lambdaContext));

        assertEquals(MigrationException.Code.INVALID_INPUT, migrationException.code());
        assertEquals("INVALID_INPUT: Unknown command: clean", migrationException.getMessage());
        verifyNoInteractions(migrationService);
    }

    @Test
    void unexpectedFieldFailsAsInvalidInputWithoutCallingTheService() {
        var eventPayloadWithExtraField =
                Map.<String, Object>of(
                        "command", "migrate",
                        "key", SNAPSHOT_KEY,
                        "versionId", VERSION_ID,
                        "sha256", SHA256_HEX,
                        "locations", "filesystem:/seed");

        var migrationException =
                assertThrows(
                        MigrationException.class,
                        () -> handler.handleRequest(eventPayloadWithExtraField, lambdaContext));

        assertEquals(MigrationException.Code.INVALID_INPUT, migrationException.code());
        verifyNoInteractions(migrationService);
    }

    @Test
    void nullEventFailsAsInvalidInputWithoutCallingTheService() {
        var migrationException =
                assertThrows(
                        MigrationException.class, () -> handler.handleRequest(null, lambdaContext));

        assertEquals(MigrationException.Code.INVALID_INPUT, migrationException.code());
        verifyNoInteractions(migrationService);
    }

    @Test
    void serviceFailureIsRethrownUnchanged() {
        var expectedRequest =
                new MigrationRequest(Command.MIGRATE, SNAPSHOT_KEY, VERSION_ID, SHA256_HEX);
        var serviceFailure =
                new MigrationException(MigrationException.Code.MIGRATION_FAILED, "boom");
        when(migrationService.handle(expectedRequest)).thenThrow(serviceFailure);

        var migrateEventPayload = buildEventPayload("migrate");
        var thrown =
                assertThrows(
                        MigrationException.class,
                        () -> handler.handleRequest(migrateEventPayload, lambdaContext));

        assertSame(serviceFailure, thrown);
    }

    @Test
    void unexpectedFailureIsWrappedWithTheCommandNameAndTheOriginalAsCause() {
        var expectedRequest =
                new MigrationRequest(Command.INFO, SNAPSHOT_KEY, VERSION_ID, SHA256_HEX);
        var unexpectedFailure = new IllegalStateException("kaboom");
        when(migrationService.handle(expectedRequest)).thenThrow(unexpectedFailure);

        var infoEventPayload = buildEventPayload("info");
        var thrown =
                assertThrows(
                        IllegalStateException.class,
                        () -> handler.handleRequest(infoEventPayload, lambdaContext));

        assertEquals("db-migration-lambda command=info failed unexpectedly", thrown.getMessage());
        assertSame(unexpectedFailure, thrown.getCause());
    }
}
