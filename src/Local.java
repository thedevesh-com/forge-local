import java.util.*;

/**
 * Lets a few jobs share the local models. One GPU runs one model at a time, so by default one call runs
 * at once (local.parallel). Waiting calls are served in order, except that a call for the model that is
 * already loaded may go first, to avoid loading and unloading big models back and forth. No call waits
 * behind more than a few of those.
 */
final class Local {
    static final class Ticket {
        final String model;
        final boolean waiting; // true if it had to queue
        final int ahead;
        private int skipped;
        private boolean granted;
        Ticket(String model, boolean waiting, int ahead) { this.model = model; this.waiting = waiting; this.ahead = ahead; }
    }

    private final Models models;
    private final Planner planner; // only for this Mac: decides from memory when several calls may run
    private final List<Ticket> queue = new ArrayList<>();
    private final Map<String, Integer> active = new HashMap<>();
    private final Set<String> used = new LinkedHashSet<>(); // models this app has loaded and not yet freed
    private int running;
    private String last = "";
    private long lastEnd;

    Local(Models models, Planner planner) { this.models = models; this.planner = planner; }

    private int permits() { return Math.max(1, (int) Math.min(8, Double.parseDouble("0" + models.get("local.parallel")))); }

    /** May this call start next to the running ones? Automatic (0): the planner decides from memory. */
    private boolean allowed(Ticket t) {
        if (running == 0) return true;
        if (Double.parseDouble("0" + models.get("local.parallel")) == 0)
            return planner != null && planner.admit(t.model, active);
        return running < permits();
    }

    synchronized Ticket ticket(String model) {
        Ticket probe = new Ticket(model, false, 0);
        boolean wait = !queue.isEmpty() || !allowed(probe);
        Ticket t = new Ticket(model, wait, queue.size() + (wait ? running : 0));
        queue.add(t);
        return t;
    }

    /** Blocks until the ticket may use a model. Interrupt (Stop) leaves the queue. */
    synchronized void await(Ticket t) throws InterruptedException {
        try {
            while (true) {
                if (choose() == t) {
                    queue.remove(t);
                    t.granted = true;
                    running++;
                    active.merge(t.model, 1, Integer::sum);
                    used.add(t.model);
                    return;
                }
                wait(2000);
            }
        } finally {
            if (!t.granted) { queue.remove(t); notifyAll(); }
        }
    }

    /** The ticket that may go now, or null: the usual pick if it fits, else the first waiting one that fits. */
    private Ticket choose() {
        if (queue.isEmpty()) return null;
        Ticket p = pick();
        if (allowed(p)) return p;
        Ticket first = queue.get(0);
        if (first.skipped >= 3) return null; // the oldest has waited long enough: nothing jumps ahead of it
        for (Ticket t : queue)
            if (t != p && allowed(t)) { if (t != first) first.skipped++; return t; }
        return null;
    }

    private Ticket pick() {
        Ticket first = queue.get(0);
        if (first.skipped < 3)
            for (Ticket t : queue)
                if (t.model.equals(last) || active.containsKey(t.model)) {
                    if (t != first) first.skipped++;
                    return t;
                }
        return first;
    }

    synchronized void release(Ticket t) {
        if (!t.granted) return;
        t.granted = false;
        running--;
        active.merge(t.model, -1, Integer::sum);
        active.remove(t.model, 0);
        last = t.model;
        lastEnd = System.currentTimeMillis();
        notifyAll();
    }

    synchronized long lastEnd() { return lastEnd; }

    /** A call is running or waiting. */
    synchronized boolean active() { return running > 0 || !queue.isEmpty(); }

    /** Models this app loaded that no call is using now, except `keep`. They are forgotten: the caller frees them. */
    synchronized List<String> idle(String keep) {
        List<String> out = new ArrayList<>();
        for (Iterator<String> it = used.iterator(); it.hasNext(); ) {
            String m = it.next();
            if (m.equals(keep) || active.containsKey(m)) continue;
            it.remove();
            out.add(m);
        }
        return out;
    }

    synchronized void forget(String model) { used.remove(model); }

    /** Models this app loaded that no call is using now, except `keep`. Unlike idle(), they are not forgotten. */
    synchronized List<String> idleList(String keep) {
        List<String> out = new ArrayList<>();
        for (String m : used) if (!m.equals(keep) && !active.containsKey(m)) out.add(m);
        return out;
    }
}
