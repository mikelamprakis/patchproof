package dev.patchproof.ecosystem;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A requirement as written in pyproject.toml or a requirements file: name[extras] versions ; marker. */
final class PythonRequirement {

    private static final Pattern FORMAT = Pattern.compile("(\\s*)([A-Za-z0-9][A-Za-z0-9._-]*)(\\s*\\[[^\\]]*\\])?(\\s*)(\\(?)([^;@()#]*?)(\\)?)(\\s*(?:;.*)?)");
    private static final Pattern CLAUSE = Pattern.compile("\\s*(===|==|~=|>=|<=|!=|>|<)\\s*(\\S+)\\s*");

    private PythonRequirement() {}

    /** PEP 503: the one spelling used by PyPI and OSV. */
    static String normalise(String name) {
        return name.strip().toLowerCase(Locale.ROOT).replaceAll("[-_.]+", "-");
    }

    /** The package a requirement is about; null for options, URLs and anything else. */
    static String name(String requirement) {
        Matcher m = FORMAT.matcher(requirement);
        return m.matches() ? normalise(m.group(2)) : null;
    }

    static boolean pinned(String requirement) {
        Matcher m = FORMAT.matcher(requirement);
        return m.matches() && m.group(6).strip().matches("={2,3}\\s*[^,*\\s]+");
    }

    /** The same requirement with its lowest accepted version moved to {@code to}; upper limits stay. */
    static String raise(String requirement, String to) {
        Matcher m = FORMAT.matcher(requirement);
        if (!m.matches()) throw new IllegalArgumentException("not a version requirement: " + requirement);
        String spaces = m.group(6).isBlank() ? "" : m.group(4);
        return m.group(1) + m.group(2) + (m.group(3) == null ? "" : m.group(3)) + spaces + m.group(5) + raiseClauses(m.group(6), to)
                + m.group(7) + (m.group(8).startsWith(";") ? " " : "") + m.group(8);
    }

    static String raiseClauses(String clauses, String to) {
        List<String> out = new ArrayList<>();
        boolean raised = false;
        for (String c : clauses.split(",")) {
            Matcher m = CLAUSE.matcher(c);
            if (!m.matches()) continue;
            switch (m.group(1)) {
                case "==", "===", "~=", ">=" -> {
                    if (!raised) out.add(m.group(1) + to);
                    raised = true;
                }
                case ">" -> {
                    if (!raised) out.add(">=" + to);
                    raised = true;
                }
                default -> out.add(m.group(1) + m.group(2));
            }
        }
        if (!raised) out.addFirst(">=" + to);
        return String.join(",", out);
    }

    /** Poetry's own notation: ^1.2, ~1.2, 1.2.3, or the standard clauses. */
    static String raisePoetry(String spec, String to) {
        String s = spec.strip();
        if (s.equals("*")) return ">=" + to;
        if (s.startsWith("^") || (s.startsWith("~") && !s.startsWith("~="))) return s.charAt(0) + to;
        if (s.matches("\\d[\\w.]*")) return to;
        return raiseClauses(s, to);
    }
}
