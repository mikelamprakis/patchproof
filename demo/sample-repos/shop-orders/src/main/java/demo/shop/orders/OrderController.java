package demo.shop.orders;

import java.math.BigDecimal;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OrderController {

    public record NewOrder(String sku, int quantity) {}

    private final PriceLookup prices;

    public OrderController(PriceLookup prices) {
        this.prices = prices;
    }

    @PostMapping("/orders")
    public ResponseEntity<Map<String, Object>> create(@RequestBody NewOrder order) {
        if (order.sku() == null || !order.sku().matches("[A-Z0-9]{1,10}") || order.quantity() < 1) {
            return ResponseEntity.badRequest().body(Map.of("error", "sku and quantity are required"));
        }
        BigDecimal price;
        try {
            price = prices.unitPrice(order.sku());
        } catch (RuntimeException e) {
            return ResponseEntity.status(502).body(Map.of("error", "no usable price from the pricing service"));
        }
        return ResponseEntity.status(201).body(Map.of("sku", order.sku(), "quantity", order.quantity(),
                "total", price.multiply(BigDecimal.valueOf(order.quantity()))));
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }
}
