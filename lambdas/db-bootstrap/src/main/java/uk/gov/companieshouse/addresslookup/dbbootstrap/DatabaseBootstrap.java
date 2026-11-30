package uk.gov.companieshouse.addresslookup.dbbootstrap;

import org.postgresql.PGConnection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

/**
 * Prepares the database before the first Flyway run, connected as the master user. Idempotent:
 * re-running it (for example after a password rotation in Vault) only resets the schema owner's
 * password and re-applies grants. It never creates schemas or tables, so the database stays empty
 * for Flyway's V2026.001 baseline.
 */
public final class DatabaseBootstrap {

    static final String UPLOAD_ROLE = "als_upload";

    private DatabaseBootstrap() {}

    public static void bootstrap(
            Connection master, String masterUsername, DatabaseCredentials owner)
            throws SQLException {
        DatabaseCredentials.require(
                !owner.username().equals(masterUsername),
                "The schema owner must not be the master user");
        boolean autoCommit = master.getAutoCommit();
        master.setAutoCommit(true);
        try {
            // Installed as the master (rds_superuser) so the baseline's CREATE EXTENSION IF NOT
            // EXISTS is
            // a no-op.
            execute(master, "CREATE EXTENSION IF NOT EXISTS postgis");

            if (roleExists(master, owner.username())) {
                execute(master, quoted(master, "ALTER ROLE %I LOGIN", owner.username()));
            } else {
                execute(master, quoted(master, "CREATE ROLE %I LOGIN", owner.username()));
            }
            // Hashed client side (SCRAM), so the plaintext never reaches the server or its logs.
            char[] password = owner.password().toCharArray();
            try {
                master.unwrap(PGConnection.class)
                        .alterUserPassword(owner.username(), password, "scram-sha-256");
            } finally {
                Arrays.fill(password, '\0');
            }

            // The schema owner cannot create roles, so the Upload Lambda group role is created here
            // and migration V2026.009 grants its privileges.
            if (!roleExists(master, UPLOAD_ROLE)) {
                execute(master, quoted(master, "CREATE ROLE %I NOLOGIN", UPLOAD_ROLE));
            }

            execute(
                    master,
                    quoted(
                            master,
                            "GRANT CONNECT, CREATE ON DATABASE %I TO %I",
                            null,
                            owner.username()));
            // PostgreSQL 15+ no longer lets everyone create in public; Flyway keeps
            // flyway_schema_history
            // there
            // unless the migration Lambda sets a default schema.
            execute(
                    master,
                    quoted(master, "GRANT USAGE, CREATE ON SCHEMA public TO %I", owner.username()));
        } finally {
            master.setAutoCommit(autoCommit);
        }
    }

    static void enableS3Import(Connection master, String schemaOwner) throws SQLException {
        execute(master, "CREATE EXTENSION IF NOT EXISTS aws_s3 CASCADE");
        try (PreparedStatement statement =
                        master.prepareStatement(
                                "SELECT extname FROM pg_extension WHERE extname IN"
                                        + " ('aws_s3', 'aws_commons')");
                ResultSet rs = statement.executeQuery()) {
            boolean awsS3 = false;
            boolean awsCommons = false;
            while (rs.next()) {
                awsS3 |= "aws_s3".equals(rs.getString(1));
                awsCommons |= "aws_commons".equals(rs.getString(1));
            }
            if (!awsS3 || !awsCommons) {
                throw new SQLException("S3 import extensions are not installed");
            }
        }

        execute(
                master,
                quoted(master, "GRANT USAGE ON SCHEMA aws_s3, aws_commons TO %I", schemaOwner));
        execute(
                master,
                quoted(master, "GRANT USAGE ON TYPE aws_commons._s3_uri_1 TO %I", schemaOwner));
        execute(
                master,
                quoted(
                        master,
                        "GRANT EXECUTE ON FUNCTION"
                                + " aws_s3.table_import_from_s3(text, text, text, text, text, text),"
                                + " aws_s3.table_import_from_s3(text, text, text, aws_commons._s3_uri_1),"
                                + " aws_commons.create_s3_uri(text, text, text) TO %I",
                        schemaOwner));
        try (PreparedStatement statement =
                master.prepareStatement(
                        """
                        SELECT has_schema_privilege(role_name, 'aws_s3', 'USAGE')
                            AND has_schema_privilege(role_name, 'aws_commons', 'USAGE')
                            AND has_type_privilege(role_name, 'aws_commons._s3_uri_1', 'USAGE')
                            AND has_function_privilege(role_name,
                                'aws_s3.table_import_from_s3(text,text,text,text,text,text)', 'EXECUTE')
                            AND has_function_privilege(role_name,
                                'aws_s3.table_import_from_s3(text,text,text,aws_commons._s3_uri_1)', 'EXECUTE')
                            AND has_function_privilege(role_name,
                                'aws_commons.create_s3_uri(text,text,text)', 'EXECUTE')
                        FROM (SELECT ?::name AS role_name) AS import_role
                        """)) {
            statement.setString(1, schemaOwner);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next() || !rs.getBoolean(1)) {
                    throw new SQLException("Schema owner lacks S3 import privileges");
                }
            }
        }
    }

    private static boolean roleExists(Connection connection, String role) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement("SELECT 1 FROM pg_roles WHERE rolname = ?")) {
            statement.setString(1, role);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Builds DDL with the server's format(), so identifiers are quoted by PostgreSQL itself (%I)
     * and never concatenated from input. A null database argument means current_database().
     */
    private static String quoted(Connection connection, String template, String role)
            throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement("SELECT format(?, ?::text)")) {
            statement.setString(1, template);
            statement.setString(2, role);
            return single(statement);
        }
    }

    private static String quoted(
            Connection connection, String template, String database, String role)
            throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement(
                        "SELECT format(?, coalesce(?::text, current_database()), ?::text)")) {
            statement.setString(1, template);
            statement.setString(2, database);
            statement.setString(3, role);
            return single(statement);
        }
    }

    private static String single(PreparedStatement statement) throws SQLException {
        try (ResultSet rs = statement.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
