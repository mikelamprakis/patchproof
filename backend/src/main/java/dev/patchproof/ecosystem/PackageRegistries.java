package dev.patchproof.ecosystem;

import dev.patchproof.config.PatchProofProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/** Which versions the npm registry and PyPI offer. */
@Component
public class PackageRegistries {

    private final RestClient http;
    private final PatchProofProperties.Registry urls;

    public PackageRegistries(PatchProofProperties properties) {
        this.urls = properties.registry();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build());
        factory.setReadTimeout(Duration.ofSeconds(30));
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    public String npmUrl(String name) {
        if (!name.matches("(@[A-Za-z0-9._~-]+/)?[A-Za-z0-9._~-]+")) throw new IllegalArgumentException("not an npm package name: " + name);
        return urls.npmUrl() + "/" + name.replace("/", "%2F");
    }

    public List<String> npmVersions(String name) {
        JsonNode body = get(npmUrl(name), "application/vnd.npm.install-v1+json");
        return body == null ? List.of() : List.copyOf(body.path("versions").propertyNames());
    }

    public String pypiUrl(String name) {
        if (!name.matches("[A-Za-z0-9._-]+")) throw new IllegalArgumentException("not a Python package name: " + name);
        return urls.pypiUrl() + "/" + name + "/";
    }

    /** Without the versions whose files were all withdrawn ("yanked"). */
    public List<String> pypiVersions(String name) {
        JsonNode body = get(pypiUrl(name), "application/vnd.pypi.simple.v1+json");
        if (body == null) return List.of();
        List<String> out = new ArrayList<>();
        Set<String> available = new TreeSet<>();
        for (JsonNode f : body.path("files")) {
            JsonNode yanked = f.path("yanked");
            if (yanked.isString() || yanked.asBoolean(false)) continue;
            String file = f.path("filename").asString("");
            if (file.endsWith(".whl")) {
                String[] parts = file.split("-");
                if (parts.length > 2) available.add(parts[1]);
            } else {
                available.add(file.replaceFirst("(\\.tar\\.(gz|bz2|xz)|\\.zip|\\.tgz)$", "").replaceFirst("^.*-", ""));
            }
        }
        body.path("versions").forEach(v -> {
            if (available.stream().anyMatch(a -> dev.patchproof.advisory.VersionScheme.PEP440.compare(a, v.asString()) == 0)) out.add(v.asString());
        });
        return out;
    }

    private JsonNode get(String url, String accept) {
        try {
            return http.get().uri(URI.create(url)).header("Accept", accept).retrieve().body(JsonNode.class);
        } catch (HttpClientErrorException.NotFound e) {
            return null;
        }
    }
}
