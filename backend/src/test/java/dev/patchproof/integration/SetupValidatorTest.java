package dev.patchproof.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.patchproof.integration.IntegrationModel.Config;
import dev.patchproof.integration.IntegrationModel.Dependency;
import dev.patchproof.integration.IntegrationModel.Expectation;
import dev.patchproof.integration.IntegrationModel.Handshake;
import dev.patchproof.integration.IntegrationModel.Service;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SetupValidatorTest {

    @Test
    void fillsInDefaults() {
        Config c = SetupValidator.normalise(config(service("orders", "api/target/api.jar"), handshake("/orders", Map.of())));
        assertThat(c.startupSeconds()).isEqualTo(90);
        assertThat(c.dependencies()).isEmpty();
        assertThat(c.suite()).isNull();
        assertThat(c.handshakes().getFirst().method()).isEqualTo("GET");
    }

    @Test
    void rejectsWhatCannotWorkOrCouldEscape() {
        rejects(config(service("Orders", null), handshake("/", Map.of())), "not a usable service name");
        rejects(config(service("--rm", null), handshake("/", Map.of())), "not a usable service name");
        rejects(config(service("orders", "../../etc/x.jar"), handshake("/", Map.of())), "inside its repository");
        rejects(config(service("orders", null), handshake("@evil.example/", Map.of())), "must start with /");
        rejects(config(service("orders", null), handshake("/a b", Map.of())), "no spaces");
        rejects(config(service("orders", null), handshake("/", Map.of("X-A", "1\r\nX-B: 2"))), "invalid header");
        rejects(new Config(List.of(service("orders", null)), List.of(new Dependency("db", "--privileged", 5432, Map.of())),
                List.of(handshake("/", Map.of())), null, null, null, null), "not a valid image");
        rejects(new Config(List.of(service("orders", null)), List.of(new Dependency("orders", "redis:7", 6379, Map.of())),
                List.of(handshake("/", Map.of())), null, null, null, null), "Two containers are called orders");
        rejects(new Config(List.of(service("orders", null)), null, List.of(), null, null, null, null), "at least one handshake or a test command");
        rejects(new Config(List.of(), null, null, null, null, null, null), "at least one service");
    }

    @Test
    void keepsOnlyWhatAWorkflowNeeds() {
        Config c = SetupValidator.normalise(ci("/.github/workflows/e2e.yml", null));
        assertThat(c.ci()).isEqualTo(new IntegrationModel.Ci(7, "e2e.yml", null, 30, true));
        assertThat(c.services().getFirst()).isEqualTo(new Service("orders", 1, null, null, Map.of(), null));
        assertThat(c.dependencies()).isEmpty();
        assertThat(c.handshakes()).isEmpty();
        rejects(ci("../other/e2e.yml", null), "file name of the workflow");
        rejects(ci("e2e.yml/dispatches?x=.yml", null), "file name of the workflow");
        rejects(ci("e2e.yml", "main..evil"), "branch");
    }

    private static Config ci(String workflow, String ref) {
        return new Config(List.of(service("orders", "x.jar")), List.of(new Dependency("db", "postgres:17", 5432, Map.of())), null,
                new IntegrationModel.Suite(1, "mvn verify"), true, 10, new IntegrationModel.Ci(7, workflow, ref, null, null));
    }

    @Test
    void sendsValuesToCurlAsQuotedOptions() {
        String c = ContainerEnvironment.curlConfig("POST", "http://orders:8080/orders", Map.of("Accept", "a\"b"),
                "{\"a\":\"x\\y\"}\nurl = http://evil", Duration.ofSeconds(5));
        assertThat(c).contains("request = \"POST\"\n", "header = \"Accept: a\\\"b\"\n", "header = \"Content-Type: application/json\"\n",
                "data-raw = \"{\\\"a\\\":\\\"x\\\\y\\\"}\\nurl = http://evil\"\n");
        assertThat(c.lines().filter(l -> l.startsWith("url"))).containsExactly("url = \"http://orders:8080/orders\"");
    }

    private static void rejects(Config c, String message) {
        assertThatThrownBy(() -> SetupValidator.normalise(c)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }

    private static Config config(Service s, Handshake h) {
        return new Config(List.of(s), null, List.of(h), null, null, null, null);
    }

    private static Service service(String name, String artifact) {
        return new Service(name, 1, 8080, "/health", null, artifact);
    }

    private static Handshake handshake(String path, Map<String, String> headers) {
        return new Handshake("h", "orders", null, path, headers, null, 200, List.of(new Expectation("total", "EQUALS", "1")));
    }
}
