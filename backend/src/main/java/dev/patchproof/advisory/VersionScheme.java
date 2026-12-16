package dev.patchproof.advisory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.maven.artifact.versioning.ComparableVersion;

/** How one ecosystem orders its versions: Maven's rules, semantic versioning (npm) or PEP 440 (PyPI). */
public enum VersionScheme implements Comparator<String> {

    MAVEN {
        @Override
        public int compare(String a, String b) {
            return new ComparableVersion(a).compareTo(new ComparableVersion(b));
        }

        @Override
        public boolean prerelease(String v) {
            return MAVEN_PRERELEASE.matcher(v).matches();
        }
    },

    SEMVER {
        @Override
        public int compare(String a, String b) {
            Semver x = Semver.parse(a);
            Semver y = Semver.parse(b);
            if (x == null || y == null) return unparsed(x == null, y == null, a, b);
            return x.compareTo(y);
        }

        @Override
        public boolean prerelease(String v) {
            Semver s = Semver.parse(v);
            return s == null || !s.pre().isEmpty();
        }
    },

    PEP440 {
        @Override
        public int compare(String a, String b) {
            Pep440 x = Pep440.parse(a);
            Pep440 y = Pep440.parse(b);
            if (x == null || y == null) return unparsed(x == null, y == null, a, b);
            return x.compareTo(y);
        }

        @Override
        public boolean prerelease(String v) {
            Pep440 p = Pep440.parse(v);
            return p == null || p.preKind() >= 0 || p.dev() >= 0;
        }
    };

    private static final Pattern MAVEN_PRERELEASE =
            Pattern.compile("(?i).*[.-](alpha|beta|rc|cr|m\\d+|milestone|snapshot|preview|ea)[.\\d-]*$");

    /** Alpha, beta, release candidate, snapshot or an unreadable version: never an upgrade target. */
    public abstract boolean prerelease(String version);

    public static VersionScheme of(String ecosystem) {
        return switch (ecosystem == null ? "" : ecosystem) {
            case "npm" -> SEMVER;
            case "PyPI" -> PEP440;
            default -> MAVEN;
        };
    }

    /** Versions nobody can read sort before every real one. */
    private static int unparsed(boolean a, boolean b, String x, String y) {
        return a && b ? x.compareTo(y) : a ? -1 : 1;
    }

    /** A semantic version. Missing minor and patch numbers count as 0, as advisories sometimes leave them out. */
    public record Semver(long major, long minor, long patch, List<String> pre) implements Comparable<Semver> {

        private static final Pattern FORMAT = Pattern.compile(
                "[v=\\s]*(\\d{1,15})(?:\\.(\\d{1,15}))?(?:\\.(\\d{1,15}))?(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]*)?\\s*");

        public static Semver parse(String v) {
            Matcher m = FORMAT.matcher(v == null ? "" : v);
            if (!m.matches()) return null;
            return new Semver(Long.parseLong(m.group(1)), number(m.group(2)), number(m.group(3)),
                    m.group(4) == null ? List.of() : List.of(m.group(4).split("\\.")));
        }

        private static long number(String s) {
            return s == null ? 0 : Long.parseLong(s);
        }

        @Override
        public int compareTo(Semver o) {
            int c = Long.compare(major, o.major);
            if (c == 0) c = Long.compare(minor, o.minor);
            if (c == 0) c = Long.compare(patch, o.patch);
            if (c != 0) return c;
            if (pre.isEmpty() || o.pre.isEmpty()) return Boolean.compare(pre.isEmpty(), o.pre.isEmpty());
            for (int i = 0; i < Math.min(pre.size(), o.pre.size()); i++) {
                c = identifier(pre.get(i), o.pre.get(i));
                if (c != 0) return c;
            }
            return Integer.compare(pre.size(), o.pre.size());
        }

        private static int identifier(String a, String b) {
            boolean x = a.matches("\\d{1,15}");
            boolean y = b.matches("\\d{1,15}");
            if (x && y) return Long.compare(Long.parseLong(a), Long.parseLong(b));
            return x ? -1 : y ? 1 : a.compareTo(b);
        }
    }

    /** A PEP 440 version. preKind: 0 alpha, 1 beta, 2 release candidate, -1 none. post and dev: -1 when absent. */
    record Pep440(long epoch, List<Long> release, int preKind, long pre, long post, long dev, List<String> local)
            implements Comparable<Pep440> {

        private static final Pattern FORMAT = Pattern.compile("\\s*v?(?:(\\d{1,15})!)?(\\d{1,15}(?:\\.\\d{1,15})*)"
                + "(?:[-_.]?(alpha|beta|preview|pre|rc|a|b|c)[-_.]?(\\d{0,15}))?"
                + "(?:-(\\d{1,15})|[-_.]?(post|rev|r)[-_.]?(\\d{0,15}))?"
                + "(?:[-_.]?(dev)[-_.]?(\\d{0,15}))?(?:\\+([a-z0-9]+(?:[-_.][a-z0-9]+)*))?\\s*");

        static Pep440 parse(String v) {
            Matcher m = FORMAT.matcher(v == null ? "" : v.toLowerCase(Locale.ROOT));
            if (!m.matches()) return null;
            List<Long> release = new ArrayList<>();
            for (String part : m.group(2).split("\\.")) release.add(Long.parseLong(part));
            while (release.size() > 1 && release.getLast() == 0) release.removeLast();   // 1.0 equals 1
            int kind = m.group(3) == null ? -1 : switch (m.group(3)) {
                case "a", "alpha" -> 0;
                case "b", "beta" -> 1;
                default -> 2;
            };
            long post = m.group(5) != null ? number(m.group(5)) : m.group(6) != null ? number(m.group(7)) : -1;
            return new Pep440(number(m.group(1)), release, kind, number(m.group(4)), post,
                    m.group(8) == null ? -1 : number(m.group(9)), m.group(10) == null ? List.of() : List.of(m.group(10).split("[-_.]")));
        }

        private static long number(String s) {
            return s == null || s.isEmpty() ? 0 : Long.parseLong(s);
        }

        /** 1.0.dev1 comes before 1.0a1, which comes before 1.0. */
        private int preRank() {
            return preKind >= 0 ? preKind : post < 0 && dev >= 0 ? -1 : 3;
        }

        @Override
        public int compareTo(Pep440 o) {
            int c = Long.compare(epoch, o.epoch);
            for (int i = 0; c == 0 && i < Math.max(release.size(), o.release.size()); i++) {
                c = Long.compare(i < release.size() ? release.get(i) : 0, i < o.release.size() ? o.release.get(i) : 0);
            }
            if (c == 0) c = Integer.compare(preRank(), o.preRank());
            if (c == 0) c = Long.compare(pre, o.pre);
            if (c == 0) c = Long.compare(post, o.post);
            if (c == 0) c = Long.compare(dev < 0 ? Long.MAX_VALUE : dev, o.dev < 0 ? Long.MAX_VALUE : o.dev);
            for (int i = 0; c == 0 && i < Math.min(local.size(), o.local.size()); i++) {
                String a = local.get(i);
                String b = o.local.get(i);
                boolean x = a.matches("\\d{1,15}");
                boolean y = b.matches("\\d{1,15}");
                c = x && y ? Long.compare(Long.parseLong(a), Long.parseLong(b)) : x ? 1 : y ? -1 : a.compareTo(b);
            }
            return c != 0 ? c : Integer.compare(local.size(), o.local.size());
        }
    }
}
