package dev.patchproof.scm;

/** PatchProof has no credential for a repository: the app is not installed on it and no token is configured. */
public class NoRepositoryAccessException extends IllegalStateException {

    public NoRepositoryAccessException(String fullName, boolean appConfigured) {
        super("PatchProof has no access to " + fullName + " yet. " + (appConfigured
                ? "On the GitHub page, press Choose repositories, add it and save."
                : "Connect the GitHub App, or set patchproof.github.token."));
    }
}
