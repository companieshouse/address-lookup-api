package uk.gov.companieshouse.addresslookup.lambda.upload.config;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import uk.gov.companieshouse.addresslookup.lambda.shared.runtime.RuntimeSupport;

/**
 * The Upload Lambda's database credentials, as JSON in the Parameter Store parameter that
 * terraform/groups/aurora writes from Vault. Accepts the RDS secret shape ({@code host, port,
 * dbname, username, password}) or an explicit {@code jdbcUrl}, in the style of db-operation's
 * DatabaseCredentials. The value is never logged.
 */
public record UploadDbCredentials(String jdbcUrl, String username, String password) {
    private static final Pattern USER_INFO = Pattern.compile("//[^/]*@");
    private static final Set<String> CREDENTIAL_PROPERTIES = Set.of("user", "password");
    private static final Set<String> ENCRYPTED_SSL_MODES = Set.of("require", "verify-ca", "verify-full");

    public static UploadDbCredentials fromJson(String json) {
        JsonNode node;
        try {
            node = RuntimeSupport.JSON.readTree(json);
        } catch (Exception _) {
            // Never include the credentials JSON in the error.
            throw new IllegalArgumentException("Database credentials are not valid JSON");
        }
        if (node == null || !node.isObject())
            throw new IllegalArgumentException("Database credentials must be a JSON object");
        return new UploadDbCredentials(
                jdbcUrl(node), text(node, "username"), text(node, "password"));
    }

    private static String jdbcUrl(JsonNode node) {
        String url =
                node.hasNonNull("jdbcUrl")
                        ? text(node, "jdbcUrl")
                        : "jdbc:postgresql://%s:%d/%s?sslmode=require"
                                .formatted(
                                        text(node, "host"),
                                        node.path("port").asInt(5432),
                                        text(node, "dbname"));
        if (!url.startsWith("jdbc:postgresql://"))
            throw new IllegalArgumentException("jdbcUrl must be a PostgreSQL JDBC URL");
        // The username and password have their own fields, so they must not be in the URL.
        if (url.contains("@"))
            throw new IllegalArgumentException("jdbcUrl must not contain a username or password");
        validateProperties(url);
        return url;
    }

    /** Rejects user/password properties in any case or encoding, and requires an encrypting sslmode. */
    private static void validateProperties(String url) {
        int start = url.indexOf('?');
        String sslMode = null;
        if (start >= 0) {
            for (String property : url.substring(start + 1).split("&")) {
                String[] pair = property.split("=", 2);
                String name = decode(pair[0]).strip().toLowerCase(Locale.ROOT);
                String value = pair.length > 1 ? decode(pair[1]) : "";
                if (CREDENTIAL_PROPERTIES.contains(name))
                    throw new IllegalArgumentException(
                            "jdbcUrl must not contain a username or password");
                if (pair[0].equals("sslmode"))
                    sslMode = value;
            }
        }
        if (sslMode == null || !ENCRYPTED_SSL_MODES.contains(sslMode))
            throw new IllegalArgumentException(
                    "jdbcUrl must set sslmode to require, verify-ca or verify-full");
    }

    private static String decode(String component) {
        try {
            return URLDecoder.decode(component, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException _) {
            // The decoder message quotes the input, which may contain a secret.
            throw new IllegalArgumentException("jdbcUrl contains malformed percent-encoding");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank())
            throw new IllegalArgumentException("Database credentials are missing " + field);
        return value.asText();
    }

    /** The URL without user info or properties, safe to log even if a stored URL embeds a password. */
    public String sanitisedJdbcUrl() {
        String withoutProperties = jdbcUrl.split("\\?", 2)[0];
        return USER_INFO.matcher(withoutProperties).replaceFirst("//");
    }

    @Override
    public String toString() {
        // The secret is deliberately left out of this text.
        return "UploadDbCredentials[jdbcUrl=" + sanitisedJdbcUrl() + ", username=" + username + "]";
    }
}
