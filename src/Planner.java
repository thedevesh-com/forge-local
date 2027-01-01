import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides how much this Mac can run at once, from measured numbers: the memory macOS lets the GPU use, memory
 * pressure, the size of each model, and the limits Ollama really runs with (read from its own log). No model is
 * asked: this is arithmetic on facts, so it is instant and cannot misjudge.
 *
 * Used when "Local model calls at the same time" is 0 (automatic).
 */
final class Planner {
    static final long GB = 1L << 30;
    private static final boolean MAC = System.getProperty("os.name", "").toLowerCase().contains("mac");
    private final Models models;
    private final Monitor monitor;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private Map<String, Long> disk = Map.of();   // model -> size on disk, from /api/tags
    private long diskAt, configAt;
    private int numParallel = 1, maxLoaded = 3;  // what Ollama runs with
    private String configSource = "Ollama's defaults (its log was not found)";

    Planner(Models models, Monitor monitor) { this.models = models; this.monitor = monitor; }

    boolean automatic() { return Double.parseDouble("0" + models.get("local.parallel")) == 0; }

    /** Memory the GPU may use for models, minus room for macOS and this app. */
    long budget() {
        String fixed = models.get("local.memory.budget.gb"); // for tests and unusual setups; 0 or empty = measure
        if (fixed != null && !fixed.isBlank() && Double.parseDouble(fixed) > 0) return (long) (Double.parseDouble(fixed) * GB);
        long total = totalMemory();
        long limit = 0;
        if (MAC) try { limit = Long.parseLong(run("sysctl", "-n", "iogpu.wired_limit_mb").strip()) << 20; } catch (RuntimeException ignored) { }
        if (limit <= 0) limit = (long) (total * (total >= 32 * GB ? 0.75 : 0.66)); // macOS's usual default share
        return Math.max(GB, limit - (long) (1.5 * GB));
    }

