package dev.patchproof.web;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;

/** Maps read-model rows to JSON-ready maps: snake_case columns become camelCase, *_json columns are parsed. */
public final class Rows {

    private Rows() {}

    public static RowMapper<Map<String, Object>> mapper(ObjectMapper json) {
        return (rs, n) -> toMap(rs, json);
    }

    private static Map<String, Object> toMap(ResultSet rs, ObjectMapper json) throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 1; i <= md.getColumnCount(); i++) {
            String col = md.getColumnLabel(i);
            Object value = rs.getObject(i);
            if (col.endsWith("_json")) {
                col = col.substring(0, col.length() - 5);
                value = value == null ? null : json.readTree(value.toString());
            } else if (value instanceof Timestamp t) {
                value = t.toInstant().toString();
            }
            row.put(camel(col), value);
        }
        return row;
    }

    private static final Set<Character> SEP = Set.of('_');

    private static String camel(String s) {
        StringBuilder out = new StringBuilder();
        boolean upper = false;
        for (char c : s.toCharArray()) {
            if (SEP.contains(c)) {
                upper = true;
            } else {
                out.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return out.toString();
    }
}
