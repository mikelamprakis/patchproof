package dev.patchproof.repair;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RepairPolicyTest {

    @Test
    void sourceCodeIsEditable() {
        assertThat(RepairPolicy.edit("src/main/java/demo/A.java")).isEqualTo(RepairPolicy.Decision.OK);
        assertThat(RepairPolicy.edit("orders-api/src/main/java/demo/A.java").allowed()).isTrue();
        assertThat(RepairPolicy.edit("./src/main/kotlin/demo/A.kt").allowed()).isTrue();
    }

    @Test
    void ciDeploymentAndBuildFilesAreNeverEdited() {
        for (String path : new String[] {".github/workflows/ci.yml", "Jenkinsfile", "Dockerfile", "deploy/app.yaml",
                "helm/values.yaml", "docker-compose.yml", "pom.xml", "orders-api/pom.xml", "build.gradle.kts",
                ".mvn/wrapper/maven-wrapper.properties", "mvnw"}) {
            assertThat(RepairPolicy.edit(path).allowed()).as(path).isFalse();
        }
    }

    @Test
    void testsSecurityCodeAndConfigurationNeedReview() {
        assertThat(RepairPolicy.edit("src/test/java/demo/ATest.java"))
                .satisfies(d -> assertThat(d.allowed() && d.needsReview()).isTrue())
                .extracting(RepairPolicy.Decision::reason).isEqualTo("test code changed");
        assertThat(RepairPolicy.edit("src/main/java/demo/security/TokenFilter.java").needsReview()).isTrue();
        assertThat(RepairPolicy.edit("src/main/java/demo/JwtSupport.java").needsReview()).isTrue();
        assertThat(RepairPolicy.edit("src/main/resources/application.yml").needsReview()).isTrue();
    }

    @Test
    void pathsMustStayInsideTheProjectAndAvoidSecrets() {
        for (String path : new String[] {"../other/src/main/java/A.java", "/etc/passwd", "src/../../x.java",
                "C:/x/A.java", "", ".git/config"}) {
            assertThat(RepairPolicy.read(path).allowed()).as(path).isFalse();
            assertThat(RepairPolicy.edit(path).allowed()).as(path).isFalse();
        }
        assertThat(RepairPolicy.read(".env").allowed()).isFalse();
        assertThat(RepairPolicy.read("src/main/resources/server.pem").allowed()).isFalse();
        assertThat(RepairPolicy.read("README.md").allowed()).isTrue();
        assertThat(RepairPolicy.edit("README.md").allowed()).isFalse();   // readable, but not source code
    }
}
