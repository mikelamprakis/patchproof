package dev.patchproof.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenProjectLocatorTest {

    @TempDir Path repo;

    private void pom(String dir) throws Exception {
        Path d = repo.resolve(dir);
        Files.createDirectories(d);
        Files.writeString(d.resolve("pom.xml"), "<project/>");
    }

    @Test
    void rootPomWins() throws Exception {
        pom("");
        pom("backend");
        assertThat(MavenProjectLocator.detect(repo)).isEqualTo(new MavenProjectLocator.Detection("", java.util.List.of()));
    }

    @Test
    void findsTheProjectInAMonorepoAndIgnoresItsModulesAndNoise() throws Exception {
        pom("backend");
        pom("backend/api");                       // a module of backend, not another project
        pom("frontend/node_modules/x");           // never a project
        pom("backend/target/classes");            // build output
        Files.createDirectories(repo.resolve("frontend"));
        Files.writeString(repo.resolve("frontend/package.json"), "{}");
        var found = MavenProjectLocator.detect(repo);
        assertThat(found.dir()).isEqualTo("backend");
        assertThat(found.others()).isEmpty();
    }

    @Test
    void reportsFurtherProjectsAndNothingWhenThereIsNoPom() throws Exception {
        assertThat(MavenProjectLocator.detect(repo).dir()).isNull();
        pom("services/orders");
        pom("billing");
        var found = MavenProjectLocator.detect(repo);
        assertThat(found.dir()).isEqualTo("billing");
        assertThat(found.others()).containsExactly("services/orders");
    }

    @Test
    void operatorFoldersStayInsideTheRepository() {
        assertThat(MavenProjectLocator.validDir(" /backend/ ")).isEqualTo("backend");
        assertThat(MavenProjectLocator.validDir("")).isEmpty();
        assertThat(MavenProjectLocator.validDir(null)).isNull();
        assertThatThrownBy(() -> MavenProjectLocator.validDir("../etc")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MavenProjectLocator.validDir("a/./b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MavenProjectLocator.validDir("a b")).isInstanceOf(IllegalArgumentException.class);
        assertThat(MavenProjectLocator.resolve(repo, "backend")).isEqualTo(repo.toAbsolutePath().normalize().resolve("backend"));
    }
}
