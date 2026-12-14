package dev.patchproof.remediation;

import dev.patchproof.config.PatchProofProperties;
import java.io.ByteArrayInputStream;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.w3c.dom.NodeList;

/** Reads published versions from a Maven repository's maven-metadata.xml (Maven Central by default). */
@Component
public class MavenRegistry {

    private final RestClient http;
    private final String baseUrl;

    public MavenRegistry(PatchProofProperties properties) {
        this.baseUrl = properties.registry().mavenUrl();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build());
        factory.setReadTimeout(Duration.ofSeconds(30));
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    /** Published versions in metadata order, or an empty list if the artifact is unknown. */
    public List<String> versions(String groupId, String artifactId) {
        byte[] xml;
        try {
            xml = http.get().uri(metadataUrl(groupId, artifactId)).retrieve().body(byte[].class);
        } catch (HttpClientErrorException.NotFound e) {
            return List.of();
        }
        if (xml == null) return List.of();
        try {
            var dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setExpandEntityReferences(false);
            NodeList nodes = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(xml)).getElementsByTagName("version");
            List<String> out = new ArrayList<>();
            for (int i = 0; i < nodes.getLength(); i++) out.add(nodes.item(i).getTextContent().trim());
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("unreadable maven-metadata.xml for " + groupId + ":" + artifactId, e);
        }
    }

    public String metadataUrl(String groupId, String artifactId) {
        return baseUrl + "/" + groupId.replace('.', '/') + "/" + artifactId + "/maven-metadata.xml";
    }

    public static String artifactPage(String groupId, String artifactId, String version) {
        return "https://central.sonatype.com/artifact/" + groupId + "/" + artifactId + "/" + version;
    }
}
