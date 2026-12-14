package miru;

import java.time.Instant;
import java.util.*;

final class Pipeline {
    record Signal(String source, String application, String resource, String metric,
                  Object value, String unit, String status, String observed_at) {
        Signal {
            if (!Set.of("healthy","warning","critical","unknown").contains(status))
                throw new IllegalArgumentException("Invalid status");
            if (!(value instanceof String || value instanceof Number n && Double.isFinite(n.doubleValue())))
                throw new IllegalArgumentException("Invalid reading");
            Objects.requireNonNull(observed_at);
            Objects.requireNonNull(source);
            Objects.requireNonNull(application);
            Objects.requireNonNull(resource);
            Objects.requireNonNull(metric);
            Objects.requireNonNull(unit);
        }
    }

    interface Reader { List<Signal> collect() throws Exception; }
    interface Sink { void ingest(List<Signal> signals) throws Exception; }
    record Collector(String source, Reader reader) {}
    record Result(List<Signal> signals, List<Map<String,Object>> statuses) {
        boolean failed() {
            return statuses.stream().anyMatch(row -> "error".equals(row.get("state")));
        }
    }

    static Result run(List<Collector> collectors, Sink sink) {
        if (collectors.isEmpty()) throw new IllegalArgumentException("No collectors enabled");
        var signals = new ArrayList<Signal>();
        var statuses = new ArrayList<Map<String,Object>>();
        for (var collector : collectors) {
            String checked = Instant.now().toString();
            try {
                var batch = collector.reader.collect();
                sink.ingest(batch);
                signals.addAll(batch);
                statuses.add(Map.of("source", collector.source, "state", "ok",
                        "count", batch.size(), "checked_at", checked));
            } catch (Exception e) {
                statuses.add(Map.of("source", collector.source, "state", "error",
                        "error_type", e.getClass().getSimpleName(), "checked_at", checked));
            }
        }
        return new Result(List.copyOf(signals), List.copyOf(statuses));
    }

    static List<Collector> demo() {
        return List.of(new Collector("DemoCollector", Pipeline::fixtures));
    }

    private static List<Signal> fixtures() {
        String now = Instant.now().toString();
        return List.of(
            new Signal("CipherTrust", "demo-commerce","demo-db","encryption_status","protected","","healthy", now),
            new Signal("TLS", "demo-commerce","demo-api","certificate_days_remaining",18,"days","warning", now),
            new Signal("Norton/Symantec", "demo-commerce","demo-host","endpoint_protection","active","","healthy", now),
            new Signal("Norton/Symantec", "demo-commerce","demo-host","definitions_age",1,"days","healthy", now),
            new Signal("CyberArk", "demo-commerce","demo-service-account","rotation_age",42,"days","warning", now),
            new Signal("Dynatrace", "demo-commerce","demo-api","response_p95",820,"ms","warning", now),
            new Signal("Dynatrace", "demo-commerce","demo-api","error_rate",0.4,"%","healthy", now),
            new Signal("CloudWatch", "demo-commerce","demo-instance","cpu_utilization",71,"%","warning", now),
            new Signal("CloudWatch", "demo-commerce","demo-volume","read_latency",24,"ms","warning", now),
            new Signal("SQL Server", "demo-commerce","demo_catalog","database_state","ONLINE","","healthy", now),
            new Signal("SQL Server", "demo-commerce","demo_orders","database_state","ONLINE","","healthy", now),
            new Signal("SQL Server", "demo-commerce","query-hash-demo-01","expensive_query_cpu",3100,"ms","warning", now),
            new Signal("SQL Server", "demo-commerce","query-hash-demo-02","long_running_query",95,"s","critical", now)
        );
    }
}
