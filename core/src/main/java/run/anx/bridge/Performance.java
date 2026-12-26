package run.anx.bridge;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How the server works, for ANX Performance: one small point a minute, worlds every five minutes, the list of plugins only when it changes.
 * Read are counters of Java and of the server. Never read are files, settings, chat, addresses, positions, inventories or variables of the
 * environment. Everything here runs on the agent thread.
 */
final class Performance {
    static final int KEEP = 120;
    static final int BATCH = 30;
    static final int EXTENSIONS = 500;

    final ArrayDeque<Map<String, Object>> points = new ArrayDeque<>();
    private long gcCount = -1, gcTime;
    private boolean tellAbout = true, tellWorlds;
    private List<Platform.World> worlds = List.of();
    private String told = "", acknowledged;

    void clear() { points.clear(); tellAbout = true; tellWorlds = false; told = ""; acknowledged = null; gcCount = -1; }

    /** Adds the point of this minute. A long time without a connection drops the oldest ones. */
    void measure(Ticks ticks, Platform.Game g, boolean game, boolean ownTicks) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("at", Players.now());
        Integer players = g == null ? null : g.players();
        if (ownTicks) p.putAll(ticks.take(players));
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage(), other = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        p.put("heap", mb(heap.getUsed())); p.put("committed", mb(heap.getCommitted())); p.put("nonheap", mb(other.getUsed()));
        p.put("threads", ManagementFactory.getThreadMXBean().getThreadCount());
        long count = 0, time = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) { count += Math.max(0, b.getCollectionCount()); time += Math.max(0, b.getCollectionTime()); }
        if (gcCount >= 0) { p.put("gc_n", count - gcCount); p.put("gc_ms", time - gcTime); }
        gcCount = count; gcTime = time;
        // The share of all processors this server may use; inside a container Java knows its limits itself.
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) { double c = os.getProcessCpuLoad(); if (c >= 0) p.put("cpu", Ticks.round(c * 100)); }
        if (game && g != null) {
            put(p, "players", players); put(p, "max", g.max()); put(p, "worlds", g.worlds()); put(p, "chunks", g.chunks()); put(p, "entities", g.entities()); put(p, "ticking", g.ticking()); put(p, "ping", g.ping()); put(p, "backends", g.backends()); put(p, "backends_up", g.backendsUp());
        }
        points.addLast(p);
        while (points.size() > KEEP) points.removeFirst();
        if (g != null && !g.list().isEmpty()) { worlds = g.list(); tellWorlds = true; }
    }

    private static void put(Map<String, Object> m, String k, Object v) { if (v != null) m.put(k, v); }
    private static long mb(long bytes) { return Math.max(0, bytes) / 1048576; }

    /** The next request without the names of the agent; null when there is nothing to say. */
    Map<String, Object> next(Platform platform, Platform.Game g, List<Platform.Extension> extensions, boolean showWorlds) {
        if (points.isEmpty()) return null;
        Map<String, Object> b = new LinkedHashMap<>();
        if (tellAbout) b.put("about", about(platform, g));
        List<Object> l = new ArrayList<>();
        for (Map<String, Object> p : points) { if (l.size() >= BATCH) break; l.add(p); }
        b.put("points", l);
        if (showWorlds && tellWorlds) {
            List<Object> w = new ArrayList<>();
            for (Platform.World x : worlds.subList(0, Math.min(64, worlds.size()))) { Map<String, Object> m = new LinkedHashMap<>(); m.put("name", x.name()); put(m, "env", x.env()); put(m, "players", x.players()); put(m, "chunks", x.chunks()); put(m, "entities", x.entities()); put(m, "ticking", x.ticking()); w.add(m); }
            b.put("worlds", w);
        }
        if (extensions != null && (!key(extensions).equals(told) || acknowledged == null)) {
            List<Object> e = new ArrayList<>();
            for (Platform.Extension x : extensions.subList(0, Math.min(EXTENSIONS, extensions.size()))) { Map<String, Object> m = new LinkedHashMap<>(); m.put("kind", x.mod() ? "mod" : "plugin"); m.put("name", x.name()); put(m, "version", x.version()); m.put("on", x.enabled()); e.add(m); }
            b.put("extensions", e);
        }
        return b;
    }

    /** anx.run has taken it. Its answer names the list of plugins it has: when somebody else has changed it, ours is sent again. */
    void taken(Map<String, Object> body, Map<String, Object> answer, List<Platform.Extension> extensions) {
        for (int i = Json.arr(body.get("points")).size(); i > 0; i--) points.pollFirst();
        tellAbout = Boolean.FALSE.equals(answer.get("about"));
        if (body.containsKey("worlds")) tellWorlds = false;
        String has = Json.text(answer.get("extensions"));
        if (body.containsKey("extensions")) { told = extensions == null ? "" : key(extensions); acknowledged = has == null ? "" : has; }
        else if (acknowledged != null && has != null && !has.equals(acknowledged)) acknowledged = null;
    }

    /** A new core or Java means a new start, so this is told once. */
    private static Map<String, Object> about(Platform p, Platform.Game g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("start", ManagementFactory.getRuntimeMXBean().getStartTime());
        m.put("java", System.getProperty("java.version", "")); m.put("vendor", System.getProperty("java.vendor", "")); m.put("vm", System.getProperty("java.vm.name", ""));
        List<GarbageCollectorMXBean> gc = ManagementFactory.getGarbageCollectorMXBeans();
        if (!gc.isEmpty()) m.put("gc", collector(gc.get(0).getName()));
        m.put("os", System.getProperty("os.name", "")); m.put("arch", System.getProperty("os.arch", "")); m.put("cpus", Runtime.getRuntime().availableProcessors());
        long max = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax();
        if (max > 0) m.put("heap", mb(max));
        m.put("core", p.software()); m.put("core_version", p.softwareVersion()); put(m, "minecraft", p.minecraft());
        if (p.regions()) m.put("regions", true);
        if (g != null) { put(m, "view", g.view()); put(m, "simulation", g.simulation()); }
        return m;
    }

    private static String collector(String name) { return name.startsWith("G1") ? "G1" : name.startsWith("ZGC") ? "ZGC" : name.startsWith("Shenandoah") ? "Shenandoah" : name.startsWith("PS") ? "Parallel" : name.equals("Copy") ? "Serial" : name; }

    static String key(List<Platform.Extension> l) {
        List<String> s = new ArrayList<>();
        for (Platform.Extension x : l) s.add(x.mod() + "\t" + x.name() + "\t" + x.version() + "\t" + x.enabled());
        s.sort(null);
        return Identity.hash(String.join("\n", s));
    }
}
