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
            # ANX Network Bridge — anx.run
            #
            # RU: После правки сохраните файл в кодировке UTF-8 и выполните в консоли: anx reload. Перезапуск не нужен.
            # EN: After a change save this file as UTF-8 and run in the console: anx reload. No restart is needed.
            #
            # RU: Инструкции: https://anx.run/guides   Для разработчиков: https://api.anx.run/docs
            # EN: Guides: https://anx.run/en/guides    For developers: https://api.anx.run/docs
            anx:
              # RU: Язык сообщений плагина в консоли и в игре: ru (русский) или en (английский).
              # EN: Language of the messages of this plugin in the console and in the game: ru (Russian) or en (English).
              language: ru

              # RU: Адрес anx.run, куда плагин отправляет данные. Менять не нужно.
              # EN: The address of anx.run this plugin sends its data to. There is no need to change it.
              api_url: "https://api.anx.run/v1"

              # RU: Оставьте как есть и выполните в консоли "anx pair <код>": ключ сохранится в identity.key, а не здесь и не в логах.
              #     Старый ключ, полученный раньше, можно вставить сюда.
              # EN: Keep it as it is and run "anx pair <code>" in the console: the key is stored in identity.key, never here and never in the log.
              #     A key you were given earlier can be pasted here.
              agent_token: "SET_YOUR_TOKEN"

              # RU: Как часто сообщать, что плагин на связи, в секундах. От 15 до 300.
              # EN: How often to say that the plugin is connected, in seconds. From 15 to 300.
              heartbeat_seconds: 30

              # RU: Как часто отправлять онлайн, в секундах. От 15 до 300.
              # EN: How often to send the number of players, in seconds. From 15 to 300.
              telemetry_seconds: 30

              # RU: Отправлять онлайн по режимам. Режимы описываются в конце файла.
              # EN: Send the number of players of every mode. Modes are described at the end of this file.
              include_modes: true

              # RU: Отправлять, сколько игроков зашло с Bedrock. Работает, если установлен Floodgate.
              # EN: Send how many players come from Bedrock. Works when Floodgate is installed.
              include_bedrock_stats: true

              # RU: Отправлять названия внутренних серверов, их состояние и онлайн. Адреса не отправляются никогда.
              # EN: Send the names of internal servers with their state and players. Addresses are never sent.
              include_servers: true

              # RU: Временно добавлять код anx.run к описанию в списке серверов, пока адрес не подтверждён.
              # EN: Add the code of anx.run to the description in the server list until the address is confirmed.
              motd_proofs: true

              # RU: ANX Players: кто на сервере, визиты и время игры на вашей странице anx.run.
              #     Включается в двух местах: здесь и на anx.run. Пока выключено хотя бы одно, ничего не отправляется.
              #     Отправляются ник, UUID, скин, время входа и выхода. Чат, координаты, команды и IP-адреса не отправляются никогда.
              #     Расскажите об этом игрокам: https://anx.run/guides/players-privacy
              # EN: ANX Players: who is online, visits and playtime on your page of anx.run.
              #     Switched on in two places: here and on anx.run. While one of them is off, nothing is sent.
              #     Names, UUIDs, skins, the time of joining and leaving are sent. Chat, positions, commands and IP addresses never.
              #     Tell your players about it: https://anx.run/en/guides/players-privacy
              players:
                # RU: true — отправлять игроков, false — не отправлять.
                # EN: true: send players, false: do not send them.
                enabled: false

                # RU: Отправлять скин, в котором игрок сейчас на этом сервере. Скин берётся с самого сервера, а не по нику или лицензии,
                #     поэтому скины из SkinsRestorer и похожих плагинов тоже видны.
                # EN: Send the skin a player wears on this server now. It is taken from the server itself, not looked up by a name or a licence,
                #     so skins of SkinsRestorer and similar plugins are seen too.
                skins: true

                # RU: Игроки, скрытые плагином ваниша, считаются вышедшими. true — сообщать о них anx.run, видеть их будете только вы.
                # EN: Players hidden by a vanish plugin count as absent. true: tell anx.run about them, for your eyes only.
                send_hidden: false

                # RU: Через сколько минут без действий игрок считается отошедшим (AFK). 0 — не следить.
                # EN: Minutes without any action after which a player counts as AFK. 0: do not look.
                afk_minutes: 5

              # RU: ANX Performance: TPS, память, процессор и версии для вашего кабинета на anx.run. Больше их никто не видит.
              #     Плагин никогда не читает пароли, ключи, файлы настроек, чат, адреса, координаты, инвентари и переменные системы.
              # EN: ANX Performance: TPS, memory, processor and versions for your own cabinet on anx.run. Nobody else sees them.
              #     Never read: passwords, tokens, settings files, chat, addresses, positions, inventories, variables of the system.
              performance:
                # RU: true — отправлять показатели, false — не отправлять.
                # EN: true: send the figures, false: do not send them.
                enabled: true

                # RU: Названия миров, их чанки и сущности, раз в пять минут.
                # EN: Names of worlds with their chunks and entities, every five minutes.
                worlds: true

                # RU: Названия и версии плагинов или модов, когда список меняется.
                # EN: Names and versions of plugins or mods, when the list changes.
                extensions: true

              rewards:
                # RU: Команды консоли, которые выполняются за голос игрока. Работают, если награды включены для этого сервера на anx.run.
                #     {player} — ник, {mode} — режим. Пробелы в нике заменяются на "_", как в Floodgate.
                #     Пример: commands: ["give {player} diamond 1"]
                # EN: Console commands that are run for the vote of a player. Used when rewards are enabled for this server on anx.run.
                #     {player} is the nickname, {mode} is the mode. Spaces in a nickname are replaced with "_", as Floodgate does.
                #     Example: commands: ["give {player} diamond 1"]
                commands: []

            """;
    /** config.yml of a proxy. */
    public static final String DEFAULT = COMMON + """
            # RU: Режимы вашей сети. Слева идентификатор режима с anx.run, справа серверы из настроек Velocity или BungeeCord.
            #     Пример: survival: [survival-1, survival-2]
            # EN: Modes of your network. On the left the id of a mode from anx.run, on the right servers from the settings of Velocity or BungeeCord.
            #     Example: survival: [survival-1, survival-2]
            modes:
              lobby: [lobby]
            """;
    /** config.yml of a game server, which is a single mode called "local". */
    public static final String DEFAULT_SINGLE = COMMON + """
            # RU: Весь этот сервер — один режим. Чтобы сообщать о нём, уберите "#" в двух строках ниже и впишите идентификатор режима с anx.run.
            #     Слово local менять не нужно: так плагин называет этот сервер.
            # EN: This whole server is one mode. To report it, remove the "#" in the two lines below and write the id of the mode from anx.run.
            #     Keep the word local: it is the name of this server for the plugin.
            # modes:
            #   survival: [local]
            """;
    /** The first lines of config.example.yml. */
    static final String EXAMPLE = """
            # RU: Это образец со всеми настройками этой версии. Плагин его не читает и обновляет сам. Ваши настройки — в config.yml.
            # EN: A sample with every setting of this version. The plugin does not read it and refreshes it by itself. Your settings are in config.yml.

            """;

    /** Messages of the plugin are Russian; false: English. */
    public final boolean russian;
    /** The file names a language. Files written before 1.3.0 do not. */
    public final boolean languageChosen;
    public final String apiUrl, agentToken;
    public final int heartbeatSeconds, telemetrySeconds;
    public final boolean includeModes, includeBedrock, includeServers, motdProofs, players, skins, sendHidden, performance, worlds, extensions;
    public final int afkMinutes;
    public final List<String> rewardCommands;
    public final Map<String, List<String>> modes;
    /** What the owner should know about this file; shown in the log when it is loaded. */
    public final List<Say> warnings;

    private Config(Map<String, Object> root, boolean single, List<Say> warnings) {
        Map<String, Object> anx = Json.obj(root.get("anx"));
        String lang = str(anx.get("language"), "").trim().toLowerCase(java.util.Locale.ROOT);
        languageChosen = !lang.isEmpty();
        russian = !lang.equals("en");
        if (languageChosen && russian && !lang.equals("ru")) warnings.add(Say.of("language \"%s\" is not known, use ru or en", "язык «%s» неизвестен, укажите ru или en", lang));
        apiUrl = trimSlash(str(anx.get("api_url"), "https://api.anx.run/v1"));
        URI api = httpUri(apiUrl);
        if (api.getScheme().equalsIgnoreCase("http") && !List.of("localhost", "127.0.0.1", "[::1]").contains(api.getHost())) warnings.add(Say.of("api_url uses http: the messages are sent unencrypted", "в api_url указан http: сообщения уходят без шифрования"));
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
            else warnings.add(Say.of("mode \"%s\" is ignored: a mode id has only a-z, 0-9, _ and -", "режим «%s» пропущен: в идентификаторе режима бывают только a-z, 0-9, _ и -", e.getKey()));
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
        throw new Problem(Say.of("api_url is not a web address", "в api_url не веб-адрес"));
    }

    /** Why a file cannot be used. */
    static final class Problem extends IllegalArgumentException {
        private static final long serialVersionUID = 1;
        final transient Say say;
        Problem(Say say) { super(say.en()); this.say = say; }
    }

    public boolean hasConfiguredToken() { return !agentToken.isBlank() && !agentToken.equals("SET_YOUR_TOKEN"); }

    public static Config load(Path file) throws IOException { return load(file, false); }

    /** Creates the default file when there is none; an existing file is never changed, new settings are shown in config.example.yml next to it. */
    public static Config load(Path file, boolean single) throws IOException {
        String sample = single ? DEFAULT_SINGLE : DEFAULT;
        if (!Files.exists(file)) { Files.createDirectories(file.getParent()); Files.writeString(file, sample, StandardCharsets.UTF_8); }
        try {
            Path example = file.resolveSibling("config.example.yml");
            if (!Files.exists(example) || !Files.readString(example, StandardCharsets.UTF_8).equals(EXAMPLE + sample)) Files.writeString(example, EXAMPLE + sample, StandardCharsets.UTF_8);
        } catch (IOException ignored) { /* a folder that cannot be written: the sample is only a help */ }
        String text;
        // Notepad of Windows may save Russian comments in another encoding: the settings themselves are plain Latin letters.
        try { text = Files.readString(file, StandardCharsets.UTF_8); } catch (java.nio.charset.CharacterCodingException e) { text = Files.readString(file, StandardCharsets.ISO_8859_1); }
        return parse(text, single);
    }

    public static Config parse(String yaml) { return parse(yaml, false); }

    /** @throws IllegalArgumentException when api_url cannot be used */
    public static Config parse(String yaml, boolean single) {
        List<Say> warnings = new ArrayList<>();
        if (yaml.lines().anyMatch(l -> l.matches("\\s*\t\\s*[^#\\s].*"))) warnings.add(Say.of("lines indented with tabs are not read correctly; use spaces", "строки с отступом из табуляций читаются неверно, ставьте пробелы"));
        return new Config(Yaml.parse(yaml.startsWith("\uFEFF") ? yaml.substring(1) : yaml), single, warnings);
    }

    /** The language of a file that cannot be used for another reason. */
    static boolean russian(Path file) {
        try { return !Files.readString(file, StandardCharsets.ISO_8859_1).lines().anyMatch(l -> l.matches("\\s+language:\\s*[\"']?[eE][nN][\"']?\\s*(#.*)?")); } catch (IOException e) { return true; }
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
