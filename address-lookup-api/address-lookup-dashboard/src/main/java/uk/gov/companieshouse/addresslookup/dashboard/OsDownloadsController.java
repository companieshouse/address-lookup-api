package uk.gov.companieshouse.addresslookup.dashboard;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@RestController
public class OsDownloadsController {
  private static final Logger LOG = LoggerFactory.getLogger(OsDownloadsController.class);
  private static final String API = "https://api.os.uk/downloads/v1/dataPackages";
  private final RestClient client;
  private final String key;
  private final String packageName;
  private final Clock clock;
  private final ObjectMapper json = new ObjectMapper();

  @Autowired
  public OsDownloadsController(
      @Value("${OS_API_KEY:}") String key,
      @Value("${dashboard.os.package-name:Address Lookup Service Data v2}") String packageName,
      Clock clock) {
    this(createClient(RestClient.builder()), key, packageName, clock);
  }

  OsDownloadsController(RestClient client, String key, String packageName, Clock clock) {
    this.client = client;
    this.key = key;
    this.packageName = packageName;
    this.clock = clock;
  }

  private static RestClient createClient(RestClient.Builder builder) {
    var factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    factory.setReadTimeout(Duration.ofSeconds(10));
    return builder.requestFactory(factory).build();
  }

  public ResponseEntity<?> metadata() {
    return metadata(0, false);
  }

  public ResponseEntity<?> metadata(
      @RequestParam(name = "offset", defaultValue = "0") int offset,
      @RequestParam(name = "all", defaultValue = "false") boolean all) {
    return metadata(offset, all, 30);
  }

  @GetMapping("/api/os-downloads")
  public ResponseEntity<?> metadata(
      @RequestParam(name = "offset", defaultValue = "0") int offset,
      @RequestParam(name = "all", defaultValue = "false") boolean all,
      @RequestParam(name = "days", defaultValue = "30") int days) {
    if (days != 30 && days != 90) {
      return problem(HttpStatus.BAD_REQUEST, "Days must be 30 or 90.");
    }
    if (offset < 0) {
      return problem(HttpStatus.BAD_REQUEST, "Offset must be zero or greater.");
    }
    if (key.isBlank()) {
      return problem(
          HttpStatus.SERVICE_UNAVAILABLE,
          "OS Downloads is not configured. Set OS_API_KEY on the dashboard service.");
    }
    try {
      JsonNode packages = read(API);
      if (!packages.isArray()) throw new IllegalArgumentException("Invalid package list");
      JsonNode selected = null;
      for (JsonNode candidate : packages) {
        if (packageName.equals(candidate.path("name").asText())) {
          if (selected != null) throw new IllegalArgumentException("Ambiguous package name");
          selected = candidate;
        }
      }
      if (selected == null) {
        return problem(
            HttpStatus.NOT_FOUND,
            "The configured address package is not available to this OS API key.");
      }
      String packageId = required(selected, "id");
      if (!packageId.matches("[a-zA-Z0-9_-]+"))
        throw new IllegalArgumentException("Invalid package ID");
      JsonNode versions = read(API + "/" + packageId).path("versions");
      if (!versions.isArray()) throw new IllegalArgumentException("Invalid versions list");
      Instant asOf = clock.instant();
      Instant from = asOf.minus(days, ChronoUnit.DAYS);
      List<PublishedVersion> published = new ArrayList<>();
      for (JsonNode version : versions) {
        if (!"CSV".equals(version.path("format").asText())) continue;
        String createdOn = required(version, "createdOn");
        Instant created =
            createdOn.length() == 10
                ? LocalDate.parse(createdOn).atStartOfDay(ZoneOffset.UTC).toInstant()
                : Instant.parse(createdOn);
        if (created.isBefore(from) || created.isAfter(asOf)) continue;
        published.add(
            new PublishedVersion(
                required(version, "id"), created, required(version, "supplyType"), "CSV"));
      }
      published.sort(
          Comparator.comparing(PublishedVersion::createdOn)
              .reversed()
              .thenComparing(PublishedVersion::versionId));
      return ResponseEntity.ok()
          .cacheControl(CacheControl.noStore())
          .body(page(packageId, asOf, from, published, offset, all));
    } catch (RestClientException
        | JsonProcessingException
        | IllegalArgumentException
        | DateTimeException exception) {
      // Upstream errors and bodies can contain credentials or signed download URLs.
      LOG.warn("OS Downloads metadata request failed ({})", exception.getClass().getSimpleName());
      return problem(
          HttpStatus.BAD_GATEWAY,
          "OS package metadata could not be loaded. Check API access and try again.");
    }
  }

  private PublishedPackage page(
      String packageId,
      Instant asOf,
      Instant from,
      List<PublishedVersion> published,
      int offset,
      boolean all) {
    int start = Math.min(offset, published.size());
    int end = all ? published.size() : start + Math.min(10, published.size() - start);
    return new PublishedPackage(
        packageId,
        packageName,
        asOf,
        from,
        published.size(),
        end,
        List.copyOf(published.subList(start, end)));
  }

  private JsonNode read(String url) throws JsonProcessingException {
    String body = client.get().uri(url).header("key", key).retrieve().body(String.class);
    if (body == null) throw new IllegalArgumentException("Empty OS metadata");
    JsonNode node = json.readTree(body);
    if (node == null) throw new IllegalArgumentException("Empty OS metadata");
    return node;
  }

  private String required(JsonNode node, String name) {
    String value = node.path(name).asText();
    if (value.isBlank()) throw new IllegalArgumentException("Missing OS metadata field");
    return value;
  }

  private ResponseEntity<ProblemDetail> problem(HttpStatus status, String message) {
    return ResponseEntity.status(status)
        .cacheControl(CacheControl.noStore())
        .body(ProblemDetail.forStatusAndDetail(status, message));
  }

  public record PublishedPackage(
      String packageId,
      String name,
      Instant asOf,
      Instant historyFrom,
      int total,
      int nextOffset,
      List<PublishedVersion> versions) {}

  public record PublishedVersion(
      String versionId, Instant createdOn, String supplyType, String format) {}
}
