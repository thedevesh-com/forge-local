import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Writes the plan of a code job as plan.md and plan.html, so it can be read and reviewed before anything runs. */
final class PlanDoc {
    static final List<String> NAMES = List.of("plan.md", "plan.html");

    private PlanDoc() {}

    static void write(Path dir, String request, String refined, Map<String, Object> plan) throws IOException {
        Files.writeString(dir.resolve("plan.md"), markdown(request, refined, plan));
        Files.writeString(dir.resolve("plan.html"), html(request, refined, plan));
    }

    // ---------- reading the plan defensively: a model wrote it ----------

    private static String text(Object o) {
        if (o == null) return "";
        if (o instanceof String s) return s.strip();
        return Json.write(o);
    }

    private static List<String> list(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) for (Object x : l) out.add(text(x));
        else if (o != null && !text(o).isEmpty()) out.add(text(o));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> tasks(Map<String, Object> plan) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (plan.get("tasks") instanceof List<?> l) for (Object o : l) if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
        return out;
    }

    private static Set<String> allFiles(List<Map<String, Object>> tasks) {
        Set<String> files = new TreeSet<>();
        for (Map<String, Object> t : tasks) files.addAll(list(t.get("files")));
        return files;
    }

    private static String firstLine(String s, int max) {
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }

    // ---------- markdown ----------

    /** A code fence longer than any run of backticks inside the text. */
    private static String fence(String body, String lang) {
        int longest = 0;
        Matcher m = Pattern.compile("`+").matcher(body);
        while (m.find()) longest = Math.max(longest, m.group().length());
        String f = "`".repeat(Math.max(3, longest + 1));
        return f + lang + "\n" + body + "\n" + f + "\n";
    }

    /** Free text in markdown: no raw HTML, so no viewer can run it. */
    private static String safe(String s) { return s.replace("<", "&lt;"); }

    private static String cell(String s) { return safe(s).replace("|", "\\|").replaceAll("\\s*\\R\\s*", " "); }

    static String markdown(String request, String refined, Map<String, Object> plan) {
        List<Map<String, Object>> tasks = tasks(plan);
        StringBuilder b = new StringBuilder("# Plan: ").append(request.isBlank() ? "Generate code" : safe(firstLine(request, 100))).append("\n\n");
        b.append("*Planned by ").append(text(plan.get("plannedBy")).isEmpty() ? "an AI model" : safe(text(plan.get("plannedBy"))))
                .append(". Nothing has been run yet.*\n\n");
        if (Boolean.TRUE.equals(plan.get("needsReview")))
            b.append("> **Planned by a local model.** Read it carefully before you approve: the tasks and the commands below are what will be built and run.\n\n");
        b.append("## Your request\n\n").append(fence(request, "text")).append('\n');
        if (!refined.isBlank()) b.append("## Request as clarified by the optimizer\n\nThe planner worked from this version.\n\n").append(fence(refined, "text")).append('\n');
        if (!text(plan.get("summary")).isEmpty()) b.append("## Summary\n\n").append(safe(text(plan.get("summary")))).append("\n\n");
        if (plan.get("changeRequests") instanceof List<?> ch && !ch.isEmpty()) {
            b.append("## Changes you asked for\n\n");
            for (Object c : ch) b.append("- ").append(safe(firstLine(text(c), 400))).append('\n');
            b.append('\n');
        }
        b.append("## Tasks (").append(tasks.size()).append(")\n\n| # | Task | Files | Check |\n|---|---|---|---|\n");
        for (Map<String, Object> t : tasks)
            b.append("| ").append(cell(text(t.get("id")))).append(" | ").append(cell(text(t.get("title")))).append(" | ")
                    .append(cell(String.join(", ", list(t.get("files"))))).append(" | ")
                    .append(text(t.get("check")).isEmpty() ? "none" : "see below").append(" |\n");
        b.append('\n');
        for (Map<String, Object> t : tasks) {
            b.append("### Task ").append(text(t.get("id")).replaceAll("\\s+", " ")).append(": ").append(safe(text(t.get("title")).replaceAll("\\s*\\R\\s*", " "))).append("\n\n");
            b.append("**Writes:** ").append(list(t.get("files")).isEmpty() ? "nothing listed" : safe(String.join(", ", list(t.get("files"))))).append("  \n");
            if (!list(t.get("reads")).isEmpty()) b.append("**Reads:** ").append(safe(String.join(", ", list(t.get("reads"))))).append("  \n");
            b.append("\n").append(safe(text(t.get("instructions")))).append("\n\n");
            if (!text(t.get("check")).isEmpty()) b.append("**Check, run on your Mac after the task:**\n\n").append(fence(text(t.get("check")), "sh"));
            else b.append("**Check:** none, so this task is only reviewed by a model.\n");
            b.append('\n');
        }
        Set<String> files = allFiles(tasks);
        b.append("## Files that will be created or changed (").append(files.size()).append(")\n\n");
        for (String f : files) b.append("- ").append(safe(f.replaceAll("\\s*\\R\\s*", " "))).append('\n');
        b.append("\n## Commands that will run on your Mac\n\nThese come from a model and run as you, with no sandbox, inside the job folder. Read each one.\n\n");
        int n = 0;
        for (Map<String, Object> t : tasks)
            if (!text(t.get("check")).isEmpty()) b.append("Task ").append(text(t.get("id"))).append(":\n\n").append(fence(text(t.get("check")), "sh")).append('\n');
            else n++;
        if (n == tasks.size()) b.append("None.\n\n");
        if (!text(plan.get("contracts")).isEmpty()) b.append("## Contracts\n\n").append(fence(text(plan.get("contracts")), "")).append('\n');
        if (!text(plan.get("style")).isEmpty()) b.append("## Style example\n\n").append(fence(text(plan.get("style")), "")).append('\n');
        if (!text(plan.get("openComments")).isEmpty())
            b.append("## Open review comments\n\nThe plan reviewer still had these objections after the last round.\n\n").append(safe(text(plan.get("openComments")))).append("\n\n");
        b.append("## How to approve\n\nIn the app, press **Approve and run**. To change something first, type what you want changed and press "
                + "**Ask for changes**, or edit `.plan/plan.json` in the job folder and then approve. Edits to that file are used.\n");
        return b.toString();
    }

    // ---------- html ----------

    static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String paras(String s) {
        StringBuilder b = new StringBuilder();
        for (String p : s.strip().split("\\R{2,}")) if (!p.isBlank()) b.append("<p>").append(esc(p.strip()).replace("\n", "<br>")).append("</p>");
        return b.toString();
    }

    static String html(String request, String refined, Map<String, Object> plan) {
        List<Map<String, Object>> tasks = tasks(plan);
        Set<String> files = allFiles(tasks);
        String by = text(plan.get("plannedBy")).isEmpty() ? "an AI model" : text(plan.get("plannedBy"));
        StringBuilder b = new StringBuilder();
        b.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
                .append("<title>Plan: ").append(esc(firstLine(request, 90))).append("</title><style>")
                .append(CSS).append("</style></head><body><main>");
        b.append("<header><p class=\"kicker\">Plan for your approval</p><h1>").append(esc(firstLine(request, 160))).append("</h1>")
                .append("<p class=\"meta\">Planned by ").append(esc(by)).append(". ").append(tasks.size()).append(tasks.size() == 1 ? " task, " : " tasks, ")
                .append(files.size()).append(files.size() == 1 ? " file. " : " files. ").append("Nothing has been run yet.</p></header>");
        if (Boolean.TRUE.equals(plan.get("needsReview")))
            b.append("<aside class=\"warn\"><b>Planned by a local model.</b> Read it carefully before you approve. The tasks and the commands below are what will be built and run.</aside>");
        b.append("<section><h2>Your request</h2><pre class=\"wrap\">").append(esc(request)).append("</pre>");
        if (!refined.isBlank()) b.append("<h2 style=\"margin-top:14px\">Clarified by the optimizer</h2><p class=\"muted\">The planner worked from this version.</p><pre class=\"wrap\">").append(esc(refined)).append("</pre>");
        b.append("</section>");
        if (!text(plan.get("summary")).isEmpty()) b.append("<section><h2>Summary</h2>").append(paras(text(plan.get("summary")))).append("</section>");
        if (plan.get("changeRequests") instanceof List<?> ch && !ch.isEmpty()) {
            b.append("<section><h2>Changes you asked for</h2><ul>");
            for (Object c : ch) b.append("<li>").append(esc(firstLine(text(c), 400))).append("</li>");
            b.append("</ul></section>");
        }
        b.append("<section><h2>Tasks</h2><table><thead><tr><th>#</th><th>Task</th><th>Files</th><th>Check</th></tr></thead><tbody>");
        for (Map<String, Object> t : tasks) {
            String id = text(t.get("id"));
            b.append("<tr><td>").append(esc(id)).append("</td><td><a href=\"#t").append(esc(id.replaceAll("[^A-Za-z0-9]", "_"))).append("\">")
                    .append(esc(text(t.get("title")))).append("</a></td><td>");
            for (String f : list(t.get("files"))) b.append("<code>").append(esc(f)).append("</code> ");
            b.append("</td><td>").append(text(t.get("check")).isEmpty() ? "none" : "yes").append("</td></tr>");
        }
        b.append("</tbody></table>");
        for (Map<String, Object> t : tasks) {
            String id = text(t.get("id"));
            b.append("<details open class=\"task\" id=\"t").append(esc(id.replaceAll("[^A-Za-z0-9]", "_"))).append("\"><summary>Task ")
                    .append(esc(id)).append(": ").append(esc(text(t.get("title")))).append("</summary>");
            b.append("<p class=\"files\"><b>Writes</b> ");
            if (list(t.get("files")).isEmpty()) b.append("nothing listed");
            for (String f : list(t.get("files"))) b.append("<code>").append(esc(f)).append("</code> ");
            if (!list(t.get("reads")).isEmpty()) {
                b.append("<br><b>Reads</b> ");
                for (String f : list(t.get("reads"))) b.append("<code>").append(esc(f)).append("</code> ");
            }
            b.append("</p>").append(paras(text(t.get("instructions"))));
            if (!text(t.get("check")).isEmpty())
                b.append("<p class=\"cmdhead\">Runs on your Mac after this task</p><pre class=\"cmd\">").append(esc(text(t.get("check")))).append("</pre>");
            else b.append("<p class=\"muted\">No check command: a model reviews this task.</p>");
            b.append("</details>");
        }
        b.append("</section><section><h2>Files that will be created or changed</h2><ul class=\"cols\">");
        for (String f : files) b.append("<li><code>").append(esc(f)).append("</code></li>");
        b.append("</ul></section>");
        b.append("<section class=\"danger\"><h2>Commands that will run on your Mac</h2><p>They come from a model and run as you, with no sandbox, inside the job folder. Read each one.</p>");
        boolean any = false;
        for (Map<String, Object> t : tasks)
            if (!text(t.get("check")).isEmpty()) {
                any = true;
                b.append("<p class=\"cmdhead\">Task ").append(esc(text(t.get("id")))).append("</p><pre class=\"cmd\">").append(esc(text(t.get("check")))).append("</pre>");
            }
        if (!any) b.append("<p>None.</p>");
        b.append("</section>");
        if (!text(plan.get("contracts")).isEmpty())
            b.append("<section><h2>Contracts</h2><p class=\"muted\">The shared agreements every task must follow.</p><pre class=\"wrap\">").append(esc(text(plan.get("contracts")))).append("</pre></section>");
        if (!text(plan.get("style")).isEmpty())
            b.append("<section><h2>Style example</h2><pre>").append(esc(text(plan.get("style")))).append("</pre></section>");
        if (!text(plan.get("openComments")).isEmpty())
            b.append("<section><h2>Open review comments</h2><p class=\"muted\">The plan reviewer still had these objections after the last round.</p><pre class=\"wrap\">")
                    .append(esc(text(plan.get("openComments")))).append("</pre></section>");
        b.append("<section><h2>How to approve</h2><p>Go back to the app and press <b>Approve and run</b>. To change something first, describe the change and press <b>Ask for changes</b>, ")
                .append("or edit <code>.plan/plan.json</code> in the job folder and then approve: edits to that file are used.</p></section>");
        return b.append("</main></body></html>").toString();
    }

    private static final String CSS = """
            :root{--bg:#f4f6f8;--card:#fff;--ink:#1c2733;--muted:#66727f;--rule:#d5dbe1;--soft:#eef1f4;--warn:#c9840e;--bad:#c2412d;--live:#2f5bea;color-scheme:light dark}
            @media (prefers-color-scheme:dark){:root{--bg:#141a21;--card:#1c242d;--ink:#e4e9ee;--muted:#93a0ad;--rule:#2d3843;--soft:#222c36}}
            *{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.55 "Avenir Next",Avenir,"Segoe UI",system-ui,sans-serif}
            main{max-width:920px;margin:0 auto;padding:32px 20px 64px}
            header{margin-bottom:20px}.kicker{margin:0;color:var(--live);font-weight:600;font-size:14px}
            h1{font-size:28px;line-height:1.25;margin:4px 0 6px;letter-spacing:-.01em;overflow-wrap:anywhere}
            h2{font-size:20px;margin:0 0 10px}.meta,.muted{color:var(--muted)}
            section{background:var(--card);border:1px solid var(--rule);border-radius:8px;padding:18px 20px;margin:0 0 16px}
            .warn{border:1px solid var(--warn);border-left-width:5px;background:var(--card);border-radius:8px;padding:12px 16px;margin:0 0 16px}
            .danger{border-color:var(--bad);border-left-width:5px}
            table{border-collapse:collapse;width:100%;font-size:14.5px;margin-bottom:14px}
            th,td{border-bottom:1px solid var(--rule);padding:7px 8px;text-align:left;vertical-align:top}th{color:var(--muted);font-weight:600}
            code,pre{font:13px/1.5 "SF Mono",Menlo,Consolas,monospace}
            code{background:var(--soft);padding:1px 5px;border-radius:3px;overflow-wrap:anywhere}
            pre{background:var(--soft);border:1px solid var(--rule);border-radius:6px;padding:10px 12px;overflow:auto;margin:8px 0}
            pre.wrap{white-space:pre-wrap;overflow-wrap:anywhere}
            pre.cmd{border-left:4px solid var(--bad);white-space:pre-wrap;overflow-wrap:anywhere}
            .cmdhead{margin:12px 0 0;font-weight:600;font-size:14px}
            details.task{border-top:1px solid var(--rule);padding:10px 0}summary{cursor:pointer;font-weight:600}
            .files{font-size:14px;color:var(--muted)}.files b{color:var(--ink)}
            ul.cols{columns:2;margin:0;padding-left:20px}@media (max-width:640px){ul.cols{columns:1}}
            a{color:var(--live)}
            @media print{body{background:#fff}section{break-inside:avoid}details>*{display:block}}
            """;
}