    private static long totalMemory() {
        try {
            var os = (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            return os.getTotalMemorySize();
        } catch (RuntimeException e) {
            return 16 * GB;
        }
    }

    /** Ollama's real settings, from the "server config" line it writes at start. */
    synchronized int[] ollama() {
        if (System.currentTimeMillis() - configAt < 60_000) return new int[] {numParallel, maxLoaded};
        configAt = System.currentTimeMillis();
        Path log = Path.of(System.getProperty("user.home"), ".ollama", "logs", "server.log");
        try {
            if (Files.isReadable(log)) {
                List<String> lines = Files.readAllLines(log);
                for (int i = lines.size() - 1; i >= 0; i--) {
                    String l = lines.get(i);
                    Matcher p = Pattern.compile("OLLAMA_NUM_PARALLEL:(\\d+)").matcher(l);
                    if (!p.find()) continue;
                    int np = Integer.parseInt(p.group(1));
                    Matcher m = Pattern.compile("OLLAMA_MAX_LOADED_MODELS:(\\d+)").matcher(l);
                    int ml = m.find() ? Integer.parseInt(m.group(1)) : 0;
                    numParallel = Math.max(1, np == 0 ? 1 : np);
                    maxLoaded = ml == 0 ? 3 : ml;
                    configSource = "Ollama's log";
                    break;
                }
            }
        } catch (IOException | RuntimeException ignored) { }
        return new int[] {numParallel, maxLoaded};
    }

    /** Memory a model takes when loaded: measured if it is loaded, else its size on disk plus room for context. */
    private List<Map<?, ?>> loadedNow = List.of();
    private long loadedAt;

    private synchronized List<Map<?, ?>> loadedNow() {
        if (System.currentTimeMillis() - loadedAt < 2000) return loadedNow;
        loadedAt = System.currentTimeMillis();
        try { loadedNow = models.loaded(models.get("local.url")); } catch (Exception e) { loadedNow = List.of(); }
        return loadedNow;
    }

    long size(String model) {
        String full = model.contains(":") ? model : model + ":latest";
        for (Map<?, ?> m : loadedNow())
            if ((full.equals(m.get("name")) || model.equals(m.get("name"))) && m.get("size") instanceof Number n) return n.longValue();
        Long d = sizes().get(full);
        if (d == null) d = sizes().get(model);
        return d == null ? 8 * GB : (long) (d * 1.15) + GB / 2;
    }

    private synchronized Map<String, Long> sizes() {
        if (System.currentTimeMillis() - diskAt < 60_000) return disk;
        diskAt = System.currentTimeMillis();
        try {
            var res = http.send(HttpRequest.newBuilder(URI.create(models.get("local.url") + "/api/tags")).timeout(Duration.ofSeconds(3)).build(),
                    HttpResponse.BodyHandlers.ofString());
            Map<String, Long> out = new HashMap<>();
            if (((Map<?, ?>) Json.parse(res.body())).get("models") instanceof List<?> l)
                for (Object o : l) if (o instanceof Map<?, ?> m && m.get("name") instanceof String n && m.get("size") instanceof Number s) out.put(n, s.longValue());
            disk = out;
        } catch (Exception ignored) { }
        return disk;
    }

    private String pressure() {
        Object p = monitor.latest() == null ? null : monitor.latest().get("pressure");
        return p == null ? "normal" : String.valueOf(p);
    }

    /** Extra memory for one more conversation on a model that is already loaded. */
    private static final long SLOT = 2 * GB;

    /**
     * May a call for this model start now, next to the calls running (model -> count)? The first call always may:
     * then Ollama itself makes room.
     */
    boolean admit(String model, Map<String, Integer> running) {
        int busy = running.values().stream().mapToInt(Integer::intValue).sum();
        if (busy == 0) return true;
        if (busy >= 4 || !pressure().equals("normal")) return false;
        int[] o = ollama();
        long used = 0;
        for (var e : running.entrySet()) used += size(e.getKey()) + (e.getValue() - 1) * SLOT;
        if (running.containsKey(model)) // the same model again: Ollama must run it in parallel, and it needs a slot
            return running.get(model) < o[0] && used + SLOT <= budget();
        return running.size() < o[1] && used + size(model) <= budget();
    }

    /**
     * How many document review lanes this Mac can take, and which model each starts with. Different models that
     * fit together each get a lane (works with Ollama's defaults); the same model runs twice only if Ollama allows.
     */
    List<String> macLanes(List<String> candidates, long alsoNeeded) {
        List<String> out = new ArrayList<>();
        if (candidates.isEmpty()) return out;
        int[] o = ollama();
        long room = budget() - alsoNeeded, used = 0;
        for (String m : candidates) {
            if (out.contains(m)) continue;
            long s = size(m);
            if (!out.isEmpty() && (used + s > room || out.size() >= o[1])) continue;
            out.add(m);
            used += s;
        }
        String first = out.get(0);
        for (int k = 1; k < o[0] && used + SLOT <= room && out.size() < 3; k++) { out.add(first); used += SLOT; }
        return out;
    }

    /** What Ollama's parallel setting should be for these models, from memory alone. */
    int recommendedParallel(String biggest, long alsoNeeded) {
        long b = budget(); // more than 2 or 4 at once gains little on one Mac GPU: it shares the same memory bandwidth
        int cap = b >= 45 * GB ? 4 : b >= 16 * GB ? 2 : 1;
        long room = budget() - size(biggest) - alsoNeeded;
        return (int) Math.max(1, Math.min(cap, 1 + room / SLOT));
    }

    /** lead: the model that would run several times at once (the document reviewer's); also: one that runs beside it. */
    Map<String, Object> view(String lead, String also) {
        Map<String, Object> v = new LinkedHashMap<>();
        int[] o = ollama();
        v.put("mac", MAC);
        v.put("automatic", automatic());
        v.put("memoryGb", Math.round(totalMemory() * 10.0 / GB) / 10.0);
        v.put("budgetGb", Math.round(budget() * 10.0 / GB) / 10.0);
        v.put("numParallel", o[0]);
        v.put("maxLoaded", o[1]);
        v.put("source", configSource);
        v.put("pressure", pressure());
        if (lead != null) {
            long other = also == null || also.equals(lead) ? 0 : size(also);
            v.put("biggest", lead);
            v.put("biggestGb", Math.round(size(lead) * 10.0 / GB) / 10.0);
            if (also != null && !also.equals(lead)) { v.put("also", also); v.put("alsoGb", Math.round(other * 10.0 / GB) / 10.0); }
            v.put("recommended", recommendedParallel(lead, other));
        }
        v.put("saved", models.get("ollama.num.parallel"));
        return v;
    }

    /**
     * Sets OLLAMA_NUM_PARALLEL for the Ollama app and restarts it, only on request and only while no local call is
     * running. Returns what happened, in words.
     */
    String tune(int parallel, boolean idle) throws Exception {
        if (!MAC) throw new IllegalStateException("Only on a Mac: on other systems set OLLAMA_NUM_PARALLEL where Ollama is started");
        if (parallel < 1 || parallel > 8) throw new IllegalArgumentException("Choose 1 to 8");
        if (!idle) throw new IllegalStateException("A job is using the local models. Try again when they are idle");
        run("launchctl", "setenv", "OLLAMA_NUM_PARALLEL", String.valueOf(parallel));
        models.setOverride("ollama.num.parallel", String.valueOf(parallel)); // applied again when this app starts
        boolean app = !run("pgrep", "-x", "Ollama").isBlank();
        if (!app) {
            configAt = 0;
            return "Saved. Ollama does not run as the Mac app here, so restart it yourself with OLLAMA_NUM_PARALLEL=" + parallel;
        }
        run("osascript", "-e", "quit app \"Ollama\"");
        for (int i = 0; i < 20 && !run("pgrep", "-x", "Ollama").isBlank(); i++) Thread.sleep(500);
        run("open", "-a", "Ollama");
        for (int i = 0; i < 40; i++) {
            Thread.sleep(500);
            try { models.version(models.get("local.url")); configAt = 0; return "Ollama restarted with " + parallel + " calls per model"; }
            catch (Exception notYet) { }
        }
        configAt = 0;
        return "Ollama was asked to restart but is not answering yet. Open it from Applications if it does not come back";
    }

    /** At start: put back the value chosen with Tune, since launchctl settings end with a restart of the Mac. */
    void reapply() {
        String v = models.get("ollama.num.parallel");
        if (!MAC || v == null || v.isBlank()) return;
        try { run("launchctl", "setenv", "OLLAMA_NUM_PARALLEL", v.strip()); } catch (RuntimeException ignored) { }
    }

    private static String run(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            p.waitFor();
            return out;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return "";
        }
    }
}
