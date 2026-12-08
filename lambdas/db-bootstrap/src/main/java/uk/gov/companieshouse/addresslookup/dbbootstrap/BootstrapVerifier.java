package uk.gov.companieshouse.addresslookup.dbbootstrap;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Checks the ALS-90 acceptance criteria against the live database. Any failure is reported together
 * and makes {@link #verify} throw, so the Lambda returns a FunctionError and the Terraform apply
 * fails.
 */
public final class BootstrapVerifier {

    private static final String TLS_1_3 = "TLSv1.3";

    public enum DatabaseState {
        /** No application objects: the first Flyway run will build everything from V2026.001. */
        EMPTY,
        /** flyway_schema_history exists, so Flyway owns the schema. */
        MIGRATED,
        /**
         * Application objects but no flyway_schema_history: Flyway would stop with a non-empty
         * schema error.
         */
        NOT_EMPTY
    }

    /**
     * Opens a connection as the schema owner. Flyway creates flyway_schema_history as the owner,
     * and the master (rds_superuser, not a superuser) cannot read it.
     */
    @FunctionalInterface
    public interface OwnerConnector {
        Connection connect() throws SQLException;
    }

    public record Report(
            String postgisVersion,
            String awsS3Version,
            String schemaOwner,
            DatabaseState databaseState,
            List<String> objects,
            List<String> tables,
            String flywayVersion,
            Integer failedMigrations,
            String plaintext,
            String sslMinProtocolVersion,
            String connectionTls,
            String tls12,
            String tls13,
            List<String> failures) {}

    private static final String HISTORY_SQL =
            """
                    SELECT n.nspname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = 'public' AND c.relname = 'flyway_schema_history' AND c.relkind IN ('r', 'p')
                    """;

    /**
     * Relations and schemas that are neither system nor owned by an extension (PostGIS's
     * spatial_ref_sys is).
     */
    private static final String OBJECTS_SQL =
            """
                    SELECT name FROM (
                        SELECT n.nspname || '.' || c.relname AS name
                        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                        WHERE c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
                          AND n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg\\_%'
                          AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_class'::regclass
                                          AND d.objid = c.oid AND d.deptype = 'e')
                        UNION ALL
                        SELECT 'schema ' || n.nspname
                        FROM pg_namespace n
                        WHERE n.nspname NOT IN ('pg_catalog', 'information_schema', 'public') AND n.nspname NOT LIKE 'pg\\_%'
                          AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_namespace'::regclass
                                          AND d.objid = n.oid AND d.deptype = 'e')
                    ) objects ORDER BY name LIMIT 20
                    """;

    /** Every application table and view, extension-owned ones excluded; views are suffixed. */
    private static final String TABLES_SQL =
            """
                    SELECT n.nspname || '.' || c.relname
                           || CASE c.relkind WHEN 'v' THEN ' (view)' WHEN 'm' THEN ' (materialized view)' ELSE '' END
                    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE c.relkind IN ('r', 'p', 'v', 'm')
                      AND n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg\\_%'
                      AND NOT c.relispartition
                      AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_class'::regclass
                                      AND d.objid = c.oid AND d.deptype = 'e')
                    ORDER BY 1
                    """;

    /** Excludes the DELETE markers that Flyway repair adds for missing migrations. */
    private static final String FLYWAY_VERSION_SQL =
            """
                    SELECT version FROM public.flyway_schema_history
                    WHERE success AND version IS NOT NULL AND type <> 'DELETE'
                    ORDER BY installed_rank DESC LIMIT 1
                    """;

    private static final String FLYWAY_FAILED_SQL =
            "SELECT count(*) FROM public.flyway_schema_history WHERE NOT success";

    private static final String OWNER_SQL =
            """
                    SELECT r.rolsuper, r.rolcanlogin,
                           CASE WHEN EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'rds_superuser')
                                THEN pg_has_role(r.oid, 'rds_superuser', 'MEMBER') ELSE false END,
                           has_database_privilege(r.oid, current_database(), 'CONNECT'),
                           has_database_privilege(r.oid, current_database(), 'CREATE'),
                           has_schema_privilege(r.oid, 'public', 'USAGE') AND has_schema_privilege(r.oid, 'public', 'CREATE')
                    FROM pg_roles r WHERE r.rolname = ?
                    """;

    private static final String AWS_S3_AVAILABLE_SQL =
            "SELECT 1 FROM pg_available_extensions WHERE name = 'aws_s3'";

    private static final String AWS_S3_VERSION_SQL =
            "SELECT extversion FROM pg_extension WHERE extname = 'aws_s3'";

    /** No row when the role does not exist; checkOwner reports that. */
    private static final String AWS_S3_GRANTS_SQL =
            """
                    SELECT has_schema_privilege(r.oid, 'aws_s3', 'USAGE')
                               AND has_schema_privilege(r.oid, 'aws_commons', 'USAGE'),
                           NOT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                                       WHERE n.nspname IN ('aws_s3', 'aws_commons')
                                         AND NOT has_function_privilege(r.oid, p.oid, 'EXECUTE'))
                    FROM pg_roles r WHERE r.rolname = ?
                    """;

    private final TlsProtocolProbe probe;

    /**
     * @param probe null skips the TLS checks (local PostgreSQL without TLS)
     */
    public BootstrapVerifier(TlsProtocolProbe probe) {
        this.probe = probe;
    }

    /**
     * @param owner opened only when flyway_schema_history exists, to read the Flyway state
     */
    public Report verify(
            Connection master,
            DatabaseCredentials masterCredentials,
            String schemaOwner,
            OwnerConnector owner)
            throws SQLException, IOException, GeneralSecurityException {
        List<String> failures = new ArrayList<>();

        String postgis =
                string(
                        master,
                        "SELECT extversion FROM pg_extension WHERE extname = 'postgis'",
                        null);
        if (postgis == null) {
            failures.add("postgis is not in pg_extension");
        }

        checkOwner(master, masterCredentials.username(), schemaOwner, failures);
        String awsS3 = checkAwsS3(master, schemaOwner, failures);

        List<String> objects = List.of();
        String flywayVersion = null;
        Integer failedMigrations = null;
        DatabaseState state;
        if (string(master, HISTORY_SQL, null) != null) {
            state = DatabaseState.MIGRATED;
            try (Connection ownerConnection = owner.connect()) {
                flywayVersion = string(ownerConnection, FLYWAY_VERSION_SQL, null);
                failedMigrations = count(ownerConnection, FLYWAY_FAILED_SQL);
            }
        } else {
            objects = strings(master, OBJECTS_SQL);
            state = objects.isEmpty() ? DatabaseState.EMPTY : DatabaseState.NOT_EMPTY;
            if (!objects.isEmpty()) {
                failures.add(
                        "database has application objects but no flyway_schema_history, so Flyway"
                                + " would refuse to migrate it: "
                                + objects);
            }
        }

        String plaintext = null;
        String minProtocol = null;
        String connectionTls = null;
        String tls12 = null;
        String tls13 = null;
        if (probe != null) {
            minProtocol =
                    string(
                            master,
                            "SELECT current_setting('ssl_min_protocol_version', true)",
                            null);
            connectionTls =
                    string(
                            master,
                            "SELECT version FROM pg_stat_ssl WHERE pid = pg_backend_pid()",
                            null);
            checkTlsSettings(minProtocol, connectionTls, failures);
            // rds.force_ssl is not readable on Aurora, so check its effect: a client without TLS is
            // refused.
            TlsProtocolProbe.Outcome noTls =
                    probe.plaintext(
                            masterCredentials.host(),
                            masterCredentials.port(),
                            masterCredentials.database());
            plaintext = noTls.result().name();
            if (noTls.result() != TlsProtocolProbe.Result.REFUSED) {
                failures.add("a client without TLS was not refused: " + noTls);
            }
            TlsProtocolProbe.Outcome old =
                    probe.probe(masterCredentials.host(), masterCredentials.port(), "TLSv1.2");
            TlsProtocolProbe.Outcome current =
                    probe.probe(masterCredentials.host(), masterCredentials.port(), TLS_1_3);
            tls12 = old.result().name();
            tls13 = current.result().name();
            if (old.result() != TlsProtocolProbe.Result.REFUSED) {
                failures.add("a TLS 1.2 client was not refused: " + old);
            }
            if (current.result() != TlsProtocolProbe.Result.ACCEPTED) {
                failures.add("a TLS 1.3 client was not accepted: " + current);
            }
        }

        Report report =
                new Report(
                        postgis,
                        awsS3,
                        schemaOwner,
                        state,
                        objects,
                        strings(master, TABLES_SQL),
                        flywayVersion,
                        failedMigrations,
                        plaintext,
                        minProtocol,
                        connectionTls,
                        tls12,
                        tls13,
                        List.copyOf(failures));
        if (!failures.isEmpty()) {
            throw new VerificationException(report);
        }
        return report;
    }

    private static void checkTlsSettings(
            String minProtocol, String connectionTls, List<String> failures) {
        if (!TLS_1_3.equals(minProtocol)) {
            failures.add("ssl_min_protocol_version is " + minProtocol + ", expected " + TLS_1_3);
        }
        if (!TLS_1_3.equals(connectionTls)) {
            failures.add("this connection uses " + connectionTls + ", expected " + TLS_1_3);
        }
    }

    private static void checkOwner(
            Connection master, String masterUsername, String owner, List<String> failures)
            throws SQLException {
        if (owner.equals(masterUsername)) {
            failures.add("the schema owner is the master user");
        }
        try (PreparedStatement statement = master.prepareStatement(OWNER_SQL)) {
            statement.setString(1, owner);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    failures.add("role " + owner + " does not exist");
                    return;
                }
                if (rs.getBoolean(1)) {
                    failures.add(owner + " is a superuser");
                }
                if (!rs.getBoolean(2)) {
                    failures.add(owner + " cannot log in");
                }
                if (rs.getBoolean(3)) {
                    failures.add(owner + " is a member of rds_superuser");
                }
                if (!rs.getBoolean(4) || !rs.getBoolean(5)) {
                    failures.add(owner + " lacks CONNECT or CREATE on the database");
                }
                if (!rs.getBoolean(6)) {
                    failures.add(owner + " lacks USAGE or CREATE on schema public");
                }
            }
        }
    }

    /**
     * Aurora only: aws_s3 is installed and the schema owner can run the FULL import. Returns the
     * installed version, or null where aws_s3 is not available (local PostgreSQL).
     */
    private static String checkAwsS3(Connection master, String owner, List<String> failures)
            throws SQLException {
        if (string(master, AWS_S3_AVAILABLE_SQL, null) == null) {
            return null;
        }
        String version = string(master, AWS_S3_VERSION_SQL, null);
        if (version == null) {
            failures.add("aws_s3 is not in pg_extension");
            return null;
        }
        try (PreparedStatement statement = master.prepareStatement(AWS_S3_GRANTS_SQL)) {
            statement.setString(1, owner);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    if (!rs.getBoolean(1)) {
                        failures.add(owner + " lacks USAGE on schema aws_s3 or aws_commons");
                    }
                    if (!rs.getBoolean(2)) {
                        failures.add(owner + " lacks EXECUTE on aws_s3 or aws_commons functions");
                    }
                }
            }
        }
        return version;
    }

    private static String string(Connection connection, String sql, String parameter)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            if (parameter != null) {
                statement.setString(1, parameter);
            }
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static int count(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static List<String> strings(Connection connection, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    /** Thrown when any check fails; carries the full report. */
    public static final class VerificationException extends IllegalStateException {

        private final transient Report report;

        VerificationException(Report report) {
            super("Database is not ready for Flyway: " + String.join("; ", report.failures()));
            this.report = report;
        }

        public Report report() {
            return report;
        }
    }
}
