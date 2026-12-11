package uk.gov.companieshouse.addresslookup.dbmigrate.fullload;

import static uk.gov.companieshouse.addresslookup.dbmigrate.support.EventFields.require;
import static uk.gov.companieshouse.addresslookup.dbmigrate.support.EventFields.text;
import static uk.gov.companieshouse.addresslookup.dbmigrate.support.MigrationException.Code.INVALID_INPUT;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import uk.gov.companieshouse.addresslookup.dbmigrate.support.MigrationException;
import uk.gov.companieshouse.addresslookup.lambda.shared.util.KeyLayout;

/**
 * FULL load invocation payload, for example:
 *
 * <pre>
 * {"command":"full-import","dataPackage":"26094","versionId":"158437"}
 * </pre>
 *
 * The request names only the IDs. The Lambda builds the Landing keys itself, always under
 * {@code landing/monthly_full/<dataPackage>/<versionId>/}, so a request cannot name a bucket, prefix or key.
 */
public record FullLoadRequest(FullLoadCommand command, String dataPackage, String versionId) {

    private static final String COMMAND_KEY = "command";
    private static final String DATA_PACKAGE = "dataPackage";
    private static final String VERSION_ID = "versionId";
    private static final Set<String> FIELDS = Set.of(COMMAND_KEY, DATA_PACKAGE, VERSION_ID);
    private static final Pattern ID_PATTERN = Pattern.compile("\\d{1,20}");

    public FullLoadRequest {
        require(command != null, "command is required");
        requireId(dataPackage, DATA_PACKAGE);
        requireId(versionId, VERSION_ID);
    }

    public static FullLoadRequest parse(Map<String, Object> event) {
        for (String field : event.keySet())
            require(FIELDS.contains(field), "Unexpected field: " + field);
        return new FullLoadRequest(
                FullLoadCommand.find(event.get(COMMAND_KEY))
                        .orElseThrow(() -> new MigrationException(INVALID_INPUT, "Unknown command")),
                text(event, DATA_PACKAGE),
                text(event, VERSION_ID));
    }

    /** The only Landing location the FULL load reads. */
    public KeyLayout.PackageVersion landingVersion() {
        return new KeyLayout.PackageVersion(KeyLayout.Feed.MONTHLY_FULL, dataPackage, versionId);
    }

    private static void requireId(String value, String field) {
        require(
                value != null && ID_PATTERN.matcher(value).matches(),
                field + " must be 1 to 20 digits");
    }
}
