import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.*;

/**
 * Samples memory, CPU and GPU every few seconds, but only while a job runs or the page is open.
 * Uses tools that ship with macOS and need no password. Values that cannot be read are left out.
 */
final class Monitor {
    private static final long GB = 1L << 30;
    private static final boolean MAC = System.getProperty("os.name").startsWith("Mac");

    private final Models models;
    private final com.sun.management.OperatingSystemMXBean os =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private final int cores = os.getAvailableProcessors();
    private volatile Map<String, Object> latest = Map.of();
    private volatile long lastAsked;
    private final Deque<List<Double>> history = new ArrayDeque<>(); // memory %, CPU %, GPU %
    private final Map<String, Double> known = new LinkedHashMap<>();  // models in memory, GB
    private final Map<String, String> expected = new HashMap<>();     // unloads this app asked for, and why
    private final Map<String, Double> freed = new LinkedHashMap<>();  // unloaded by this app in this job, GB
    private final Deque<Map<String, Object>> activity = new ArrayDeque<>();
    private boolean baseline = true;
    private final Map<String, Double> peaks = new LinkedHashMap<>();

    Monitor(Models models) { this.models = models; }

    void start(BooleanSupplier busy) {
        os.getCpuLoad(); // the first reading is never valid
        Thread t = new Thread(() -> {
            long printed = 0;
            try { syncModels(); } catch (InterruptedException e) { return; }
            while (true) {
                try {
                    Thread.sleep(2000);
                    boolean running = busy.getAsBoolean();
                    if (!running && System.currentTimeMillis() - lastAsked > 10_000) continue;
                    latest = sample(running);
                    if (running && System.currentTimeMillis() - printed > 30_000) {
                        printed = System.currentTimeMillis();
                        System.out.println(line());
                    }
                } catch (InterruptedException e) {
                    return;
                } catch (Exception e) {
                    latest = Map.of("error", String.valueOf(e.getMessage()));
                }
            }
        }, "monitor");
        t.setDaemon(true);
        t.start();
    }

    Map<String, Object> latest() {
        lastAsked = System.currentTimeMillis();
        return latest;
    }

    void resetJob() {
        synchronized (peaks) { peaks.clear(); }
        synchronized (known) { freed.clear(); }
    }

    void expectUnload(String model, String why) {
        synchronized (known) { expected.put(model.contains(":") ? model : model + ":latest", why); }
    }

    /**
     * Compares what Ollama holds now with the last look and notes every load and unload, whoever caused it.
     * Returns the GB freed since that look.
     */
    double syncModels() throws InterruptedException {
        synchronized (known) {
            Map<String, Double> now = new LinkedHashMap<>();
            try {
                for (Map<?, ?> m : models.loaded())
                    now.put(String.valueOf(m.get("name")), m.get("size") instanceof Number n ? n.doubleValue() / GB : 0.0);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                return 0; // Ollama is not answering: keep the last known list
            }
            double released = 0;
            for (String name : List.copyOf(known.keySet())) {
                if (now.containsKey(name)) continue;
                double gb = known.get(name);
                String why = expected.remove(name);
                if (why != null) freed.put(name, gb);
                released += gb;
                note("unloaded", name, gb, why != null ? why : "idle in Ollama, or unloaded by another app");
            }
            for (var e : now.entrySet()) {
                if (known.containsKey(e.getKey())) continue;
                freed.remove(e.getKey());
                note("loaded", e.getKey(), e.getValue(), baseline ? "already in memory when the app started" : "");
            }
            known.clear();
            known.putAll(now);
            baseline = false;
            return released;
        }
    }

    private void note(String what, String name, double gb, String why) {
        activity.addFirst(Map.of("time", java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")),
                "what", what, "name", name, "gb", round(gb), "why", why));
        if (activity.size() > 50) activity.removeLast();
    }

    /** One line for the Terminal. */
    private String line() {
        Map<String, Object> s = latest;
        StringBuilder b = new StringBuilder("[resources] ");
        b.append("RAM ").append(s.get("memUsed")).append('/').append(s.get("memTotal")).append(" GB");
        b.append(", CPU ").append(s.get("cpu")).append('%');
        if (s.get("gpu") != null) b.append(", GPU ").append(s.get("gpu")).append('%');
        for (Object o : (List<?>) s.get("models"))
            b.append(", ").append(((Map<?, ?>) o).get("name")).append(' ').append(((Map<?, ?>) o).get("size")).append(" GB");
        return b.toString();
    }

