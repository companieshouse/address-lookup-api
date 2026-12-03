package uk.gov.companieshouse.addresslookup.dbbootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import static uk.gov.companieshouse.addresslookup.dbbootstrap.FakeDatabase.row;
import static uk.gov.companieshouse.addresslookup.dbbootstrap.TlsProtocolProbe.Result.ACCEPTED;
import static uk.gov.companieshouse.addresslookup.dbbootstrap.TlsProtocolProbe.Result.REFUSED;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

class BootstrapVerifierTest {

    private static final DatabaseCredentials MASTER =
            new DatabaseCredentials(
                    "jdbc:postgresql://writer.example:5432/addressdb?sslmode=require",
                    "master",
                    "pw");
    private static final TlsProtocolProbe.Outcome HBA_REJECTED =
            new TlsProtocolProbe.Outcome(
                    REFUSED,
                    "no pg_hba.conf entry for host \"10.0.0.1\", user \"address_lookup_tls_probe\","
                        + " database \"addressdb\", SSL off");
    private static final String OWNER = "address_lookup_owner";

    /** Fails the test if the verifier connects as the owner when the database is not MIGRATED. */
    private static final BootstrapVerifier.OwnerConnector NO_OWNER =
            () -> {
                throw new AssertionError("unexpected owner connection");
            };

    private final TlsProtocolProbe probe = mock(TlsProtocolProbe.class);

    @BeforeEach
    void tls13Only() throws Exception {
        when(probe.probe("writer.example", 5432, "TLSv1.2"))
                .thenReturn(new TlsProtocolProbe.Outcome(REFUSED, "protocol_version"));
        when(probe.probe("writer.example", 5432, "TLSv1.3"))
                .thenReturn(new TlsProtocolProbe.Outcome(ACCEPTED, null));
        when(probe.plaintext("writer.example", 5432, "addressdb")).thenReturn(HBA_REJECTED);
    }

    @Test
    void passesAnEmptyPreparedDatabase() throws Exception {
        BootstrapVerifier.Report report =
                new BootstrapVerifier(probe)
                        .verify(FakeDatabase.ready().connection, MASTER, OWNER, NO_OWNER);

        assertEquals("3.6.0", report.postgisVersion());
        assertNull(report.awsS3Version());
        assertEquals(BootstrapVerifier.DatabaseState.EMPTY, report.databaseState());
        assertEquals(List.of(), report.tables());
        assertNull(report.flywayVersion());
        assertNull(report.failedMigrations());
        assertEquals("REFUSED", report.plaintext());
        assertEquals("TLSv1.3", report.sslMinProtocolVersion());
        assertEquals("REFUSED", report.tls12());
        assertEquals("ACCEPTED", report.tls13());
        assertTrue(report.failures().isEmpty());
    }

    @Test
    void readsFlywayStateAsTheOwnerWhenMigrated() throws Exception {
        FakeDatabase db =
                FakeDatabase.ready()
                        .returns("relname = 'flyway_schema_history'", row("public"))
                        .returns("UNION ALL", row("os_data.address"))
                        .returns(
                                "' (view)'",
                                row("address_lookup.address_lookup (view)"),
                                row("public.flyway_schema_history"));
        FakeDatabase owner =
                new FakeDatabase()
                        .returns("ORDER BY installed_rank", row("2026.007"))
                        .returns("NOT success", row(0));

        BootstrapVerifier.Report report =
                new BootstrapVerifier(probe)
                        .verify(db.connection, MASTER, OWNER, () -> owner.connection);

        assertEquals(BootstrapVerifier.DatabaseState.MIGRATED, report.databaseState());
        assertEquals("2026.007", report.flywayVersion());
        assertEquals(0, report.failedMigrations());
        assertEquals(
                List.of("address_lookup.address_lookup (view)", "public.flyway_schema_history"),
                report.tables());
        assertEquals(List.of(), report.objects());
        assertTrue(report.failures().isEmpty(), report.failures().toString());
        assertTrue(
                db.prepared.stream()
                        .noneMatch(sql -> sql.contains("FROM public.flyway_schema_history")),
                "the master must not read flyway_schema_history");
        verify(owner.connection).close();
    }

