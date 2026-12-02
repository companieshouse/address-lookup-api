package uk.gov.companieshouse.addresslookup.dashboard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DashboardController {

  private static final Logger LOGGER = LoggerFactory.getLogger(DashboardController.class);
  private final DashboardRepository repository;

  public DashboardController(DashboardRepository repository) {
    this.repository = repository;
  }

  @GetMapping("/api/overview")
  public ResponseEntity<?> overview(@RequestParam(name = "days", defaultValue = "30") int days) {
    if (days != 30 && days != 90) {
      return ResponseEntity.badRequest()
          .body(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Days must be 30 or 90."));
    }
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(days == 30 ? repository.snapshot() : repository.snapshot(days));
  }

  @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
  public ResponseEntity<ProblemDetail> databaseUnavailable(RuntimeException exception) {
    LOGGER.error("Unable to read dashboard data", exception);
    ProblemDetail problem =
        ProblemDetail.forStatusAndDetail(
            HttpStatus.SERVICE_UNAVAILABLE,
            "Dashboard data could not be loaded. Please try again or contact the service team.");
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .cacheControl(CacheControl.noStore())
        .body(problem);
  }
}
