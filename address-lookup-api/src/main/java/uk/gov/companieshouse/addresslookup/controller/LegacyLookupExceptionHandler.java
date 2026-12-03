package uk.gov.companieshouse.addresslookup.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/**
 * Writes error responses on the legacy paths in the same way as legacy: a status code with an
 * empty body and no Content-Type.
 *
 * <p>Errors on /address-lookup-api/addresses are not affected. They are passed on to Spring, as
 * before.
 */
@RestControllerAdvice(assignableTypes = AddressLookupController.class)
public class LegacyLookupExceptionHandler {

    private static final Logger LOG =
            LoggerFactory.getLogger(LegacyLookupExceptionHandler.class.getName());

    private static final Set<String> LEGACY_PATH_PATTERNS =
            Set.of("/postcode/{postcode}", "/multiple-addresses/{postcode}");

    /**
     * Returns the status with no body on the legacy paths. On other paths, sends the error in the
     * same way as Spring's own handling, so the default JSON error body is kept.
     *
     * @param exception the error with its status
     * @param request the request that failed
     * @param response the response to send the error on, for other paths
     * @return the status with no body on the legacy paths, otherwise null
     * @throws IOException when the error cannot be sent
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Void> handleResponseStatus(
            ResponseStatusException exception,
            HttpServletRequest request,
            HttpServletResponse response)
            throws IOException {
        if (!isLegacyPath(request)) {
            response.sendError(exception.getStatusCode().value(), exception.getReason());
            return null;
        }
        return ResponseEntity.status(exception.getStatusCode()).build();
    }

    /**
     * Returns 404 for a database error on the legacy paths, as legacy does. This includes a failed
     * retry on SQLSTATE 40001. The error is logged at ERROR level, so that outages can still be
     * monitored. On other paths, the error is passed on to Spring, as before.
     *
     * @param exception the database error
     * @param request the request that failed
     * @return 404 with no body
     */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Void> handleDatabaseError(
            DataAccessException exception, HttpServletRequest request) {
        if (!isLegacyPath(request)) {
            throw exception;
        }
        Object pathVariables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        String postcode =
                pathVariables instanceof Map<?, ?> pathVariableMap
                        ? String.valueOf(pathVariableMap.get("postcode"))
                        : "null";
        LOG.error(
                "Error querying the database for the given postcode",
                exception,
                Map.of("postcode", postcode, "endpoint", matchedPathPattern(request)));
        return ResponseEntity.notFound().build();
    }

    private static boolean isLegacyPath(HttpServletRequest request) {
        return LEGACY_PATH_PATTERNS.contains(matchedPathPattern(request));
    }

    private static String matchedPathPattern(HttpServletRequest request) {
        return String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
    }
}

