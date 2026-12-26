package run.anx.bridge;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Who plays here, for ANX Players. Off until the owner switches it on both in config.yml and on anx.run.
 *
 * <p>A change is an event with a growing number, so a repeated delivery is recognised and a lost one is noticed. Between the events only a
 * short sign of life with a checksum is sent; the whole list goes out at the start, when anx.run asks for it and every ten minutes.
 * Chat, positions, inventories, commands and IP addresses are never read. A player hidden by a vanish plugin counts as absent.
 *
 * <p>Everything here runs on the agent thread.
 */
final class Players {
    static final int EVENTS_MAX = 4000;
    static final int PART = 1000;
    static final int BATCH = 500;

    static final class Seen {
        final UUID id;
        String name, place, skin;
        boolean slim, afk;
        Boolean bedrock;
        final long since;
        Seen(UUID id, long since) { this.id = id; this.since = since; }
    }

    private final Map<UUID, Seen> here = new LinkedHashMap<>();
    private final Set<UUID> hidden = new HashSet<>();
    final ArrayDeque<Map<String, Object>> events = new ArrayDeque<>();
    private long number;
    private boolean wantWhole = true;
    private long wholeAt;

    /** Forgets everybody: collecting was switched off or another key is used. */
    void clear() { here.clear(); hidden.clear(); events.clear(); wantWhole = true; wholeAt = 0; }

    int count() { return here.size(); }
    boolean knows(UUID id) { return here.containsKey(id); }

    /** The answer of anx.run: a gap, a different checksum or a new beginning. */
    void askWhole() { wantWhole = true; }

    // ---------------------------------------------------------------- what happens on the server

    void joined(Platform.Person p, long now, Config c) {
        if (p.hidden() && !c.sendHidden) { hide(p.id(), now); return; }
        if (here.containsKey(p.id())) { update(p, now, c); return; } // a second join of one connection
        Seen s = new Seen(p.id(), p.since() > 0 ? Math.min(p.since(), now) : now);
        s.name = p.name(); s.place = p.place(); s.bedrock = Bedrock.is(p.id());
        if (c.skins) { s.skin = texture(p.skin()); s.slim = p.slim(); }
        here.put(p.id(), s);
        Map<String, Object> e = event("join", p.id(), s.since);
        describe(e, s, c);
        push(e);
        if (p.hidden()) push(flag("hide", p.id(), now, true));
    }

    void left(UUID id, String why, long now) {
        hidden.remove(id);
        if (here.remove(id) == null) return;
        Map<String, Object> e = event("quit", id, now);
        e.put("r", why);
        push(e);
    }

    /** The server stops: everybody leaves now. */
    void stopped(long now) { for (UUID id : new ArrayList<>(here.keySet())) left(id, "stop", now); }

    void moved(UUID id, String place, long now, Config c) {
        Seen s = here.get(id);
        if (s == null || place == null || place.equals(s.place)) return;
        s.place = place;
        Map<String, Object> e = event("move", id, now);
        where(e, place, c);
        push(e);
    }

    /** Compares the present players of the platform with what is known: missed events, vanish, renames, idle players. */
    void compare(Collection<Platform.Person> all, long now, Config c) {
        Set<UUID> present = new HashSet<>();
        for (Platform.Person p : all) {
            present.add(p.id());
            boolean secret = p.hidden() && !c.sendHidden;
            if (secret) { hide(p.id(), now); continue; }
            if (hidden.contains(p.id()) && !p.hidden()) { hidden.remove(p.id()); push(flag("hide", p.id(), now, false)); }
            if (here.containsKey(p.id())) update(p, now, c); else joined(p, now, c);
        }
        for (UUID id : new ArrayList<>(here.keySet())) if (!present.contains(id)) left(id, "missed", now);
        hidden.retainAll(present);
    }

    /** To everybody outside the player has left; the id alone is told, so that a proxy of the same network does not show the player either. */
    private void hide(UUID id, long now) {
        if (here.containsKey(id)) { here.remove(id); Map<String, Object> e = event("quit", id, now); e.put("r", "hidden"); push(e); }
        if (hidden.add(id)) push(flag("hide", id, now, true));
    }

    private void update(Platform.Person p, long now, Config c) {
        Seen s = here.get(p.id());
        if (p.place() != null) moved(p.id(), p.place(), now, c);
        if (!p.name().equals(s.name)) { s.name = p.name(); Map<String, Object> e = event("name", p.id(), now); e.put("n", s.name); push(e); }
        String skin = c.skins ? texture(p.skin()) : null;
        if (skin != null && !skin.equals(s.skin)) { s.skin = skin; s.slim = p.slim(); Map<String, Object> e = event("skin", p.id(), now); e.put("k", skin); e.put("w", s.slim); push(e); }
        if (p.hidden() && hidden.add(p.id())) push(flag("hide", p.id(), now, true));
        if (c.afkMinutes > 0 && p.idleMillis() >= 0) {
            boolean afk = p.idleMillis() >= c.afkMinutes * 60_000L;
            // The idle time began with the last movement, not when it was noticed.
            if (afk != s.afk) { s.afk = afk; push(flag("afk", p.id(), afk ? Math.max(s.since, now - p.idleMillis()) : now, afk)); }
        }
    }