    private Map<String, Object> sample(boolean running) throws InterruptedException {
        syncModels();
        Map<String, Object> s = new LinkedHashMap<>();
        double total = os.getTotalMemorySize(), used = total - os.getFreeMemorySize();
        s.put("cores", cores);
        s.put("cpu", round(Math.max(0, os.getCpuLoad()) * 100));

        if (MAC) {
            // Same sum as "Memory Used" in Activity Monitor: app + wired + compressed. File cache is not counted.
            String vm = run("vm_stat");
            Matcher page = Pattern.compile("page size of (\\d+)").matcher(vm);
            if (page.find()) {
                double size = Double.parseDouble(page.group(1));
                used = size * (pages(vm, "Anonymous pages") - pages(vm, "Pages purgeable")
                        + pages(vm, "Pages wired down") + pages(vm, "Pages occupied by compressor"));
            }
            Matcher swap = Pattern.compile("used = ([\\d.]+)M").matcher(run("sysctl", "-n", "vm.swapusage"));
            if (swap.find()) s.put("swap", round(Double.parseDouble(swap.group(1)) / 1024));
            s.put("pressure", switch (run("sysctl", "-n", "kern.memorystatus_vm_pressure_level").strip()) {
                case "1" -> "normal";
                case "2" -> "high";
                case "4" -> "critical";
                default -> null;
            });
            String gpu = run("ioreg", "-r", "-d", "1", "-w", "0", "-c", "IOAccelerator");
            Matcher g = Pattern.compile("\"Device Utilization %\"\\s*=\\s*(\\d+)").matcher(gpu);
            if (g.find()) s.put("gpu", Double.parseDouble(g.group(1)));
            Matcher c = Pattern.compile("\"gpu-core-count\"\\s*=\\s*(\\d+)").matcher(gpu);
            if (c.find()) s.put("gpuCores", Double.parseDouble(c.group(1)));
        }
        s.put("memTotal", round(total / GB));
        s.put("memUsed", round(used / GB));

        // CPU per program, as a share of the whole Mac, including child processes.
        Map<Long, long[]> procs = new HashMap<>(); // pid -> parent, memory in KB
        Map<Long, Double> cpu = new HashMap<>();
        Set<Long> ollama = new HashSet<>();
        for (String l : run("ps", "-axo", "pid=,ppid=,rss=,pcpu=,comm=").split("\\R")) {
            String[] f = l.strip().split("\\s+", 5);
            if (f.length < 5) continue;
            long pid = Long.parseLong(f[0]);
            procs.put(pid, new long[] {Long.parseLong(f[1]), Long.parseLong(f[2])});
            cpu.put(pid, Double.parseDouble(f[3]));
            if (f[4].substring(f[4].lastIndexOf('/') + 1).toLowerCase().startsWith("ollama")) ollama.add(pid);
        }
        double[] app = tree(Set.of(ProcessHandle.current().pid()), procs, cpu), ol = tree(ollama, procs, cpu);
        s.put("appCpu", round(app[0] / cores));
        s.put("appMem", round(app[1] / (1 << 20)));
        s.put("ollamaCpu", round(ol[0] / cores));

        List<Map<String, Object>> loaded = new ArrayList<>();
        double modelMem = 0;
        try {
            for (Map<?, ?> m : models.loaded()) {
                double size = m.get("size") instanceof Number n ? n.doubleValue() : 0;
                double vram = m.get("size_vram") instanceof Number n ? n.doubleValue() : 0;
                modelMem += size;
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("name", m.get("name"));
                r.put("size", round(size / GB));
                r.put("gpuShare", size == 0 ? 0 : Math.round(100 * vram / size));
                r.put("expires", m.get("expires_at"));
                loaded.add(r);
            }
        } catch (Exception e) {
            s.put("ollamaError", "Ollama is not answering");
        }
        s.put("models", loaded);
        s.put("modelMem", round(modelMem / GB));

        synchronized (peaks) {
            if (running) for (String k : List.of("memUsed", "cpu", "gpu", "swap"))
                if (s.get(k) instanceof Number n) peaks.merge(k, n.doubleValue(), Math::max);
            s.put("peaks", new LinkedHashMap<>(peaks));
        }
        synchronized (known) {
            s.put("activity", List.copyOf(activity));
            s.put("freed", round(freed.values().stream().mapToDouble(Double::doubleValue).sum()));
        }
        history.addLast(Arrays.asList(round(100 * used / total), (Double) s.get("cpu"), (Double) s.get("gpu")));
        if (history.size() > 150) history.removeFirst(); // five minutes
        s.put("history", List.copyOf(history));
        return s;
    }

    /** CPU percent and memory in KB of the given processes and everything they started. */
    private static double[] tree(Set<Long> roots, Map<Long, long[]> procs, Map<Long, Double> cpu) {
        double[] sum = new double[2];
        for (long pid : procs.keySet()) {
            long p = pid;
            for (int depth = 0; depth < 30 && procs.containsKey(p); depth++, p = procs.get(p)[0]) {
                if (!roots.contains(p)) continue;
                sum[0] += cpu.get(pid);
                sum[1] += procs.get(pid)[1];
                break;
            }
        }
        return sum;
    }

    private static double pages(String vm, String label) {
        Matcher m = Pattern.compile(Pattern.quote(label) + ":\\s+(\\d+)").matcher(vm);
        return m.find() ? Double.parseDouble(m.group(1)) : 0;
    }

    private static double round(double v) { return Math.round(v * 10) / 10.0; }

    private static String run(String... command) {
        try {
            var pb = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
            pb.environment().put("LC_ALL", "C"); // decimal points, not commas
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly();
            return out;
        } catch (Exception e) {
            return "";
        }
    }
}
