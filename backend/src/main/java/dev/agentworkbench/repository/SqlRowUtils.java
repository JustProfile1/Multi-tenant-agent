package dev.agentworkbench.repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * Case-insensitive row map accessor preventing H2 (UPPERCASE) vs MySQL 8.0 (lowercase) mismatches.
 */
public final class SqlRowUtils {
    private SqlRowUtils() {}

    public static Object getIgnoreCase(Map<String, Object> row, String column) {
        if (row == null || column == null) {
            return null;
        }
        if (row.containsKey(column)) {
            return row.get(column);
        }
        String lower = column.toLowerCase();
        if (row.containsKey(lower)) {
            return row.get(lower);
        }
        String upper = column.toUpperCase();
        if (row.containsKey(upper)) {
            return row.get(upper);
        }
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(column)) {
                return entry.getValue();
            }
        }
        return null;
    }

    public static String getString(Map<String, Object> row, String column) {
        Object value = getIgnoreCase(row, column);
        return value == null ? null : String.valueOf(value);
    }

    public static long getLong(Map<String, Object> row, String column) {
        Object value = getIgnoreCase(row, column);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String str && !str.isBlank()) {
            return Long.parseLong(str.trim());
        }
        return 0L;
    }

    public static BigDecimal getBigDecimal(Map<String, Object> row, String column) {
        Object value = getIgnoreCase(row, column);
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return BigDecimal.valueOf(number.doubleValue());
        }
        if (value instanceof String str && !str.isBlank()) {
            return new BigDecimal(str.trim());
        }
        return BigDecimal.ZERO;
    }

    public static boolean getBoolean(Map<String, Object> row, String column) {
        Object value = getIgnoreCase(row, column);
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    public static Instant getInstant(Map<String, Object> row, String column) {
        Object value = getIgnoreCase(row, column);
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        return null;
    }
}
