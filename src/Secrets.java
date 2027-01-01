import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.crypto.*;
import javax.crypto.spec.*;

/**
 * API keys, encrypted twice.
 *   Layer 1: every key is encrypted with AES-256-GCM under a random master key, bound to its provider id,
 *            and saved in keys.enc.
 *   Layer 2: the master key is kept in the macOS Keychain, which macOS encrypts with your login password
 *            (on other systems: master.key, readable only by you). With a passphrase set, the master key is
 *            also encrypted with a key derived from it (PBKDF2-HMAC-SHA256, 600,000 rounds) and must be
 *            unlocked once after each start.
 * Keys are never sent to the page, logged, or passed on a command line.
 */
final class Secrets {
    static final Pattern KEY = Pattern.compile("[A-Za-z0-9_\\-.:+/=]{8,400}");
    // the Keychain entry keeps its first name: renaming it would lose the saved master key
    private static final String SERVICE = "ai-orchestrator", ACCOUNT = "master-key";
    private static final int ROUNDS = 600_000;
    private static final Map<String, String> ENV = Map.of("claude", "ANTHROPIC_API_KEY", "openai", "OPENAI_API_KEY",
            "gemini", "GEMINI_API_KEY", "vast", "VAST_API_KEY");

    private final Path file, masterFile;
    private final boolean keychain;
    private final SecureRandom random = new SecureRandom();
    private byte[] master;        // in memory only while unlocked
    private String stored = "";   // the master key record as kept in the Keychain or master.key
    private String problem = "";

    Secrets(Path dir) {
        file = dir.resolve("keys.enc");
        masterFile = dir.resolve("master.key");
        keychain = System.getProperty("os.name").startsWith("Mac") && Files.isExecutable(Path.of("/usr/bin/security"));
        load();
    }

    // ---------- the master key (layer 2) ----------

    private synchronized void load() {
        stored = readMaster();
        if (stored.startsWith("v1:raw:")) master = HexFormat.of().parseHex(stored.substring(7));
        else if (stored.isEmpty() && items().isEmpty()) { // first run: make one
            byte[] k = new byte[32];
            random.nextBytes(k);
            if (writeMaster("v1:raw:" + HexFormat.of().formatHex(k))) master = k;
            else problem = "Could not save the master key" + (keychain ? " in the Keychain" : "");
        } else if (stored.isEmpty()) problem = "The master key is missing" + (keychain ? " from the Keychain" : "")
                + ", so the saved keys cannot be read. Add your keys again.";
    }

    boolean hasPassphrase() { return stored.startsWith("v1:pbkdf2:"); }
    synchronized boolean locked() { return master == null; }
    String problem() { return problem; }
    String where() { return keychain ? "macOS Keychain" : "master.key (readable only by you)"; }

    /** Unlocks with the passphrase. Slow on purpose, and slower after a wrong one. */
    synchronized void unlock(String passphrase) throws InterruptedException {
        if (!hasPassphrase()) return;
        String[] f = stored.split(":");
        try {
            master = open(derive(passphrase, Base64.getDecoder().decode(f[3]), Integer.parseInt(f[2])), Base64.getDecoder().decode(f[4]), "master");
            problem = "";
        } catch (GeneralSecurityException | RuntimeException e) {
            Thread.sleep(1500);
            throw new IllegalArgumentException("Wrong passphrase");
        }
    }

    synchronized void lock() { if (hasPassphrase() && master != null) { Arrays.fill(master, (byte) 0); master = null; } }

    /** Sets or changes the passphrase (current may be empty if none is set). Empty new one removes it. */
    synchronized void setPassphrase(String current, String next) throws Exception {
        if (hasPassphrase()) unlock(current);
        if (master == null) throw new IllegalStateException("Unlock first");
        String rec;
        if (next.isEmpty()) rec = "v1:raw:" + HexFormat.of().formatHex(master);
        else {
            if (next.length() < 10) throw new IllegalArgumentException("Use at least 10 characters");
            byte[] salt = new byte[16];
            random.nextBytes(salt);
            rec = "v1:pbkdf2:" + ROUNDS + ":" + Base64.getEncoder().encodeToString(salt) + ":"
                    + Base64.getEncoder().encodeToString(seal(derive(next, salt, ROUNDS), master, "master"));
        }
        if (!writeMaster(rec)) throw new IOException("Could not save the master key");
        stored = rec;
    }

    private static SecretKey derive(String passphrase, byte[] salt, int rounds) throws GeneralSecurityException {
        var spec = new PBEKeySpec(passphrase.toCharArray(), salt, rounds, 256);
        byte[] k = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        spec.clearPassword();
        return new SecretKeySpec(k, "AES");
    }

    private String readMaster() {
        if (keychain) return run(List.of("/usr/bin/security", "find-generic-password", "-s", SERVICE, "-a", ACCOUNT, "-w"), null).strip();
        try { return Files.exists(masterFile) ? Files.readString(masterFile).strip() : ""; } catch (IOException e) { return ""; }
    }

