package uk.gov.companieshouse.addresslookup.dboperation.support;

import static uk.gov.companieshouse.addresslookup.dboperation.support.MigrationException.Code.INVALID_INPUT;

import java.util.Map;

/** Reads the fields of a pipeline invocation payload, rejecting anything unexpected. */
public final class EventFields {
    private EventFields() {}

    /** The text value of {@code field}, or INVALID_INPUT when it is absent or not a string. */
    public static String text(Map<String, Object> event, String field) {
        Object value = event.get(field);
        require(value instanceof String, field + " must be a string");
        return (String) value;
    }

    /** Throws INVALID_INPUT unless {@code isValid}. */
    public static void require(boolean isValid, String message) {
        if (!isValid)
            throw new MigrationException(INVALID_INPUT, message);
    }
}
