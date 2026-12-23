package uk.gov.companieshouse.addresslookup.lambda.upload.apply;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Locale;
import uk.gov.companieshouse.addresslookup.lambda.upload.csv.Timestamps;

/**
 * Binds one CSV value to a statement parameter as the table's real column type, as reported by
 * {@code format_type}. A value the column cannot take (unparsable, out of range, too long, or NULL
 * in a NOT NULL column) raises {@link IllegalArgumentException} here, before the database sees it,
 * so the caller can name the key and column. The message names the type but never the value,
 * because COU values are address data.
 */
final class ColumnBinder {
    private static final String TIMESTAMP = "timestamp";
    private static final String REQUIRED = "NULL where a value is required";

    private ColumnBinder() {}

    /**
     * @throws IllegalArgumentException when the value does not fit the column
     * @throws IllegalStateException when the column type is not one the active tables use
     */
    static void bind(PreparedStatement statement, int parameter, String value, TableSchema.Column column)
            throws SQLException {
        if (value == null) {
            if (column.notNull())
                throw new IllegalArgumentException(REQUIRED);
            statement.setNull(parameter, Types.NULL);
            return;
        }
        String formatType = column.type();
        String type = normalise(formatType);
        try {
            switch (type) {
                case "smallint" -> statement.setLong(parameter, inRange(value, Short.MIN_VALUE, Short.MAX_VALUE, type));
                case "integer" -> statement.setLong(parameter, inRange(value, Integer.MIN_VALUE, Integer.MAX_VALUE, type));
                case "bigint" -> statement.setLong(parameter, Long.parseLong(value));
                case "numeric" -> statement.setBigDecimal(parameter, numeric(value, formatType));
                case TIMESTAMP ->
                    statement.setObject(parameter, LocalDateTime.ofInstant(Timestamps.parse(value), ZoneOffset.UTC));
                case "date" ->
                    statement.setDate(
                            parameter, Date.valueOf(Timestamps.parse(value).atZone(ZoneOffset.UTC).toLocalDate()));
                case "boolean" -> statement.setBoolean(parameter, parseBoolean(value));
                case "character varying" -> statement.setString(parameter, withinLength(value, formatType));
                case "text" -> statement.setString(parameter, value);
                default -> throw new IllegalStateException("Unsupported column type: " + formatType);
            }
        } catch (NumberFormatException | DateTimeParseException e) {
            throw new IllegalArgumentException("not a valid " + type, e);
        }
    }

    /**
     * Binds one geometry coordinate; null stays null so the rebuilt point is null too.
     *
     * @param required whether the geometry column is NOT NULL, so a missing coordinate cannot build it
     */
    static void bindCoordinate(PreparedStatement statement, int parameter, String value, boolean required)
            throws SQLException {
        if (value == null) {
            if (required)
                throw new IllegalArgumentException("NULL where the geometry requires a value");
            statement.setNull(parameter, Types.DOUBLE);
            return;
        }
        try {
            statement.setDouble(parameter, Double.parseDouble(value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a valid coordinate", e);
        }
    }

    private static long inRange(String value, long min, long max, String type) {
        long number = Long.parseLong(value);
        if (number < min || number > max)
            throw new IllegalArgumentException("out of range for " + type);
        return number;
    }

    /** numeric(p,s) rounds to s places half away from zero, then allows p - s integer digits. */
    private static BigDecimal numeric(String value, String formatType) {
        BigDecimal number = new BigDecimal(value);
        int[] modifiers = modifiers(formatType);
        if (modifiers.length == 0)
            return number;
        int precision = modifiers[0];
        int scale = modifiers.length > 1 ? modifiers[1] : 0;
        BigDecimal rounded = number.setScale(scale, RoundingMode.HALF_UP);
        if (rounded.precision() - rounded.scale() > precision - scale)
            throw new IllegalArgumentException("too large for " + formatType);
        return number;
    }

    /** varchar(n) counts characters, not UTF-16 units. */
    private static String withinLength(String value, String formatType) {
        int[] modifiers = modifiers(formatType);
        if (modifiers.length > 0 && value.codePointCount(0, value.length()) > modifiers[0])
            throw new IllegalArgumentException("longer than " + modifiers[0] + " characters");
        return value;
    }

    // Boolean.parseBoolean would silently turn any unexpected value into false.
    private static boolean parseBoolean(String value) {
        if ("true".equalsIgnoreCase(value))
            return true;
        if ("false".equalsIgnoreCase(value))
            return false;
        throw new IllegalArgumentException("not a valid boolean");
    }

    /** The type modifiers of {@code format_type} output, for example {@code [9, 2]} for numeric(9,2). */
    private static int[] modifiers(String formatType) {
        int open = formatType.indexOf('(');
        if (open < 0)
            return new int[0];
        String inside = formatType.substring(open + 1, formatType.indexOf(')', open));
        return Arrays.stream(inside.split(",")).map(String::strip).mapToInt(Integer::parseInt).toArray();
    }

    private static String normalise(String formatType) {
        String type = formatType.toLowerCase(Locale.ROOT);
        int cut = type.indexOf('(');
        if (cut >= 0)
            type = type.substring(0, cut);
        return type.startsWith(TIMESTAMP) ? TIMESTAMP : type.strip();
    }
}
