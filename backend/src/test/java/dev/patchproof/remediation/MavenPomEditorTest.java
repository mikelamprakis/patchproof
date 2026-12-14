package dev.patchproof.remediation;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenPomEditorTest {

    @TempDir
    Path dir;

    private static final String ROOT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>demo</groupId>
              <artifactId>parent</artifactId>
              <version>1</version>
              <packaging>pom</packaging>
              <modules><module>api</module></modules>
              <properties>
                <text.version>1.9</text.version>
              </properties>
              <dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.apache.commons</groupId>
                    <artifactId>commons-text</artifactId>
                    <version>${text.version}</version>
                  </dependency>
                  <dependency>
                    <groupId>com.fasterxml.jackson.dataformat</groupId>
                    <artifactId>jackson-dataformat-yaml</artifactId>
                    <version>2.13.4</version>
                  </dependency>
                </dependencies>
              </dependencyManagement>
              <build>
                <plugins>
                  <plugin>
                    <artifactId>x</artifactId>
                    <dependencies>
                      <dependency><groupId>org.yaml</groupId><artifactId>snakeyaml</artifactId><version>1.31</version></dependency>
                    </dependencies>
                  </plugin>
                </plugins>
              </build>
            </project>
            """;

    private static final String MODULE = """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <parent>
                <groupId>demo</groupId>
                <artifactId>parent</artifactId>
                <version>1</version>
              </parent>
              <artifactId>api</artifactId>
              <dependencies>
                <dependency>
                  <groupId>com.fasterxml.jackson.dataformat</groupId>
                  <artifactId>jackson-dataformat-yaml</artifactId>
                </dependency>
              </dependencies>
            </project>
            """;

    private MavenPomEditor project() throws Exception {
        Files.writeString(dir.resolve("pom.xml"), ROOT);
        Files.createDirectories(dir.resolve("api"));
        Files.writeString(dir.resolve("api/pom.xml"), MODULE);
        return MavenPomEditor.load(dir);
    }

    @Test
    void editsTheDefiningPropertyOnly() throws Exception {
        var editor = project();
        var edits = editor.setDeclaredVersion("org.apache.commons", "commons-text", "1.9", "1.10.0");

        assertThat(edits).singleElement().satisfies(e -> {
            assertThat(e.strategy()).isEqualTo(MavenPomEditor.Strategy.VERSION_PROPERTY);
            assertThat(e.pom()).isEqualTo(dir.resolve("pom.xml"));
        });
        String text = editor.text(dir.resolve("pom.xml"));
        assertThat(text).contains("<text.version>1.10.0</text.version>").contains("<version>${text.version}</version>");
        assertThat(ROOT.replace("<text.version>1.9<", "<text.version>1.10.0<")).isEqualTo(text);
    }

    @Test
    void editsManagedLiteralVersion() throws Exception {
        var editor = project();
        var edits = editor.setDeclaredVersion("com.fasterxml.jackson.dataformat", "jackson-dataformat-yaml", "2.13.4", "2.15.0");
        assertThat(edits).singleElement().satisfies(e -> {
            assertThat(e.strategy()).isEqualTo(MavenPomEditor.Strategy.VERSION_LITERAL);
            assertThat(e.detail()).isEqualTo("dependencyManagement");
        });
    }

    @Test
    void transitiveDependencyIsNotDeclaredAndGetsPinnedInTheInheritanceRoot() throws Exception {
        var editor = project();
        // The only snakeyaml declaration is a plugin dependency inside <build>, which must be ignored.
        assertThat(editor.setDeclaredVersion("org.yaml", "snakeyaml", "1.31", "2.0")).isEmpty();

        Path target = editor.inheritanceRoot("api");
        assertThat(target).isEqualTo(dir.resolve("pom.xml"));
        editor.pinManaged(target, "org.yaml", "snakeyaml", "2.0", "PatchProof: pin transitive org.yaml:snakeyaml");
        editor.save();

        String text = unindent(Files.readString(dir.resolve("pom.xml")), 4);
        assertThat(text).contains("""
                    <dependencies>
                      <!-- PatchProof: pin transitive org.yaml:snakeyaml -->
                      <dependency>
                        <groupId>org.yaml</groupId>
                        <artifactId>snakeyaml</artifactId>
                        <version>2.0</version>
                      </dependency>
                      <dependency>
                        <groupId>org.apache.commons</groupId>""");
        assertThat(editor.changedFiles()).containsExactly(dir.resolve("pom.xml"));
    }

    @Test
    void createsDependencyManagementWhenMissing() throws Exception {
        Files.writeString(dir.resolve("pom.xml"), MODULE.replace("""
                  <parent>
                    <groupId>demo</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                  </parent>
                """, "  <groupId>demo</groupId>\n  <version>1</version>\n"));
        var editor = MavenPomEditor.load(dir);
        editor.pinManaged(editor.rootPom(), "org.yaml", "snakeyaml", "2.0", "pin");
        String text = unindent(editor.text(editor.rootPom()), 2);
        assertThat(text).contains("""
                  <dependencyManagement>
                    <dependencies>
                      <!-- pin -->
                      <dependency>
                        <groupId>org.yaml</groupId>
                        <artifactId>snakeyaml</artifactId>
                        <version>2.0</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>

                  <dependencies>""");
    }

    @Test
    void overridesPropertyInheritedFromExternalParent() throws Exception {
        Files.writeString(dir.resolve("pom.xml"), """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.0.0</version>
                  </parent>
                  <artifactId>svc</artifactId>
                  <dependencies>
                    <dependency>
                      <groupId>org.yaml</groupId>
                      <artifactId>snakeyaml</artifactId>
                      <version>${snakeyaml.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """);
        var editor = MavenPomEditor.load(dir);
        var edits = editor.setDeclaredVersion("org.yaml", "snakeyaml", "1.33", "2.0");
        assertThat(edits).singleElement().extracting(MavenPomEditor.Edit::strategy)
                .isEqualTo(MavenPomEditor.Strategy.PROPERTY_OVERRIDE);
        assertThat(unindent(editor.text(editor.rootPom()), 2)).contains("""
                  <properties>
                    <snakeyaml.version>2.0</snakeyaml.version>
                  </properties>""");
    }

    /** Text blocks drop common indentation; drop the same amount from the actual text before comparing. */
    private static String unindent(String text, int spaces) {
        return text.replaceAll("(?m)^ {" + spaces + "}", "");
    }
}
