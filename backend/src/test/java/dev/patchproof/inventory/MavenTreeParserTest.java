package dev.patchproof.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class MavenTreeParserTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final MavenTreeParser parser = new MavenTreeParser();

    private JsonNode resource(String name) throws Exception {
        try (var in = getClass().getResourceAsStream("/maven-tree/" + name)) {
            return json.readTree(in);
        }
    }

    @Test
    void parsesMultiModuleTreeWithPathsScopesAndReactorModulesExcluded() throws Exception {
        var modules = parser.parse(List.of(resource("orders-core.json"), resource("orders-api.json")));

        assertThat(modules).extracting(MavenTreeParser.ParsedModule::coordinates)
                .containsExactly("demo.orders:orders-core:1.0.0-SNAPSHOT", "demo.orders:orders-api:1.0.0-SNAPSHOT");

        var api = modules.get(1).packages();
        // The sibling module is part of paths but is not a package.
        assertThat(api).noneMatch(p -> p.name().equals("demo.orders:orders-core"));

        var snakeyaml = api.stream().filter(p -> p.name().equals("org.yaml:snakeyaml")).findFirst().orElseThrow();
        assertThat(snakeyaml.version()).isEqualTo("1.31");
        assertThat(snakeyaml.direct()).isFalse();
        assertThat(snakeyaml.depth()).isEqualTo(2);
        assertThat(snakeyaml.scope()).isEqualTo("compile");
        assertThat(snakeyaml.path()).containsExactly(
                "demo.orders:orders-api:1.0.0-SNAPSHOT",
                "com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.13.4",
                "org.yaml:snakeyaml:1.31");

        // commons-text reaches orders-api through the sibling module.
        var text = api.stream().filter(p -> p.name().equals("org.apache.commons:commons-text")).findFirst().orElseThrow();
        assertThat(text.path()).containsExactly("demo.orders:orders-api:1.0.0-SNAPSHOT",
                "demo.orders:orders-core:1.0.0-SNAPSHOT", "org.apache.commons:commons-text:1.9");

        var core = modules.get(0).packages();
        assertThat(core).filteredOn(p -> p.name().equals("org.apache.commons:commons-text"))
                .singleElement().satisfies(p -> assertThat(p.direct()).isTrue());
        assertThat(core).filteredOn(p -> p.name().startsWith("org.junit"))
                .allSatisfy(p -> assertThat(p.scope()).isEqualTo("test"));
    }

    @Test
    void rejectsNodesWithoutCoordinates() {
        JsonNode bad = json.readTree("""
                {"groupId":"g","artifactId":"a","version":"1","children":[{"groupId":"x","version":"1"}]}""");
        assertThatThrownBy(() -> parser.parse(List.of(bad)))
                .isInstanceOf(InvalidInventoryException.class).hasMessageContaining("artifactId");
    }

    @Test
    void rejectsEmptyUpload() {
        assertThatThrownBy(() -> parser.parse(List.of())).isInstanceOf(InvalidInventoryException.class);
    }
}
