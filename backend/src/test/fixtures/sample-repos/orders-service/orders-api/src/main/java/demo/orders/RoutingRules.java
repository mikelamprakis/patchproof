package demo.orders;

import java.io.InputStream;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.Constructor;

/** Reads typed routing rules. Uses the SnakeYAML 1.x Constructor(Class) API, removed in SnakeYAML 2.0. */
public final class RoutingRules {

    public static class Rule {
        public String region;
        public String warehouse;
    }

    public Rule load(InputStream in) {
        return new Yaml(new Constructor(Rule.class)).load(in);
    }
}
