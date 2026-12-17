package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static uk.gov.companieshouse.addresslookup.dboperation.support.EventFields.require;
import static uk.gov.companieshouse.addresslookup.dboperation.support.EventFields.text;
import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.INVALID_INPUT;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException;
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
 *
 * <p>{@code full-status} may also be invoked as {@code {"command":"full-status"}} without IDs, to
 * report the latest recorded FULL; then both IDs are absent and {@link #hasIds()} is false. The
 * data-changing commands always require both.
 */
public record FullLoadRequest(FullLoadCommand command, String dataPackage, String versionId) {

    private static final String COMMAND_KEY = "command";
    private static final String DATA_PACKAGE = "dataPackage";
    private static final String VERSION_ID = "versionId";
    private static final Set<String> FIELDS = Set.of(COMMAND_KEY, DATA_PACKAGE, VERSION_ID);
    private static final Pattern ID_PATTERN = Pattern.compile("\\d{1,20}");

    public FullLoadRequest {
        require(command != null, "command is required");
        boolean withIds = dataPackage != null || versionId != null;
        require(
                dataPackage != null && versionId != null || !withIds,
                DATA_PACKAGE + " and " + VERSION_ID + " must be given together");
        if (withIds) {
            requireId(dataPackage, DATA_PACKAGE);
            requireId(versionId, VERSION_ID);
        } else {
            require(
                    !command.changesDatabase(),
                    DATA_PACKAGE + " and " + VERSION_ID + " are required for " + command.wireName());
        }
    }

    public static FullLoadRequest parse(Map<String, Object> event) {
        for (String field : event.keySet())
            require(FIELDS.contains(field), "Unexpected field: " + field);
        return new FullLoadRequest(
                FullLoadCommand.find(event.get(COMMAND_KEY))
                        .orElseThrow(() -> new MigrationException(INVALID_INPUT, "Unknown command")),
                optionalText(event, DATA_PACKAGE),
                optionalText(event, VERSION_ID));
    }

    /** Whether the request names a release; full-status may leave out both IDs. */
    public boolean hasIds() {
        return dataPackage != null;
    }

    /** The only Landing location the FULL load reads; needs the IDs, which the data-changing commands require. */
    public KeyLayout.PackageVersion landingVersion() {
        return new KeyLayout.PackageVersion(KeyLayout.Feed.MONTHLY_FULL, dataPackage, versionId);
    }

    /** Null when the field is absent, which only full-status allows. */
    private static String optionalText(Map<String, Object> event, String field) {
        return event.get(field) == null ? null : text(event, field);
    }

    private static void requireId(String value, String field) {
        require(
                value != null && ID_PATTERN.matcher(value).matches(),
                field + " must be 1 to 20 digits");
    }
}
