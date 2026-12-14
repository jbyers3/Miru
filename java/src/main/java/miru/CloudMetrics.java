package miru;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.*;
import static miru.Pipeline.*;

final class CloudMetrics {
    static List<Signal> read(JsonNode config) {
        var builder = CloudWatchClient.builder();
        if (config.hasNonNull("region")) builder.region(Region.of(config.get("region").asText()));
        var rows = new ArrayList<Signal>();
        var now = Instant.now();
        try (var client = builder.build()) {
            for (var metric : config.required("metrics")) {
                int period = metric.path("period").asInt(300);
                var stat = Statistic.fromValue(metric.path("statistic").asText("Average"));
                var dimensions = new ArrayList<Dimension>();
                for (var d : metric.path("dimensions"))
                    dimensions.add(Dimension.builder().name(d.required("Name").asText())
                            .value(d.required("Value").asText()).build());
                var response = client.getMetricStatistics(r -> r
                        .namespace(metric.required("namespace").asText())
                        .metricName(metric.required("name").asText())
                        .dimensions(dimensions).statistics(stat).period(period)
                        .startTime(now.minusSeconds(period * 3L)).endTime(now));
                rows.add(reading(config.path("application").asText("default"), metric, stat,
                        response.datapoints(), now));
            }
        }
        return rows;
    }

    static Signal reading(String app, JsonNode metric, Statistic stat, List<Datapoint> points, Instant now) {
        String resource = metric.required("resource").asText();
        String name = metric.required("name").asText();
        var p = points.stream().max(Comparator.comparing(Datapoint::timestamp)).orElse(null);
        if (p == null) return new Signal("CloudWatch", app, resource, name, "no data", "", "unknown", now.toString());
        double value = switch (stat) {
            case AVERAGE -> p.average();
            case MINIMUM -> p.minimum();
            case MAXIMUM -> p.maximum();
            case SUM -> p.sum();
            case SAMPLE_COUNT -> p.sampleCount();
            default -> throw new IllegalArgumentException("Unsupported statistic");
        };
        boolean critical = metric.hasNonNull("critical_above");
        boolean warning = metric.hasNonNull("warning_above");
        String status = critical && value >= metric.get("critical_above").asDouble() ? "critical"
                : warning && value >= metric.get("warning_above").asDouble() ? "warning"
                : critical || warning ? "healthy" : "unknown";
        return new Signal("CloudWatch", app, resource, name, value,
                Objects.toString(p.unitAsString(), ""), status, p.timestamp().toString());
    }
}
