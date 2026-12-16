package dev.patchproof.inventory;

import java.util.List;

/** One buildable unit of a project with its resolved dependencies: a Maven module, npm workspace or Python project. */
public record ParsedModule(String coordinates, List<ParsedPackage> packages) {}
