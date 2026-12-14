package dev.patchproof.remediation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class MavenLogAnalyzerTest {

    @Test
    void compileFailureFromRealMavenOutput() {
        var a = MavenLogAnalyzer.analyze(List.of(
                "[INFO] BUILD FAILURE",
                "[ERROR] COMPILATION ERROR : ",
                "[ERROR] /workspace/orders-api/src/main/java/demo/orders/RoutingRules.java:[16,45] incompatible types: java.lang.Class<demo.orders.RoutingRules.Rule> cannot be converted to org.yaml.snakeyaml.LoaderOptions",
                "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile (default-compile) on project orders-api: Compilation failure",
                "[ERROR] -> [Help 1]",
                "[ERROR] ",
                "[ERROR] To see the full stack trace of the errors, re-run Maven with the -e switch."));
        assertThat(a.failedStage()).isEqualTo("compile");
        assertThat(a.failedModule()).isEqualTo("orders-api");
        assertThat(a.excerpt()).hasSize(3).anyMatch(l -> l.contains("RoutingRules.java:[16,45]"));
    }

    @Test
    void testFailure() {
        var a = MavenLogAnalyzer.analyze(List.of(
                "[ERROR] Tests run: 1, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 0.02 s <<< FAILURE! -- in demo.XTest",
                "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.2.5:test (default-test) on project billing-service: There are test failures."));
        assertThat(a.failedStage()).isEqualTo("test");
        assertThat(a.failedModule()).isEqualTo("billing-service");
    }
}
