package uk.gov.companieshouse.addresslookup.dboperation.connection;

import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.DATABASE_UNAVAILABLE;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Properties;
import uk.gov.companieshouse.addresslookup.dboperation.credentials.DatabaseCredentials;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;

/**
 * Opens schema-owner connections. Flyway asks for more than one per run (its schema history lock
 * uses a second), so it gets a factory, not a single connection.
 */
@FunctionalInterface
public interface ConnectionFactory {
    /** Passed to the JDBC driver as a string property. */
    String CONNECT_TIMEOUT_SECONDS = "10";

    String APPLICATION_NAME = "address-lookup-db-operation";

    Connection open(DatabaseCredentials credentials);

    /**
     * Opens a connection whose socket read timeout is set, so a hung server cannot hold the Lambda
     * past its run. Factories that ignore the timeout fall back to {@link #open}.
     */
    default Connection open(DatabaseCredentials credentials, Duration socketTimeout) {
        return open(credentials);
    }

    static ConnectionFactory jdbc() {
        return new ConnectionFactory() {
            @Override
            public Connection open(DatabaseCredentials credentials) {
                return connect(credentials, null);
            }

            @Override
            public Connection open(DatabaseCredentials credentials, Duration socketTimeout) {
                return connect(credentials, socketTimeout);
            }
        };
    }

    private static Connection connect(DatabaseCredentials credentials, Duration socketTimeout) {
        var props = new Properties();
        props.setProperty("user", credentials.username());
        props.setProperty("password", credentials.password());
        props.setProperty("connectTimeout", CONNECT_TIMEOUT_SECONDS);
        props.setProperty("ApplicationName", APPLICATION_NAME);
        if (socketTimeout != null)
            props.setProperty("socketTimeout", String.valueOf(Math.max(1, socketTimeout.toSeconds())));
        try {
            return DriverManager.getConnection(credentials.jdbcUrl(), props);
        } catch (SQLException e) {
            // The driver message and cause can include the full URL, so they are left out.
            throw new MigrationException(
                    DATABASE_UNAVAILABLE,
                    "Cannot connect to "
                            + credentials.sanitisedJdbcUrl()
                            + " (SQLState "
                            + e.getSQLState()
                            + ")");
        }
    }
}
