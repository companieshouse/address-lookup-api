package uk.gov.companieshouse.addresslookup.lambda.shared.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import uk.gov.companieshouse.release.model.ReleaseJson;

public final class RuntimeSupport {
    public static final ObjectMapper JSON = ReleaseJson.MAPPER;

    private static final String DETAIL_FIELD = "detail";

    private RuntimeSupport() {}

    public static void check(boolean value, String message) {
        if (!value) throw new IllegalArgumentException(message);
    }

    public static <E extends Exception> void check(boolean value, Supplier<E> exceptionSupplier)
            throws E {
        if (!value) throw exceptionSupplier.get();
    }

    public static String sha(byte[] bytes) {
        return digest("SHA-256", bytes);
    }

    static String digest(String algorithm, byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Digest algorithm is not available: " + algorithm, e);
        }
    }

    public static JsonNode detail(Map<String, Object> e) {
        JsonNode n = JSON.valueToTree(e);
        if (!n.has(DETAIL_FIELD)) return n;
        JsonNode detail = n.get(DETAIL_FIELD);
        if (!detail.isTextual()) return detail;
        try {
            return JSON.readTree(detail.asText());
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid event detail", ex);
        }
    }

    public static JsonNode detail(String e) {
        try {
            return detailNode(JSON.readTree(e));
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid event detail", ex);
        }
    }

    private static JsonNode detailNode(JsonNode node) {
        return node.has(DETAIL_FIELD) ? node.get(DETAIL_FIELD) : node;
    }

    public static String required(JsonNode jsonNode, String field) {
        check(
                jsonNode.hasNonNull(field) && !jsonNode.get(field).asText().isBlank(),
                "Missing " + field);
        return jsonNode.get(field).asText();
    }

    public static String sanitizeUrl(String value) {
        URI uri = URI.create(value);
        return uri.getScheme()
                + "://"
                + uri.getHost()
                + (uri.getRawPath() == null ? "" : uri.getRawPath())
                + (uri.getRawQuery() == null ? "" : "?***")
                + (uri.getRawFragment() == null ? "" : "#" + uri.getRawFragment());
    }

    public static String getExceptionText(Exception exception) {
        return Objects.toString(exception.getMessage(), exception.getClass().getSimpleName());
    }
}
