package uk.gov.companieshouse.addresslookup.dboperation;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import java.util.Map;
import java.util.function.Supplier;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadCommand;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadOutcome;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadRequest;
import uk.gov.companieshouse.addresslookup.dboperation.fullload.FullLoadService;
import uk.gov.companieshouse.addresslookup.dboperation.migration.MigrationOutcome;
import uk.gov.companieshouse.addresslookup.dboperation.migration.MigrationRequest;
import uk.gov.companieshouse.addresslookup.dboperation.migration.MigrationService;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * Invoked synchronously by the DB pipeline. A thrown {@link MigrationException} surfaces to the
 * caller as {@code FunctionError}, with {@code errorMessage} of the form {@code CODE: detail}.
 */
public final class Handler implements RequestHandler<Map<String, Object>, Map<String, Object>> {
    private static final Logger LOG = LoggerFactory.getLogger(Handler.class.getName());
    private static final String COMMAND = "command";
    private static final String VERSION_ID = "versionId";
    private static final String STATUS = "status";
    private static final String DURATION_MS = "durationMs";

    private final MigrationService service;
    private final Supplier<FullLoadService> fullLoadService;

    public Handler() {
        this(new LambdaEnvironment(System.getenv()));
    }

    /** The FULL load service is built on first use, so the Flyway commands never need its configuration. */
    private Handler(LambdaEnvironment environment) {
        this(environment.migrationService(), environment::fullLoadService);
    }

    Handler(MigrationService service, Supplier<FullLoadService> fullLoadService) {
        this.service = service;
        this.fullLoadService = new LazySupplier<>(fullLoadService);
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> event, Context context) {
        if (event != null && FullLoadCommand.find(event.get(COMMAND)).isPresent())
            return handleFullLoad(event, context);
        return handleMigration(event);
    }

    private Map<String, Object> handleMigration(Map<String, Object> event) {
        // Stays "unknown" when the request cannot be parsed, so the failure log shows command=unknown.
        String command = "unknown";
        try {
            MigrationRequest request = MigrationRequest.parse(event);
            command = request.command().wireName();
            LOG.info(
                    "db-migration-lambda start",
                    Map.of(
                            COMMAND, command,
                            "key", request.key(),
                            VERSION_ID, request.versionId(),
                            "sha256", request.sha256()));
            MigrationOutcome result = service.handle(request);
            LOG.info(
                    "db-migration-lambda finished",
                    Map.of(
                            COMMAND, command,
                            STATUS, MigrationOutcome.SUCCESS_STATUS,
                            "schemaVersion", String.valueOf(result.schemaVersion()),
                            "summary", result.summary(),
                            DURATION_MS, String.valueOf(result.durationMillis())));
            return result.toMap();
        } catch (RuntimeException e) {
            throw failure(command, e);
        }
    }

    private Map<String, Object> handleFullLoad(Map<String, Object> event, Context context) {
        FullLoadRequest request = FullLoadRequest.parse(event);
        String command = request.command().wireName();
        // full-status may be invoked without IDs, and Map.of rejects null values, so the IDs are
        // stringified and logged as "null" when the request leaves them out.
        String dataPackage = String.valueOf(request.dataPackage());
        String versionId = String.valueOf(request.versionId());
        LOG.info(
                "db-migration-lambda full load start",
                Map.of(COMMAND, command, "dataPackage", dataPackage, VERSION_ID, versionId));
        try {
            FullLoadOutcome result = fullLoadService.get().handle(request, context::getRemainingTimeInMillis);
            LOG.info(
                    "db-migration-lambda full load finished",
                    Map.of(
                            COMMAND, command,
                            "dataPackage", dataPackage,
                            VERSION_ID, versionId,
                            STATUS, result.status().name(),
                            "unit", result.unit().orElse("null"),
                            "reason", result.reason().orElse("null"),
                            DURATION_MS, String.valueOf(result.durationMillis())));
            return result.toMap();
        } catch (RuntimeException e) {
            throw failure(command, e);
        }
    }

    /** Coded failures already read {@code CODE: detail}, so they surface unchanged; anything else is wrapped. */
    private static RuntimeException failure(String command, RuntimeException cause) {
        if (cause instanceof MigrationException)
            return cause;
        return new IllegalStateException("db-migration-lambda command=" + command + " failed unexpectedly", cause);
    }

    private static final class LazySupplier<T> implements Supplier<T> {
        private final Supplier<T> delegate;
        private T value;

        LazySupplier(Supplier<T> delegate) {
            this.delegate = delegate;
        }

        @Override
        public synchronized T get() {
            if (value == null)
                value = delegate.get();
            return value;
        }
    }
}
