package run.anx.bridge;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** config.yml reader for the small YAML subset the default file uses (maps, scalars, [inline] and "- block" lists). */
public final class Config {
    /** The name under which a game server reports itself. */
    public static final String LOCAL = "local";
    private static final Map<String, List<String>> SAMPLE_MODES = Map.of("lobby", List.of("lobby"));

    private static final String COMMON = """
            # ANX Network Bridge — anx.run network agent. Documentation: https://api.anx.run/docs (tag "Agents").
            anx:
              api_url: "https://api.anx.run/v1"
              # Keep this placeholder and run "anx pair <code>" in the console: the key is then stored in identity.key,
              # never in this file and never in the log. An older key can also be pasted here.
              agent_token: "SET_YOUR_TOKEN"
              heartbeat_seconds: 30
              telemetry_seconds: 30
              include_modes: true
              include_bedrock_stats: true
              # Send internal server names with their state and player count (never addresses).
              include_servers: true
              # Add pending anx.run proof codes to the description in the server list until the address is proven.
              motd_proofs: true
              # ANX Players: who is online, sessions and playtime on your page of anx.run. Off until you switch it on here AND on anx.run.
              # Names, ids, skins, the time of joining and leaving are sent; chat, positions, commands and IP addresses never.
              # Tell your players about it: https://anx.run/guides/players-privacy
              players:
                enabled: false
                skins: true
                # Players hidden by a vanish plugin are treated as absent. true: tell anx.run about them, for your eyes only.
                send_hidden: false
                # Minutes without any action after which a player counts as AFK. 0: do not look.
                afk_minutes: 5
              # ANX Performance: TPS, memory, processor and versions for your own cabinet on anx.run. Nobody else sees them.
              # Never read: passwords, tokens, settings files, chat, addresses, positions, inventories, variables of the system.
              performance:
                enabled: true
                # Names of worlds with their chunks and entities, every five minutes.
                worlds: true
                # Names and versions of plugins or mods, when the list changes.
                extensions: true
              rewards:
                # Only used when rewards are enabled for this agent on anx.run. {player} and {mode} are replaced.
                # Spaces in a nickname are replaced with "_", as Floodgate does.
                commands: []
            """;
    /** config.yml of a proxy. */
    public static final String DEFAULT = COMMON + """
            # anx.run mode id -> backend servers (Velocity / BungeeCord names).
            modes:
              lobby: [lobby]
            """;
    /** config.yml of a game server, which is a single mode called "local". */
    public static final String DEFAULT_SINGLE = COMMON + """
            # This whole server is one mode. To report it, remove the "#" and write its mode id from anx.run.
            # modes:
            #   survival: [local]
            """;

    public final String apiUrl, agentToken;
    public final int heartbeatSeconds, telemetrySeconds;
    public final boolean includeModes, includeBedrock, includeServers, motdProofs, players, skins, sendHidden, performance, worlds, extensions;
    public final int afkMinutes;
    public final List<String> rewardCommands;
    public final Map<String, List<String>> modes;
    /** What the owner should know about this file; shown in the log when it is loaded. */
    public final List<String> warnings;

