package uk.gov.companieshouse.addresslookup.lambda.upload.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The credential parser is the boundary between Vault-written JSON and the JDBC driver. */
class UploadDbCredentialsTest {
    private static final String RDS_SECRET =
            """
                    {"host":"db.example","port":5433,"dbname":"os_data","username":"upload","password":"s3cret"}
                    """;

    @Test
    void buildsThePostgresUrlFromTheRdsSecretShape() {
        var credentials = UploadDbCredentials.fromJson(RDS_SECRET);

        assertEquals("jdbc:postgresql://db.example:5433/os_data?sslmode=require", credentials.jdbcUrl());
        assertEquals("upload", credentials.username());
        assertEquals("s3cret", credentials.password());
    }

    @Test
    void defaultsThePortWhenTheSecretOmitsIt() {
        var credentials =
                UploadDbCredentials.fromJson(
                        """
                                {"host":"db.example","dbname":"os_data","username":"upload","password":"s3cret"}
                                """);

        assertTrue(credentials.jdbcUrl().startsWith("jdbc:postgresql://db.example:5432/os_data?"));
    }

    @Test
    void acceptsAnExplicitEncryptingJdbcUrl() {
        var credentials =
                UploadDbCredentials.fromJson(
                        """
                                {"jdbcUrl":"jdbc:postgresql://db.example/os_data?sslmode=verify-full",
                                 "username":"upload","password":"s3cret"}
                                """);

        assertEquals("jdbc:postgresql://db.example/os_data?sslmode=verify-full", credentials.jdbcUrl());
    }

    @Test
    void rejectsANonPostgresJdbcUrl() {
        var e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> UploadDbCredentials.fromJson(
                                """
                                        {"jdbcUrl":"jdbc:mysql://db.example/os_data?sslmode=require",
                                         "username":"upload","password":"s3cret"}
                                        """));

        assertEquals("jdbcUrl must be a PostgreSQL JDBC URL", e.getMessage());
    }

    @Test
    void rejectsUserInfoEmbeddedInTheUrl() {
        var e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> UploadDbCredentials.fromJson(
                                """
                                        {"jdbcUrl":"jdbc:postgresql://upload:s3cret@db.example/os_data?sslmode=require",
                                         "username":"upload","password":"s3cret"}
                                        """));

        assertEquals("jdbcUrl must not contain a username or password", e.getMessage());
    }

    @Test
    void rejectsCredentialPropertiesInAnyCaseOrEncoding() {
        assertCredentialPropertyRejected("sslmode=require&User=s3cret");
        assertCredentialPropertyRejected("sslmode=require&%75ser=upload");
        assertCredentialPropertyRejected("sslmode=require&Password=s3cret");
        assertCredentialPropertyRejected("sslmode=require&p%61ssword=s3cret");
    }

    @Test
    void rejectsAMissingOrNonEncryptingSslMode() {
        var missing =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> UploadDbCredentials.fromJson(
                                """
                                        {"jdbcUrl":"jdbc:postgresql://db.example/os_data",
                                         "username":"upload","password":"s3cret"}
                                        """));
        assertEquals(
                "jdbcUrl must set sslmode to require, verify-ca or verify-full", missing.getMessage());

        var disabled =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> UploadDbCredentials.fromJson(
                                """
                                        {"jdbcUrl":"jdbc:postgresql://db.example/os_data?sslmode=disable",
                                         "username":"upload","password":"s3cret"}
                                        """));
        assertEquals(
                "jdbcUrl must set sslmode to require, verify-ca or verify-full", disabled.getMessage());
    }

    @Test
    void rejectsMalformedPercentEncodingWithoutEchoingTheInput() {
        var e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> UploadDbCredentials.fromJson(
                                """
                                        {"jdbcUrl":"jdbc:postgresql://db.example/os_data?sslmode=%zz",
                                         "username":"upload","password":"s3cret"}
                                        """));

        assertEquals("jdbcUrl contains malformed percent-encoding", e.getMessage());
    }

    @Test
    void rejectsNonJsonAndNonObjectDocumentsWithoutEchoingThem() {
        var notJson =
                assertThrows(
                        IllegalArgumentException.class, () -> UploadDbCredentials.fromJson("host=s3cret"));
        assertEquals("Database credentials are not valid JSON", notJson.getMessage());
        assertFalse(notJson.getMessage().contains("s3cret"));

        var notAnObject =
                assertThrows(IllegalArgumentException.class, () -> UploadDbCredentials.fromJson("[1,2]"));
        assertEquals("Database credentials must be a JSON object", notAnObject.getMessage());
    }

    @Test
    void rejectsMissingOrBlankRequiredFields() {
        var missingHost =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> UploadDbCredentials.fromJson("{\"username\":\"u\",\"password\":\"p\"}"));
        assertEquals("Database credentials are missing host", missingHost.getMessage());

        var blankPassword =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> UploadDbCredentials.fromJson(
                                "{\"host\":\"h\",\"dbname\":\"d\",\"username\":\"u\",\"password\":\"  \"}"));
        assertEquals("Database credentials are missing password", blankPassword.getMessage());
    }

    @Test
    void sanitisedUrlStripsUserInfoAndProperties() {
        var credentials =
                new UploadDbCredentials(
                        "jdbc:postgresql://stored:user@s3cret@db.example:5432/os_data?sslmode=require",
                        "upload",
                        "s3cret");

        assertEquals("jdbc:postgresql://db.example:5432/os_data", credentials.sanitisedJdbcUrl());
    }

    @Test
    void toStringNeverCarriesThePassword() {
        var credentials = UploadDbCredentials.fromJson(RDS_SECRET);

        var text = credentials.toString();

        assertTrue(text.contains("upload"));
        assertFalse(text.contains("s3cret"));
    }

    private static void assertCredentialPropertyRejected(String properties) {
        var e =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> UploadDbCredentials.fromJson(
                                ("{\"jdbcUrl\":\"jdbc:postgresql://db.example/os_data?"
                                        + properties
                                        + "\",\"username\":\"upload\",\"password\":\"s3cret\"}")));
        assertEquals("jdbcUrl must not contain a username or password", e.getMessage());
    }
}
