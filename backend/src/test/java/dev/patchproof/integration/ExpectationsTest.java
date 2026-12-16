package dev.patchproof.integration;

import static org.assertj.core.api.Assertions.assertThat;

import dev.patchproof.integration.IntegrationModel.Expectation;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExpectationsTest {

    static final String BODY = "{\"total\":19.980,\"price\":\"9.99\",\"day\":\"2026-12-16\",\"ok\":true,\"none\":null,\"items\":[{\"sku\":\"A1\"}]}";

    @Test
    void comparesFieldsByValueAndType() {
        assertThat(check("total", "EQUALS", "19.98")).isEmpty();
        assertThat(check("ok", "EQUALS", "true")).isEmpty();
        assertThat(check("none", "EQUALS", "null")).isEmpty();
        assertThat(check("day", "EQUALS", "2026-12-16")).isEmpty();
        assertThat(check("items[0].sku", "EQUALS", "A1")).isEmpty();
        assertThat(check("items", "EQUALS", "[{\"sku\":\"A1\"}]")).isEmpty();
        assertThat(check("items[0]", "EXISTS", null)).isEmpty();
        assertThat(check("day", "CONTAINS", "2026")).isEmpty();
        assertThat(check("", "CONTAINS", "\"sku\"")).isEmpty();
        // A number that became text is a real break between services.
        assertThat(check("price", "EQUALS", "9.99")).containsExactly("price is the text \"9.99\", expected the number 9.99");
        assertThat(check("price", "EQUALS", "\"9.99\"")).isEmpty();
    }

    @Test
    void explainsWhatIsWrong() {
        assertThat(check("total", "EQUALS", "20")).containsExactly("total is the number 19.98, expected the number 20");
        assertThat(check("items[3].sku", "EXISTS", null)).containsExactly("items[3].sku is missing");
        assertThat(check("day", "CONTAINS", "2027")).singleElement().asString().contains("does not contain \"2027\"");
        assertThat(Expectations.failures("<html>", List.of(new Expectation("total", "EXISTS", null))))
                .containsExactly("total: the response is not JSON");
        assertThat(Expectations.failures("UP\n", List.of(new Expectation("", "EQUALS", "UP")))).isEmpty();
    }

    private static List<String> check(String path, String op, String value) {
        return Expectations.failures(BODY, List.of(new Expectation(path, op, value)));
    }
}
