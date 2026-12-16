package dev.patchproof.ecosystem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.patchproof.ecosystem.UpgradeBatch.Refused;
import dev.patchproof.inventory.ParsedPackage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Reading lockfiles and making small edits to manifests, without running any tool. */
class ManifestEditingTest {

    @Test
    void jsonEditsKeepTheFormatting() {
        String text = "{\n\t\"name\": \"a\",\n\t\"files\": [\"x\", \"dependencies\"],\n\t\"dependencies\": {\"b\": \"^1.0.0\"}\n}\n";
        assertThat(JsonText.put(text, "dependencies", "b", "^1.2.0")).isEqualTo(text.replace("^1.0.0", "^1.2.0"));
        assertThat(JsonText.put(text, "overrides", "c@1.0.0", "1.0.1"))
                .isEqualTo("{\n\t\"name\": \"a\",\n\t\"files\": [\"x\", \"dependencies\"],\n\t\"dependencies\": {\"b\": \"^1.0.0\"},\n"
                        + "\t\"overrides\": {\n\t\t\"c@1.0.0\": \"1.0.1\"\n\t}\n}\n");
        String twice = JsonText.put(JsonText.put(text, "overrides", "c@1.0.0", "1.0.1"), "overrides", "d@2.0.0", "2.0.1");
        assertThat(twice).contains("\t\"overrides\": {\n\t\t\"d@2.0.0\": \"2.0.1\",\n\t\t\"c@1.0.0\": \"1.0.1\"\n\t}");
        assertThat(JsonText.put("{\n  \"o\": {\n    \"a\": {\n      \"x\": \"1\"\n    }\n  }\n}", List.of("o", "a", "y"), "2"))
                .isEqualTo("{\n  \"o\": {\n    \"a\": {\n      \"y\": \"2\",\n      \"x\": \"1\"\n    }\n  }\n}");
        assertThat(JsonText.put("{\n  \"overrides\": {}\n}", "overrides", "c", "1")).isEqualTo("{\n  \"overrides\": {\n    \"c\": \"1\"\n  }\n}");
    }

    @Test
    void npmRangesKeepTheirStyle() throws Exception {
        assertThat(NpmAdapter.raise("^4.17.20", "4.18.0")).isEqualTo("^4.18.0");
        assertThat(NpmAdapter.raise("~4.17.20", "4.18.0")).isEqualTo("~4.18.0");
        assertThat(NpmAdapter.raise("4.17.20", "4.18.0")).isEqualTo("4.18.0");
        assertThat(NpmAdapter.raise(">=4 <5", "4.18.0")).isEqualTo("^4.18.0");
        assertThat(NpmAdapter.raise("npm:lodash@^4.17.20", "4.18.0")).isEqualTo("npm:lodash@^4.18.0");
        assertThatThrownBy(() -> NpmAdapter.raise("git+https://example.com/a.git", "1.0.0")).isInstanceOf(Refused.class);
    }

    @Test
    void npmLockfileGivesPathsForWorkspacesNestedCopiesAndAliases() {
        var modules = new NpmLock("""
                {"lockfileVersion": 3, "packages": {
                  "": {"name": "root", "version": "1.0.0", "workspaces": ["packages/*"], "dependencies": {"a": "^1"}, "devDependencies": {"t": "^1"}},
                  "packages/api": {"name": "api", "version": "2.0.0", "dependencies": {"b": "^2", "web": "*", "old": "npm:b@^1"}},
                  "packages/web": {"name": "web", "version": "2.0.0"},
                  "node_modules/api": {"resolved": "packages/api", "link": true},
                  "node_modules/web": {"resolved": "packages/web", "link": true},
                  "node_modules/a": {"version": "1.0.0", "dependencies": {"b": "^1"}},
                  "node_modules/a/node_modules/b": {"version": "1.5.0"},
                  "node_modules/b": {"version": "2.1.0"},
                  "node_modules/old": {"name": "b", "version": "1.1.0"},
                  "node_modules/t": {"version": "1.0.0", "dev": true}}}""").modules();
        assertThat(modules).extracting(m -> m.coordinates()).containsExactly("root@1.0.0", "api@2.0.0", "web@2.0.0");
        assertThat(modules.get(0).packages()).extracting(ParsedPackage::path).containsExactly(List.of("root@1.0.0", "a@1.0.0"),
                List.of("root@1.0.0", "t@1.0.0"), List.of("root@1.0.0", "a@1.0.0", "b@1.5.0"));
        assertThat(modules.get(0).packages().get(1).scope()).isEqualTo("dev");
        assertThat(modules.get(1).packages()).extracting(p -> p.name() + "@" + p.version()).containsExactly("b@2.1.0", "b@1.1.0");
        assertThatThrownBy(() -> new NpmLock("{\"lockfileVersion\": 1, \"dependencies\": {}}")).hasMessageContaining("npm 7 or newer");
    }