    @Test
    void reportsFailedMigrationsWithoutFailing() throws Exception {
        FakeDatabase db =
                FakeDatabase.ready().returns("relname = 'flyway_schema_history'", row("public"));
        FakeDatabase owner =
                new FakeDatabase()
                        .returns("ORDER BY installed_rank", row("2026.006"))
                        .returns("NOT success", row(1));

        BootstrapVerifier.Report report =
                new BootstrapVerifier(probe)
                        .verify(db.connection, MASTER, OWNER, () -> owner.connection);

        assertEquals(1, report.failedMigrations());
        assertEquals("2026.006", report.flywayVersion());
        assertTrue(report.failures().isEmpty(), report.failures().toString());
    }

    @Test
    void failsWhenApplicationObjectsExistWithoutFlywayHistory() throws Exception {
        FakeDatabase db =
                FakeDatabase.ready()
                        .returns("UNION ALL", row("public.address"), row("schema os_data"));

        BootstrapVerifier.VerificationException e =
                assertThrows(
                        BootstrapVerifier.VerificationException.class,
                        () ->
                                new BootstrapVerifier(probe)
                                        .verify(db.connection, MASTER, OWNER, NO_OWNER));

        assertEquals(BootstrapVerifier.DatabaseState.NOT_EMPTY, e.report().databaseState());
        assertEquals(List.of("public.address", "schema os_data"), e.report().objects());
        assertTrue(e.getMessage().contains("no flyway_schema_history"), e.getMessage());
    }

    @Test
    void failsWithoutPostgisOrTheSchemaOwner() throws Exception {
        FakeDatabase db = new FakeDatabase();

        BootstrapVerifier.VerificationException e =
                assertThrows(
                        BootstrapVerifier.VerificationException.class,
                        () ->
                                new BootstrapVerifier(null)
                                        .verify(db.connection, MASTER, OWNER, NO_OWNER));

        assertTrue(e.report().failures().contains("postgis is not in pg_extension"));
        assertTrue(e.report().failures().contains("role address_lookup_owner does not exist"));
    }

    @Test
    void reportsAwsS3OnAuroraWhenTheOwnerCanImport() throws Exception {
      FakeDatabase db =
          FakeDatabase.ready()
              .returns("pg_available_extensions", row(1))
              .returns("extname = 'aws_s3'", row("1.2"))
              .returns("has_function_privilege", row(true, true));

      BootstrapVerifier.Report report =
          new BootstrapVerifier(probe).verify(db.connection, MASTER, OWNER, NO_OWNER);

      assertEquals("1.2", report.awsS3Version());
      assertTrue(report.failures().isEmpty(), report.failures().toString());
    }

    @Test
    void failsOnAuroraWithoutAwsS3() throws Exception {
      FakeDatabase db = FakeDatabase.ready().returns("pg_available_extensions", row(1));

      BootstrapVerifier.VerificationException e =
          assertThrows(
              BootstrapVerifier.VerificationException.class,
              () -> new BootstrapVerifier(probe).verify(db.connection, MASTER, OWNER, NO_OWNER));

      assertEquals(List.of("aws_s3 is not in pg_extension"), e.report().failures());
    }

    @Test
    void failsWhenTheSchemaOwnerCannotRunAwsS3() throws Exception {
      FakeDatabase db =
          FakeDatabase.ready()
              .returns("pg_available_extensions", row(1))
              .returns("extname = 'aws_s3'", row("1.2"))
              .returns("has_function_privilege", row(false, false));

      BootstrapVerifier.VerificationException e =
          assertThrows(
              BootstrapVerifier.VerificationException.class,
              () -> new BootstrapVerifier(probe).verify(db.connection, MASTER, OWNER, NO_OWNER));

      assertEquals(
          List.of(
              OWNER + " lacks USAGE on schema aws_s3 or aws_commons",
              OWNER + " lacks EXECUTE on aws_s3 or aws_commons functions"),
          e.report().failures());
    }

