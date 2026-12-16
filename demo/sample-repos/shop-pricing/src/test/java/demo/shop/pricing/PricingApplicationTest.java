package demo.shop.pricing;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PricingApplicationTest {

    @Test
    void knowsThePriceOfAProduct() {
        assertThat(new PricingApplication().price("A1")).isEqualTo("9.99");
    }

    @Test
    void formatsLabels() {
        assertThat(PricingApplication.format("blue-mug")).isEqualTo("Blue Mug");
    }
}
