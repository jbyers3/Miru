package miru;

import static miru.Codec.JSON;

import java.security.MessageDigest;
import java.util.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.*;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.s3.S3Client;
import static miru.Pipeline.*;

public final class Aws {
    private static final JsonMapper IDENTITY = JsonMapper.builder()
            .enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();
    private final String mode = System.getenv("MIRU_MODE");
    private final String table = System.getenv("TABLE_NAME");
    private final DynamoDbClient db = DynamoDbClient.create();

    static String identity(Signal s) throws Exception {
        // Match json.dumps(..., separators=(',', ':')) including lowercase Unicode escapes.
        String json = IDENTITY.writeValueAsString(List.of(s.source(),s.application(),s.resource(),s.metric()));
        var normalized = new StringBuilder();
        for (int i = 0; i < json.length(); i++) {
            char ch = json.charAt(i);
            normalized.append(ch);
            if (ch == 92) {
                char escape = json.charAt(++i);
                normalized.append(escape);
                if (escape == 'u') {
                    normalized.append(json.substring(i+1,i+5).toLowerCase(Locale.ROOT));
                    i += 4;
                }
            }
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(normalized.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private Map<String,AttributeValue> key(String kind, String id) {
        return Map.of("pk", AttributeValue.fromS(mode + "#" + kind), "sk", AttributeValue.fromS(id));
    }

    private void put(String kind, String id, Object data) throws Exception {
        var item = new HashMap<>(key(kind,id));
        item.put("payload", AttributeValue.fromS(JSON.writeValueAsString(data)));
        db.putItem(r -> r.tableName(table).item(item));
    }

    private List<Collector> configured() throws Exception {
        if ("demo".equals(mode)) return demo();
        if (!"live".equals(mode)) throw new IllegalArgumentException("Invalid mode");
        try (var secrets = SecretsManagerClient.create()) {
            var secret = secrets.getSecretValue(r -> r.secretId(System.getenv("CONFIG_SECRET_ARN")));
            var result = new ArrayList<Collector>();
            JSON.readTree(secret.secretString()).fields().forEachRemaining(entry -> {
                var config = entry.getValue();
                if (!config.path("enabled").asBoolean()) return;
                result.add(entry.getKey().equals("CLOUDWATCH")
                        ? new Collector("CloudWatch", () -> CloudMetrics.read(config))
                        : Collectors.adapter(entry.getKey(),config));
            });
            return result;
        }
    }

    static Map<String,Object> snapshot(String mode, Result result) {
        if (!"demo".equals(mode)) throw new IllegalArgumentException("Demo only");
        var signals = result.signals().stream().sorted(Comparator.comparing(Signal::source)
                .thenComparing(Signal::resource).thenComparing(Signal::metric)).toList();
        var statuses = result.statuses().stream().map(row -> {
            var safe = new HashMap<>(row);
            safe.keySet().retainAll(Set.of("source","state","count","checked_at"));
            return safe;
        }).toList();
        return Map.of("mode",mode,"generated_at",Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
                "signals",signals,"collectors",statuses);
    }

    public Map<String,Object> collect(Map<String,Object> event) throws Exception {
        var result = run(configured(), batch -> {
            for (var signal : batch) put("signals",identity(signal),signal);
        });
        put("status","latest",result.statuses());
        String bucket = System.getenv("SNAPSHOT_BUCKET");
        if ("demo".equals(mode) && bucket != null && !bucket.isBlank()) {
            try (var s3 = S3Client.create()) {
                s3.putObject(r -> r.bucket(bucket).key(System.getenv().getOrDefault("SNAPSHOT_KEY","lab/data/miru.json"))
                        .contentType("application/json").cacheControl("public, max-age=60"),
                        RequestBody.fromBytes(JSON.writeValueAsBytes(snapshot(mode,result))));
            } catch (Exception e) {
                System.err.println("Snapshot failed: " + e.getClass().getSimpleName());
            }
        }
        if (result.failed()) throw new IllegalStateException("Check collector status");
        return Map.of("collectors",result.statuses());
    }

    public Map<String,Object> query(Map<String,Object> event) throws Exception {
        Object body;
        if ("/api/signals".equals(event.get("resource"))) {
            var rows = JSON.createArrayNode();
            var pages = db.queryPaginator(QueryRequest.builder().tableName(table)
                    .keyConditionExpression("pk = :pk")
                    .expressionAttributeValues(Map.of(":pk", AttributeValue.fromS(mode + "#signals"))).build());
            for (var item : pages.items()) rows.add(JSON.readTree(item.get("payload").s()));
            body = rows;
        } else if ("/api/collectors".equals(event.get("resource"))) {
            var item = db.getItem(r -> r.tableName(table).key(key("status","latest"))).item();
            body = Map.of("mode",mode,"collectors",item.isEmpty() ? JSON.createArrayNode()
                    : JSON.readTree(item.get("payload").s()));
        } else return Map.of("statusCode",404,"body","{}");
        return Map.of("statusCode",200,"headers",Map.of("Content-Type","application/json","Cache-Control","no-store"),
                "body",JSON.writeValueAsString(body));
    }
}
