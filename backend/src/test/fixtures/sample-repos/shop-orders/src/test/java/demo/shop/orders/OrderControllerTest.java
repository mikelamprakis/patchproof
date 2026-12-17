package demo.shop.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

/** Runs without the pricing service: the price is a stand-in. */
class OrderControllerTest {

    @Test
    void multipliesThePriceByTheQuantity() {
        var response = new OrderController(sku -> new BigDecimal("9.99")).create(new OrderController.NewOrder("A1", 2));
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(response.getBody()).containsEntry("total", new BigDecimal("19.98"));
    }
}
