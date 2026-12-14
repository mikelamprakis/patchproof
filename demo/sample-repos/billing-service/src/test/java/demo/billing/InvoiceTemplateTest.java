package demo.billing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

class InvoiceTemplateTest {
    @Test
    void substitutesValues() {
        assertEquals("Due: 42.00 GBP", InvoiceTemplate.render("Due: ${amount} ${currency}",
                Map.of("amount", "42.00", "currency", "GBP")));
    }
}
