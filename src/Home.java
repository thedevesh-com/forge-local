import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/**
 * Your jobs, lessons, spend and settings live in one folder outside the app, so a new version of the
 * app finds them again. Jobs made by older versions, which kept them in the app folder, are copied in once.
 */
final class Home {
    final Path dir, data, workspace, settingsFile;
    final Properties settings = new Properties(); // your pinned values; they win over config.properties

    // The data folder keeps its first name, so jobs, settings and keys from before the rename stay where they are.
    Home(Path app, Properties cfg) throws IOException {
        dir = Path.of(cfg.getProperty("home.dir", "~/AI-Orchestrator").trim()
                .replaceFirst("^~(?=/|$)", System.getProperty("user.home"))).toAbsolutePath();
        data = Files.createDirectories(dir.resolve("data"));
        workspace = Files.createDirectories(dir.resolve("workspace"));
        Path mine = settingsFile = dir.resolve("settings.properties");
        if (!Files.exists(mine))
            Files.writeString(mine, "# Your settings. They win over config.properties and survive upgrades.\n"
                    + "# The Models button on the page writes here when you pin a model. You can also edit by hand:\n"
                    + "# agent.reviewer=qwen3-coder:30b,gpt-oss:20b\n# cooldown.seconds=20\n# review.author=YourName\n");
        try (var in = Files.newBufferedReader(mine)) { settings.load(in); }
    }

    /** Looks for older versions beside this one: ../forge-local* or ../ai-orchestrator*, one folder further up too. */
    void importNearby(Path app) throws IOException {
        Set<Path> found = new LinkedHashSet<>(List.of(app));
        Path parent = app.getParent();
        if (parent != null) {
            versions(parent, found);
            if (parent.getParent() != null)
                try (var near = Files.newDirectoryStream(parent.getParent(), Files::isDirectory)) {
                    for (Path p : near) versions(p, found);
                } catch (IOException | DirectoryIteratorException e) {
                    // a folder we may not read: nothing to import from there
                }
        }
        for (Path p : found) importFrom(p, false);
    }

    private static void versions(Path parent, Set<Path> found) {
        try (var list = Files.newDirectoryStream(parent, "{ai-orchestrator,forge-local}*")) {
            for (Path p : list) if (Files.isDirectory(p)) found.add(p.toAbsolutePath());
        } catch (IOException | DirectoryIteratorException e) {
            // unreadable folder, skip it
        }
    }

    /** Copies jobs, lessons and spend. The old folder is not changed. */
    void importFrom(Path old, boolean asked) throws IOException {
        old = old.toAbsolutePath().normalize();
        Path marker = data.resolve("imported.txt");
        List<String> seen = Files.exists(marker) ? Files.readAllLines(marker) : List.of();
        boolean usable = !old.equals(dir) && Files.exists(old.resolve("config.properties"))
                && (Files.isDirectory(old.resolve("workspace")) || Files.isDirectory(old.resolve("data")));
        if (!usable) {
            if (asked) System.out.println("Nothing to import: " + old + " has no workspace or data folder");
            return;
        }
        if (seen.contains(old.toString()) && !asked) return;
        int jobs = 0;
        Path ws = old.resolve("workspace");
        if (Files.isDirectory(ws))
            try (var list = Files.newDirectoryStream(ws, Files::isDirectory)) {
                for (Path job : list) {
                    Path target = workspace.resolve(job.getFileName().toString());
                    if (Files.exists(target)) continue;
                    Path part = workspace.resolve(".importing-" + job.getFileName());
                    copy(job, part);
                    Files.move(part, target); // appears only when complete
                    jobs++;
                }
            }
        for (String f : List.of("lessons.md", "spend.csv")) {
            Path from = old.resolve("data").resolve(f), to = data.resolve(f);
            if (!Files.exists(from)) continue;
            Set<String> lines = new LinkedHashSet<>(Files.exists(to) ? Files.readAllLines(to) : List.of());
            lines.addAll(Files.readAllLines(from));
            Files.write(to, lines);
        }
        if (!seen.contains(old.toString()))
            Files.writeString(marker, old + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        System.out.println("Imported " + jobs + " jobs from " + old);
    }

    private static void copy(Path from, Path to) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                Files.createDirectories(to.resolve(from.relativize(d).toString()));
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.copy(f, to.resolve(from.relativize(f).toString()), LinkOption.NOFOLLOW_LINKS,
                        StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
