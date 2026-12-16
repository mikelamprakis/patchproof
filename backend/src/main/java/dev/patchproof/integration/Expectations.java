package dev.patchproof.integration;

import dev.patchproof.integration.IntegrationModel.Expectation;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Compares a response with what the operator expects. Types matter: a price that changes from the number 9.99 to
 * the text "9.99" is exactly the kind of break an integration test is for, so the two are not equal.
 */
final class Expectations {

    static final Pattern PATH = Pattern.compile("[A-Za-z_$@][\\w$@-]*(\\[\\d{1,6}])*(\\.[A-Za-z_$@][\\w$@-]*(\\[\\d{1,6}])*)*|(\\[\\d{1,6}])+(\\.[A-Za-z_$@][\\w$@-]*(\\[\\d{1,6}])*)*");
    private static final Pattern STEP = Pattern.compile("\\[(\\d+)]|([^.\\[\\]]+)");
    private static final ObjectMapper JSON = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private Expectations() {}

    /** One sentence per expectation that does not hold. */
    static List<String> failures(String body, List<Expectation> expectations) {
        List<String> out = new ArrayList<>();
        JsonNode root = parse(body);
        for (Expectation e : expectations) {
            String failure = check(body, root, e);
            if (failure != null) out.add(failure);
        }
        return out;
    }

    private static String check(String body, JsonNode root, Expectation e) {
        boolean whole = e.path() == null || e.path().isBlank();
        String what = whole ? "the response" : e.path();
        if (whole && "CONTAINS".equals(e.op())) {
            return body.contains(e.value()) ? null : "the response does not contain " + quote(e.value());
        }
        if (whole && "EQUALS".equals(e.op()) && body.strip().equals(e.value().strip())) return null;
        if (root == null) return whole && "EQUALS".equals(e.op()) ? "the response is not " + quote(e.value())
                : what + ": the response is not JSON";
        JsonNode node = whole ? root : at(root, e.path());
        if (node.isMissingNode()) return what + " is missing";
        return switch (e.op()) {
            case "EXISTS" -> null;
            case "CONTAINS" -> text(node).contains(e.value()) ? null : what + " is " + show(node) + ", which does not contain " + quote(e.value());
            default -> {
                JsonNode expected = expected(e.value());
                yield same(expected, node) ? null : what + " is " + show(node) + ", expected " + show(expected);
            }
        };
    }

    private static boolean same(JsonNode expected, JsonNode actual) {
        if (expected.isNumber() && actual.isNumber()) return expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        return expected.equals(actual);
    }

    /** 9.99, true, null, [1,2] and "text" are read as JSON; anything else (for example 2026-12-16) is plain text. */
    private static JsonNode expected(String value) {
        JsonNode parsed = parse(value);
        return parsed != null ? parsed : JSON.getNodeFactory().stringNode(value);
    }

    private static JsonNode parse(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return JSON.readTree(text);
        } catch (JacksonException e) {
            return null;
        }
    }

    private static JsonNode at(JsonNode root, String path) {
        JsonNode node = root;
        Matcher m = STEP.matcher(path);
        while (m.find()) node = m.group(1) != null ? node.path(Integer.parseInt(m.group(1))) : node.path(m.group(2));
        return node;
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.stringValue() : node.toString();
    }

    private static String show(JsonNode node) {
        String kind = node.isNumber() ? "the number " : node.isString() ? "the text " : "";
        String s = node.toString();
        return kind + (s.length() > 120 ? s.substring(0, 119) + "…" : s);
    }

    private static String quote(String s) {
        return "\"" + (s.length() > 120 ? s.substring(0, 119) + "…" : s) + "\"";
    }
}
