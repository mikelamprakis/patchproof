package dev.patchproof.advisory;

/** An exact package version in one ecosystem: the unit OSV is queried with. */
public record PackageKey(String ecosystem, String name, String version) {

    @Override
    public String toString() {
        return ecosystem + ":" + name + "@" + version;
    }
}