    private Config(Map<String, Object> root, boolean single, List<String> warnings) {
        Map<String, Object> anx = Json.obj(root.get("anx"));
        apiUrl = trimSlash(str(anx.get("api_url"), "https://api.anx.run/v1"));
        URI api = httpUri(apiUrl);
        if (api.getScheme().equalsIgnoreCase("http") && !List.of("localhost", "127.0.0.1", "[::1]").contains(api.getHost())) warnings.add("api_url uses http: the agent key is sent unencrypted");
        agentToken = str(anx.get("agent_token"), "");
        heartbeatSeconds = clamp(num(anx.get("heartbeat_seconds"), 30), 15, 300);
        telemetrySeconds = clamp(num(anx.get("telemetry_seconds"), 30), 15, 300);
        includeModes = bool(anx.get("include_modes"), true);
        includeBedrock = bool(anx.get("include_bedrock_stats"), true);
        includeServers = bool(anx.get("include_servers"), true);
        motdProofs = bool(anx.get("motd_proofs"), true);
        Map<String, Object> pl = Json.obj(anx.get("players"));
        players = bool(pl.get("enabled"), false);
        skins = bool(pl.get("skins"), true);
        sendHidden = bool(pl.get("send_hidden"), false);
        afkMinutes = clamp(num(pl.get("afk_minutes"), 5), 0, 240);
        Map<String, Object> pf = Json.obj(anx.get("performance"));
        performance = bool(pf.get("enabled"), true);
        worlds = bool(pf.get("worlds"), true);
        extensions = bool(pf.get("extensions"), true);
        List<String> cmds = new ArrayList<>();
        for (Object o : Json.arr(Json.obj(anx.get("rewards")).get("commands"))) if (o != null && !String.valueOf(o).isBlank()) cmds.add(String.valueOf(o).replaceFirst("^/", ""));
        rewardCommands = List.copyOf(cmds);
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : Json.obj(root.get("modes")).entrySet()) {
            List<String> servers = new ArrayList<>();
            Object value = e.getValue() instanceof String one && !one.isBlank() ? List.of(one) : e.getValue(); // "survival: s1" means [s1]
            for (Object o : Json.arr(value)) servers.add(String.valueOf(o));
            if (e.getKey().matches("[a-z0-9][a-z0-9_-]{0,31}")) m.put(e.getKey(), List.copyOf(servers));
            else warnings.add("mode \"" + e.getKey() + "\" is ignored: a mode id has only a-z, 0-9, _ and -");
        }
        modes = single ? singleServerModes(m) : m;
        this.warnings = List.copyOf(warnings);
    }

    /** Files written by 1.0.0 name a sample "lobby" backend, and one mode always meant the whole server. */
    private static Map<String, List<String>> singleServerModes(Map<String, List<String>> m) {
        if (m.equals(SAMPLE_MODES)) return Map.of();
        if (m.size() == 1 && !m.values().iterator().next().contains(LOCAL)) return Map.of(m.keySet().iterator().next(), List.of(LOCAL));
        return m;
    }

    private static URI httpUri(String url) {
        try {
            URI u = URI.create(url);
            if (u.getHost() != null && ("https".equalsIgnoreCase(u.getScheme()) || "http".equalsIgnoreCase(u.getScheme()))) return u;
        } catch (IllegalArgumentException ignored) { /* reported below */ }
        throw new IllegalArgumentException("api_url is not a web address");
    }

    public boolean hasConfiguredToken() { return !agentToken.isBlank() && !agentToken.equals("SET_YOUR_TOKEN"); }

    public static Config load(Path file) throws IOException { return load(file, false); }

    /** Creates the default file when there is none; an existing file is never changed. */
    public static Config load(Path file, boolean single) throws IOException {
        if (!Files.exists(file)) { Files.createDirectories(file.getParent()); Files.writeString(file, single ? DEFAULT_SINGLE : DEFAULT, StandardCharsets.UTF_8); }
        return parse(Files.readString(file, StandardCharsets.UTF_8), single);
    }

    public static Config parse(String yaml) { return parse(yaml, false); }

    /** @throws IllegalArgumentException when api_url cannot be used */
    public static Config parse(String yaml, boolean single) {
        List<String> warnings = new ArrayList<>();
        if (yaml.lines().anyMatch(l -> l.matches("\\s*\t\\s*[^#\\s].*"))) warnings.add("lines indented with tabs are not read correctly; use spaces");
        return new Config(Yaml.parse(yaml.startsWith("\uFEFF") ? yaml.substring(1) : yaml), single, warnings);
    }

    private static String trimSlash(String s) { return s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }
    private static String str(Object v, String d) { return v == null ? d : String.valueOf(v); }
    private static int num(Object v, int d) { try { return v == null ? d : Integer.parseInt(String.valueOf(v)); } catch (NumberFormatException e) { return d; } }
    private static boolean bool(Object v, boolean d) { return v == null ? d : Boolean.parseBoolean(String.valueOf(v)); }
    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    /** Indentation based YAML subset. */
    static final class Yaml {
        private record Line(int indent, String text) {}

        static Map<String, Object> parse(String src) {
            List<Line> lines = new ArrayList<>();
            for (String raw : src.split("\\R")) {
                String t = stripComment(raw);
                if (t.isBlank()) continue;
                int ind = 0; while (ind < t.length() && t.charAt(ind) == ' ') ind++;
                lines.add(new Line(ind, t.trim()));
            }
            int[] pos = {0};
            return map(lines, pos, 0);
        }

        private static Map<String, Object> map(List<Line> lines, int[] pos, int indent) {
            Map<String, Object> m = new LinkedHashMap<>();
            while (pos[0] < lines.size() && lines.get(pos[0]).indent >= indent) {
                Line l = lines.get(pos[0]);
                if (l.indent > indent || l.text.startsWith("- ")) { pos[0]++; continue; }
                int c = l.text.indexOf(':');
                if (c < 0) { pos[0]++; continue; }
                String key = unquote(l.text.substring(0, c).trim()), rest = l.text.substring(c + 1).trim();
                pos[0]++;
                if (!rest.isEmpty()) { m.put(key, scalar(rest)); continue; }
                if (pos[0] < lines.size() && lines.get(pos[0]).indent > indent) {
                    int child = lines.get(pos[0]).indent;
                    if (lines.get(pos[0]).text.startsWith("- ")) {
                        List<Object> list = new ArrayList<>();
                        while (pos[0] < lines.size() && lines.get(pos[0]).indent == child && lines.get(pos[0]).text.startsWith("- ")) list.add(scalar(lines.get(pos[0]++).text.substring(2).trim()));
                        m.put(key, list);
                    } else m.put(key, map(lines, pos, child));
                } else m.put(key, null);
            }
            return m;
        }

        private static Object scalar(String v) {
            if (v.startsWith("[") && v.endsWith("]")) {
                List<Object> l = new ArrayList<>();
                String inner = v.substring(1, v.length() - 1).trim();
                if (!inner.isEmpty()) for (String part : splitList(inner)) l.add(unquote(part.trim()));
                return l;
            }
            return unquote(v);
        }

        private static List<String> splitList(String s) {
            List<String> out = new ArrayList<>(); StringBuilder cur = new StringBuilder(); char q = 0;
            for (char c : s.toCharArray()) {
                if (q != 0) { if (c == q) q = 0; cur.append(c); }
                else if (c == '"' || c == '\'') { q = c; cur.append(c); }
                else if (c == ',') { out.add(cur.toString()); cur.setLength(0); }
                else cur.append(c);
            }
            out.add(cur.toString());
            return out;
        }

        private static String unquote(String v) {
            if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'")))) return v.substring(1, v.length() - 1);
            return v;
        }

        private static String stripComment(String line) {
            char q = 0;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (q != 0) { if (c == q) q = 0; }
                else if (c == '"' || c == '\'') q = c;
                else if (c == '#' && (i == 0 || line.charAt(i - 1) == ' ')) return line.substring(0, i);
            }
            return line;
        }
    }
}