    private boolean writeMaster(String rec) {
        if (keychain) {
            run(List.of("/usr/bin/security", "delete-generic-password", "-s", SERVICE, "-a", ACCOUNT), null);
            // on stdin to "security -i", so it never shows in the process list
            run(List.of("/usr/bin/security", "-i"), "add-generic-password -s " + SERVICE + " -a " + ACCOUNT + " -w \"" + rec + "\" -U\n");
            return rec.equals(readMaster());
        }
        try {
            writePrivate(masterFile, rec);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ---------- the keys (layer 1) ----------

    private static byte[] seal(SecretKey k, byte[] plain, String id) throws GeneralSecurityException {
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, k, new GCMParameterSpec(128, iv));
        c.updateAAD(id.getBytes(StandardCharsets.UTF_8)); // binds it to this provider
        byte[] ct = c.doFinal(plain), out = new byte[12 + ct.length];
        System.arraycopy(iv, 0, out, 0, 12);
        System.arraycopy(ct, 0, out, 12, ct.length);
        return out;
    }

    private static byte[] open(SecretKey k, byte[] blob, String id) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, blob, 0, 12));
        c.updateAAD(id.getBytes(StandardCharsets.UTF_8));
        return c.doFinal(blob, 12, blob.length - 12);
    }

    private Map<String, String> items() {
        Map<String, String> out = new TreeMap<>();
        try {
            if (Files.exists(file) && Json.parse(Files.readString(file)) instanceof Map<?, ?> m && m.get("keys") instanceof Map<?, ?> k)
                k.forEach((a, b) -> out.put(String.valueOf(a), String.valueOf(b)));
        } catch (IOException | RuntimeException e) {
            problem = "keys.enc is damaged";
        }
        return out;
    }

    private void saveItems(Map<String, String> items) throws IOException {
        writePrivate(file, Json.write(Map.of("version", 1, "cipher", "AES-256-GCM, master key in " + where(), "keys", items)));
    }

    /** The key, or "" if there is none or the store is locked. Environment variables are the fallback. */
    synchronized String get(String id) {
        String blob = items().get(id);
        if (blob != null && master != null) {
            try {
                return new String(open(new SecretKeySpec(master, "AES"), Base64.getDecoder().decode(blob), id), StandardCharsets.UTF_8);
            } catch (GeneralSecurityException | RuntimeException e) {
                problem = "A saved key could not be decrypted: add it again";
            }
        }
        if (blob == null && ENV.containsKey(id)) { String e = System.getenv(ENV.get(id)); if (e != null) return e.strip(); }
        return "";
    }

    /** "saved", "locked" (saved, but the passphrase is needed), "environment", or "". */
    synchronized String state(String id) {
        if (items().containsKey(id)) return master == null ? "locked" : "saved";
        return ENV.containsKey(id) && System.getenv(ENV.get(id)) != null ? "environment" : "";
    }

    synchronized void set(String id, String key) throws IOException {
        key = key.strip();
        if (!KEY.matcher(key).matches()) throw new IllegalArgumentException("That does not look like an API key");
        if (master == null) throw new IllegalStateException(problem.isEmpty() ? "Unlock the keys with your passphrase first" : problem);
        Map<String, String> items = items();
        try {
            items.put(id, Base64.getEncoder().encodeToString(seal(new SecretKeySpec(master, "AES"), key.getBytes(StandardCharsets.UTF_8), id)));
        } catch (GeneralSecurityException e) {
            throw new IOException("Encryption failed: " + e.getMessage());
        }
        saveItems(items);
    }

    synchronized void remove(String id) throws IOException {
        Map<String, String> items = items();
        if (items.remove(id) != null) saveItems(items);
    }

    /** Removes any saved key from a message before it is shown or logged. Providers sometimes echo part of it. */
    String scrub(String message, String... ids) {
        if (message == null) return "";
        for (String id : ids) {
            String k = get(id);
            if (k.length() >= 8) message = message.replace(k, "[key]");
        }
        return message.replaceAll("(sk-[A-Za-z0-9_-]{2})[A-Za-z0-9_*-]{6,}", "$1…[key]").replaceAll("AIza[0-9A-Za-z_-]{10,}", "AIza…[key]")
                .replaceAll("\\b(gsk_|xai-|fw_|sk-or-)[A-Za-z0-9_-]{8,}", "$1…[key]");
    }

    // ---------- files ----------

    private static void writePrivate(Path target, String text) throws IOException {
        Path part = target.resolveSibling(target.getFileName() + ".part");
        Files.deleteIfExists(part);
        try {
            Files.createFile(part, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            Files.createFile(part);
        }
        Files.writeString(part, text);
        Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String run(List<String> cmd, String stdin) {
        try {
            Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (OutputStream o = p.getOutputStream()) { if (stdin != null) o.write(stdin.getBytes(StandardCharsets.UTF_8)); }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); return ""; }
            return p.exitValue() == 0 ? out : "";
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }
}