    @Test
    void pythonRequirementsKeepExtrasMarkersAndUpperLimits() {
        assertThat(PythonRequirement.raise("Jinja2==3.1.2", "3.1.6")).isEqualTo("Jinja2==3.1.6");
        assertThat(PythonRequirement.raise("requests[socks] >=2.31, <3 ; python_version > '3.8'", "2.33.0"))
                .isEqualTo("requests[socks] >=2.33.0,<3 ; python_version > '3.8'");
        assertThat(PythonRequirement.raise("requests (>=2.31,<3)", "2.33.0")).isEqualTo("requests (>=2.33.0,<3)");
        assertThat(PythonRequirement.raise("urllib3", "2.8.0")).isEqualTo("urllib3>=2.8.0");
        assertThat(PythonRequirement.name("-r base.txt")).isNull();
        assertThat(PythonRequirement.name("pkg @ https://example.com/p.whl")).isNull();
        assertThat(PythonRequirement.name("Zope.Interface>=5")).isEqualTo("zope-interface");
        assertThat(PythonRequirement.pinned("a==1.0")).isTrue();
        assertThat(PythonRequirement.pinned("a==1.*")).isFalse();
    }

    @Test
    void pyprojectEditsCoverStandardAndPoetryTables() {
        String text = """
                [project]
                name = "jinja2-user"
                dependencies = [
                    "jinja2==3.1.2",  # templates
                ]
                [tool.poetry.dependencies]
                python = "^3.10"
                Jinja2 = "^3.1.2"
                [tool.poetry.group.dev.dependencies]
                jinja2 = { version = "~3.1", extras = ["i18n"] }
                [tool.other]
                jinja2 = "3.1.2"
                """;
        assertThat(PythonAdapter.declare(text, "jinja2", "3.1.6")).isEqualTo(text.replace("jinja2==3.1.2", "jinja2==3.1.6")
                .replace("\"^3.1.2\"", "\"^3.1.6\"").replace("\"~3.1\"", "\"~3.1.6\""));
    }

    @Test
    void resolvedRequirementsNameWhoNeedsWhat() {
        var m = PythonLocks.requirements("requirements.txt", """
                idna==3.6 \\
                    --hash=sha256:aa
                    # via requests
                requests==2.31.0
                    # via
                    #   -r requirements.in
                    #   other
                other==1.0   # via -r requirements.in
                """);
        assertThat(m.packages()).extracting(ParsedPackage::path).containsExactlyInAnyOrder(
                List.of("requirements.txt", "requests@2.31.0"), List.of("requirements.txt", "other@1.0"),
                List.of("requirements.txt", "requests@2.31.0", "idna@3.6"));
    }

    @Test
    void linksOutOfTheProjectAreNotFollowed(@TempDir Path tmp) throws Exception {
        Path project = Files.createDirectories(tmp.resolve("project"));
        Path secret = Files.writeString(tmp.resolve("secret"), "outside");
        Files.createSymbolicLink(project.resolve("package.json"), secret);
        Files.createSymbolicLink(project.resolve("sub"), tmp);
        assertThat(ProjectFiles.exists(project, "package.json")).isFalse();
        assertThat(ProjectFiles.exists(project, "sub/secret")).isFalse();
        assertThatThrownBy(() -> ProjectFiles.write(project, "package.json", "x")).hasMessageContaining("not a plain file");
        assertThatThrownBy(() -> ProjectFiles.write(project, "sub/new", "x")).hasMessageContaining("outside");
        assertThat(Files.readString(secret)).isEqualTo("outside");
    }

    @Test
    void excerptsKeepTheReasonAndDropTheNoise() {
        assertThat(LogExcerpt.of(List.of("$ uv run python -m pytest", "collected 0 items / 1 error", "==================== ERRORS ====================",
                "mailer/invoice.py:1: in <module>", "    from jinja2 import Environment, Markup",
                "E   ImportError: cannot import name 'Markup' from 'jinja2' (/w/.venv/lib/site-packages/jinja2/__init__.py)", "ERROR tests/test_invoice.py")))
                .containsExactly("mailer/invoice.py:1: in <module>",
                        "E   ImportError: cannot import name 'Markup' from 'jinja2' (/w/.venv/lib/site-packages/jinja2/__init__.py)", "ERROR tests/test_invoice.py");
        assertThat(LogExcerpt.of(List.of("\u001B[31mnpm error code ERESOLVE\u001B[0m", "npm error A complete log of this run can be found in: /x", "ℹ fail 0")))
                .containsExactly("npm error code ERESOLVE");
    }
}
