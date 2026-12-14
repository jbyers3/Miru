package miru;

import static miru.Codec.JSON;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static miru.Pipeline.*;

public final class Main {
    public static void main(String[] args) throws Exception {
        var flags = new HashMap<String,String>();
        for (int i = 0; i < args.length; i++) {
            String key = args[i];
            switch (key) {
                case "--once" -> flags.put(key,"true");
                case "--mode","--port","--interval","--db" -> flags.put(key,args[++i]);
                default -> throw new IllegalArgumentException("Unknown option");
            }
        }
        String mode = flags.getOrDefault("--mode","demo");
        var collectors = switch (mode) {
            case "demo" -> demo();
            case "live" -> Collectors.local(System.getenv());
            default -> throw new IllegalArgumentException("Choose demo or live");
        };
        int interval = Integer.parseInt(flags.getOrDefault("--interval","60"));
        if (interval < 1) throw new IllegalArgumentException("Interval must be positive");
        var store = new LocalStore(flags.getOrDefault("--db","miru-" + mode + ".sqlite3"));
        var latest = new AtomicReference<>(run(collectors, store));
        if (flags.containsKey("--once")) {
            System.out.println(JSON.writeValueAsString(latest.get().statuses()));
            System.exit(latest.get().failed() ? 1 : 0);
        }
        var server = server(Integer.parseInt(flags.getOrDefault("--port","8080")), mode, store, latest);
        var timer = Executors.newSingleThreadScheduledExecutor();
        timer.scheduleWithFixedDelay(() -> latest.set(run(collectors, store)), interval, interval, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            timer.shutdownNow();
            server.stop(1);
        }));
        server.start();
        System.out.println("Miru " + mode + " http://127.0.0.1:" + server.getAddress().getPort());
    }

    static HttpServer server(int port, String mode, LocalStore store, AtomicReference<Result> latest) throws Exception {
        byte[] page;
        try (var in = Main.class.getResourceAsStream("/dashboard.html")) {
            page = in.readAllBytes();
        }
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",port), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getResponseHeaders();
                headers.set("Cache-Control","no-store");
                if (!exchange.getRequestMethod().equals("GET")) {
                    exchange.sendResponseHeaders(405,-1);
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                byte[] data;
                try {
                    data = switch (path) {
                        case "/" -> page;
                        case "/api/signals" -> JSON.writeValueAsBytes(store.latest());
                        case "/api/collectors" -> JSON.writeValueAsBytes(Map.of("mode",mode,
                                "collectors",latest.get().statuses()));
                        default -> null;
                    };
                } catch (Exception e) {
                    exchange.sendResponseHeaders(500,-1);
                    return;
                }
                if (data == null) {
                    exchange.sendResponseHeaders(404,-1);
                    return;
                }
                headers.set("Content-Type", path.equals("/") ? "text/html; charset=utf-8" : "application/json");
                exchange.sendResponseHeaders(200,data.length);
                exchange.getResponseBody().write(data);
            }
        });
        return server;
    }
}
