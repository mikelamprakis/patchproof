package dev.patchproof.integration;

import dev.patchproof.integration.IntegrationModel.Ci;
import dev.patchproof.integration.IntegrationModel.Config;
import dev.patchproof.integration.IntegrationModel.Dependency;
import dev.patchproof.integration.IntegrationModel.Expectation;
import dev.patchproof.integration.IntegrationModel.Handshake;
import dev.patchproof.integration.IntegrationModel.Service;
import dev.patchproof.integration.IntegrationModel.Suite;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Fills in defaults and rejects settings that cannot work, with a message the form can show. */
final class SetupValidator {

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,30}");
    private static final Pattern IMAGE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._/:@-]{0,254}");
    private static final Pattern WORKFLOW = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,150}\\.ya?ml");
    private static final Pattern REF = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,200}");
    private static final Pattern ENV = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,99}");
    private static final Pattern HEADER = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,100}");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private static final Set<String> OPS = Set.of("EQUALS", "CONTAINS", "EXISTS");

    private SetupValidator() {}

    static Config normalise(Config c) {
        check(c != null, "The setup is empty.");
        Ci ci = c.ci() == null ? null : ci(c.ci());
        Set<String> hosts = new HashSet<>();
        List<Service> services = new ArrayList<>();
        for (Service s : list(c.services())) {
            String name = host(s.name(), hosts);
            if (ci != null) {   // the workflow knows how to build and start it
                services.add(new Service(name, s.repositoryId(), null, null, Map.of(), null));
                continue;
            }
            port(s.port(), name);
            String health = blankToNull(s.healthPath());
            check(health == null || path(health), "The health check of " + name + " must be a path such as /health.");
            String artifact = blankToNull(s.artifact());
            check(artifact == null || (artifact.endsWith(".jar") && !artifact.startsWith("/") && !List.of(artifact.split("/")).contains("..")),
                    "The jar of " + name + " must be a path inside its repository, such as api/target/api.jar.");
            services.add(new Service(name, s.repositoryId(), s.port(), health, env(s.env(), name), artifact));
        }
        check(!services.isEmpty(), "Add at least one service.");
        check(services.size() <= 8, "A setup can have at most 8 services.");

        List<Dependency> dependencies = new ArrayList<>();
        for (Dependency d : ci != null ? List.<Dependency>of() : list(c.dependencies())) {
            String name = host(d.name(), hosts);
            port(d.port(), name);
            String image = d.image() == null ? "" : d.image().strip();
            check(IMAGE.matcher(image).matches(), "The image of " + name + " is not a valid image name, such as postgres:17-alpine.");
            dependencies.add(new Dependency(name, image, d.port(), env(d.env(), name)));
        }
        check(dependencies.size() <= 8, "A setup can have at most 8 supporting containers.");

        Set<String> serviceNames = new HashSet<>(services.stream().map(Service::name).toList());
        List<Handshake> handshakes = new ArrayList<>();
        Set<String> handshakeNames = new HashSet<>();
        for (Handshake h : list(c.handshakes())) {
            String name = h.name() == null ? "" : h.name().strip();
            check(!name.isEmpty() && name.length() <= 100, "Every handshake needs a name of at most 100 characters.");
            check(handshakeNames.add(name), "Two handshakes are called \"" + name + "\".");
            check(serviceNames.contains(h.service()), "Handshake \"" + name + "\" calls a service that is not in this setup.");
            String method = h.method() == null ? "GET" : h.method().toUpperCase(Locale.ROOT);
            check(METHODS.contains(method), "Handshake \"" + name + "\" has an unknown method.");
            String path = h.path() == null ? "" : h.path().strip();
            check(path(path), "The path of handshake \"" + name + "\" must start with / and contain no spaces.");
            check(h.expectedStatus() >= 100 && h.expectedStatus() <= 599, "Handshake \"" + name + "\" needs an expected status such as 200.");
            String body = h.body() == null || h.body().isBlank() ? null : h.body();
            check(body == null || body.length() <= 65_536, "The body of handshake \"" + name + "\" is too long.");
            Map<String, String> headers = new LinkedHashMap<>();
            if (h.headers() != null) h.headers().forEach((k, v) -> {
                check(HEADER.matcher(k).matches() && v != null && v.chars().noneMatch(ch -> ch < 32 && ch != '\t') && v.length() <= 4000,
                        "Handshake \"" + name + "\" has an invalid header: " + k);
                headers.put(k, v.strip());
            });
            check(headers.size() <= 30, "Handshake \"" + name + "\" has too many headers.");
            List<Expectation> expectations = new ArrayList<>();
            for (Expectation e : list(h.expectations())) {
                String at = e.path() == null ? "" : e.path().strip();
                check(at.isEmpty() || Expectations.PATH.matcher(at).matches(),
                        "\"" + at + "\" in handshake \"" + name + "\" is not a field path such as total or items[0].price.");
                check(OPS.contains(e.op()), "Handshake \"" + name + "\" has an unknown comparison.");
                boolean exists = "EXISTS".equals(e.op());
                check(!(exists && at.isEmpty()), "Say which field must exist in handshake \"" + name + "\".");
                check(exists || (e.value() != null && !e.value().isEmpty() && e.value().length() <= 4000),
                        "Handshake \"" + name + "\" has an expected field without a value.");
                expectations.add(new Expectation(at, e.op(), exists ? null : e.value()));
            }
            check(expectations.size() <= 30, "Handshake \"" + name + "\" has too many expected fields.");
            handshakes.add(new Handshake(name, h.service(), method, path, headers, body, h.expectedStatus(), expectations));
        }
        check(handshakes.size() <= 50, "A setup can have at most 50 handshakes.");

        if (ci != null) return new Config(services, dependencies, handshakes, null, null, null, ci);   // the workflow itself is a test too
        Suite suite = c.suite();
        if (suite != null && (suite.command() == null || suite.command().isBlank())) suite = null;
        if (suite != null) {
            check(suite.command().length() <= 500 && !suite.command().strip().startsWith("-"), "The test command is not valid.");
            suite = new Suite(suite.repositoryId(), suite.command().strip());
        }
        check(!handshakes.isEmpty() || suite != null, "Add at least one handshake or a test command.");
        int startup = c.startupSeconds() == null ? 90 : c.startupSeconds();
        check(startup >= 5 && startup <= 600, "The startup time must be between 5 and 600 seconds.");
        return new Config(services, dependencies, handshakes, suite, Boolean.TRUE.equals(c.allowInternet()), startup, null);
    }

    private static Ci ci(Ci c) {
        String workflow = c.workflow() == null ? "" : c.workflow().strip().replaceFirst("^/?\\.github/workflows/", "");
        check(WORKFLOW.matcher(workflow).matches(), "Give the file name of the workflow, such as patchproof-integration.yml.");
        String ref = blankToNull(c.ref());
        check(ref == null || (REF.matcher(ref).matches() && !ref.contains("..")), "The workflow branch is not a valid branch name.");
        int timeout = c.timeoutMinutes() == null ? 30 : c.timeoutMinutes();
        check(timeout >= 1 && timeout <= 180, "The workflow may take between 1 and 180 minutes.");
        return new Ci(c.repositoryId(), workflow, ref, timeout, !Boolean.FALSE.equals(c.compare()));
    }

    private static String host(String value, Set<String> taken) {
        String name = value == null ? "" : value.strip();
        check(NAME.matcher(name).matches(), "\"" + name + "\" is not a usable service name: use lowercase letters, digits and dashes, starting with a letter.");
        check(!name.equals(ContainerEnvironment.PROBE) && !name.equals("localhost"), "The name " + name + " is reserved.");
        check(taken.add(name), "Two containers are called " + name + ".");
        return name;
    }

    private static void port(Integer port, String name) {
        check(port != null && port >= 1 && port <= 65535, "The port of " + name + " must be between 1 and 65535.");
    }

    private static Map<String, String> env(Map<String, String> env, String name) {
        Map<String, String> out = new LinkedHashMap<>();
        if (env != null) env.forEach((k, v) -> {
            check(ENV.matcher(k).matches(), "\"" + k + "\" is not a valid environment variable name (" + name + ").");
            check(v != null && v.length() <= 4000 && v.indexOf('\0') < 0, "The value of " + k + " is not valid (" + name + ").");
            out.put(k, v);
        });
        check(out.size() <= 50, name + " has too many environment variables.");
        return out;
    }

    private static boolean path(String p) {
        return p.startsWith("/") && p.length() <= 2000 && p.chars().allMatch(ch -> ch > 32 && ch < 127);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static <T> List<T> list(List<T> l) {
        return l == null ? List.of() : l;
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }
}