    @Test
    void failsWhenTheSchemaOwnerIsPrivileged() throws Exception {
        FakeDatabase db =
                FakeDatabase.ready()
                        .returns("r.rolsuper", row(true, true, true, false, false, false));

        BootstrapVerifier.VerificationException e =
                assertThrows(
                        BootstrapVerifier.VerificationException.class,
                        () ->
                                new BootstrapVerifier(probe)
                                        .verify(db.connection, MASTER, OWNER, NO_OWNER));

        assertEquals(
                List.of(
                        OWNER + " is a superuser",
                        OWNER + " is a member of rds_superuser",
                        OWNER + " lacks CONNECT or CREATE on the database",
                        OWNER + " lacks USAGE or CREATE on schema public"),
                e.report().failures());
    }

    @Test
    void failsWhenTheSchemaOwnerIsTheMaster() {
        BootstrapVerifier.VerificationException e =
                assertThrows(
                        BootstrapVerifier.VerificationException.class,
                        () ->
                                new BootstrapVerifier(probe)
                                        .verify(
                                                FakeDatabase.ready().connection,
                                                MASTER,
                                                "master",
                                                NO_OWNER));

        assertTrue(e.report().failures().contains("the schema owner is the master user"));
    }

    @Test
    void failsWhenTls12IsAcceptedOrTlsIsNotForced() throws Exception {
        FakeDatabase db =
                FakeDatabase.ready()
                        .returns("ssl_min_protocol_version", row("TLSv1.2"))
                        .returns("pg_stat_ssl", row("TLSv1.2"));
        when(probe.probe("writer.example", 5432, "TLSv1.2"))
                .thenReturn(new TlsProtocolProbe.Outcome(ACCEPTED, null));
        when(probe.plaintext("writer.example", 5432, "addressdb"))
                .thenReturn(
                        new TlsProtocolProbe.Outcome(
                                ACCEPTED, "the server asked a non-TLS client to authenticate"));

        BootstrapVerifier.VerificationException e =
                assertThrows(
                        BootstrapVerifier.VerificationException.class,
                        () ->
                                new BootstrapVerifier(probe)
                                        .verify(db.connection, MASTER, OWNER, NO_OWNER));

        assertEquals(4, e.report().failures().size(), e.report().failures().toString());
        assertTrue(e.getMessage().contains("a client without TLS was not refused"));
        assertTrue(e.getMessage().contains("ssl_min_protocol_version is TLSv1.2"));
        assertTrue(e.getMessage().contains("this connection uses TLSv1.2"));
        assertTrue(e.getMessage().contains("TLS 1.2 client was not refused"));
    }

    @Test
    void failsWhenTheClientWithoutTlsGetsAnUnexpectedAnswer() throws Exception {
        when(probe.plaintext("writer.example", 5432, "addressdb"))
                .thenReturn(
                        new TlsProtocolProbe.Outcome(
                                TlsProtocolProbe.Result.UNEXPECTED, "53300: too many clients"));

        BootstrapVerifier.VerificationException e =
                assertThrows(
                        BootstrapVerifier.VerificationException.class,
                        () ->
                                new BootstrapVerifier(probe)
                                        .verify(
                                                FakeDatabase.ready().connection,
                                                MASTER,
                                                OWNER,
                                                NO_OWNER));

        assertEquals("UNEXPECTED", e.report().plaintext());
        assertTrue(e.getMessage().contains("a client without TLS was not refused"), e.getMessage());
    }

    @Test
    void failsWhenTls13IsRefused() throws Exception {
        when(probe.probe("writer.example", 5432, "TLSv1.3"))
                .thenReturn(new TlsProtocolProbe.Outcome(REFUSED, "PKIX path"));

        BootstrapVerifier.VerificationException e =
                assertThrows(
                        BootstrapVerifier.VerificationException.class,
                        () ->
                                new BootstrapVerifier(probe)
                                        .verify(
                                                FakeDatabase.ready().connection,
                                                MASTER,
                                                OWNER,
                                                NO_OWNER));

        assertTrue(e.getMessage().contains("TLS 1.3 client was not accepted"), e.getMessage());
    }

    @Test
    void skipsTlsChecksWithoutAProbe() throws Exception {
        BootstrapVerifier.Report report =
                new BootstrapVerifier(null)
                        .verify(FakeDatabase.ready().connection, MASTER, OWNER, NO_OWNER);

        assertNull(report.plaintext());
        assertNull(report.tls12());
    }
}
