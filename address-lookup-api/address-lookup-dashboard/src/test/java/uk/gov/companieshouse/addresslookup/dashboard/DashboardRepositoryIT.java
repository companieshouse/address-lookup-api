package uk.gov.companieshouse.addresslookup.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(
    properties = "spring.datasource.hikari.connection-init-sql=SET ROLE dashboard_reader")
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Testcontainers
class DashboardRepositoryIT {

  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

  private static JdbcTemplate fixtures;
  private static final Instant NOW = Instant.parse("2026-11-26T10:00:00Z");
  @Autowired private DashboardRepository repository;
  @Autowired private MockMvc mockMvc;
  @MockitoBean private Clock clock;

  @DynamicPropertySource
  static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
  }

  @BeforeAll
  static void createAuditSchema() {
    DriverManagerDataSource source =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    fixtures = new JdbcTemplate(source);
    fixtures.execute("CREATE SCHEMA os_control");
    fixtures.execute("CREATE SCHEMA os_stage");
    fixtures.execute("CREATE SCHEMA os_data");
    new ResourceDatabasePopulator(
            new ClassPathResource("db/migrations/V2026.002__create_dataset_contract.sql"),
            new ClassPathResource(
                "db/migrations/V2026.005__create_staging_manifest_and_import_ledger.sql"),
            new ClassPathResource("db/migrations/V2026.007__create_release_history.sql"),
            new ClassPathResource(
                "db/migrations/V2026.016__register_ngd_builtaddress_datasets.sql"))
        .execute(source);
    fixtures.execute("CREATE ROLE dashboard_reader");
    fixtures.execute("GRANT USAGE ON SCHEMA os_control, os_stage, os_data TO dashboard_reader");
    fixtures.execute(
        """
        GRANT SELECT ON os_control.schema_contract, os_stage.data_package_manifest,
            os_data.release_history TO dashboard_reader
        """);
  }

  @BeforeEach
  void clearHistory() {
    when(clock.instant()).thenReturn(NOW);
    fixtures.execute(
        "TRUNCATE os_data.release_history, os_stage.import_ledger, os_stage.data_package_manifest");
  }

  @Test
  void shouldPreserveUnknownMetricsWhenNoReleaseExists() {
    DashboardSnapshot snapshot = repository.snapshot();

    assertEquals(2, snapshot.tables().size());
    assertTrue(snapshot.updates().isEmpty());
    assertNull(snapshot.lastUpdated());
    snapshot
        .tables()
        .forEach(table -> {
          assertNull(table.totalRows());
          assertNull(table.lastUpdated());
          assertTrue(table.tableName().endsWith("_v2"));
        });
    assertEquals(Duration.ofDays(30), Duration.between(snapshot.historyFrom(), snapshot.asOf()));
  }

  @Test
  void shouldReturnRecentReleasesNewestFirstWithoutLosingMissingManifestsOrCounts() {
    Instant now = NOW;
    release("old", "FULL", now.minus(Duration.ofDays(31)), "{\"add_gb_royalmailaddress\":100}");
    release("recent", "COU", now.minus(Duration.ofDays(2)), "{\"add_gb_royalmailaddress\":125}");
    release("newest", "FULL", now.minus(Duration.ofDays(1)), "{}");
    release("future", "COU", now.plus(Duration.ofDays(1)), "{\"add_gb_royalmailaddress\":999}");
    fixtures.update(
        """
        INSERT INTO os_stage.data_package_manifest
            (release_id, mode, target, package_id, version_id, datasets)
        VALUES ('recent', 'COU', '2026-11-25', 'package-1', 'version-1', '[]')
        """);

    DashboardSnapshot snapshot = repository.snapshot();

    assertEquals(
        List.of("newest", "recent"),
        snapshot.updates().stream().map(DashboardSnapshot.SyncUpdate::releaseId).toList());
    assertTrue(snapshot.updates().getFirst().tables().isEmpty());
    assertNull(snapshot.updates().getFirst().packageId());
    assertNull(snapshot.updates().getFirst().versionId());
    var update = snapshot.updates().get(1);
    assertEquals("package-1", update.packageId());
    assertEquals("version-1", update.versionId());
    assertEquals("COU", update.mode());
    assertEquals(125L, update.tables().getFirst().totalRows());
    assertNull(update.tables().getFirst().added());
    assertNull(update.tables().getFirst().deleted());
    assertNull(update.tables().getFirst().updated());
    assertEquals(125L, snapshot.tables().getFirst().totalRows());
    assertNull(snapshot.tables().get(1).totalRows());
    assertEquals(
        now.minus(Duration.ofDays(1)).getEpochSecond(), snapshot.lastUpdated().getEpochSecond());
  }

  @Test
  void shouldUseLatestPerDatasetCountsEvenWhenTheyAreOutsideTheHistoryWindow() {
    Instant now = NOW;
    release(
        "old",
        "FULL",
        now.minus(Duration.ofDays(60)),
        "{\"add_gb_royalmailaddress\":500,\"add_isl_royalmailaddress\":0}");

    DashboardSnapshot snapshot = repository.snapshot();

    assertTrue(snapshot.updates().isEmpty());
    assertEquals(500L, snapshot.tables().getFirst().totalRows());
    assertEquals(0L, snapshot.tables().get(1).totalRows());
    assertFalse(
        snapshot.tables().stream().anyMatch(table -> table.dataset().contains("builtaddress")));
    assertEquals(
        now.minus(Duration.ofDays(60)).getEpochSecond(), snapshot.lastUpdated().getEpochSecond());
  }

  @Test
  void shouldGroupAllTableCountsUnderOneRelease() {
    release(
        "multi",
        "FULL",
        NOW.minusSeconds(10),
        "{\"add_gb_royalmailaddress\":200,\"add_isl_royalmailaddress\":20}");

    DashboardSnapshot snapshot = repository.snapshot();

    assertEquals(1, snapshot.updates().size());
    assertEquals(2, snapshot.updates().getFirst().tables().size());
  }

  @Test
  void shouldIncludeExactThirtyDayBoundaryAndExcludeAnythingOlderOrInTheFuture() {
    release("boundary", "FULL", NOW.minus(Duration.ofDays(30)), "{}");
    release("too-old", "FULL", NOW.minus(Duration.ofDays(30)).minusMillis(1), "{}");
    release("now", "COU", NOW, "{}");
    release("future", "COU", NOW.plusMillis(1), "{}");

    assertEquals(
        List.of("now", "boundary"),
        repository.snapshot().updates().stream()
            .map(DashboardSnapshot.SyncUpdate::releaseId)
            .toList());
  }

  @Test
  void shouldApplyNinetyDayWindowWithoutChangingCurrentMetrics() throws Exception {
    release(
        "boundary", "FULL", NOW.minus(Duration.ofDays(90)), "{\"add_gb_royalmailaddress\":100}");
    release("old", "FULL", NOW.minus(Duration.ofDays(90)).minusMillis(1), "{}");
    release("recent", "COU", NOW.minus(Duration.ofDays(45)), "{\"add_gb_royalmailaddress\":125}");
    var thirty = repository.snapshot();
    var ninety = repository.snapshot(90);
    assertTrue(thirty.updates().isEmpty());
    assertEquals(
        List.of("recent", "boundary"),
        ninety.updates().stream().map(DashboardSnapshot.SyncUpdate::releaseId).toList());
    assertEquals(thirty.tables(), ninety.tables());
    assertEquals(90, ninety.historyDays());
    mockMvc
        .perform(
            get("/address-lookup-dashboard/api/overview")
                .contextPath("/address-lookup-dashboard")
                .param("days", "90"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.historyDays").value(90))
        .andExpect(jsonPath("$.updates.length()").value(2));
    mockMvc
        .perform(
            get("/address-lookup-dashboard/api/overview")
                .contextPath("/address-lookup-dashboard")
                .param("days", "60"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void shouldServeRecordedDataAndDatabaseHealthThroughTheApplication() throws Exception {
    release("http-release", "FULL", NOW.minusSeconds(60), "{\"add_gb_royalmailaddress\":250}");

    mockMvc
        .perform(
            get("/address-lookup-dashboard/api/overview").contextPath("/address-lookup-dashboard"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tables[0].totalRows").value(250))
        .andExpect(jsonPath("$.updates[0].releaseId").value("http-release"))
        .andExpect(jsonPath("$.asOf").value(NOW.toString()));
    mockMvc
        .perform(
            get("/address-lookup-dashboard/healthcheck").contextPath("/address-lookup-dashboard"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"));
  }

  private void release(String id, String mode, Instant time, String counts) {
    fixtures.update(
        """
        INSERT INTO os_data.release_history (release_id, mode, target, applied_at, row_counts)
        VALUES (?, ?, '2026-11-25', ?, ?::jsonb)
        """,
        id,
        mode,
        OffsetDateTime.ofInstant(time, ZoneOffset.UTC),
        counts);
  }
}
