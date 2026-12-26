package run.anx.bridge;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Length of the ticks of one minute. The game thread only writes a number into an array; everything else is counted on the agent thread.
 * Platforms without one common tick (proxies, Folia) never call it, and then nothing is said about ticks.
 */
public final class Ticks {
    private static final int SIZE = 4096;
    /** A tick has 50 ms; a longer one is felt by the players. */
    private static final int LONG = 50_000;

    private int[] now = new int[SIZE], spare = new int[SIZE];
    private int n;
    private long since = System.nanoTime();

    /** Called on the game thread once a tick, with the time the work of this tick has taken. */
    public synchronized void tick(long nanos) { if (n < SIZE) now[n++] = (int) Math.min(Integer.MAX_VALUE, Math.max(0, nanos / 1000)); }

    /** The figures since the last call; empty when there were no ticks at all. An empty server may sleep: then there is no TPS either. */
    Map<String, Object> take(Integer players) {
        int[] all; int count; double seconds;
        synchronized (this) {
            all = now; count = n; now = spare; spare = all; n = 0;
            long t = System.nanoTime(); seconds = (t - since) / 1e9; since = t;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        if (count == 0 || seconds < 1) return m;
        int[] s = Arrays.copyOf(all, count);
        Arrays.sort(s);
        long sum = 0; int over = 0;
        for (int v : s) { sum += v; if (v > LONG) over++; }
        double tps = Math.min(20, count / seconds), mean = sum / 1000.0 / count;
        if (players != null && players == 0 && tps < 19 && mean < 25) return m; // paused because nobody is here
        m.put("tps", round(tps)); m.put("mspt", round(mean)); m.put("p50", round(at(s, .5))); m.put("p95", round(at(s, .95))); m.put("p99", round(at(s, .99))); m.put("worst", round(s[count - 1] / 1000.0));
        m.put("long", over); m.put("ticks", count);
        return m;
    }

    private static double at(int[] sorted, double share) { return sorted[Math.min(sorted.length - 1, (int) Math.ceil(share * sorted.length) - 1)] / 1000.0; }
    static double round(double v) { return Math.round(v * 100) / 100.0; }
}