    // ---------------------------------------------------------------- what is sent

    /** The next request, or null when there is nothing to say. */
    List<Map<String, Object>> next(long now, long aliveEvery, long wholeEvery, long[] lastAlive, Config c) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (wantWhole || (events.isEmpty() && now - wholeAt >= wholeEvery)) {
            events.clear(); // the list says it all
            wantWhole = false; wholeAt = now; lastAlive[0] = now;
            List<Seen> all = new ArrayList<>(here.values());
            int parts = Math.max(1, (all.size() + PART - 1) / PART);
            for (int i = 0; i < parts; i++) {
                List<Object> list = new ArrayList<>();
                for (Seen s : all.subList(i * PART, Math.min(all.size(), (i + 1) * PART))) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("u", s.id.toString()); m.put("t", s.since); describe(m, s, c);
                    if (s.afk) m.put("afk", true);
                    list.add(m);
                }
                Map<String, Object> whole = new LinkedHashMap<>();
                whole.put("i", number); whole.put("part", i + 1); whole.put("parts", parts); whole.put("players", list);
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("whole", whole);
                if (i == parts - 1) alive(b);
                out.add(b);
            }
            return out;
        }
        if (!events.isEmpty()) {
            Map<String, Object> b = new LinkedHashMap<>();
            List<Object> part = new ArrayList<>();
            for (Map<String, Object> e : events) { if (part.size() >= BATCH) break; part.add(e); }
            b.put("events", part);
            if (part.size() == events.size()) alive(b);
            lastAlive[0] = now;
            out.add(b);
        } else if (now - lastAlive[0] >= aliveEvery) {
            Map<String, Object> b = new LinkedHashMap<>();
            alive(b);
            lastAlive[0] = now;
            out.add(b);
        }
        return out;
    }

    /** anx.run has taken these events. */
    void taken(Map<String, Object> body) {
        List<Object> l = Json.arr(body.get("events"));
        if (l.isEmpty()) return;
        long last = ((Number) Json.obj(l.get(l.size() - 1)).get("i")).longValue();
        events.removeIf(e -> ((Number) e.get("i")).longValue() <= last);
    }

    private void alive(Map<String, Object> b) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("i", number); a.put("n", here.size()); a.put("sum", sum());
        if (!hidden.isEmpty()) { List<Object> h = new ArrayList<>(); for (UUID id : hidden) h.add(id.toString()); a.put("hidden", h); }
        b.put("alive", a);
    }

    /** Does not depend on the order. The same is computed by anx.run from its own list. */
    String sum() {
        long x = 0;
        for (UUID id : here.keySet()) x ^= id.getMostSignificantBits() ^ Long.rotateLeft(id.getLeastSignificantBits(), 1);
        return String.format("%016x", x);
    }

    private void push(Map<String, Object> e) {
        e.put("i", ++number);
        events.addLast(e);
        if (events.size() > EVENTS_MAX) { events.clear(); wantWhole = true; } // too long without a connection: the list replaces the story
    }

    private static Map<String, Object> event(String kind, UUID id, long at) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("i", 0L); e.put("e", kind); e.put("t", at); e.put("u", id.toString());
        return e;
    }

    private static Map<String, Object> flag(String kind, UUID id, long at, boolean on) { Map<String, Object> e = event(kind, id, at); e.put("v", on); return e; }

    private static void describe(Map<String, Object> m, Seen s, Config c) {
        m.put("n", s.name);
        if (s.bedrock != null) m.put("b", s.bedrock);
        if (s.skin != null) { m.put("k", s.skin); if (s.slim) m.put("w", true); }
        if (s.place != null) where(m, s.place, c);
    }

    private static void where(Map<String, Object> m, String place, Config c) {
        if (c.includeServers && place.matches("[\\p{L}\\p{N} _.\\-]{1,48}")) m.put("s", place);
        for (Map.Entry<String, List<String>> e : c.modes.entrySet()) if (e.getValue().contains(place)) { m.put("m", e.getKey()); break; }
    }

    /** Only the name of a texture of Mojang leaves the server, never an address: anx.run knows where these pictures are kept. */
    static String texture(String url) {
        if (url == null) return null;
        String tail = url.substring(url.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT);
        return url.matches("(?i)https?://textures\\.minecraft\\.net/texture/[0-9a-f]{32,64}") ? tail : null;
    }

    /** For the texture property of a profile: {textures:{SKIN:{url, metadata:{model}}}} in Base64. */
    static Platform.Skin skin(String base64) {
        try {
            Map<String, Object> d = Json.obj(Json.parse(new String(java.util.Base64.getDecoder().decode(base64), java.nio.charset.StandardCharsets.UTF_8)));
            Map<String, Object> s = Json.obj(Json.obj(d.get("textures")).get("SKIN"));
            String url = Json.text(s.get("url"));
            return url == null ? null : new Platform.Skin(url, "slim".equals(Json.obj(s.get("metadata")).get("model")));
        } catch (RuntimeException e) { return null; }
    }

    static long now() { return Instant.now().toEpochMilli(); }
}
