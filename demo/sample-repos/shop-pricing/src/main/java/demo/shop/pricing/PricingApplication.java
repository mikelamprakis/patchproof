package demo.shop.pricing;

import java.util.Map;
import org.apache.commons.text.WordUtils;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Answers "what does this product cost?" for other services, as plain text. */
@SpringBootApplication
@RestController
public class PricingApplication {

    private static final Map<String, String> PRICES = Map.of("A1", "9.99", "B2", "24.50");

    public static void main(String[] args) {
        SpringApplication.run(PricingApplication.class, args);
    }

    @GetMapping(value = "/prices/{sku}", produces = MediaType.TEXT_PLAIN_VALUE)
    public String price(@PathVariable String sku) {
        String price = PRICES.get(sku);
        if (price == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return price;
    }

    @GetMapping("/labels/{name}")
    public Map<String, String> label(@PathVariable String name) {
        return Map.of("label", format(name));
    }

    /** commons-text is only used for harmless formatting here, so its upgrade changes nothing. */
    static String format(String name) {
        return WordUtils.capitalizeFully(name.replace('-', ' '));
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }
}
