package demo.shop.orders;

import java.math.BigDecimal;
import org.apache.commons.text.StringSubstitutor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Reads the price from the pricing service with a commons-text "url" lookup. commons-text 1.10 fixes
 * CVE-2022-42889 by switching that lookup off by default: the text then comes back unchanged instead of as a
 * price. The unit tests replace this class, so only a test with the real pricing service notices.
 */
@Component
public class PricingServiceLookup implements PriceLookup {

    private final String pricingUrl;

    public PricingServiceLookup(@Value("${PRICING_URL:http://localhost:8081}") String pricingUrl) {
        this.pricingUrl = pricingUrl;
    }

    @Override
    public BigDecimal unitPrice(String sku) {
        String text = StringSubstitutor.createInterpolator().replace("${url:UTF-8:" + pricingUrl + "/prices/" + sku + "}");
        return new BigDecimal(text.strip());
    }
}
