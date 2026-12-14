package miru;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.services.cloudwatch.model.*;
import static org.junit.jupiter.api.Assertions.*;
import static miru.Codec.JSON;
import static miru.Pipeline.*;

class MiruTest {
    @TempDir Path dir;

    @Test void failuresAreIsolated() {
        PipelineTest.main(new String[0]);
    }

    @Test void localApi() throws Exception {
        var store = new LocalStore(dir.resolve("demo.db").toString());
        var result = run(demo(),store);
        assertFalse(result.failed());
        store.ingest(result.signals());
        assertEquals(13,store.latest().size());
        var server = Main.server(0,"demo",store,new AtomicReference<>(result));
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            for (String path : List.of("/","/api/signals","/api/collectors","/missing")) {
                URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
                var response = client.send(HttpRequest.newBuilder(uri).GET().build(),HttpResponse.BodyHandlers.ofString());
                assertEquals(path.equals("/missing") ? 404 : 200,response.statusCode());
                assertEquals("no-store",response.headers().firstValue("Cache-Control").orElseThrow());
                switch (path) {
                    case "/" -> assertTrue(response.body().contains("/api/signals"));
                    case "/api/signals" -> assertEquals(13,JSON.readTree(response.body()).size());
                    case "/api/collectors" -> assertEquals(13,JSON.readTree(response.body()).at("/collectors/0/count").asInt());
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test void adapterContract() throws Exception {
        var data = JSON.readTree("""
            {"items":[{"resource":"demo","metric":"latency","value":120}]}
            """);
        assertEquals("unknown",Collectors.normalize("Dynatrace","app",data).getFirst().status());
        assertThrows(IllegalArgumentException.class, () -> Collectors.fetch(JSON.readTree("""
            {"base_url":"http://example.invalid","path":"metrics"}
            """)));
        assertThrows(IllegalArgumentException.class, () -> new Signal("a","b","c","d",1,"","bad","now"));
    }

    @Test void cloudWatchThresholds() throws Exception {
        var m = JSON.readTree("""
            {"resource":"host","name":"cpu","critical_above":80,"warning_above":50}
            """);
        var now = Instant.now();
        var high = Datapoint.builder().timestamp(now).average(80.0).build();
        var low = Datapoint.builder().timestamp(now.minusSeconds(60)).average(1.0).build();
        assertEquals("critical",CloudMetrics.reading("app",m,Statistic.AVERAGE,List.of(high,low),now).status());
        assertEquals("unknown",CloudMetrics.reading("app",m,Statistic.AVERAGE,List.of(),now).status());
    }

    @Test void awsCompatibility() throws Exception {
        assertEquals("27ef948301ca94fca8b6c5567354b92aede91acf4debaab28d51676da9585900",
                Aws.identity(new Signal("TLS","app","é","days",10,"days","warning","now")));
        var result = new Result(List.of(),List.of(Map.of("source","demo","error_type","private")));
        assertThrows(IllegalArgumentException.class, () -> Aws.snapshot("live",result));
        assertFalse(JSON.writeValueAsString(Aws.snapshot("demo",result)).contains("private"));
    }
}
