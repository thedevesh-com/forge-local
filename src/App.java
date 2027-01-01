import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class App {
    public static void main(String[] args) throws Exception {
        Path root = Path.of("").toAbsolutePath();
        Properties cfg = new Properties();
        try (var in = Files.newBufferedReader(root.resolve("config.properties"))) { cfg.load(in); }
        int port = Integer.parseInt(cfg.getProperty("port").trim());
        // Localhost only: this app runs commands on your machine.
        HttpServer server;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        } catch (java.net.BindException e) {
            System.err.println("Port " + port + " is in use. Stop the older version first (Ctrl+C in its Terminal).");
            System.exit(1);
            return;
        }
        Home home = new Home(root, cfg);
        home.importNearby(root);
        for (String old : args) home.importFrom(Path.of(old), true);
        Path page = root.resolve("web/index.html");
        String version = Files.getLastModifiedTime(page).toMillis() + "-" + Files.size(page);
        Models models = new Models(cfg, home.settings, home.settingsFile, home.data);
        Jobs jobs = new Jobs(models, home, version);
        System.out.println("Your jobs and settings are in " + home.dir);

        server.createContext("/", ex -> {
            try {
                String host = ex.getRequestHeaders().getFirst("Host");
                String path = ex.getRequestURI().getPath();
                boolean get = ex.getRequestMethod().equals("GET");
                if (!("localhost:" + port).equals(host) && !("127.0.0.1:" + port).equals(host)) {
                    reply(ex, 403, "text/plain", "forbidden");
                } else if (get && path.equals("/")) {
                    reply(ex, 200, "text/html", Files.readString(page));
                } else if (get && path.equals("/api/state")) {
                    reply(ex, 200, "application/json", jobs.state(query(ex, "job")));
                } else if (get && path.equals("/api/models")) {
                    reply(ex, 200, "application/json", Settings.json(models, jobs.providers, jobs.planner));
                } else if (get && path.equals("/view")) { // plan.html and plan.md, shown in the browser
                    String name = query(ex, "name");
                    if (!PlanDoc.NAMES.contains(name)) throw new IllegalArgumentException("Unknown file");
                    Path file = jobs.get(query(ex, "job")).file(name);
                    boolean html = name.endsWith(".html");
                    // The page was written by a model: no scripts, no images, no network, no forms.
                    ex.getResponseHeaders().set("Content-Security-Policy",
                            "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; sandbox");
                    ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
                    reply(ex, 200, html ? "text/html" : "text/plain", Files.readString(file));
                } else if (get && path.equals("/api/file")) {
                    String name = query(ex, "name");
                    Path file = jobs.get(query(ex, "job")).file(name);
                    String ascii = name.replaceAll("[^A-Za-z0-9._ -]", "_");
                    ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + ascii
                            + "\"; filename*=UTF-8''" + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"));
                    ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    ex.sendResponseHeaders(200, Files.size(file));
                    try (OutputStream out = ex.getResponseBody()) { Files.copy(file, out); }
                } else if (!get && "1".equals(ex.getRequestHeaders().getFirst("X-App"))) { // blocks other websites
                    Map<?, ?> b = (Map<?, ?>) Json.parse(
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    String id = b.get("job") instanceof String s ? s : "";
                    String result = "{}";
                    switch (path) {
                        case "/api/start" -> result = Json.write(Map.of("job", jobs.start(b)));
                        case "/api/stop" -> jobs.get(id).stop();
                        case "/api/run" -> jobs.get(id).execute();
                        case "/api/revise" -> jobs.get(id).revise(b.get("changes") instanceof String s ? s : "");
                        case "/api/resume" -> jobs.get(id).resume();
                        case "/api/lesson" -> jobs.addLesson(b.get("lesson") instanceof String s ? s : "");
                        case "/api/unload" -> jobs.unload(b.get("machine") instanceof String s ? s : "", b.get("model") instanceof String s ? s : "");
                        case "/api/providers" -> result = Json.write(Map.of("warning", jobs.providers.change(b)));
                        case "/api/providers/test" -> result = Json.write(jobs.providers.test(b));
                        case "/api/keys" -> {
                            Secrets k = jobs.providers.secrets();
                            String pass = b.get("passphrase") instanceof String x ? x : "";
                            switch (b.get("action") instanceof String x ? x : "") {
                                case "unlock" -> k.unlock(pass);
                                case "lock" -> k.lock();
                                case "passphrase" -> k.setPassphrase(pass, b.get("next") instanceof String x ? x : "");
                                default -> throw new IllegalArgumentException("Unknown action");
                            }
                        }
                        case "/api/settings" -> Settings.apply(models, b.get("key") instanceof String s ? s : "", b.get("value"));
                        case "/api/tune" -> result = Json.write(Map.of("message", jobs.planner.tune(
                                b.get("parallel") instanceof Number n ? n.intValue() : 0, !jobs.gate("mac").active())));
                        case "/api/open" -> new ProcessBuilder("open", jobs.get(id).folder().toString()).start();
                        default -> throw new IllegalArgumentException("Unknown action");
                    }
                    reply(ex, 200, "application/json", result);
                } else {
                    reply(ex, 404, "text/plain", "not found");
                }
            } catch (Exception e) {
                reply(ex, 400, "text/plain", String.valueOf(e.getMessage()));
            }
        });
        server.start();
        System.out.println("Open http://localhost:" + port);
    }

    private static String query(HttpExchange ex, String key) {
        for (String part : Objects.requireNonNullElse(ex.getRequestURI().getRawQuery(), "").split("&"))
            if (part.startsWith(key + "=")) return URLDecoder.decode(part.substring(key.length() + 1), StandardCharsets.UTF_8);
        return "";
    }

    private static void reply(HttpExchange ex, int code, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store"); // a new version must never show the old page
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
    }
}
