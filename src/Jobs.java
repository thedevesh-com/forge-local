import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** All jobs. Each job is its own Workflow, so several can run at once. Shared here: models, monitor, local gate. */
final class Jobs {
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final int KEEP = 20; // finished jobs kept in memory

    final Models models;
    final Home home;
    final Monitor monitor;
    final Planner planner;
    final Providers providers;
    private final Map<String, Local> gates = new ConcurrentHashMap<>(); // one queue per machine: one GPU each
    final String pageVersion;
    final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "job");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Workflow> live = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Map<String, Object>> summaries = new ConcurrentHashMap<>();
    private String newest() { return summaries.entrySet().stream().max(Comparator.comparingLong(e -> ((Number) e.getValue().getOrDefault("created", 0L)).longValue())).map(Map.Entry::getKey).orElse(null); }

    Jobs(Models models, Home home, String pageVersion) throws IOException {
        this.models = models;
        this.home = home;
        this.pageVersion = pageVersion;
        this.providers = new Providers(models, new Secrets(home.dir), home.dir);
        providers.inUse(id -> { Local g = gates.get(id); return g != null && g.active(); });
        this.monitor = new Monitor(models);
        this.planner = new Planner(models, monitor);
        planner.reapply();
        try (var dirs = Files.list(home.workspace)) {
            for (Path d : dirs.filter(p -> !p.getFileName().toString().startsWith(".")).sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed())
                    .filter(p -> ID.matcher(p.getFileName().toString()).matches())
                    .filter(p -> Files.exists(p.resolve(".plan/job.json")) || Files.exists(p.resolve(".plan/plan.json")))
                    .limit(100).toList()) {
                try {
                    Workflow w = Workflow.load(this, d.getFileName().toString());
                    summaries.put(w.id(), w.summary());
                } catch (IOException | RuntimeException e) {
                    System.err.println("Skipped a damaged job, " + d + ": " + e.getMessage());
                }
            }
        }
        monitor.start(this::anyBusy);
        providers.startWatching();
    }

    Local gate(String machineId) { return gates.computeIfAbsent(machineId, k -> new Local(models, k.equals("mac") ? planner : null)); }

    Map<String, Local> gates() { return gates; }

    // ---------- finding jobs ----------

    /** The job with this id, loaded from disk if needed. */
    Workflow get(String id) throws IOException {
        if (id == null || !ID.matcher(id).matches()) throw new IllegalArgumentException("Unknown job");
        Workflow w = live.get(id);
        if (w != null) return w;
        if (!Files.isDirectory(home.workspace.resolve(id))) throw new IllegalArgumentException("Unknown job");
        synchronized (live) {
            w = live.get(id);
            if (w == null) {
                w = Workflow.load(this, id);
                live.put(id, w);
                if (live.size() > KEEP)
                    for (var e : live.entrySet())
                        if (!e.getValue().busy() && !e.getKey().equals(id) && live.size() > KEEP) live.remove(e.getKey());
            }
        }
        return w;
    }

    void register(Workflow w) { live.put(w.id(), w); }

    void forget(String id) { live.remove(id); summaries.remove(id); }

    boolean anyBusy() { return busyCount() > 0; }

    int busyCount() { return (int) live.values().stream().filter(Workflow::busy).count(); }

    /** Models that running jobs (other than `except`) still need: they stay loaded until those jobs end. */
    Set<String> neededBy(Workflow except) {
        Set<String> out = new HashSet<>();
        for (Workflow w : live.values()) if (w != except && w.busy()) out.addAll(w.neededModels());
        return out;
    }

    boolean othersBusy(Workflow me) { return live.values().stream().anyMatch(w -> w != me && w.busy()); }

    int maxParallel() { return (int) Math.max(1, models.num("max.parallel.jobs")); }

    void ensureRoom() {
        int n = busyCount();
        if (n >= maxParallel())
            throw new IllegalStateException(n + (n == 1 ? " job is" : " jobs are") + " already running, which is the limit. "
                    + "Wait for one to finish, stop one, or raise the limit under Models.");
    }

    /** Called when a job is about to run. Checks the limit and claims the slot in one step. */
    synchronized void begin(Workflow w) {
        ensureRoom();
        if (!othersBusy(w)) monitor.resetJob(); // the peaks shown are for what is running now
        w.claim();
    }

    // ---------- requests ----------

    String start(Map<?, ?> b) throws IOException {
        ensureRoom();
        Workflow w = new Workflow(this);
        w.start(b);
        return w.id();
    }

    void addLesson(String lesson) throws IOException {
        if (lesson.isBlank()) return;
        Files.writeString(home.data.resolve("lessons.md"), "- " + lesson.strip().replace("\n", " ") + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Frees one model on request. Not while a job runs: it would only be loaded again. */
    void unload(String machineId, String model) throws Exception {
        if (anyBusy()) throw new IllegalStateException("A job is running. Models are unloaded as soon as they are not needed");
        Providers.Provider m = providers.get(machineId.isBlank() ? Providers.MAC : machineId);
        if (m == null || !m.kind().equals("ollama") || providers.urlOf(m) == null) throw new IllegalArgumentException("Unknown machine");
        if (!models.isLoaded(providers.urlOf(m), model)) return;
        if (m.local()) monitor.expectUnload(model, "you pressed Unload");
        models.unload(providers.urlOf(m), model);
        gate(m.id()).forget(model);
        if (m.local()) monitor.syncModels(); else providers.refresh(m);
    }

    Map<String, Object> keysView() {
        Secrets k = providers.secrets();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("locked", k.locked());
        m.put("passphrase", k.hasPassphrase());
        m.put("where", k.where());
        m.put("problem", k.problem());
        m.put("vast", k.state("vast"));
        return m;
    }

    // ---------- what the page shows ----------

    String state(String id) throws IOException {
        Workflow w = null;
        try {
            if (id != null && !id.isBlank()) w = get(id);
        } catch (IllegalArgumentException e) {
            w = null; // an old or deleted job: show the latest instead
        }
        if (w == null && !summaries.isEmpty()) w = get(newest());
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("page", pageVersion);
        s.put("jobs", summaries.values().stream().sorted(Comparator.comparingLong((Map<String, Object> m) -> ((Number) m.getOrDefault("created", 0L)).longValue()).reversed()).limit(60).toList());
        s.put("anyBusy", anyBusy());
        s.put("running", busyCount());
        s.put("maxParallel", maxParallel());
        s.put("resources", monitor.latest());
        s.put("providers", providers.view());
        s.put("keys", keysView());
        s.put("spent", models.spentThisMonth());
        s.put("cap", models.num("monthly.cap.usd"));
        s.put("claudeModel", models.get("claude.model"));
        Map<String, Object> roles = new LinkedHashMap<>();
        for (Settings.Role r : Settings.ROLES) roles.put(r.key(), Settings.split(models.get("agent." + r.key())));
        s.put("roles", roles);
        Map<String, String> types = new LinkedHashMap<>();
        Workflow.DOC_TYPES.forEach((k, v) -> types.put(k, v[0]));
        s.put("docTypes", types);
        if (w == null) { s.putAll(Workflow.emptyView()); return Json.write(s); }
        synchronized (w) { // the job adds events while it runs: write them out in one piece
            Map<String, Object> v = w.view();
            v.putAll(s);
            return Json.write(v);
        }
    }
}
