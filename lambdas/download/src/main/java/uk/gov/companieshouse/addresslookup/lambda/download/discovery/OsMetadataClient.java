package uk.gov.companieshouse.addresslookup.lambda.download.discovery;

import static uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport.sanitizeUrl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.TreeNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.Optional;
import uk.gov.companieshouse.addresslookup.lambda.download.failure.NeedsAttentionException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.PermanentFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.exception.TransientFailureException;
import uk.gov.companieshouse.addresslookup.lambda.shared.os.OsClient;
import uk.gov.companieshouse.logging.Logger;
import uk.gov.companieshouse.logging.LoggerFactory;

/**
 * Adapter over {@link OsClient} for JSON metadata (version listings and order summaries). It reads
 * a typed record and turns each OS failure into the run failure it gives.
 */
final class OsMetadataClient {
    private static final Logger LOG = LoggerFactory.getLogger(OsMetadataClient.class.getName());
    private static final String URL_FIELD = "url";

    private final OsClient os;
    private final ObjectMapper objectMapper;

    OsMetadataClient(OsClient os, ObjectMapper objectMapper) {
        this.os = os;
        this.objectMapper = objectMapper;
    }

    /**
     * Reads {@code url} as {@code type}; empty when OS returns no data. A 401 or 403 needs attention.
     * A 404 needs attention only for a listed file, so {@code listedFileName} is null for a version
     * listing.
     */
    <T> Optional<T> read(String url, Class<T> type, String listedFileName)
            throws PermanentFailureException, TransientFailureException, NeedsAttentionException {
        TreeNode tree = fetch(url, listedFileName);
        if (tree == null || tree.size() == 0) {
            LOG.error("OS returned no data", Map.of(URL_FIELD, sanitizeUrl(url)));
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.treeToValue(tree, type));
        } catch (JsonProcessingException e) {
            LOG.error(
                    "Failed to parse OS response",
                    e,
                    Map.of("response_type", type.getName(), URL_FIELD, sanitizeUrl(url)));
            throw PermanentFailureException.builder()
                    .description("Failed to parse OS response")
                    .cause(e)
                    .build();
        }
    }

    private TreeNode fetch(String url, String listedFileName)
            throws TransientFailureException, NeedsAttentionException {
        try {
            return os.json(url);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.error("Interrupted while getting data from OS", e, Map.of(URL_FIELD, sanitizeUrl(url)));
            throw TransientFailureException.builder()
                    .description("Interrupted while getting data from OS")
                    .cause(e)
                    .build();
        } catch (Exception e) {
            NeedsAttentionException needsAttention = NeedsAttentionException.fromOsStatus(e, listedFileName);
            if (needsAttention != null) {
                throw needsAttention;
            }
            LOG.error("Failed to get data from OS", e, Map.of(URL_FIELD, sanitizeUrl(url)));
            throw TransientFailureException.builder()
                    .description("Failed to get data from OS")
                    .cause(e)
                    .build();
        }
    }
}
