package dev.patchproof.inventory;

import java.util.List;

/** One resolved dependency of a module. path runs from the module to the package, both included. */
public record ParsedPackage(String name, String version, String scope, String type, String classifier,
                            boolean optional, boolean direct, int depth, List<String> path) {}
