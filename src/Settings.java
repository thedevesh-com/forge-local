import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/** What the Models panel can change. Only these keys, and only values that make sense. */
final class Settings {
    record Role(String key, String name, String about) {}

    static final List<Role> ROLES = List.of(
            new Role("optimizer", "Prompt optimization", "Rewrites your request so it is clear and specific."),
            new Role("planner", "Planning", "Splits a code request into tasks, contracts and checks. The most important role: the others follow its plan."),
            new Role("coder", "Writing code", "Writes the files of each task."),
            new Role("reviewer", "Review", "Checks plans, code, document sections and review comments, and sends work back for changes."),
            new Role("writer", "Code folder review and docs", "Reviews a project folder or writes its documentation."),
            new Role("docwriter", "Document writing", "Outlines and writes requirements, design and specification documents."),
            new Role("docreviewer", "Document review", "Reviews a document against requirements and writes the comments."),
            new Role("finder", "Finder (sub-agent)", "Picks the requirements that matter for each document section, so reviewers get a short list. A small fast model is enough."));

    /** key -> {min, max, label} */
    static final Map<String, Object[]> LIMITS = new LinkedHashMap<>();
    static {
        LIMITS.put("max.rounds", new Object[] {1, 5, "Review rounds per step", "How many times work is sent back for changes before moving on."});
        LIMITS.put("agent.max.steps", new Object[] {3, 60, "Tool steps per coding task", "How many read, search and check steps the coder may take in one go."});
        LIMITS.put("agent.max.checks", new Object[] {1, 20, "Check runs per coding task", "How often the coder may rerun the task's approved check itself."});
        LIMITS.put("agent.max.replans", new Object[] {0, 10, "Task splits per job", "How often the coder may split a task that is too big into smaller ones."});
        LIMITS.put("doc.lanes", new Object[] {1, 8, "Sections reviewed at the same time", "Document review: one lane per machine that can do it. More lanes than machines only help if the machine runs several calls at once."});
        LIMITS.put("doc.finder.min.requirements", new Object[] {0, 1000, "Use the finder from this many requirements", "Below this, every reviewer sees all requirements. 0 always uses the finder."});
        LIMITS.put("max.parallel.jobs", new Object[] {1, 6, "Jobs at the same time", "More jobs share the same GPU, so local models take turns."});
        LIMITS.put("local.parallel", new Object[] {0, 4, "Local model calls at the same time", "0 = decide automatically from free memory and model sizes (recommended). 1 is the safest fixed value."});
        LIMITS.put("cooldown.seconds", new Object[] {0, 600, "Rest between local calls (seconds)", "Lets the Mac cool down. 0 is off."});
        LIMITS.put("monthly.cap.usd", new Object[] {0, 10000, "Monthly budget for everything paid (USD)", "Paid APIs and rented GPUs together. Once reached they are skipped and rented GPUs are stopped."});
    }

    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/-]{0,99}(@[a-z0-9][a-z0-9-]{0,19})?");

    static String json(Models models, Providers providers) { return json(models, providers, null); }

    static String json(Models models, Providers providers, Planner planner) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> installed = List.of();
        String problem = "";
        try {
            installed = models.installed();
        } catch (Exception e) {
            problem = "Could not read the model list from Ollama: " + e.getMessage();
        }
        out.put("installed", installed);
        out.put("problem", problem);
        // other machines: what each has installed, from the last look (Test refreshes it)
        List<Object> ms = new ArrayList<>();
        for (Object o : providers.view()) {
            @SuppressWarnings("unchecked") Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) o);
            if (Boolean.TRUE.equals(m.get("local"))) m.put("models", installed);
            ms.add(m);
        }
        out.put("providers", ms);
        Secrets sec = providers.secrets();
        out.put("keys", Map.of("locked", sec.locked(), "passphrase", sec.hasPassphrase(), "where", sec.where(), "problem", sec.problem(), "vast", sec.state("vast")));
        out.put("claudeModel", models.get("claude.model"));
        List<Object> roles = new ArrayList<>();
        for (Role r : ROLES) {
            String key = "agent." + r.key();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("role", r.key());
            m.put("name", r.name());
            m.put("about", r.about());
            m.put("default", split(models.defaultOf(key)));
            m.put("effective", split(models.get(key)));
            m.put("pinned", models.pinned(key));
            roles.add(m);
        }
        out.put("roles", roles);
        List<Object> limits = new ArrayList<>();
        LIMITS.forEach((k, v) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", k);
            m.put("min", v[0]);
            m.put("max", v[1]);
            m.put("name", v[2]);
            m.put("about", v[3]);
            m.put("value", models.get(k));
            m.put("default", models.defaultOf(k));
            m.put("pinned", models.pinned(k));
            limits.add(m);
        });
        out.put("limits", limits);
        if (planner != null) {
            String lead = null, also = null; // the document reviewer's first model on this Mac, and the finder's
            for (String e : split(models.get("agent.docreviewer"))) if (providers.serversFor(e, false).contains("mac")) { lead = Providers.modelOf(e); break; }
            for (String e : split(models.get("agent.finder"))) if (providers.serversFor(e, false).contains("mac")) { also = Providers.modelOf(e); break; }
            out.put("mac", planner.view(lead, also));
        }
        return Json.write(out);
    }

    static List<String> split(String chain) {
        return Arrays.stream(chain.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /** value null or blank: back to the default. */
    static void apply(Models models, String key, Object value) throws IOException {
        boolean reset = value == null || value.toString().isBlank();
        if (key.startsWith("agent.") && ROLES.stream().anyMatch(r -> ("agent." + r.key()).equals(key))) {
            if (reset) { models.setOverride(key, null); return; }
            if (!(value instanceof List<?> l)) throw new IllegalArgumentException("Give a list of models");
            List<String> chain = new ArrayList<>();
            for (Object o : l) {
                String m = String.valueOf(o).strip();
                if (!m.equals("claude") && !MODEL.matcher(m).matches()) throw new IllegalArgumentException("Not a model name: " + m);
                if (chain.contains(m)) throw new IllegalArgumentException("A model can only appear once: " + m);
                chain.add(m);
            }
            if (chain.isEmpty() || chain.size() > 4) throw new IllegalArgumentException("Choose 1 to 4 models");
            models.setOverride(key, String.join(",", chain));
        } else if (LIMITS.containsKey(key)) {
            if (reset) { models.setOverride(key, null); return; }
            double v;
            try {
                v = Double.parseDouble(value.toString().strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Give a number for " + key);
            }
            Object[] lim = LIMITS.get(key);
            if (Double.isNaN(v) || v < ((Number) lim[0]).doubleValue() || v > ((Number) lim[1]).doubleValue())
                throw new IllegalArgumentException(lim[2] + " must be between " + lim[0] + " and " + lim[1]);
            models.setOverride(key, v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v));
        } else {
            throw new IllegalArgumentException("That setting cannot be changed here");
        }
    }
}
