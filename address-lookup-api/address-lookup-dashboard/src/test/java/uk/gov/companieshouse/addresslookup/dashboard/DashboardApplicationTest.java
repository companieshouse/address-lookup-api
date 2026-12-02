package uk.gov.companieshouse.addresslookup.dashboard;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;

@AutoConfigureMockMvc
@SpringBootTest(
    useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
    properties = {
      "management.health.db.enabled=false",
      "spring.datasource.url=jdbc:postgresql://localhost:5433/dashboard_test"
    })
class DashboardApplicationTest {

  @Autowired private MockMvc mockMvc;
  @MockitoBean private DashboardRepository repository;

  @Test
  void shouldServeLandingPage() throws Exception {
    mockMvc
        .perform(
            get("/address-lookup-dashboard/index.html").contextPath("/address-lookup-dashboard"))
        .andExpect(status().isOk())
        .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
        .andExpect(content().string(containsString("Address Lookup Dashboard")))
        .andExpect(
            content().string(containsString("<h1>OS NGD (National Geographic Database)</h1>")))
        .andExpect(content().string(containsString("Recorded release information")))
        .andExpect(content().string(containsString("Current table metrics")))
        .andExpect(content().string(containsString("Data sync activity")))
        .andExpect(content().string(not(containsString("sample-address-package"))))
        .andExpect(content().string(containsString("Not recorded")))
        .andExpect(content().string(containsString("Diagnosis mode")));
  }

  @Test
  void shouldServeDashboardStyles() throws Exception {
    mockMvc
        .perform(
            get("/address-lookup-dashboard/dashboard.css").contextPath("/address-lookup-dashboard"))
        .andExpect(status().isOk())
        .andExpect(content().contentTypeCompatibleWith("text/css"));
  }

  @Test
  void shouldServeDashboardScript() throws Exception {
    mockMvc
        .perform(
            get("/address-lookup-dashboard/dashboard.js").contextPath("/address-lookup-dashboard"))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("loadDashboard")));
  }

  @Test
  void shouldReturnRecordedOverviewAndUnknownCounts() throws Exception {
    Instant now = Instant.parse("2026-11-26T10:00:00Z");
    when(repository.snapshot())
        .thenReturn(
            new DashboardSnapshot(
                now,
                now.minusSeconds(30 * 86400),
                30,
                now,
                List.of(new DashboardSnapshot.TableMetric("dataset", "dataset_v2", 123L, now)),
                List.of(
                    new DashboardSnapshot.SyncUpdate(
                        "release",
                        null,
                        null,
                        "FULL",
                        now,
                        List.of(
                            new DashboardSnapshot.TableChange(
                                "dataset", 123L, null, null, null))))));

    mockMvc
        .perform(
            get("/address-lookup-dashboard/api/overview").contextPath("/address-lookup-dashboard"))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.historyDays").value(30))
        .andExpect(jsonPath("$.tables[0].totalRows").value(123))
        .andExpect(jsonPath("$.updates[0].releaseId").value("release"))
        .andExpect(jsonPath("$.updates[0].packageId").isEmpty())
        .andExpect(jsonPath("$.updates[0].tables[0].added").isEmpty());
  }

  @Test
  void shouldReportDatabaseQueryFailureWithoutExposingDetails() throws Exception {
    when(repository.snapshot())
        .thenThrow(new DataAccessResourceFailureException("private SQL details"));
    assertDataUnavailable();
  }

  @Test
  void shouldReportDatabaseConnectionFailureWithoutExposingDetails() throws Exception {
    when(repository.snapshot())
        .thenThrow(new CannotCreateTransactionException("private connection details"));
    assertDataUnavailable();
  }

  private void assertDataUnavailable() throws Exception {
    mockMvc
        .perform(
            get("/address-lookup-dashboard/api/overview").contextPath("/address-lookup-dashboard"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(
            jsonPath("$.detail")
                .value(
                    "Dashboard data could not be loaded. Please try again or contact the service team."))
        .andExpect(content().string(not(containsString("private"))));
  }

  @Test
  void shouldReturnHealthyStatusWithoutDetails() throws Exception {
    mockMvc
        .perform(
            get("/address-lookup-dashboard/healthcheck").contextPath("/address-lookup-dashboard"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"))
        .andExpect(jsonPath("$.components").doesNotExist());
  }

  @Test
  void shouldNotExposeOtherActuatorEndpoints() throws Exception {
    mockMvc
        .perform(get("/address-lookup-dashboard/info").contextPath("/address-lookup-dashboard"))
        .andExpect(status().isNotFound());
  }
}
