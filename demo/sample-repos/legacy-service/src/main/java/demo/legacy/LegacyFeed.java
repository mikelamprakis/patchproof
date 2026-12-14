package demo.legacy;

import java.io.IOException;
import java.util.Map;
import org.codehaus.jackson.map.ObjectMapper;

/** Parses the legacy partner feed with Jackson 1.x. */
public final class LegacyFeed {
    private final ObjectMapper mapper = new ObjectMapper();

    @SuppressWarnings("unchecked")
    public Map<String, Object> parse(String json) throws IOException {
        return mapper.readValue(json, Map.class);
    }
}
