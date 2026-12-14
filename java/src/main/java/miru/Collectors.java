package miru;

import static miru.Codec.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import javax.net.ssl.*;
import java.net.*;
import java.security.cert.X509Certificate;
import java.time.*;
import java.util.*;
import static miru.Pipeline.*;

final class Collectors {
    static final Map<String,String> NAMES = Map.of(
        "CIPHERTRUST","CipherTrust", "NORTON","Norton/Symantec",
        "CYBERARK","CyberArk", "DYNATRACE","Dynatrace",
        "CLOUDWATCH","CloudWatch", "SQLSERVER","SQL Server", "TLS","TLS");

    static List<Collector> local(Map<String,String> env) {
        var result = new ArrayList<Collector>();
        for (var key : new TreeSet<>(NAMES.keySet())) {
            String prefix = key + "_";
            if (!"1".equals(env.get(prefix + "ENABLED"))) continue;
            var config = JSON.createObjectNode();
            for (String field : List.of("URL","PATH","APPLICATION","TOKEN","HOST","PORT")) {
                var value = env.get(prefix + field);
                if (value != null)
                    config.put(field.equals("URL") ? "base_url" : field.toLowerCase(Locale.ROOT), value);
            }
            result.add(adapter(key, config));
        }
        return result;
    }

    static Collector adapter(String key, JsonNode config) {
        String source = Objects.requireNonNull(NAMES.get(key), "Unknown collector");
        String app = config.path("application").asText("default");
        if (key.equals("TLS"))
            return new Collector(source, () -> tls(app, config.required("host").asText(),
                    Integer.parseInt(config.path("port").asText("443"))));
        return new Collector(source, () -> normalize(source, app, fetch(config)));
    }

    static JsonNode fetch(JsonNode config) throws Exception {
        String base = config.required("base_url").asText();
        String path = config.required("path").asText();
        if (path.isBlank()) throw new IllegalArgumentException("Empty endpoint");
        URI url = URI.create(base.replaceFirst("/+$","") + "/" + path.replaceFirst("^/+",""));
        if (!"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null || url.getUserInfo() != null)
            throw new IllegalArgumentException("HTTPS required");
        var conn = (HttpsURLConnection) url.toURL().openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("Accept","application/json");
        String token = config.path("token").asText("");
        if (!token.isEmpty()) conn.setRequestProperty("Authorization","Bearer " + token);
        try {
            if (conn.getResponseCode() / 100 != 2) throw new java.io.IOException("Vendor HTTP failure");
            try (var in = conn.getInputStream()) {
                byte[] body = in.readNBytes(5_000_001);
                if (body.length > 5_000_000) throw new java.io.IOException("Response too large");
                return JSON.readTree(body);
            }
        } finally {
            conn.disconnect();
        }
    }

    static List<Signal> normalize(String source, String app, JsonNode payload) {
        var rows = new ArrayList<Signal>();
        if (!payload.path("items").isArray()) throw new IllegalArgumentException("Missing items");
        String now = Instant.now().toString();
        for (var item : payload.get("items")) {
            var value = item.required("value");
            rows.add(new Signal(source, app, item.required("resource").asText(), item.required("metric").asText(),
                    value.isNumber() ? value.numberValue() : value.textValue(), item.path("unit").asText(""),
                    item.path("status").asText("unknown"), item.path("observed_at").asText(now)));
        }
        return rows;
    }

    private static List<Signal> tls(String app, String host, int port) throws Exception {
        Instant now = Instant.now();
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 10000);
            socket.setSoTimeout(10000);
            var factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            try (var ssl = (SSLSocket) factory.createSocket(socket, host, port, true)) {
                var params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                var cert = (X509Certificate) ssl.getSession().getPeerCertificates()[0];
                long days = Duration.between(now, cert.getNotAfter().toInstant()).toDays();
                return List.of(new Signal("TLS", app, host, "certificate_days_remaining", days, "days",
                        days < 7 ? "critical" : days < 30 ? "warning" : "healthy", now.toString()));
            }
        }
    }
}
