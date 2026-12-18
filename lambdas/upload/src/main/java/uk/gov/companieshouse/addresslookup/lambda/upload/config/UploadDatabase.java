package uk.gov.companieshouse.addresslookup.lambda.upload.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * Opens the single database connection an apply runs on, in the style of db-operation: the environment
 * holds the SSM parameter <em>name</em>, the value is read at runtime through the SSM endpoint and
 * never logged. The parameter is re-read per invocation, so a rotated password needs no redeploy.
 */
public final class UploadDatabase implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(UploadDatabase.class.getName());

    private final HikariDataSource dataSource;

    private UploadDatabase(HikariDataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Reads the credentials from SSM and opens a one-connection pool.

     * @param parameterName the SecureString parameter holding the credentials JSON
     */
    public static UploadDatabase open(SsmClient ssm, String parameterName) {
        // Only the parameter name is logged, never its value.
        LOG.info("Reading upload database credentials", Map.of("parameter", parameterName));
        String json;
        try {
            json =
                    ssm.getParameter(b -> b.name(parameterName).withDecryption(true))
                            .parameter()
                            .value();
        } catch (ParameterNotFoundException e) {
            throw new IllegalStateException(
                    "Parameter " + parameterName + " does not exist", e);
        }
        UploadDbCredentials credentials = UploadDbCredentials.fromJson(json);

        var config = new HikariConfig();
        config.setJdbcUrl(credentials.jdbcUrl());
        config.setUsername(credentials.username());
        config.setPassword(credentials.password());
        // One connection per run: reserved concurrency 1 makes this the whole workload.
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(10_000);
        config.addDataSourceProperty("connectTimeout", "10");
        // Above CouApplier's 5-minute statement_timeout, so the server's cancel arrives first; this only
        // ends a read on a connection that has silently gone away.
        config.addDataSourceProperty("socketTimeout", "330");
        config.addDataSourceProperty("ApplicationName", "address-lookup-upload");
        // A server error's Detail can quote the failing row (address data); keep it out of messages.
        config.addDataSourceProperty("logServerErrorDetail", "false");
        return new UploadDatabase(new HikariDataSource(config));
    }

    /** A fresh connection; the applier turns autoCommit off and owns commit and rollback. */
    public Connection connection() throws SQLException {
        return dataSource.getConnection();
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
