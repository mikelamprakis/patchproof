package dev.patchproof.mock;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Settings of the stand-ins for GitHub and OSV that the tests talk to over HTTP. */
@ConfigurationProperties("patchproof.mock")
public record MockProperties(@DefaultValue Osv osv, @DefaultValue GitHub github) {

    public record Osv(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("src/test/fixtures/osv") String fixturesDir,
            @DefaultValue("day1") String scenario,
            @DefaultValue("1") int pageSize) {}

    /** Bare git repositories on disk plus a minimal pull request API. */
    public record GitHub(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("target/mock-github") String gitRoot) {}
}
