import java.io.*;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Every source of models, kept in settings.properties as providers=[...].
 *   ollama  This Mac, a machine on your network, or a rented GPU reached through an SSH tunnel (optionally a
 *           Vast.ai instance the app starts and stops to save money)
 *   compat  any OpenAI-compatible server (vLLM, llama.cpp, another host), billed by the hour if at all
 *   api     a paid API with a key added by the user (OpenRouter, Groq, DeepSeek, Mistral ...), billed per token
 *   claude, openai, gemini   the paid APIs
 * A chain entry "model@id" runs on that provider; a plain model name runs on the first Ollama machine that has it.
 */
final class Providers {
    static final String MAC = "mac";
    static final List<String> BUILT_IN = List.of(MAC, "claude", "openai", "gemini");
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,19}");
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N} ._'()-]{1,30}");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,252}");
    private static final Pattern USER = Pattern.compile("[a-z_][a-z0-9_-]{0,31}");

    record Provider(String id, String kind, String name, String url, boolean on, String where,
                    Map<String, Object> ssh, Map<String, Object> vast, double hourly, double cap, Map<String, Object> prices) {
        boolean local() { return id.equals(MAC); }
        boolean cloud() { return kind.equals("claude") || kind.equals("openai") || kind.equals("gemini") || kind.equals("api"); }
        boolean gpu() { return kind.equals("ollama") || kind.equals("compat"); }
        boolean builtIn() { return BUILT_IN.contains(id); }
        boolean managed() { return vast != null && !String.valueOf(vast.getOrDefault("instance", "")).isEmpty(); }
        /** Stays on this Mac or your own network: allowed for "local only" jobs. */
        boolean privateUse() { return where.equals("mac") || where.equals("network"); }
        String label() {
            return switch (kind) { case "claude" -> "Claude"; case "openai" -> "ChatGPT"; case "gemini" -> "Gemini"; default -> name; };
        }
    }

    record Target(Provider p, String model, String url) {}

    private final Models models;
    private final Secrets secrets;
    private final Path home;
    private final Map<String, Map<String, Object>> status = new ConcurrentHashMap<>();
    private final Map<String, Tunnel> tunnels = new ConcurrentHashMap<>();
    private final Map<String, Long> lastUsed = new ConcurrentHashMap<>(), restUntil = new ConcurrentHashMap<>(), lastTick = new ConcurrentHashMap<>();
    private final Map<String, double[]> pending = new ConcurrentHashMap<>(); // unbilled cost, seconds
    private final Map<String, Long> vastAsked = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> vastInfo = new ConcurrentHashMap<>();
    private final Set<String> warnedPrice = ConcurrentHashMap.newKeySet();
    private Predicate<String> inUse = id -> false;

    Providers(Models models, Secrets secrets, Path home) {
        this.models = models;
        this.secrets = secrets;
        this.home = home;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { tunnels.values().forEach(Tunnel::close); flushAll(); }));
    }

    void inUse(Predicate<String> p) { inUse = p; }

    Secrets secrets() { return secrets; }

    // ---------- the list ----------

    private static String str(Object o) { return o == null ? "" : o.toString(); }

    private static double dbl(Object o) { try { return o == null ? 0 : Double.parseDouble(o.toString()); } catch (NumberFormatException e) { return 0; } }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) { return o instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : null; }

    private Provider builtIn(String id, Map<String, Object> saved) {
        boolean on = saved == null || !"false".equals(str(saved.get("on")));
        double cap = saved == null ? 0 : dbl(saved.get("cap"));
        Map<String, Object> prices = saved == null || map(saved.get("prices")) == null ? new LinkedHashMap<>() : map(saved.get("prices"));
        return switch (id) {
            case MAC -> new Provider(MAC, "ollama", "This Mac", models.get("local.url"), true, "mac", null, null, 0, 0, Map.of());
            case "claude" -> {
                prices.putIfAbsent(models.get("claude.model"), List.of(models.num("claude.price.input"), models.num("claude.price.output")));
                yield new Provider(id, id, "Claude", models.get("claude.url"), on, "cloud", null, null, 0, cap, prices);
            }
            case "openai" -> new Provider(id, id, "ChatGPT", models.get("openai.url"), on, "cloud", null, null, 0, cap, prices);
            default -> new Provider(id, id, "Gemini", models.get("gemini.url"), on, "cloud", null, null, 0, cap, prices);
        };
    }

    synchronized List<Provider> all() {
        List<Provider> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Object parsed;
        try {
            parsed = Json.parse(models.get("providers").isEmpty() ? "[]" : models.get("providers"));
        } catch (RuntimeException e) {
            parsed = List.of();
        }
        List<Object> saved = new ArrayList<>(parsed instanceof List<?> l ? l : List.of());
        if (saved.isEmpty() && !models.get("machines").isEmpty()) // from the version that only had machines
            for (String part : models.get("machines").split(";")) {
                String[] f = part.split("\\|", -1);
                if (f.length == 4 && ID.matcher(f[0]).matches())
                    saved.add(f[0].equals(MAC) ? Map.of("id", MAC) : Map.of("id", f[0], "kind", "ollama", "name", f[1], "url", f[2], "on", f[3].equals("on"), "where", "network"));
            }
        for (Object o : saved) {
            Map<String, Object> m = map(o);
            if (m == null || !ID.matcher(str(m.get("id"))).matches() || !seen.add(str(m.get("id")))) continue;
            String id = str(m.get("id"));
            if (BUILT_IN.contains(id)) { out.add(builtIn(id, m)); continue; }
            String kind = str(m.get("kind"));
            if (!kind.equals("ollama") && !kind.equals("compat") && !kind.equals("api")) continue;
            Map<String, Object> prices = map(m.get("prices"));
            out.add(new Provider(id, kind, str(m.get("name")), str(m.get("url")), !"false".equals(str(m.get("on"))),
                    kind.equals("api") ? "cloud" : List.of("network", "rented").contains(str(m.get("where"))) ? str(m.get("where")) : "rented",
                    map(m.get("ssh")), map(m.get("vast")), dbl(m.get("hourly")), dbl(m.get("cap")), prices == null ? new LinkedHashMap<>() : prices));
        }
        for (String id : BUILT_IN) if (seen.add(id)) out.add(id.equals(MAC) ? 0 : out.size(), builtIn(id, null));
        return out;
    }

    Provider get(String id) {
        for (Provider p : all()) if (p.id().equals(id)) return p;
        return null;
    }

    Provider mac() { return get(MAC); }

    boolean othersConfigured() { return all().stream().anyMatch(p -> p.gpu() && !p.local()); }

    private void save(List<Provider> list) throws IOException {
        List<Object> out = new ArrayList<>();
        for (Provider p : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            if (!p.builtIn()) {
                m.put("kind", p.kind());
                m.put("name", p.name());
                m.put("url", p.url());
                m.put("where", p.where());
                if (p.ssh() != null) m.put("ssh", p.ssh());
                if (p.vast() != null) m.put("vast", p.vast());
                if (p.hourly() > 0) m.put("hourly", p.hourly());
            }
            if (!p.local()) m.put("on", p.on());
            if (p.cap() > 0) m.put("cap", p.cap());
            if (p.prices() != null && !p.prices().isEmpty() && !p.local()) m.put("prices", p.prices());
            out.add(m);
        }
        models.setOverride("providers", Json.write(out));
        if (!models.get("machines").isEmpty()) models.setOverride("machines", null);
    }

    // ---------- changes from the page ----------

    /** Returns a warning to show, or "". */
    synchronized String change(Map<?, ?> b) throws Exception {
        String action = str(b.get("action")), id = str(b.get("id"));
        List<Provider> list = new ArrayList<>(all());
        int i = -1;
        for (int k = 0; k < list.size(); k++) if (list.get(k).id().equals(id)) i = k;
        Provider p = i < 0 ? null : list.get(i);
        String warning = "";
        switch (action) {
            case "add", "update" -> {
                if (action.equals("update") && (p == null || p.builtIn())) throw new IllegalArgumentException("Unknown provider");
                Provider n = fromForm(b, action.equals("add") ? newId(str(b.get("name"))) : id, p);
                for (Provider o : list)
                    if (!o.id().equals(n.id()) && o.name().equalsIgnoreCase(n.name())) throw new IllegalArgumentException("A provider with that name exists");
                if (action.equals("add")) {
                    if (list.size() >= 16) throw new IllegalArgumentException("That is enough providers");
                    list.add(n);
                } else {
                    list.set(i, n);
                    closeTunnel(id);
                    status.remove(id);
                }
                save(list);
                if (str(b.get("key")).strip().length() > 0) secrets.set(n.id(), str(b.get("key")));
                if (n.managed() && str(b.get("vastKey")).strip().length() > 0) secrets.set("vast", str(b.get("vastKey")));
                warning = warningFor(n);
                Provider saved = get(n.id());
                new Thread(() -> { if (saved.ssh() != null) watchOne(saved, true); else refresh(saved); }, "provider-first").start();
                return warning;
            }
            case "on", "off" -> {
                if (p == null || p.local()) throw new IllegalArgumentException("This Mac is always available");
                list.set(i, with(p, action.equals("on"), p.cap(), p.prices()));
                if (action.equals("off")) closeTunnel(id);
            }
            case "up", "down" -> {
                int j = action.equals("up") ? i - 1 : i + 1;
                if (i < 0 || j < 0 || j >= list.size()) return "";
                Collections.swap(list, i, j);
            }
            case "remove" -> {
                if (p == null || p.builtIn()) throw new IllegalArgumentException("Built-in providers can be switched off, not removed");
                list.remove(i);
                closeTunnel(id);
                status.remove(id);
                secrets.remove(id);
            }
            case "cap" -> {
                if (p == null || p.local()) throw new IllegalArgumentException("Unknown provider");
                double cap = dbl(b.get("cap"));
                if (cap < 0 || cap > 10000) throw new IllegalArgumentException("Budget must be between 0 and 10000 USD");
                list.set(i, with(p, p.on(), cap, p.prices()));
            }
            case "price" -> { // model, in, out (USD per million tokens); empty in/out removes
                if (p == null || p.local()) throw new IllegalArgumentException("Unknown provider");
                String model = str(b.get("model")).strip();
                if (!model.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,99}")) throw new IllegalArgumentException("Not a model name");
                Map<String, Object> prices = new LinkedHashMap<>(p.prices());
                if (str(b.get("in")).isBlank()) prices.remove(model);
                else {
                    double in = dbl(b.get("in")), out = dbl(b.get("out"));
                    if (in < 0 || out < 0 || in > 1000 || out > 1000) throw new IllegalArgumentException("Prices are USD per million tokens, 0 to 1000");
                    prices.put(model, List.of(in, out));
                }
                list.set(i, with(p, p.on(), p.cap(), prices));
            }
            case "key" -> {
                if (p == null || p.local()) throw new IllegalArgumentException("Unknown provider");
                secrets.set(id, str(b.get("key")));
                status.remove(id);
                new Thread(() -> refresh(get(id)), "provider-key").start();
                return "";
            }
            case "vastkey" -> { secrets.set("vast", str(b.get("key"))); return ""; }
            case "forgetkey" -> { secrets.remove(id.equals("vast") ? "vast" : id); status.remove(id); return ""; }
            case "start", "stop" -> {
                if (p == null || !p.managed()) throw new IllegalArgumentException("Only a Vast.ai instance can be started and stopped from here");
                vastState(p, action.equals("start") ? "running" : "stopped", "you pressed " + (action.equals("start") ? "Start" : "Stop"));
                return "";
            }
            case "forgethost" -> {
                if (p == null || p.ssh() == null) throw new IllegalArgumentException("No SSH connection to forget");
                closeTunnel(id);
                Map<String, Object> v = vastInfo.get(id);
                String host = v != null && v.get("ssh_host") != null ? str(v.get("ssh_host")) : str(p.ssh().get("host"));
                String port = v != null && v.get("ssh_port") != null ? str(v.get("ssh_port")).replaceAll("\\.0$", "") : str(p.ssh().get("port")).replaceAll("\\.0$", "");
                // ssh stores port 22 as a bare host name, other ports as [host]:port
                for (String entry : List.of("[" + host + "]:" + port, host))
                    new ProcessBuilder("ssh-keygen", "-R", entry, "-f", home.resolve("known_hosts").toString())
                            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
                status.remove(id);
                return "";
            }
            default -> throw new IllegalArgumentException("Unknown action");
        }
        save(list);
        return warning;
    }

    private static Provider with(Provider p, boolean on, double cap, Map<String, Object> prices) {
        return new Provider(p.id(), p.kind(), p.name(), p.url(), on, p.where(), p.ssh(), p.vast(), p.hourly(), cap, prices);
    }

    private String newId(String name) {
        String base = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (base.isEmpty() || BUILT_IN.contains(base) || base.equals("vast")) base = "gpu";
        base = base.substring(0, Math.min(14, base.length()));
        String id = base;
        for (int n = 2; get(id) != null; n++) id = base + "-" + n;
        return id;
    }

    /** Builds a provider from the form, checking every field. */
    private Provider fromForm(Map<?, ?> b, String id, Provider old) {
        String type = str(b.get("type")), name = str(b.get("name")).strip();
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("Give a name of 1 to 30 letters, digits or spaces");
        double hourly = dbl(b.get("hourly")), cap = dbl(b.get("cap"));
        if (hourly < 0 || hourly > 100) throw new IllegalArgumentException("The hourly price must be between 0 and 100 USD");
        if (cap < 0 || cap > 10000) throw new IllegalArgumentException("The budget must be between 0 and 10000 USD");
        Map<String, Object> prices = old == null ? new LinkedHashMap<>() : old.prices();
        boolean on = old == null || old.on();
        switch (type) {
            case "network" -> {
                return new Provider(id, "ollama", name, cleanUrl(str(b.get("url")), false), on, "network", null, null, 0, 0, prices);
            }
            case "rented" -> {
                Map<String, Object> ssh = new LinkedHashMap<>(), vast = null;
                String instance = str(b.get("instance")).strip();
                String host = str(b.get("sshHost")).strip(), user = str(b.get("sshUser")).strip(), keyFile = str(b.get("sshKey")).strip();
                int port = (int) dbl(b.get("sshPort")), remote = b.get("remotePort") == null || str(b.get("remotePort")).isBlank() ? 11434 : (int) dbl(b.get("remotePort"));
                if (user.isEmpty()) user = "root";
                if (keyFile.isEmpty()) keyFile = "~/.ssh/id_ed25519";
                if (!instance.isEmpty()) {
                    if (!instance.matches("\\d{1,12}")) throw new IllegalArgumentException("The Vast.ai instance ID is a number");
                    int stop = (int) dbl(b.get("autoStop")), wait = (int) dbl(b.get("waitMin"));
                    if (stop < 0 || stop > 1440 || wait < 0 || wait > 30) throw new IllegalArgumentException("Check the start and stop minutes");
                    vast = new LinkedHashMap<>(Map.of("instance", instance, "autoStart", Boolean.TRUE.equals(b.get("autoStart")),
                            "autoStop", stop, "onStart", wait > 0 ? "wait" : "fallback", "waitMin", wait));
                } else {
                    if (!HOST.matcher(host).matches()) throw new IllegalArgumentException("Give the SSH host, like ssh4.vast.ai or an IP address");
                    if (port < 1 || port > 65535) throw new IllegalArgumentException("Give the SSH port");
                    ssh.put("host", host);
                    ssh.put("port", port);
                }
                if (!USER.matcher(user).matches()) throw new IllegalArgumentException("Not a user name: " + user);
                if (keyFile.startsWith("-") || keyFile.contains("\n") || keyFile.length() > 300) throw new IllegalArgumentException("Not a key file path");
                if (!Files.isReadable(expand(keyFile))) throw new IllegalArgumentException("Cannot read the SSH key " + keyFile + " on this Mac");
                if (remote < 1 || remote > 65535) throw new IllegalArgumentException("Check the Ollama port on the GPU");
                ssh.put("user", user);
                ssh.put("key", keyFile);
                ssh.put("remotePort", remote);
                if (vast == null && hourly == 0) throw new IllegalArgumentException("Give the hourly price, so the cost meter and budget work");
                return new Provider(id, "ollama", name, "", on, "rented", ssh, vast, hourly, cap, prices);
            }
            case "api" -> {
                String url = cleanUrl(str(b.get("url")), true);
                if (!url.startsWith("https://") && !privateAddress(url)) throw new IllegalArgumentException("A paid API must use an https address");
                if (old == null && str(b.get("key")).isBlank()) throw new IllegalArgumentException("Give the API key");
                return new Provider(id, "api", name, url, on, "cloud", null, null, 0, cap, prices);
            }
            case "compat" -> {
                String where = "network".equals(str(b.get("where"))) ? "network" : "rented";
                return new Provider(id, "compat", name, cleanUrl(str(b.get("url")), true), on, where, null, null, hourly, cap, prices);
            }
            default -> throw new IllegalArgumentException("Choose what kind of provider this is");
        }
    }

    private String warningFor(Provider p) {
        if (p.ssh() != null || p.url().isEmpty()) return "";
        boolean priv = privateAddress(p.url());
        if (!priv && p.url().startsWith("http://"))
            return "This address is on the internet without encryption: prompts, code and any key can be read on the way. "
                    + "Use https, or an SSH tunnel, or Tailscale.";
        if (!priv && p.kind().equals("compat") && secrets.get(p.id()).isEmpty())
            return "No API key: anyone who finds this address can use your GPU. Start the server with an API key.";
        if (!priv && p.kind().equals("ollama"))
            return "Ollama has no password. On the internet, anyone can use it: use the rented GPU type with an SSH tunnel instead.";
        return "";
    }

    static Path expand(String path) {
        return Path.of(path.startsWith("~/") ? System.getProperty("user.home") + path.substring(1) : path);
    }

    /** http(s)://host[:port] plus, for OpenAI-style servers, a path like /v1. No user name, query or fragment. */
    static String cleanUrl(String raw, boolean path) {
        if (raw.isBlank()) throw new IllegalArgumentException(path ? "Give the address, like https://api.example.com/v1" : "Give the address, like http://192.168.1.20:11434");
        String s = raw.strip().replaceAll("/+$", "");
        if (!s.matches("(?i)https?://.*")) s = "http://" + s;
        URI u;
        try {
            u = new URI(s);
        } catch (Exception e) {
            throw new IllegalArgumentException("Not an address: " + raw);
        }
        String p = u.getRawPath() == null ? "" : u.getRawPath();
        if (u.getHost() == null || u.getRawUserInfo() != null || (!path && !p.isEmpty()) || u.getRawQuery() != null
                || u.getRawFragment() != null || !p.matches("[A-Za-z0-9/._-]*"))
            throw new IllegalArgumentException(path ? "Give the server address, like https://my-gpu.example.com/v1"
                    : "Give only the address and port, like http://192.168.1.20:11434");
        int port = u.getPort() == -1 ? (path ? (u.getScheme().equalsIgnoreCase("https") ? 443 : 80) : 11434) : u.getPort();
        String host = u.getHost().contains(":") && !u.getHost().startsWith("[") ? "[" + u.getHost() + "]" : u.getHost();
        return u.getScheme().toLowerCase(Locale.ROOT) + "://" + host.toLowerCase(Locale.ROOT) + ":" + port + p;
    }

    static boolean privateAddress(String url) {
        String h = URI.create(url).getHost().toLowerCase(Locale.ROOT).replaceAll("[\\[\\]]", "");
        if (h.equals("localhost") || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home") || h.endsWith(".ts.net")
                || h.equals("::1") || h.startsWith("fd") || h.startsWith("fe80") || !h.contains(".")) return true;
        String[] p = h.split("\\.");
        if (p.length != 4 || !h.matches("[0-9.]+")) return false;
        int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]);
        return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31) || (a == 169 && b == 254)
                || (a == 100 && b >= 64 && b <= 127);
    }

    // ---------- where a model runs ----------

    static String modelOf(String ref) { int at = ref.lastIndexOf('@'); return at < 0 ? ref : ref.substring(0, at); }

    static String providerOf(String ref) { int at = ref.lastIndexOf('@'); return at < 0 ? "" : ref.substring(at + 1); }

    /** "claude" alone is the configured Claude model, as in older settings. */
    String normal(String ref) { return ref.equals("claude") ? models.get("claude.model") + "@claude" : ref; }

    static String full(String model) { return model.contains(":") ? model : model + ":latest"; }

    static String label(String model, Provider p) { return p == null || p.local() || (p.cloud() && p.builtIn()) ? model : model + " on " + p.name(); }

    /** The address to call, or null while not reachable (tunnel not up). */
    String urlOf(Provider p) {
        if (p.ssh() == null) return p.url();
        Tunnel t = tunnels.get(p.id());
        return t != null && t.alive() ? "http://127.0.0.1:" + t.port : null;
    }

    /** Why this provider cannot be used now, or null. Budget checks cover everything that costs money. */
    String blocked(Provider p, boolean localOnly) {
        if (p == null) return "it was removed";
        if (!p.on()) return p.label() + " is switched off";
        if (localOnly && !p.privateUse()) return p.label() + " is not used for local-only jobs";
        if (p.cloud()) {
            String k = secrets.state(p.id());
            if (k.isEmpty()) return p.label() + " has no API key";
            if (k.equals("locked")) return "the keys are locked: unlock them with your passphrase";
        }
        boolean costs = p.cloud() || p.hourly() > 0 || p.managed();
        if (costs && models.spentThisMonth() >= models.num("monthly.cap.usd")) return "the monthly budget for paid models is used up";
        if (costs && p.cap() > 0 && models.spentThisMonth(p.id()) >= p.cap()) return p.label() + "'s monthly budget is used up";
        long rest = restUntil.getOrDefault(p.id(), 0L) - System.currentTimeMillis();
        if (rest > 0) return p.label() + " is rate limited, trying again in " + (rest / 1000 + 1) + " s";
        return null;
    }

    /** A chain entry that is simply not set up (no key, switched off, not local): skipped without a fuss. */
    boolean quietSkip(String ref, boolean localOnly) {
        ref = normal(ref);
        String pid = providerOf(ref);
        if (pid.isEmpty()) return false;
        Provider p = get(pid);
        return p == null || !p.on() || (localOnly && !p.privateUse()) || (p.cloud() && secrets.state(p.id()).isEmpty());
    }

    /** Why quietSkip skipped this entry, in words for the timeline. */
    String skipReason(String ref, boolean localOnly) {
        Provider p = get(providerOf(normal(ref)));
        if (p == null) return "its provider was removed";
        if (!p.on()) return p.label() + " is switched off";
        if (localOnly && !p.privateUse()) return "this job is Local only, and " + p.label() + " is not on this Mac or your network";
        return p.label() + " has no API key";
    }

    /** True if the first usable entry of the chain is a paid API: it can take a bigger prompt. */
    boolean cloudFirst(List<String> chain, boolean localOnly) {
        for (String ref : chain) {
            if (quietSkip(ref, localOnly)) continue;
            Provider p = get(providerOf(normal(ref)));
            return p != null && p.cloud() && blocked(p, localOnly) == null;
        }
        return false;
    }

    /** Picks the provider for a chain entry. Throws with a plain reason when it cannot run now. */
    Target resolve(String ref, boolean localOnly, java.util.function.Consumer<String> log) throws Exception {
        ref = normal(ref);
        String model = modelOf(ref), pid = providerOf(ref);
        if (!pid.isEmpty()) {
            Provider p = get(pid);
            if (p == null) throw new IOException(model + ": its provider was removed");
            String why = blocked(p, localOnly);
            if (why != null) throw new IOException(why);
            if (p.gpu() && !p.local() && !Boolean.TRUE.equals(status(p).get("online"))) waitForStart(p, log);
            if (p.gpu() && urlOf(p) == null) throw new IOException(p.name() + " is not connected yet");
            if (p.kind().equals("ollama") && status(p).get("models") instanceof List<?> have && !have.isEmpty() && !has(status(p), "models", model))
                throw new IOException(model + " is not installed on " + p.name() + " (it has " + String.join(", ", have.stream().map(String::valueOf).toList())
                        + "). Pull it there with: ollama pull " + model);
            return new Target(p, model, urlOf(p));
        }
        // any Ollama machine that has it, in list order, preferring one that holds it in memory
        List<Provider> ready = new ArrayList<>(), asleep = new ArrayList<>();
        List<String> away = new ArrayList<>();
        for (Provider p : all()) {
            if (!p.kind().equals("ollama") || blocked(p, localOnly) != null) continue;
            if (p.local()) { if (!othersConfigured() || installedOnMac(model)) ready.add(p); continue; }
            Map<String, Object> s = status(p);
            boolean has = has(s, "models", model);
            if (Boolean.TRUE.equals(s.get("online")) && urlOf(p) != null) { if (has) ready.add(p); }
            else if (has && p.managed() && Boolean.TRUE.equals(p.vast().get("autoStart"))) asleep.add(p);
            else away.add(p.name());
        }
        for (Provider p : ready) if (!p.local() && has(status(p), "loaded", model)) return new Target(p, model, urlOf(p));
        if (!ready.isEmpty()) return new Target(ready.get(0), model, urlOf(ready.get(0)));
        // only a stopped rented GPU has it: start it, since nothing else can run this model
        if (!asleep.isEmpty()) {
            waitForStart(asleep.get(0), log);
            return new Target(asleep.get(0), model, urlOf(asleep.get(0)));
        }
        throw new IOException(model + " is not installed on any machine that is online"
                + (away.isEmpty() ? "" : " (" + String.join(", ", away) + (away.size() == 1 ? " is" : " are") + " not answering)"));
    }

    /**
     * The providers that could run this chain entry right now, for spreading parallel work: a pinned entry gives its
     * provider, a bare Ollama model every online machine that has it. Nothing is started or connected.
     */
    List<String> serversFor(String ref, boolean localOnly) {
        ref = normal(ref);
        String model = modelOf(ref), pid = providerOf(ref);
        List<String> out = new ArrayList<>();
        if (quietSkip(ref, localOnly)) return out;
        if (!pid.isEmpty()) {
            Provider p = get(pid);
            if (p != null && blocked(p, localOnly) == null
                    && (p.cloud() || p.local() || Boolean.TRUE.equals(status(p).get("online")))) out.add(pid);
            return out;
        }
        for (Provider p : all()) {
            if (!p.kind().equals("ollama") || blocked(p, localOnly) != null) continue;
            if (p.local()) { if (!othersConfigured() || installedOnMac(model)) out.add(p.id()); continue; }
            Map<String, Object> s = status(p);
            if (Boolean.TRUE.equals(s.get("online")) && urlOf(p) != null && has(s, "models", model)) out.add(p.id());
        }
        return out;
    }

    /** A rented GPU that is not answering: start it if allowed, then wait for it or let the next model take over. */
    private void waitForStart(Provider p, java.util.function.Consumer<String> log) throws Exception {
        if (!p.managed()) throw new IOException(p.name() + " is not answering" + errorSuffix(p));
        Map<String, Object> v = vastInfo.get(p.id());
        String state = v == null ? "" : str(v.get("actual_status"));
        if (!state.equals("running") && !state.equals("loading")) {
            if (!Boolean.TRUE.equals(p.vast().get("autoStart")))
                throw new IOException(p.name() + " is stopped. Start it under Models, or allow automatic start");
            if (secrets.get("vast").isEmpty()) throw new IOException("No Vast.ai API key saved, so " + p.name() + " cannot be started");
            vastState(p, "running", "a job needs it");
            log.accept("Starting " + p.name() + " on Vast.ai, because a job needs one of its models");
        }
        int waitMin = (int) dbl(p.vast().get("waitMin"));
        if (!"wait".equals(p.vast().get("onStart")) || waitMin <= 0)
            throw new IOException(p.name() + " is starting, which takes a few minutes. Using the next model meanwhile");
        long until = System.currentTimeMillis() + waitMin * 60_000L;
        log.accept("Waiting up to " + waitMin + " min for " + p.name() + " to be ready");
        while (System.currentTimeMillis() < until) {
            Thread.sleep(5000); // a Stop interrupts this
            watchOne(p, true);
            if (Boolean.TRUE.equals(status(p).get("online")) && urlOf(p) != null) return;
        }
        throw new IOException(p.name() + " was not ready after " + waitMin + " min");
    }

    private String errorSuffix(Provider p) {
        String e = str(status(p).get("error"));
        return e.isEmpty() ? "" : ": " + e;
    }

    private boolean installedOnMac(String model) {
        try {
            return models.installed(models.get("local.url")).contains(full(model));
        } catch (Exception e) {
            return true;
        }
    }

    private static boolean has(Map<String, Object> s, String key, String model) {
        return s.get(key) instanceof List<?> l && l.stream().anyMatch(o -> {
            Object n = o instanceof Map<?, ?> m ? m.get("name") : o;
            return full(model).equals(n) || model.equals(n);
        });
    }

    // ---------- calls to paid and OpenAI-style APIs ----------

    /** USD per million tokens, or null if not set. */
    double[] price(Provider p, String model) {
        Object o = p.prices().get(model);
        if (o instanceof List<?> l && l.size() == 2) return new double[] {dbl(l.get(0)), dbl(l.get(1))};
        return null;
    }

    boolean priceMissing(Provider p, String model) { return p.cloud() && price(p, model) == null && warnedPrice.add(p.id() + "/" + model); }

    Models.Reply call(Target t, String system, String user) throws Exception {
        Provider p = t.p();
        String key = secrets.get(p.id());
        Models.Bill bill = (in, out) -> {
            double[] pr = price(p, t.model());
            double cost = pr == null ? 0 : in / 1e6 * pr[0] + out / 1e6 * pr[1];
            models.ledger(t.model() + "@" + p.id(), in, out, cost);
            return cost;
        };
        try {
            Models.Reply r = switch (p.kind()) {
                case "claude" -> models.claude(t.url(), key, t.model(), system, user, bill);
                case "openai" -> models.chat(t.url(), key, t.model(), system, user, "max_completion_tokens", true, bill);
                case "gemini", "api" -> models.chat(t.url(), key, t.model(), system, user, "max_tokens", true, bill);
                default -> models.chat(t.url(), key, t.model(), system, user, "max_tokens", false, (in, out) -> 0);
            };
            lastUsed.put(p.id(), System.currentTimeMillis());
            return r;
        } catch (Models.HttpError e) {
            if (e.code == 429) {
                restUntil.put(p.id(), System.currentTimeMillis() + 60_000);
                throw new IOException(p.label() + " is rate limiting us. Resting it for a minute");
            }
            if (e.code == 401 || e.code == 403) throw new IOException(p.label() + " rejected the API key. Replace it under Models");
            throw new IOException(p.label() + ": " + secrets.scrub(e.getMessage(), p.id()));
        } catch (Models.Unreachable e) {
            markOffline(p, e.getMessage());
            throw new IOException(p.label() + " is not answering");
        }
    }

    void touch(Provider p) { lastUsed.put(p.id(), System.currentTimeMillis()); }

    // ---------- SSH tunnels to rented GPUs ----------

    /** ssh -L to the GPU's Ollama. It closes by itself if this app dies, because its input ends. */
    private final class Tunnel {
        final Process proc;
        final int port;
        final String target;
        final Path log;
        final long started = System.currentTimeMillis();

        Tunnel(Provider p, String host, int sshPort) throws IOException {
            try (ServerSocket s = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) { port = s.getLocalPort(); }
            target = host + ":" + sshPort;
            log = home.resolve("data/ssh-" + p.id() + ".log");
            Map<String, Object> ssh = p.ssh();
            List<String> cmd = List.of("ssh", "-T", "-o", "BatchMode=yes", "-o", "ExitOnForwardFailure=yes",
                    "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=3", "-o", "ConnectTimeout=10",
                    "-o", "StrictHostKeyChecking=accept-new", "-o", "UserKnownHostsFile=" + home.resolve("known_hosts"),
                    "-o", "IdentitiesOnly=yes", "-i", expand(str(ssh.get("key"))).toString(), "-p", String.valueOf(sshPort),
                    "-L", "127.0.0.1:" + port + ":127.0.0.1:" + (int) dbl(ssh.getOrDefault("remotePort", 11434)),
                    str(ssh.get("user")) + "@" + host, "cat > /dev/null");
            proc = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        }

        boolean alive() { return proc.isAlive(); }

        /** True once the forwarded port accepts a connection. */
        boolean ready() {
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), port), 500);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        String error() {
            try {
                String t = Files.readString(log).strip();
                if (t.contains("REMOTE HOST IDENTIFICATION HAS CHANGED"))
                    return "the GPU's SSH host key changed (normal for a new instance). Press Forget host key, then it reconnects";
                if (t.contains("Permission denied")) return "SSH login refused: check the SSH user and key file, and that your public key is added at the GPU provider (Vast.ai: Keys page; GHive: Security)";
                String[] lines = t.split("\\R");
                return lines.length == 0 ? "" : "SSH: " + lines[lines.length - 1];
            } catch (IOException e) {
                return "";
            }
        }

        void close() { proc.destroy(); }
    }

    private void closeTunnel(String id) { Tunnel t = tunnels.remove(id); if (t != null) t.close(); }

    /** Opens or reopens the tunnel if needed. Returns an error text or "". */
    private String ensureTunnel(Provider p) {
        String host, port;
        Map<String, Object> v = vastInfo.get(p.id());
        if (p.managed()) {
            if (v == null || !"running".equals(str(v.get("actual_status")))) { closeTunnel(p.id()); return ""; }
            host = str(v.get("ssh_host"));
            port = str(v.get("ssh_port")).replaceAll("\\.0$", "");
        } else {
            host = str(p.ssh().get("host"));
            port = str(p.ssh().get("port")).replaceAll("\\.0$", "");
        }
        if (host.isEmpty() || !HOST.matcher(host).matches() || !port.matches("\\d{1,5}")) return "no SSH address yet";
        Tunnel t = tunnels.get(p.id());
        if (t != null && t.alive() && t.target.equals(host + ":" + port)) return "";
        String why = t == null ? "" : t.error();
        if (t != null && System.currentTimeMillis() - t.started < 20_000 && t.target.equals(host + ":" + port)) return why; // let it retry slowly
        closeTunnel(p.id());
        try {
            tunnels.put(p.id(), new Tunnel(p, host, Integer.parseInt(port)));
        } catch (IOException e) {
            return "cannot start ssh: " + e.getMessage();
        }
        return why;
    }

    // ---------- Vast.ai ----------

    private void vastState(Provider p, String state, String why) throws Exception {
        String key = secrets.get("vast");
        if (key.isEmpty()) throw new IllegalStateException("Save your Vast.ai API key under Models first");
        if (state.equals("running")) {
            String b = blocked(p, false);
            if (b != null) throw new IllegalStateException(b);
        }
        Long asked = vastAsked.get(p.id() + state);
        if (asked != null && System.currentTimeMillis() - asked < 60_000) return; // already asked
        try {
            models.vast(key, str(p.vast().get("instance")), state);
        } catch (Models.HttpError e) {
            throw new IOException(secrets.scrub(e.getMessage(), "vast"));
        }
        vastAsked.put(p.id() + state, System.currentTimeMillis());
        vastAsked.remove(p.id() + (state.equals("running") ? "stopped" : "running"));
        if (state.equals("running")) lastUsed.put(p.id(), System.currentTimeMillis());
        else closeTunnel(p.id());
        note(p, (state.equals("running") ? "Start" : "Stop") + " requested: " + why);
        pollVast(p);
    }

    private void note(Provider p, String text) {
        Map<String, Object> s = new LinkedHashMap<>(status(p));
        s.put("lastAction", java.time.LocalTime.now().withNano(0) + " " + text);
        status.put(p.id(), s);
        System.out.println("[" + p.name() + "] " + text);
    }

    private void pollVast(Provider p) {
        String key = secrets.get("vast");
        if (key.isEmpty()) return;
        try {
            Map<?, ?> r = models.vast(key, str(p.vast().get("instance")), null);
            Map<String, Object> inst = map(r.get("instances"));
            if (inst == null) throw new IOException("Vast.ai did not return the instance. Check the instance ID");
            Map<String, Object> keep = new LinkedHashMap<>();
            for (String k : List.of("actual_status", "intended_status", "cur_state", "status_msg", "ssh_host", "ssh_port", "dph_total", "gpu_name", "num_gpus"))
                if (inst.get(k) != null) keep.put(k, inst.get(k));
            keep.put("checked", System.currentTimeMillis());
            vastInfo.put(p.id(), keep);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Map<String, Object> keep = new LinkedHashMap<>(Objects.requireNonNullElse(vastInfo.get(p.id()), Map.of()));
            keep.put("error", secrets.scrub(e.getMessage(), "vast"));
            keep.put("checked", System.currentTimeMillis());
            vastInfo.put(p.id(), keep);
        }
    }

    /** Stops an idle instance, or one over budget, unless a job is using it right now. */
    private void autoStop(Provider p) {
        Map<String, Object> v = vastInfo.get(p.id());
        if (v == null || !"running".equals(str(v.get("actual_status"))) || inUse.test(p.id())) return;
        String over = null;
        if (models.spentThisMonth() >= models.num("monthly.cap.usd")) over = "the monthly budget is used up";
        else if (p.cap() > 0 && models.spentThisMonth(p.id()) >= p.cap()) over = "its budget is used up";
        int idleMin = (int) dbl(p.vast().get("autoStop"));
        long idle = System.currentTimeMillis() - lastUsed.computeIfAbsent(p.id(), k -> System.currentTimeMillis());
        try {
            if (over != null) vastState(p, "stopped", over);
            else if (idleMin > 0 && idle > idleMin * 60_000L) vastState(p, "stopped", "idle for " + idle / 60_000 + " min");
        } catch (Exception e) {
            note(p, "Could not stop it: " + e.getMessage());
        }
    }

    // ---------- cost meter for rented GPUs ----------

    private double hourlyOf(Provider p) {
        Map<String, Object> v = vastInfo.get(p.id());
        if (p.managed() && v != null && v.get("dph_total") != null) return dbl(v.get("dph_total"));
        return p.hourly();
    }

    /** Counts time while the GPU bills: a Vast instance while running, others while they answer. */
    private void tick(Provider p, boolean billing) {
        long now = System.currentTimeMillis();
        Long last = lastTick.put(p.id(), now);
        if (last == null || !billing) { flush(p); return; }
        double secs = (now - last) / 1000.0, cost = hourlyOf(p) * secs / 3600;
        double[] acc = pending.computeIfAbsent(p.id(), k -> new double[2]);
        synchronized (acc) { acc[0] += cost; acc[1] += secs; }
        if (acc[0] >= 0.01) flush(p);
    }

    private void flush(Provider p) {
        double[] acc = pending.get(p.id());
        if (acc == null) return;
        synchronized (acc) {
            if (acc[0] <= 0) return;
            try {
                models.ledger("gpu-time@" + p.id(), Math.round(acc[1]), 0, acc[0]);
                acc[0] = acc[1] = 0;
            } catch (IOException e) {
                // try again next time
            }
        }
    }

    private void flushAll() { for (Provider p : all()) flush(p); }

    // ---------- looking at providers ----------

    Map<String, Object> status(Provider p) {
        Map<String, Object> s = status.get(p.id());
        return s == null ? Map.of() : s;
    }

    void markOffline(Provider p, String why) {
        Map<String, Object> s = new LinkedHashMap<>(status(p));
        s.put("online", false);
        s.put("error", why);
        status.put(p.id(), s);
    }

    /** Fresh look at one provider: version, models, what is in memory. Keeps the last model list when offline. */
    Map<String, Object> refresh(Provider p) {
        if (p == null) return Map.of();
        Map<String, Object> s = new LinkedHashMap<>();
        Map<String, Object> old = status(p);
        if (old.get("models") != null) s.put("models", old.get("models"));
        if (old.get("lastAction") != null) s.put("lastAction", old.get("lastAction"));
        long t0 = System.nanoTime();
        try {
            if (p.cloud()) {
                String k = secrets.state(p.id());
                if (k.isEmpty()) throw new IOException("no API key");
                if (k.equals("locked")) throw new IOException("keys locked");
                s.put("models", models.listModels(p.kind(), p.url(), secrets.get(p.id())));
            } else if (p.kind().equals("compat")) {
                s.put("models", models.listModels("compat", p.url(), secrets.get(p.id())));
            } else {
                String url = urlOf(p);
                if (url == null) {
                    Tunnel t = tunnels.get(p.id());
                    String why = t == null ? "" : t.error();
                    throw new IOException(p.managed() ? vastWords(p) : why.isEmpty() ? "connecting through SSH" : why);
                }
                s.put("version", models.version(url));
                s.put("models", models.installed(url));
                List<Object> loaded = new ArrayList<>();
                for (Map<?, ?> x : models.loaded(url)) {
                    Map<String, Object> l = new LinkedHashMap<>();
                    l.put("name", x.get("name"));
                    l.put("gb", x.get("size") instanceof Number n ? Math.round(n.doubleValue() / (1L << 30) * 10) / 10.0 : 0);
                    l.put("gpuGb", x.get("size_vram") instanceof Number n ? Math.round(n.doubleValue() / (1L << 30) * 10) / 10.0 : 0);
                    loaded.add(l);
                }
                s.put("loaded", loaded);
            }
            s.put("ms", (System.nanoTime() - t0) / 1_000_000);
            s.put("online", true);
            s.put("error", "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return status(p);
        } catch (Exception e) {
            s.put("online", false);
            String msg = e instanceof Models.HttpError h && (h.code == 401 || h.code == 403) ? "the API key was rejected"
                    : e instanceof java.net.http.HttpTimeoutException || e instanceof java.net.ConnectException || e instanceof Models.Unreachable
                    ? "not answering at " + Objects.requireNonNullElse(urlOf(p), p.url()) : secrets.scrub(String.valueOf(e.getMessage()), p.id());
            Tunnel t = tunnels.get(p.id());
            if (t != null && !t.error().isEmpty() && !msg.contains("SSH")) msg = t.error();
            s.put("error", msg);
        }
        s.put("checked", System.currentTimeMillis());
        if (!p.local() && get(p.id()) != null) status.put(p.id(), s);
        return s;
    }

    private String vastWords(Provider p) {
        Map<String, Object> v = vastInfo.get(p.id());
        if (v == null) return secrets.get("vast").isEmpty() ? "no Vast.ai API key saved" : "asking Vast.ai";
        if (v.get("error") != null && v.get("actual_status") == null) return str(v.get("error"));
        String st = str(v.get("actual_status"));
        return switch (st) {
            case "running" -> "connecting through SSH";
            case "loading" -> "starting on Vast.ai";
            case "", "null" -> "Vast.ai is preparing it";
            default -> "stopped on Vast.ai" + (v.get("status_msg") != null ? " (" + v.get("status_msg") + ")" : "");
        };
    }

    /** A test of a new address before saving. */
    Map<String, Object> test(Map<?, ?> b) {
        String type = str(b.get("type"));
        if (type.equals("rented")) return testSsh(b);
        if (type.equals("api")) {
            String url = cleanUrl(str(b.get("url")), true), key = str(b.get("key")).strip();
            String id = str(b.get("id"));
            if (key.isEmpty() && get(id) != null) key = secrets.get(id); // editing: the saved key
            if (key.isEmpty()) throw new IllegalArgumentException("Type the API key first");
            Map<String, Object> r = new LinkedHashMap<>();
            long t0 = System.nanoTime();
            try {
                r.put("models", models.listModels("api", url, key));
                r.put("online", true);
                r.put("ms", (System.nanoTime() - t0) / 1_000_000);
            } catch (Models.HttpError e) {
                r.put("online", false);
                r.put("error", e.code == 401 || e.code == 403 ? "the API key was rejected" : secrets.scrub(e.getMessage().replace(key, "[key]")));
            } catch (Exception e) {
                r.put("online", false);
                r.put("error", "not answering: " + secrets.scrub(String.valueOf(e.getMessage()).replace(key, "[key]")));
            }
            return r;
        }
        if (str(b.get("url")).isBlank()) throw new IllegalArgumentException("Type the address first");
        Provider p = type.equals("compat")
                ? new Provider("test", "compat", "test", cleanUrl(str(b.get("url")), true), true, "rented", null, null, 0, 0, Map.of())
                : new Provider("test", "ollama", "test", cleanUrl(str(b.get("url")), false), true, "network", null, null, 0, 0, Map.of());
        return refresh(p);
    }

    /** Opens the SSH tunnel for a moment, asks Ollama, and closes it again. */
    private Map<String, Object> testSsh(Map<?, ?> b) {
        Map<Object, Object> f = new LinkedHashMap<>(b);
        if (str(f.get("name")).isBlank()) f.put("name", "test");
        if (str(f.get("hourly")).isBlank() || dbl(f.get("hourly")) == 0) f.put("hourly", "1");
        Provider p = fromForm(f, "sshtest", null);
        if (p.managed()) throw new IllegalArgumentException("Clear the Vast.ai instance ID to test a plain SSH connection");
        String why = "";
        try {
            long end = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < end) {
                why = ensureTunnel(p);
                if (urlOf(p) != null) {
                    Map<String, Object> r = refresh(p);
                    if (Boolean.TRUE.equals(r.get("online"))) return r;
                    why = str(r.get("error"));
                }
                Thread.sleep(500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeTunnel("sshtest");
            status.remove("sshtest");
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("online", false);
        r.put("error", why.isEmpty() ? "the SSH connection did not open in 15 seconds" : why);
        return r;
    }

    private long lastCloud;

    private void watchOne(Provider p, boolean now) {
        if (p.managed()) {
            Map<String, Object> v = vastInfo.get(p.id());
            String st = v == null ? "" : str(v.get("actual_status"));
            long age = v == null ? Long.MAX_VALUE : System.currentTimeMillis() - (long) dbl(v.get("checked"));
            boolean starting = vastAsked.containsKey(p.id() + "running") && !st.equals("running");
            if (now || age > (starting || st.equals("running") ? 15_000 : 60_000)) pollVast(p);
            v = vastInfo.get(p.id());
            tick(p, v != null && "running".equals(str(v.get("actual_status"))));
            autoStop(p);
        }
        if (p.ssh() != null) {
            String why = ensureTunnel(p);
            Tunnel t = tunnels.get(p.id());
            // a new tunnel needs a few seconds to log in: wait for it rather than report it as down
            for (int i = 0; i < 24 && t != null && t.alive() && System.currentTimeMillis() - t.started < 12_000 && !t.ready(); i++)
                try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            if (urlOf(p) == null) {
                if (why.isEmpty() && t != null) why = t.error();
                markOffline(p, why.isEmpty() ? "connecting through SSH" : why);
                return;
            }
        }
        refresh(p);
        if (!p.managed() && p.gpu() && p.hourly() > 0) tick(p, Boolean.TRUE.equals(status(p).get("online")));
    }

    void startWatching() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(5000);
                    boolean cloudDue = System.currentTimeMillis() - lastCloud > 30 * 60_000;
                    for (Provider p : all()) {
                        if (p.local()) continue;
                        if (!p.on()) { closeTunnel(p.id()); if (p.managed()) { pollVastIfRunning(p); } continue; }
                        if (p.cloud()) { if (cloudDue || status.get(p.id()) == null) refresh(p); continue; }
                        watchOne(p, false);
                    }
                    if (cloudDue) lastCloud = System.currentTimeMillis();
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    System.err.println("Provider watch: " + e);
                }
            }
        }, "providers");
        t.setDaemon(true);
        t.start();
    }

    /** A switched-off Vast instance still bills if it runs: keep the meter honest and show it. */
    private void pollVastIfRunning(Provider p) {
        Map<String, Object> v = vastInfo.get(p.id());
        if (v != null && System.currentTimeMillis() - (long) dbl(v.get("checked")) < 60_000) return;
        pollVast(p);
        v = vastInfo.get(p.id());
        tick(p, v != null && "running".equals(str(v.get("actual_status"))));
    }

    // ---------- for the page ----------

    List<Object> view() {
        List<Object> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Provider p : all()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", p.id());
            v.put("kind", p.kind());
            v.put("name", p.label());
            v.put("where", p.where());
            v.put("on", p.on());
            v.put("local", p.local());
            v.put("builtIn", p.builtIn());
            v.put("url", p.local() || (p.cloud() && p.builtIn()) ? "" : p.ssh() != null ? "ssh " + str(p.ssh().get("user")) + "@"
                    + (p.managed() ? "Vast.ai instance " + p.vast().get("instance") : p.ssh().get("host") + ":" + str(p.ssh().get("port")).replaceAll("\\.0$", "")) : p.url());
            if (!p.local() && !p.cloud() && p.ssh() == null) v.put("private", privateAddress(p.url()));
            if (p.ssh() != null) v.put("ssh", p.ssh());
            if (p.vast() != null) v.put("vast", p.vast());
            if (p.cloud() || p.kind().equals("compat")) v.put("key", secrets.state(p.id()));
            v.put("cap", p.cap());
            v.put("hourly", hourlyOf(p));
            v.put("prices", p.prices());
            boolean costs = p.cloud() || p.hourly() > 0 || p.managed();
            if (costs) v.put("spent", Math.round(models.spentThisMonth(p.id()) * 10000) / 10000.0);
            if (!p.local()) v.putAll(status(p));
            Map<String, Object> vi = vastInfo.get(p.id());
            if (vi != null) v.put("vastInfo", vi);
            if (p.gpu() && !p.local() && (p.managed() || p.hourly() > 0)) {
                Long used = lastUsed.get(p.id());
                boolean billing = p.managed() ? vi != null && "running".equals(str(vi.get("actual_status"))) : Boolean.TRUE.equals(status(p).get("online"));
                v.put("billing", billing);
                if (billing) v.put("idleMin", used == null ? null : (now - used) / 60_000);
            }
            out.add(v);
        }
        return out;
    }
}
