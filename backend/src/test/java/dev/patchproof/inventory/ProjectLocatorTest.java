package dev.patchproof.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectLocatorTest {

    @TempDir Path repo;

    private List<String> found() throws Exception {
        return ProjectLocator.find(repo, d -> Files.isRegularFile(d.resolve("pom.xml")), d -> Files.exists(d.resolve("own.lock")));
    }

    private void pom(String dir) throws Exception {
        Path d = repo.resolve(dir);
        Files.createDirectories(d);
        Files.writeString(d.resolve("pom.xml"), "<project/>");
    }

    @Test
    void rootPomWins() throws Exception {
        pom("");
        pom("backend");
        assertThat(found()).containsExactly("");
    }

    @Test
    void findsTheProjectInAMonorepoAndIgnoresItsModulesAndNoise() throws Exception {
        pom("backend");
        pom("backend/api");                       // a module of backend, not another project
        pom("frontend/node_modules/x");           // never a project
        pom("backend/target/classes");            // build output
        Files.createDirectories(repo.resolve("frontend"));
        Files.writeString(repo.resolve("frontend/package.json"), "{}");
        assertThat(found()).containsExactly("backend");
    }

    @Test
    void reportsFurtherProjectsAndNothingWhenThereIsNoPom() throws Exception {
        assertThat(found()).isEmpty();
        pom("services/orders");
        pom("billing");
        assertThat(found()).containsExactly("billing", "services/orders");
    }

    @Test
    void operatorFoldersStayInsideTheRepository() {
        assertThat(ProjectLocator.validDir(" /backend/ ")).isEqualTo("backend");
        assertThat(ProjectLocator.validDir("")).isEmpty();
        assertThat(ProjectLocator.validDir(null)).isNull();
        assertThatThrownBy(() -> ProjectLocator.validDir("../etc")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProjectLocator.validDir("a/./b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProjectLocator.validDir("a b")).isInstanceOf(IllegalArgumentException.class);
        assertThat(ProjectLocator.resolve(repo, "backend")).isEqualTo(repo.toAbsolutePath().normalize().resolve("backend"));
    }

    @Test
    void keepsAProjectBelowAnotherOnlyWhenItStandsAlone(@org.junit.jupiter.api.io.TempDir Path repo) throws Exception {
        for (String d : java.util.List.of("", "module", "tools/lint")) {
            Files.createDirectories(repo.resolve(d));
            Files.writeString(repo.resolve(d).resolve("pom.xml"), "<project/>");
        }
        Files.writeString(repo.resolve("tools/lint/own.lock"), "");
        org.assertj.core.api.Assertions.assertThat(ProjectLocator.find(repo, d -> Files.exists(d.resolve("pom.xml")),
                d -> Files.exists(d.resolve("own.lock")))).containsExactly("", "tools/lint");
    }
}
