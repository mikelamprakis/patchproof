package demo.shop.orders;

import java.math.BigDecimal;

/** The unit price of a product. */
public interface PriceLookup {

    BigDecimal unitPrice(String sku);
}
