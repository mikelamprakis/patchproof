package demo.billing;

import java.util.Map;
import org.apache.commons.text.StringSubstitutor;

/** Renders invoice lines from a template such as "Due: ${amount}". */
public final class InvoiceTemplate {
    private InvoiceTemplate() {}

    public static String render(String template, Map<String, String> values) {
        return new StringSubstitutor(values).replace(template);
    }
}
