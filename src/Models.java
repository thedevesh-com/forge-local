import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/** Clients for Ollama, Claude and OpenAI-style APIs (ChatGPT, Gemini, rented vLLM), plus the monthly spend ledger. */
final class Models {
    record Reply(String text, String model, boolean paid, long in, long out, double cost, String timing) {}

    private final Properties cfg, overrides; // overrides: your pinned settings, they win over the defaults
    private final Path ledger, settingsFile;
    private final Object ledgerLock = new Object();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(4)).build();

    Models(Properties cfg, Properties overrides, Path settingsFile, Path dataDir) {
        this.cfg = cfg;
        this.overrides = overrides;
        this.settingsFile = settingsFile;
        this.ledger = dataDir.resolve("spend.csv");
    }

    /** Your pinned value if there is one, otherwise the default from config.properties. */
    String get(String key) { return overrides.getProperty(key, cfg.getProperty(key, "")).trim(); }
    String defaultOf(String key) { return cfg.getProperty(key, "").trim(); }
    boolean pinned(String key) { return overrides.getProperty(key) != null; }
    double num(String key) { return Double.parseDouble(get(key)); }

    /** Pins a value (null goes back to the default) and saves it in settings.properties without touching other lines. */
    synchronized void setOverride(String key, String value) throws IOException {
        List<String> lines = new ArrayList<>();
        if (Files.exists(settingsFile))
            for (String l : Files.readAllLines(settingsFile)) {
                String t = l.strip();
                if (!t.startsWith("#") && t.matches("(?s)" + java.util.regex.Pattern.quote(key) + "\\s*[=:].*")) continue;
                lines.add(l);
            }
        if (value != null) lines.add(key + "=" + value);
        Path part = settingsFile.resolveSibling(settingsFile.getFileName() + ".part");
        Files.writeString(part, String.join("\n", lines) + "\n");
        Files.move(part, settingsFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        if (value == null) overrides.remove(key); else overrides.setProperty(key, value);
    }

    /** Names of the models installed in this Mac's Ollama. */
    List<String> installed() throws Exception { return installed(get("local.url")); }

    /** Names of the models installed in the Ollama at this address. */
    List<String> installed(String url) throws Exception {
        var res = http.send(HttpRequest.newBuilder(URI.create(url + "/api/tags"))
                .timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString());
        List<String> out = new ArrayList<>();
        if (((Map<?, ?>) Json.parse(res.body())).get("models") instanceof List<?> l)
            for (Object o : l) if (((Map<?, ?>) o).get("name") instanceof String n) out.add(n);
        Collections.sort(out);
        return out;
    }

    /** All paid use this month: API calls and rented GPU time. */
    double spentThisMonth() { return spentThisMonth(null); }

    /** Spend of one provider this month (null: all). Old lines without "@provider" were Claude. */
    double spentThisMonth(String provider) {
        if (!Files.exists(ledger)) return 0;
        String month = YearMonth.now().toString();
        double sum = 0;
        try {
            for (String l : Files.readAllLines(ledger)) {
                if (!l.startsWith(month)) continue;
                String[] f = l.split(",");
                if (f.length < 5) continue;
                String who = f[1].contains("@") ? f[1].substring(f[1].lastIndexOf('@') + 1) : "claude";
                if (provider == null || provider.equals(who)) sum += Double.parseDouble(f[f.length - 1]);
            }
        } catch (IOException | NumberFormatException e) {
            throw new IllegalStateException("Cannot read " + ledger, e);
        }
        return sum;
    }

    /** One line of spend: what (model@provider or gpu-time@provider), tokens or seconds, cost in USD. */
    void ledger(String what, long in, long out, double cost) throws IOException {
        synchronized (ledgerLock) {
            Files.writeString(ledger, LocalDate.now() + "," + what.replace(",", " ") + "," + in + "," + out + "," + cost + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    /** Called with the token counts as soon as a paid reply arrives, before it is checked; returns the cost. */
    interface Bill { double charge(long in, long out) throws IOException; }

    Reply claude(String url, String key, String model, String system, String user, Bill bill) throws Exception {
        var body = Map.of(
                "model", model,
                "max_tokens", num("claude.max.tokens"),
                "system", system,
                "messages", List.of(Map.of("role", "user", "content", user)));
        var req = HttpRequest.newBuilder(URI.create(url + "/v1/messages"))
                .header("x-api-key", key)
                .header("anthropic-version", "2023-06-01")
                .header("content-type", "application/json");
        Map<?, ?> res = send(req, body);
        Map<?, ?> usage = (Map<?, ?>) res.get("usage");
        long in = count(usage, "input_tokens"), out = count(usage, "output_tokens");
        double cost = bill.charge(in, out); // a cut-off reply is still billed
        if ("max_tokens".equals(res.get("stop_reason")))
            throw new IOException("Claude reply was cut off (cost $" + String.format("%.4f", cost) + "). Raise claude.max.tokens or ask for less.");
        StringBuilder text = new StringBuilder();
        for (Object block : (List<?>) res.get("content")) {
            Map<?, ?> b = (Map<?, ?>) block;
            if ("text".equals(b.get("type"))) text.append(b.get("text"));
        }
        return new Reply(text.toString(), model, true, in, out, cost, "");
    }

    /**
     * OpenAI chat completions, which ChatGPT, Gemini's compatible endpoint, vLLM and llama.cpp all speak.
     * tokensField: OpenAI's newer models want max_completion_tokens, the others max_tokens.
     */
    Reply chat(String url, String key, String model, String system, String user, String tokensField, boolean paid, Bill bill) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
        body.put(tokensField, num("claude.max.tokens"));
        var req = HttpRequest.newBuilder(URI.create(url + "/chat/completions")).header("content-type", "application/json");
        if (!key.isEmpty()) req.header("authorization", "Bearer " + key);
        Map<?, ?> res = send(req, body);
        Map<?, ?> usage = (Map<?, ?>) res.get("usage");
        long in = count(usage, "prompt_tokens"), out = count(usage, "completion_tokens");
        double cost = bill.charge(in, out);
        Map<?, ?> choice = (Map<?, ?>) ((List<?>) res.get("choices")).get(0);
        if ("length".equals(choice.get("finish_reason")))
            throw new IOException(model + " reply was cut off" + (cost > 0 ? String.format(" (cost $%.4f)", cost) : "") + ". Raise claude.max.tokens or ask for less.");
        Object content = ((Map<?, ?>) choice.get("message")).get("content");
        String text = content == null ? "" : content.toString().replaceAll("(?s)<think>.*?</think>", "").trim();
        return new Reply(text, model, paid, in, out, cost, "");
    }

    /** Model names a cloud or OpenAI-style provider offers. */
    List<String> listModels(String kind, String url, String key) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(url + (kind.equals("claude") ? "/v1/models?limit=100" : "/models"))).timeout(Duration.ofSeconds(8));
        if (kind.equals("claude")) req.header("x-api-key", key).header("anthropic-version", "2023-06-01");
        else if (!key.isEmpty()) req.header("authorization", "Bearer " + key);
        var res = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new HttpError(res.statusCode(), brief(res.body()));
        List<String> out = new ArrayList<>();
        if (((Map<?, ?>) Json.parse(res.body())).get("data") instanceof List<?> l)
            for (Object o : l) if (((Map<?, ?>) o).get("id") instanceof String id) out.add(id.startsWith("models/") ? id.substring(7) : id);
        Collections.sort(out);
        return out;
    }

    /** Vast.ai REST API: GET or PUT one instance. At most about one request a second, as Vast asks. */
    private long lastVast;
    synchronized Map<?, ?> vast(String key, String instance, String state) throws Exception {
        long wait = lastVast + 1100 - System.currentTimeMillis();
        if (wait > 0) Thread.sleep(wait);
        lastVast = System.currentTimeMillis();
        var req = HttpRequest.newBuilder(URI.create(get("vast.url") + "/api/v0/instances/" + instance + "/"))
                .timeout(Duration.ofSeconds(15)).header("authorization", "Bearer " + key);
        if (state != null) req.header("content-type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(Json.write(Map.of("state", state))));
        var res = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new HttpError(res.statusCode(), "Vast.ai: " + brief(res.body()));
        return (Map<?, ?>) Json.parse(res.body());
    }

    private static String brief(String body) { return body.substring(0, Math.min(300, body.length())); }

    String version(String url) throws Exception {
        var res = http.send(HttpRequest.newBuilder(URI.create(url + "/api/version"))
                .timeout(Duration.ofSeconds(4)).build(), HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new IOException("HTTP " + res.statusCode() + " from " + url + ": is this Ollama?");
        return String.valueOf(((Map<?, ?>) Json.parse(res.body())).get("version"));
    }

    Reply local(String model, String system, String user) throws Exception { return local(get("local.url"), model, system, user); }

    Reply local(String url, String model, String system, String user) throws Exception {
        int ctx = (int) num("local.context");
        // Ollama silently drops text that does not fit, so refuse instead. About 3 characters per token.
        if ((system.length() + user.length()) / 3 > ctx * 0.75)
            throw new IOException("Prompt is too large for the local model. Use a smaller folder or task.");
        var body = Map.of(
                "model", model,
                "stream", false,
                "keep_alive", get("local.keep.alive"), // safety net if the app is closed
                "options", Map.of("num_ctx", ctx, "temperature", 0.2),
                "messages", List.of(
                        Map.of("role", "system", "content", system),
                        Map.of("role", "user", "content", user)));
        var req = HttpRequest.newBuilder(URI.create(url + "/api/chat"))
                .header("content-type", "application/json");
        Map<?, ?> res = send(req, body);
        if ("length".equals(res.get("done_reason")))
            throw new IOException("Local reply was cut off. Make the task smaller or raise local.context.");
        String text = (String) ((Map<?, ?>) res.get("message")).get("content");
        text = text.replaceAll("(?s)<think>.*?</think>", "").trim();
        return new Reply(text, model, false, count(res, "prompt_eval_count"), count(res, "eval_count"), 0,
                timing(res));
    }

    /** Speed and load time as Ollama reports them. A falling speed is the clearest sign of overheating. */
    private static String timing(Map<?, ?> res) {
        double load = count(res, "load_duration") / 1e9, gen = count(res, "eval_duration") / 1e9;
        String speed = gen > 0 ? String.format("%.0f tokens/s", count(res, "eval_count") / gen) : "";
        return speed + (load >= 1 ? (speed.isEmpty() ? "" : ", ") + String.format("%.0f s to load", load) : "");
    }

    /** Models Ollama has in memory now. */
    List<Map<?, ?>> loaded() throws Exception { return loaded(get("local.url")); }

    List<Map<?, ?>> loaded(String url) throws Exception {
        var res = http.send(HttpRequest.newBuilder(URI.create(url + "/api/ps"))
                .timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString());
        List<Map<?, ?>> out = new ArrayList<>();
        if (((Map<?, ?>) Json.parse(res.body())).get("models") instanceof List<?> l)
            for (Object o : l) out.add((Map<?, ?>) o);
        return out;
    }

    boolean isLoaded(String model) throws Exception { return isLoaded(get("local.url"), model); }

    boolean isLoadedQuiet(String url, String model) { try { return isLoaded(url, model); } catch (Exception e) { return false; } }

    boolean isLoaded(String url, String model) throws Exception {
        String full = model.contains(":") ? model : model + ":latest";
        return loaded(url).stream().anyMatch(m -> full.equals(m.get("name")));
    }

    /** Frees the model's memory. True once Ollama no longer lists it. */
    boolean unload(String model) throws Exception { return unload(get("local.url"), model); }

    boolean unload(String url, String model) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(url + "/api/generate"))
                .timeout(Duration.ofSeconds(10)).header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(Map.of("model", model, "keep_alive", 0)))).build();
        http.send(req, HttpResponse.BodyHandlers.ofString());
        for (int i = 0; i < 10; i++) {
            if (!isLoaded(url, model)) return true;
            Thread.sleep(300);
        }
        return false;
    }

    /** The computer could not be reached at all, as opposed to a model error. */
    static final class Unreachable extends IOException { Unreachable(String m) { super(m); } }

    /** The server answered with an error status; 429 means rate limited, 401 or 403 a rejected key. */
    static final class HttpError extends IOException {
        final int code;
        HttpError(int code, String body) { super("HTTP " + code + ": " + body); this.code = code; }
    }

    private static long count(Map<?, ?> m, String key) {
        return m != null && m.get(key) instanceof Number n ? n.longValue() : 0;
    }

    private Map<?, ?> send(HttpRequest.Builder req, Object body) throws Exception {
        HttpRequest r = req.timeout(Duration.ofMinutes(30))
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build();
        HttpResponse<String> res;
        try {
            res = http.send(r, HttpResponse.BodyHandlers.ofString());
        } catch (java.net.ConnectException | java.net.http.HttpConnectTimeoutException e) {
            throw new Unreachable("Cannot connect to " + r.uri().getScheme() + "://" + r.uri().getAuthority() + " (is it running?)");
        }
        if (res.statusCode() != 200) throw new HttpError(res.statusCode(), brief(res.body()));
        return (Map<?, ?>) Json.parse(res.body());
    }
}
