package dev.patchproof.advisory;

/** An exact package version in one ecosystem: the unit OSV is queried with. */
public record PackageKey(String ecosystem, String name, String version) {

    /** Python package names are equal regardless of case and of - _ . between words. */
    public static boolean sameName(String ecosystem, String a, String b) {
        return a.equals(b) || (ecosystem.equals("PyPI") && normalised(a).equals(normalised(b)));
    }

    private static String normalised(String name) {
        return name.toLowerCase(java.util.Locale.ROOT).replaceAll("[-_.]+", "-");
    }

    @Override
    public String toString() {
        return ecosystem + ":" + name + "@" + version;
    }
}
