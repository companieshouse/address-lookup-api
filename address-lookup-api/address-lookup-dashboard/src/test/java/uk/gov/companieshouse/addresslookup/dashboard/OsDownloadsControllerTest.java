package uk.gov.companieshouse.addresslookup.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class OsDownloadsControllerTest {
  private static final String API = "https://api.os.uk/downloads/v1/dataPackages";
  private final Clock clock = Clock.fixed(Instant.parse("2026-11-26T10:00:00Z"), ZoneOffset.UTC);

  @Test
  void shouldIncludeOlderPublicationsForNinetyDays() {
    var builder = RestClient.builder();
    var server = MockRestServiceServer.bindTo(builder).build();
    var controller = new OsDownloadsController(builder.build(), "test-key", "Addresses", clock);
    server
        .expect(requestTo(API))
        .andRespond(
            withSuccess("[{\"id\":\"123\",\"name\":\"Addresses\"}]", MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(API + "/123"))
        .andRespond(
            withSuccess(
                """
                {"versions":[
                  {"id":"included","createdOn":"2026-09-15","format":"CSV","supplyType":"FULL"},
                  {"id":"excluded","createdOn":"2026-08-01","format":"CSV","supplyType":"FULL"}
                ]}
                """,
                MediaType.APPLICATION_JSON));
    var result =
        (OsDownloadsController.PublishedPackage) controller.metadata(0, false, 90).getBody();
    assertEquals(1, result.total());
    assertEquals("included", result.versions().getFirst().versionId());
    assertEquals(HttpStatus.BAD_REQUEST, controller.metadata(0, false, 60).getStatusCode());
    server.verify();
  }

  @Test
  void shouldReturnTenVersionsPerRequestAndAllRemainingOnDemand() {
    var builder = RestClient.builder();
    var server = MockRestServiceServer.bindTo(builder).build();
    var controller = new OsDownloadsController(builder.build(), "test-key", "Addresses", clock);
    String versions =
        java.util.stream.IntStream.range(0, 25)
            .mapToObj(i ->
                "{\"id\":\"v%02d\",\"createdOn\":\"2026-11-26\",\"format\":\"CSV\",\"supplyType\":\"COU\"}"
                    .formatted(i))
            .collect(java.util.stream.Collectors.joining(","));
    for (int request = 0; request < 3; request++) {
      server
          .expect(requestTo(API))
          .andRespond(
              withSuccess("[{\"id\":\"123\",\"name\":\"Addresses\"}]", MediaType.APPLICATION_JSON));
      server
          .expect(requestTo(API + "/123"))
          .andRespond(withSuccess("{\"versions\":[" + versions + "]}", MediaType.APPLICATION_JSON));
    }
    var first = (OsDownloadsController.PublishedPackage) controller.metadata(0, false).getBody();
    assertEquals(25, first.total());
    assertEquals(10, first.versions().size());
    assertEquals(10, first.nextOffset());
    var next = (OsDownloadsController.PublishedPackage) controller.metadata(10, false).getBody();
    assertEquals(10, next.versions().size());
    assertEquals("v10", next.versions().getFirst().versionId());
    var remaining =
        (OsDownloadsController.PublishedPackage) controller.metadata(20, true).getBody();
    assertEquals(5, remaining.versions().size());
    assertEquals(25, remaining.nextOffset());
    server.verify();
  }

  @Test
  void shouldRejectNegativeOffsetWithoutCallingOs() {
    var controller = new OsDownloadsController("test-key", "Addresses", clock);
    assertEquals(HttpStatus.BAD_REQUEST, controller.metadata(-1, false).getStatusCode());
  }

  @Test
  void shouldAcceptOsDateOnlyPublicationsAlongsideTimestamps() {
    var builder = RestClient.builder();
    var server = MockRestServiceServer.bindTo(builder).build();
    var controller = new OsDownloadsController(builder.build(), "test-key", "Addresses", clock);
    server
        .expect(requestTo(API))
        .andRespond(
            withSuccess("[{\"id\":\"123\",\"name\":\"Addresses\"}]", MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(API + "/123"))
        .andRespond(
            withSuccess(
                """
                {"versions":[
                  {"id":"today","createdOn":"2026-11-26","format":"CSV","supplyType":"COU"},
                  {"id":"timestamp","createdOn":"2026-11-25T12:00:00Z","format":"CSV","supplyType":"COU"},
                  {"id":"old","createdOn":"2026-10-26","format":"CSV","supplyType":"FULL"},
                  {"id":"future","createdOn":"2026-11-27","format":"CSV","supplyType":"COU"}
                ]}
                """,
                MediaType.APPLICATION_JSON));
    var response = controller.metadata();
    assertEquals(HttpStatus.OK, response.getStatusCode());
    var result = (OsDownloadsController.PublishedPackage) response.getBody();
    assertNotNull(result);
    assertEquals(
        java.util.List.of("today", "timestamp"),
        result.versions().stream().map(OsDownloadsController.PublishedVersion::versionId).toList());
    assertEquals(Instant.parse("2026-11-26T00:00:00Z"), result.versions().getFirst().createdOn());
    server.verify();
  }

  @Test
  void shouldRejectInvalidPublicationDates() {
    var builder = RestClient.builder();
    var server = MockRestServiceServer.bindTo(builder).build();
    var controller = new OsDownloadsController(builder.build(), "test-key", "Addresses", clock);
    server
        .expect(requestTo(API))
        .andRespond(
            withSuccess("[{\"id\":\"123\",\"name\":\"Addresses\"}]", MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(API + "/123"))
        .andRespond(
            withSuccess(
                "{\"versions\":[{\"id\":\"v1\",\"format\":\"CSV\",\"createdOn\":\"invalid\"}]}",
                MediaType.APPLICATION_JSON));
    assertEquals(HttpStatus.BAD_GATEWAY, controller.metadata().getStatusCode());
    server.verify();
  }

  @Test
  void shouldReportMissingConfiguration() {
    var controller = new OsDownloadsController("", "Addresses", clock);
    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, controller.metadata().getStatusCode());
  }

  @Test
  void shouldReturnOnlyRecentCsvPublicationsNewestFirst() {
    var builder = RestClient.builder();
    var server = MockRestServiceServer.bindTo(builder).build();
    var controller = new OsDownloadsController(builder.build(), "test-key", "Addresses", clock);
    server
        .expect(requestTo(API))
        .andExpect(header("key", "test-key"))
        .andRespond(
            withSuccess(
                """
                [{"id":"123","name":"Addresses"}]
                """,
                MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(API + "/123"))
        .andRespond(
            withSuccess(
                """
                {"versions":[
                  {"id":"boundary","createdOn":"2026-10-27T10:00:00Z","format":"CSV","supplyType":"FULL"},
                  {"id":"old","createdOn":"2026-10-27T09:59:59Z","format":"CSV","supplyType":"FULL"},
                  {"id":"future","createdOn":"2026-11-27T10:00:00Z","format":"CSV","supplyType":"COU"},
                  {"id":"other","createdOn":"2026-11-25T10:00:00Z","format":"GPKG","supplyType":"FULL"},
                  {"id":"latest","createdOn":"2026-11-26T10:00:00Z","format":"CSV","supplyType":"COU"}
                ]}
                """,
                MediaType.APPLICATION_JSON));
    var response = controller.metadata();
    assertEquals(HttpStatus.OK, response.getStatusCode());
    var result = (OsDownloadsController.PublishedPackage) response.getBody();
    assertNotNull(result);
    assertEquals("123", result.packageId());
    assertEquals(
        java.util.List.of("latest", "boundary"),
        result.versions().stream().map(OsDownloadsController.PublishedVersion::versionId).toList());
    server.verify();
  }

  @Test
  void shouldNotExposeUpstreamErrorDetailsOrKey() {
    var builder = RestClient.builder();
    var server = MockRestServiceServer.bindTo(builder).build();
    var controller = new OsDownloadsController(builder.build(), "test-key", "Addresses", clock);
    server
        .expect(requestTo(API))
        .andRespond(withStatus(HttpStatus.FORBIDDEN).body("secret test-key"));
    var response = controller.metadata();
    assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
    assertFalse(((ProblemDetail) response.getBody()).getDetail().contains("test-key"));
    server.verify();
  }

  @Test
  void shouldDistinguishMissingPackageFromEmptyVersionHistory() {
    var builder = RestClient.builder();
    var server = MockRestServiceServer.bindTo(builder).build();
    var controller = new OsDownloadsController(builder.build(), "test-key", "Addresses", clock);
    server.expect(requestTo(API)).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
    assertEquals(HttpStatus.NOT_FOUND, controller.metadata().getStatusCode());
    server.verify();
  }
}
