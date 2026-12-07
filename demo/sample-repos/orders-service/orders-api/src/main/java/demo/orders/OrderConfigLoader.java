package demo.orders;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/** Loads order-routing configuration from YAML. */
public final class OrderConfigLoader {
    private final ObjectMapper yaml = new ObjectMapper(new YAMLFactory());

    @SuppressWarnings("unchecked")
    public Map<String, Object> load(InputStream in) throws IOException {
        return yaml.readValue(in, Map.class);
    }
}
