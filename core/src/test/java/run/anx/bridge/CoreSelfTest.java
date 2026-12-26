package run.anx.bridge;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/** Dependency-free tests of the agent core, including a full agent run against a local stand-in for the anx.run API. */
public final class CoreSelfTest {
    /** The agents under test run on a clock 20 times faster than real time. */
    static final long SECOND = 50;
    static final AtomicInteger passed = new AtomicInteger();

    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); passed.incrementAndGet(); }

    public static void main(String[] a) throws Exception {
        json(); config(); singleServer(); telemetry(); queue(); commands(); playerBook(); identity(); languages(); skins(); ticks(); performanceBook();
        // the agent runs mostly wait for the clock and use separate servers and folders
        ExecutorService runs = Executors.newFixedThreadPool(9);
        List<Callable<Void>> parts = List.of(() -> { agentRun(); return null; }, () -> { nicknames(); return null; }, () -> { proofRun(); return null; }, () -> { reload(); return null; }, () -> { ownKey(); return null; }, () -> { clocks(); return null; }, () -> { figures(); return null; }, () -> { players(); return null; }, () -> { russian(); return null; });
        for (Future<Void> f : runs.invokeAll(parts)) f.get();
        runs.shutdown();
        System.out.println("core self-test: " + passed + " checks passed");
    }

    static void json() {
        Object v = Json.parse("{\"a\":[1,2,{\"b\":\"x\\\"y\\u00e9\"}],\"c\":null,\"d\":true,\"e\":-3.5}");
        check(Json.obj(v).get("c") == null && Json.obj(v).get("d").equals(true), "json literals");
        check("x\"yé".equals(Json.obj(Json.arr(Json.obj(v).get("a")).get(2)).get("b")), "json escapes");
        check(Json.parse(Json.write(Map.of("k", "a\nb"))).equals(Map.of("k", "a\nb")), "json round trip");
        boolean threw = false; try { Json.parse("{\"a\":1} x"); } catch (IllegalArgumentException e) { threw = true; } check(threw, "json trailing data");
    }

    static void config() {
        Config c = Config.parse(Config.DEFAULT);
        check(c.apiUrl.equals("https://api.anx.run/v1") && !c.hasConfiguredToken() && c.telemetrySeconds == 30, "default config");
        Config d = Config.parse("""
                anx:
                  api_url: "http://127.0.0.1:9/v1/"   # comment
                  agent_token: 'abc'
                  telemetry_seconds: 5
                  rewards:
                    commands:
                      - "/give {player} diamond 1"
                modes:
                  survival: [survival-1, "survival-2"]
                  BAD KEY: [x]
                  lobby:
                    - lobby
                """);
        check(d.apiUrl.equals("http://127.0.0.1:9/v1") && d.hasConfiguredToken() && d.telemetrySeconds == 15, "custom config, clamped interval");
        check(d.rewardCommands.equals(List.of("give {player} diamond 1")), "reward commands");
        check(d.modes.equals(Map.of("survival", List.of("survival-1", "survival-2"), "lobby", List.of("lobby"))), "modes: " + d.modes);
    }

    static void singleServer() throws Exception {
        check(Config.parse(Config.DEFAULT_SINGLE, true).modes.isEmpty(), "a game server starts without modes");
        check(Config.parse(Config.DEFAULT, true).modes.isEmpty(), "the sample mode of 1.0.0 is not reported by a game server");
        check(Config.parse("modes:\n  survival: [world]\n", true).modes.equals(Map.of("survival", List.of("local"))), "one mode means the whole game server");
        Map<String, List<String>> two = Map.of("survival", List.of("local"), "old", List.of("x"));
        check(Config.parse("modes:\n  survival: [local]\n  old: [x]\n", true).modes.equals(two), "several modes stay as written");
        check(Config.parse("modes:\n  survival: s1\n").modes.equals(Map.of("survival", List.of("s1"))), "a single name without brackets");
        check(Config.parse("\uFEFFanx:\n  telemetry_seconds: 60\n").telemetrySeconds == 60, "byte order mark");
        check(Config.parse(Config.DEFAULT).warnings.isEmpty(), "no warnings for the default file");
        check(Config.parse("anx:\n  api_url: \"http://api.example.org/v1\"\nmodes:\n  Big: [a]\n").warnings.size() == 2, "warns about http and a wrong mode id");
        for (String bad : List.of("api.anx.run", "file:///etc/passwd", "ht tp://x")) {
            boolean threw = false; try { Config.parse("anx:\n  api_url: \"" + bad + "\"\n"); } catch (IllegalArgumentException e) { threw = true; }
            check(threw, "api_url refused: " + bad);
        }
        Path file = Files.createTempDirectory("anx-c").resolve("sub/config.yml");
        Config.load(file, true); check(Files.readString(file).equals(Config.DEFAULT_SINGLE), "default file of a game server");
        Files.writeString(file, "anx:\n  heartbeat_seconds: 60\n"); Config.load(file, true);
        check(Files.readString(file).equals("anx:\n  heartbeat_seconds: 60\n"), "an existing file is not changed");
        Path example = file.resolveSibling("config.example.yml");
        check(Files.readString(example).endsWith(Config.DEFAULT_SINGLE) && Config.parse(Files.readString(example), true).warnings.isEmpty(), "the sample with every setting lies next to it");
        Files.writeString(example, "old"); Config.load(file, true); check(Files.readString(example).endsWith(Config.DEFAULT_SINGLE), "the sample of an older version is refreshed");
        Files.write(file, "anx:\n  # Комментарий\n  language: en\n  telemetry_seconds: 60\n".getBytes(java.nio.charset.Charset.forName("windows-1251")));
        Config foreign = Config.load(file, true); check(foreign.telemetrySeconds == 60 && !foreign.russian, "a file saved in another encoding is still read");
    }

    /** Every setting is described in both languages, and the owner chooses the language of the messages. */
    static void languages() throws Exception {
        for (String file : List.of(Config.DEFAULT, Config.DEFAULT_SINGLE)) {
            String[] l = file.split("\n");
            for (int i = 0; i < l.length; i++) {
                if (!l[i].matches("\\s+(?!lobby|survival)[a-z_]+: .*|\\s+(players|performance):|modes:")) continue;
                StringBuilder above = new StringBuilder(); for (int k = i - 1; k >= 0 && l[k].trim().startsWith("#"); k--) above.append(l[k]).append('\n');
                check(above.indexOf("# RU: ") >= 0 && above.indexOf("# EN: ") >= 0, "a comment in both languages above: " + l[i]);
            }
        }
        check(Config.parse(Config.DEFAULT).russian && Config.parse(Config.DEFAULT).languageChosen && Config.parse("anx:\n  api_url: https://x.example\n").russian && !Config.parse("anx:\n  api_url: https://x.example\n").languageChosen, "Russian unless another one is chosen");
        check(!Config.parse("anx:\n  language: \"EN\"\n").russian && Config.parse("anx:\n  language: de\n").warnings.size() == 1, "English, and an unknown language");
        check(Say.showsRussian("UTF-8") && Say.showsRussian("windows-1251") && Say.showsRussian(null) && !Say.showsRussian("ANSI_X3.4-1968") && !Say.showsRussian("ISO-8859-1"), "consoles that can show Russian");
        check(Say.of("a %s", "б %s", Say.of("one", "один")).ru().equals("б один"), "a message inside a message");
        // No message is left in one language only.
        for (Path f : List.of(Path.of("src/main/java/run/anx/bridge/Agent.java"), Path.of("core/src/main/java/run/anx/bridge/Agent.java"))) if (Files.exists(f)) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("Say\\.of\\(\"((?:[^\"\\\\]|\\\\.)*)\", *\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(Files.readString(f));
            int n = 0; while (m.find()) { n++; check(m.group(2).matches("(?s).*[А-Яа-я].*|(?:[^A-Za-z]|%s|%[0-9]\\$s|HTTP|ANX Network Bridge|anx\\.run)*") && m.group(1).split("%", -1).length == m.group(2).split("%", -1).length, "both languages: " + m.group()); }
            check(n > 60, "messages are found: " + n);
        }
    }

    /** Skins come from the profile a player has on this server. */
    static void skins() {
        java.util.function.Function<String, String> profile = c -> java.util.Base64.getEncoder().encodeToString(("{\"textures\":{\"SKIN\":{\"url\":\"http://textures.minecraft.net/texture/" + c.repeat(64) + "\"}}}").getBytes(StandardCharsets.UTF_8));
        Skins s = new Skins(); UUID a = UUID.randomUUID();
        check(s.of(a, null) == null, "no skin yet");
        check(s.of(a, profile.apply("a")).url().endsWith("a".repeat(64)), "a skin that was set later is seen at once");
        check(s.of(a, profile.apply("a")) == s.of(a, profile.apply("a")), "decoded once");
        check(s.of(a, profile.apply("b")).url().endsWith("b".repeat(64)), "a changed skin is seen at once");
        check(s.of(a, "%%%") == null && s.of(a, null) == null, "a profile without a skin");
    }

    /** The same agent in Russian, and what a player is told when statistics cannot be joined. */
    static void russian() throws Exception {
        try (Api api = new Api()) {
            api.language = "ru"; api.collect = true; api.link = false;
            FakePlatform p = new FakePlatform(api.dir("  players:\n    enabled: true\n"), new AtomicInteger(1), new ArrayList<>());
            Agent ag = new Agent(p, SECOND); ag.cyrillicConsole = true; ag.start();
            check(p.logged("ещё не подключён") && !p.logged("not paired"), "the log is Russian");
            List<String> out = new CopyOnWriteArrayList<>();
            UUID[] who = new UUID[8]; for (int i = 0; i < who.length; i++) who[i] = UUID.randomUUID();
            java.util.function.IntFunction<String> ask = i -> { int n = out.size(); Commands.link(ag, who[i], "Steve", new String[]{"ABCD1234"}, out::add); try { waitFor(() -> out.size() > n, 15000, "an answer"); } catch (InterruptedException e) { throw new IllegalStateException(e); } return out.get(n); };
            check(ask.apply(0).contains("ещё не подключён к anx.run"), "not paired: " + out);
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().in(ag.russian(true)).startsWith("Подключено: agt_test"), "paired in Russian");
            waitFor(() -> !api.telemetry.isEmpty(), 15000, "works in Russian");
            check(api.spoken.contains("ru") && !api.spoken.contains("en"), "anx.run is asked for Russian answers");
            check(ask.apply(1).contains("не включил раздел игроков"), "switched off by the owner: " + out);
            api.link = true; Thread.sleep(12 * SECOND);
            check(ask.apply(2).startsWith("Готово"), "switched on a moment ago: no waiting for the next settings: " + out);
            Commands.run(ag, new String[0], false, out::add);
            check(String.join("\n", out).contains("Агент: agt_test") && String.join("\n", out).contains("подписаны ключом"), "status in Russian");
            ag.cyrillicConsole = false; out.clear();
            Commands.run(ag, new String[0], true, out::add); Commands.link(ag, who[3], "Steve", new String[]{"?"}, out::add);
            check(out.get(1).startsWith("Agent: ") && out.get(out.size() - 1).startsWith("Возьмите код"), "a console without Russian letters gets English, a player does not");
            api.mode = Api.Mode.REVOKED;
            check(ask.apply(4).contains("ключ больше не действует"), "a revoked key is named to the player: " + out);
            check(ask.apply(5).contains("ключ больше не действует") && text(ag).contains("Sending stopped"), "and the agent knows it from then on");
            ag.stop();
        }
    }

    static String text(Agent ag) { return String.join("\n", ag.status().stream().map(Say::en).toList()); }

    static void commands() {
        check(Commands.complete(new String[0]).equals(List.of("status", "pair", "reload", "update", "rotate")) && Commands.complete(new String[]{"RE"}).equals(List.of("reload")) && Commands.complete(new String[]{"pair", ""}).isEmpty(), "completion");
        List<String> out = new ArrayList<>();
        Commands.run(null, new String[]{"pair", "123"}, false, out::add); Commands.run(null, new String[]{"what"}, false, out::add);
        check(out.size() == 2 && out.get(0).startsWith("Expected a code") && out.get(1).startsWith("Usage"), "wrong arguments are explained");
        check(out.get(0).contains(" / Нужен код"), "in both languages while the choice of the owner is not known");
    }

    static void telemetry() {
        Config c = Config.parse("anx:\n  include_servers: true\nmodes:\n  survival: [s1, s2]\n  lobby: [lobby]\n");
        UUID player = UUID.randomUUID();
        Platform.Stats s = new Platform.Stats(42, 100, List.of(player), Map.of("s1", 20, "s2", 10, "lobby", 12), Map.of("s1", true, "s2", false, "lobby", true), List.of("Velocity 3.4.0"));
        Map<String, Object> b = Telemetry.build("agt_x", "boot_1", 7, Instant.parse("2026-11-25T10:00:00Z"), s, c, 50);
        String json = Json.write(b);
        check(!json.contains(player.toString()), "no player ids in telemetry");
        Map<String, Object> n = Json.obj(b.get("network"));
        check(n.get("online_unique").equals(42) && n.get("bedrock_online").equals(42) && n.get("java_online").equals(0), "bedrock never above total: " + n);
        Map<String, Object> m = Json.obj(Json.arr(b.get("modes")).get(0));
        check(m.get("id").equals("survival") && m.get("online").equals(30) && m.get("status").equals("online"), "mode sums its servers");
        check(Json.arr(b.get("servers")).size() == 3, "internal servers by name");
        Map<String, Object> nob = Json.obj(Telemetry.build("agt_x", "boot_1", 8, Instant.now(), s, c, null).get("network"));
        check(!nob.containsKey("bedrock_online"), "no bedrock without floodgate");
        Config unknown = Config.parse("modes:\n  arena: [missing]\n  down: [s2]\n");
        List<Object> states = Json.arr(Telemetry.build("agt_x", "boot_1", 9, Instant.now(), new Platform.Stats(0, null, List.of(), Map.of("s2", 0), Map.of("s2", false), List.of()), unknown, null).get("modes"));
        check(Json.obj(states.get(0)).get("status").equals("unknown") && Json.obj(states.get(1)).get("status").equals("offline"), "a server that does not exist is unknown, not offline");
    }

    static void queue() throws Exception {
        Path dir = Files.createTempDirectory("anx-q");
        Files.writeString(dir.resolve("config.yml"), "anx:\n  api_url: \"http://127.0.0.1:9/v1\"\n");
        Agent ag = new Agent(new FakePlatform(dir, new AtomicInteger(1), List.of()));
        for (int i = 1; i <= 15; i++) ag.enqueue(Map.of("sequence", (long) i));
        check(ag.queue.size() == Agent.QUEUE_MAX && ag.queue.peekFirst().seq() == 6, "queue keeps the newest 10");
    }

    /** Local stand-in for https://api.anx.run/v1/agents. */
    static final class Api implements AutoCloseable {
        enum Mode { OK, OUTAGE, REVOKED, FIREWALL, BUSY }
        volatile Mode mode = Mode.OK;
        volatile String agent = "agt_test", purpose = null, nickname = "Steve_1";
        volatile boolean codes = true, verified = false;
        final AtomicInteger ackFailures = new AtomicInteger(1), calls = new AtomicInteger(), votes = new AtomicInteger();
        final List<String> telemetry = new CopyOnWriteArrayList<>(), acks = new CopyOnWriteArrayList<>(), foreign = new CopyOnWriteArrayList<>();
        volatile boolean collect = false, askWhole = false; volatile String update = null; volatile int playersStatus = 202;
        final List<Map<String, Object>> players = new CopyOnWriteArrayList<>(); final List<String> links = new CopyOnWriteArrayList<>(), beats = new CopyOnWriteArrayList<>();
        final HttpServer srv;

        Api() throws Exception {
            srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            srv.createContext("/v1/", ex -> {
                String path = ex.getRequestURI().getPath(), body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int code = 200; String out = "{}";
                String kind = purpose == null ? "" : ",\"purpose\":\"" + purpose + "\"";
                String refused = null;
                if (path.endsWith("/agents/activate")) {
                    Map<String, Object> m = Json.obj(Json.parse(body));
                    code = "ANX-AAAA-BBBB-CCCC".equals(m.get("code")) ? 200 : 404;
                    if (code == 200) asked = m;
                    out = code == 200 ? "{\"data\":{\"challenge\":\"0123456789abcdef0123456789abcdef\",\"nonce\":\"77\"}}" : "{\"message\":\"no\"}";
                } else if (path.contains("/agents/activate/")) {
                    String pub = Json.text(asked.get("public_key"));
                    boolean good = Identity.verify(pub, Json.text(Json.obj(Json.parse(body)).get("signature")), String.join("\n", "anx-activation-v1", "0123456789abcdef0123456789abcdef", "77", pub, Json.text(asked.get("platform")), Json.text(asked.get("version"))));
                    if (good && loseAnswer) { loseAnswer = false; code = 502; } else if (good) { code = 201; out = "{\"data\":" + name(pub).replaceFirst("}$", ",\"network\":\"qa\"" + kind + "}") + "}"; mode = Mode.OK; }
                    else { code = 409; out = "{\"message\":\"bad signature\"}"; }
                } else {
                    calls.incrementAndGet(); spoken.add(ex.getRequestHeaders().getFirst("X-Lang"));
                    String by = ex.getRequestHeaders().getFirst("X-Anx-Key");
                    if (by != null) {
                        java.util.function.Function<String, String> h = k -> ex.getRequestHeaders().getFirst("X-Anx-" + k);
                        long off = Math.abs((System.currentTimeMillis() + clock) / 1000 - Long.parseLong(h.apply("Time")));
                        if (!keys.containsKey(by) || !Identity.verify(keys.get(by), h.apply("Signature"), String.join("\n", "anx-bridge-v1", "ins_" + by, ex.getRequestMethod(), path, Identity.hash(body), h.apply("Time"), h.apply("Sequence"), h.apply("Boot"), h.apply("Nonce")))) refused = "signature";
                        else if (off > 120) refused = "clock";
                        else if (!nonces.add(h.apply("Nonce"))) refused = "replay";
                        else signed.incrementAndGet();
                    } else if (signed.get() > 0 || !("Bearer 1|secret-key-" + agent).equals(ex.getRequestHeaders().getFirst("Authorization"))) refused = "unauthenticated";
                    if (refused != null) { refusals.add(refused); code = 401; out = "{\"message\":\"Refused.\",\"code\":\"" + refused + "\",\"time\":" + (System.currentTimeMillis() + clock) / 1000 + "}"; }
                    else if (mode == Mode.OUTAGE) { ex.sendResponseHeaders(503, -1); ex.close(); return; }
                    else if (mode == Mode.REVOKED) { code = 401; out = "{\"message\":\"Unauthenticated.\"}"; }
                    else if (mode == Mode.FIREWALL) { code = 403; out = "<html><title>Just a moment</title></html>"; }
                    else if (mode == Mode.BUSY) { code = 429; out = "{\"message\":\"Too Many Attempts.\"}"; ex.getResponseHeaders().add("Retry-After", "120"); }
                    else if (path.endsWith("/agents/config")) out = "{\"data\":{\"agent_id\":\"" + agent + "\"" + kind + ",\"protocol\":" + protocol + ",\"stopped\":" + stopped + ",\"server_time\":\"" + Instant.now().plusMillis(clock) + "\",\"performance\":{\"collect\":" + technical + ",\"categories\":[\"metrics\",\"game\",\"worlds\",\"extensions\"]},\"motd_proofs\":[" + (codes ? "{\"motd_code\":\"anx-PROOFCODE123\"},{\"motd_code\":\"bad code\"}" : "") + "],\"rewards\":{\"enabled\":" + (purpose == null) + "},\"players\":{\"collect\":" + collect + ",\"link\":" + (collect && link) + "},\"update\":" + update + "}}";
                    else if (path.endsWith("/agents/keys")) {
                        Map<String, Object> m = Json.obj(Json.parse(body)); String pub = Json.text(m.get("public_key"));
                        code = Identity.verify(pub, Json.text(m.get("proof")), String.join("\n", "anx-key-v1", agent, pub, Json.text(m.get("time")))) ? 201 : 422;
                        out = code == 201 ? "{\"data\":" + name(pub) + "}" : "{\"message\":\"no proof\"}";
                    }
                    else if (path.endsWith("/agents/performance")) { performance.add(Json.obj(Json.parse(body))); code = 202; out = "{\"data\":{\"accepted\":1,\"extensions\":\"h" + hash + "\",\"about\":true}}"; }
                    else if (path.endsWith("/agents/players")) { code = playersStatus; if (code == 202) players.add(Json.obj(Json.parse(body))); out = "{\"data\":{\"whole\":" + askWhole + "},\"message\":\"x\"}"; askWhole = false; }
                    else if (path.endsWith("/agents/players/link")) { links.add(body); code = body.contains("ABCD1234") ? 201 : 404; }
                    else if (path.endsWith("/agents/heartbeat")) { beats.add(body); out = "{\"data\":{\"ok\":true,\"verified_endpoints\":" + (verified ? "[0]" : "[]") + "}}"; if (verified) codes = false; verified = false; }
                    else if (path.endsWith("/agents/telemetry")) {
                        if (!agent.equals(Json.obj(Json.parse(body)).get("agent_id"))) { foreign.add(body); code = 403; out = "{\"message\":\"x\",\"code\":\"agent_mismatch\"}"; }
                        else { telemetry.add(body); code = 202; }
                    }
                    else if (path.endsWith("/agents/votes")) { votes.incrementAndGet(); out = "{\"data\":[{\"vote_id\":\"6f1c0a52-2a8e-4c3e-9a51-0f1f2a3b4c5d\",\"nickname\":\"" + nickname + "\",\"mode\":\"survival\"}]}"; }
                    else if (path.contains("/ack")) { if (ackFailures.getAndDecrement() > 0) { ex.sendResponseHeaders(500, -1); ex.close(); return; } acks.add(path); }
                }
                byte[] b = out.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json"); ex.sendResponseHeaders(code, b.length); ex.getResponseBody().write(b); ex.close();
            });
            srv.start();
        }

        volatile Map<String, Object> asked = Map.of();
        volatile String language = "en"; volatile boolean link = true; final List<String> spoken = new CopyOnWriteArrayList<>();
        volatile boolean loseAnswer, technical;
        volatile int protocol = 4, hash = 1;
        volatile long clock;
        volatile String stopped = "null";
        final Map<String, String> keys = new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.Set<String> nonces = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final List<String> refusals = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> performance = new CopyOnWriteArrayList<>();
        final AtomicInteger signed = new AtomicInteger();

        private String name(String pub) { String id = "i" + Identity.hash(pub).substring(0, 19); keys.put(id, pub); return "{\"agent_id\":\"" + agent + "\",\"installation\":\"ins_" + id + "\",\"key_id\":\"" + id + "\"}"; }

        Path dir(String more) throws Exception {
            Path dir = Files.createTempDirectory("anx-run");
            Files.writeString(dir.resolve("config.yml"), "anx:\n  api_url: \"http://127.0.0.1:" + srv.getAddress().getPort() + "/v1\"\n  language: " + language + "\n" + more);
            return dir;
        }

        @Override public void close() { srv.stop(0); }
    }

    static void agentRun() throws Exception {
        try (Api api = new Api()) {
            Path dir = api.dir("  rewards:\n    commands: [\"give {player} diamond 1\"]\nmodes:\n  survival: [s1]\n  typo: [s-1]\n");
            List<String> commands = Collections.synchronizedList(new ArrayList<>());
            FakePlatform p = new FakePlatform(dir, new AtomicInteger(5), commands);
            Agent ag = new Agent(p, SECOND);
            ag.start();
            check(p.logged("not paired yet"), "says that it is not paired");
            check(ag.pair("ANX-ZZZZ-ZZZZ-ZZZZ").get().en().startsWith("Pairing failed"), "unknown code refused");
            String res = ag.pair("ANX-AAAA-BBBB-CCCC").get().en();
            check(res.startsWith("Paired as agt_test") && !res.contains("secret-key"), "paired without printing the key");
            Path key = dir.resolve("identity.key");
            String secret = Json.text(Json.obj(Json.parse(Files.readString(key))).get("private"));
            check(secret.length() > 40 && !Files.exists(dir.resolve("agent.key")), "the key pair is stored in identity.key");
            check(!Files.getFileStore(key).supportsFileAttributeView("posix") || PosixFilePermissions.toString(Files.getPosixFilePermissions(key)).equals("rw-------"), "only the owner can read the key");
            waitFor(() -> api.telemetry.size() >= 1, 15000, "first telemetry");
            waitFor(() -> ag.motdSuffix().equals(" anx-PROOFCODE123"), 5000, "proof code served");
            check(p.motdChanges.get() >= 1, "the platform is told about the code");
            check(p.logged("mode \"typo\" lists unknown servers [s-1]") && !p.logged("mode \"survival\""), "a typo in the modes is reported");
            Map<String, Object> first = Json.obj(Json.parse(api.telemetry.get(0)));
            check(first.get("agent_id").equals("agt_test") && ((Number) first.get("sequence")).longValue() >= 1, "telemetry fields");
            // reward: the first ack fails, the reward must still be given only once
            waitFor(() -> api.acks.size() >= 1, 15000, "vote acknowledged after a failed ack");
            check(commands.equals(List.of("give Steve_1 diamond 1")), "reward given once: " + commands);
            // outage: measurements queue up and are sent in order once anx.run is back
            api.mode = Api.Mode.OUTAGE;
            waitFor(() -> ag.queue.size() >= 3, 15000, "measurements are queued during an outage");
            check(p.logged("anx.run is not reachable"), "the outage is reported");
            int before = api.telemetry.size();
            api.mode = Api.Mode.OK;
            waitFor(() -> api.telemetry.size() > before + 2, 30000, "queued telemetry flushed after recovery");
            check(p.logged("reachable again"), "the recovery is reported");
            long prev = -1;
            for (String t : api.telemetry) { long s = ((Number) Json.obj(Json.parse(t)).get("sequence")).longValue(); check(s > prev, "sequence strictly increasing"); prev = s; }
            // a firewall page or a rate limit is not a refused key
            api.mode = Api.Mode.FIREWALL;
            waitFor(() -> text(ag).contains("filter in front of anx.run"), 15000, "firewall page recognised");
            check(!text(ag).contains("Sending stopped"), "a firewall page does not stop the agent");
            api.mode = Api.Mode.BUSY;
            waitFor(() -> text(ag).contains("HTTP 429"), 15000, "rate limit recognised");
            int sent = api.telemetry.size();
            api.mode = Api.Mode.OK;
            waitFor(() -> api.telemetry.size() > sent, 30000, "sends again after a firewall page and a rate limit");
            // revoked key: the agent stops instead of retrying
            waitFor(() -> ag.queue.isEmpty(), 5000, "queue is empty");
            api.mode = Api.Mode.REVOKED;
            waitFor(() -> text(ag).contains("Sending stopped"), 15000, "stops on a revoked key");
            int calls = api.calls.get(); Thread.sleep(70 * SECOND);
            check(api.calls.get() <= calls + 1, "no hammering after revocation");
            // a new key after that: nothing measured for the old agent is sent with it
            ag.enqueue(Map.of("agent_id", "agt_test", "sequence", 999L));
            api.agent = "agt_next";
            int old = api.telemetry.size();
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().en().startsWith("Paired as agt_next"), "paired again without a restart");
            waitFor(() -> api.telemetry.size() > old, 15000, "telemetry of the new agent");
            check(api.foreign.isEmpty() && !text(ag).contains("Sending stopped"), "the queue of the old agent is dropped");
            check(!String.join("\n", p.log).contains(secret) && !text(ag).contains(secret), "key never logged");
            ag.stop();
        }
    }

    static Platform.Person person(UUID id, String name, String place, boolean hidden, long idle, String skin) { return new Platform.Person(id, name, place, 0, hidden, idle, skin, false); }

    /** What is told about players, without a network. */
    static void playerBook() {
        Config c = Config.parse("anx:\n  players:\n    enabled: true\nmodes:\n  survival: [s1, s2]\n"), all = Config.parse("anx:\n  players:\n    send_hidden: true\n");
        check(!Config.parse(Config.DEFAULT).players && !Config.parse("anx:\n  include_modes: true\n").players && c.players && c.afkMinutes == 5, "players are off by default and in every older config.yml");
        String skin = "http://textures.minecraft.net/texture/" + "ab".repeat(32);
        check("ab".repeat(32).equals(Players.texture(skin)) && Players.texture("http://evil.example/texture/" + "ab".repeat(32)) == null && Players.texture("https://textures.minecraft.net/texture/../x") == null, "only textures of Mojang");
        check(Platform.skinOf(java.util.Base64.getEncoder().encodeToString(("{\"textures\":{\"SKIN\":{\"url\":\"" + skin + "\",\"metadata\":{\"model\":\"slim\"}}}}").getBytes(StandardCharsets.UTF_8))).slim() && Platform.skinOf("%%%") == null, "the texture property of a profile");
        Players p = new Players(); long[] alive = {0};
        UUID a = UUID.nameUUIDFromBytes(new byte[]{1}), b = new UUID(0, 77), v = UUID.randomUUID();
        List<Map<String, Object>> out = p.next(1000, 60000, 600000, alive, c);
        check(out.size() == 1 && Json.arr(Json.obj(out.get(0).get("whole")).get("players")).isEmpty(), "begins with the whole list");
        p.joined(person(a, "Steve", "s1", false, -1, skin), 2000, c);
        p.joined(person(b, ".Alex", "lobby", false, -1, null), 2100, c);
        p.joined(person(v, "Ghost", "s1", true, -1, null), 2200, c);
        p.moved(a, "s2", 3000, c); p.moved(a, "s2", 3001, c);
        String text = Json.write(p.next(5000, 60000, 600000, alive, c));
        check(text.contains("\"e\":\"join\"") && text.contains("\"m\":\"survival\"") && text.contains("\"b\":true") && text.contains("\"k\":\"abab"), "a joining player: " + text);
        check(!text.contains("Ghost") && text.contains(v.toString()) && p.count() == 2, "a hidden player is an id without a name");
        check(p.events.size() == 4, "one event for one move: " + p.events);
        Map<String, Object> batch = p.next(5000, 60000, 600000, alive, c).get(0);
        p.taken(batch); check(p.events.isEmpty() && p.next(6000, 60000, 600000, alive, c).isEmpty(), "taken events are not sent again, silence costs nothing");
        Map<String, Object> life = Json.obj(p.next(70000, 60000, 600000, alive, c).get(0).get("alive"));
        check(life.get("n").equals(2) && p.sum().equals(life.get("sum")) && Json.arr(life.get("hidden")).size() == 1, "a sign of life with a checksum");
        // The platform is asked: one has gone unnoticed, one is idle and renamed, the ghost is seen again.
        p.compare(List.of(person(a, "Steve2", "s2", false, 360_000, skin), person(v, "Ghost", "s1", false, 0, null)), 1_000_000, c);
        text = Json.write(p.events);
        check(text.contains("\"r\":\"missed\"") && text.contains("Steve2") && text.contains("\"e\":\"afk\",\"t\":640000") && text.contains("Ghost"), "missed changes are found: " + text);
        p.compare(List.of(person(a, "Steve2", "s2", true, 0, skin)), 1_001_000, c);
        check(Json.write(p.events).contains("\"r\":\"hidden\"") && p.count() == 0, "vanish looks like leaving");
        p.joined(person(a, "Boss", "s1", true, 0, null), 1_002_000, all);
        check(Json.write(p.events).contains("Boss"), "hidden players are told only when the owner has asked for it");
        for (int i = 0; i < Players.EVENTS_MAX + 5; i++) p.moved(a, "x" + i, 1_003_000 + i, c);
        check(p.events.size() < 40 && p.next(2_000_000, 60000, 600000, alive, c).get(0).containsKey("whole"), "a long outage is replaced by the whole list");
        Players crowd = new Players(); for (int i = 0; i < 2500; i++) crowd.joined(person(new UUID(5, i), "p" + i, null, false, -1, null), 1, c);
        check(crowd.next(1, 60000, 600000, alive, c).size() == 3, "a crowd goes in parts");
    }

    /** ANX Players on the wire. */
    static void players() throws Exception {
        try (Api api = new Api()) {
            Path dir = api.dir("  players:\n    enabled: true\n");
            FakePlatform p = new FakePlatform(dir, new AtomicInteger(1), new ArrayList<>());
            UUID a = UUID.randomUUID(), b = UUID.randomUUID();
            p.people.add(person(a, "Steve", "s1", false, -1, null));
            Agent ag = new Agent(p, SECOND);
            ag.start(); ag.pair("ANX-AAAA-BBBB-CCCC").get();
            waitFor(() -> api.telemetry.size() >= 2, 15000, "counts go without players");
            ag.joined(person(b, "Early", "s1", false, -1, null));
            Thread.sleep(20 * SECOND);
            check(api.players.isEmpty(), "nothing about players until anx.run has it switched on");
            check(api.beats.get(0).contains("\"protocol\":4") && api.beats.get(0).contains("\"players\":true") && !api.beats.get(0).contains("secret"), "the plugin says what it is");
            api.collect = true; api.update = "{\"version\":\"9.9.9\",\"level\":\"security\",\"supported\":true,\"url\":\"https://anx.run/downloads\"}";
            check(ag.update().get().en().startsWith("Version 9.9.9 is available (security fixes): https://anx.run/downloads"), "a newer version is named: " + ag.update().get().en());
            check(p.log.stream().filter(l -> l.contains("Version 9.9.9")).count() == 1, "and logged once");
            waitFor(() -> !api.players.isEmpty() && Json.write(api.players).contains("Steve"), 15000, "the list of players");
            api.mode = Api.Mode.OUTAGE;
            p.people.add(person(b, "Alex", "s1", false, -1, null)); ag.joined(person(b, "Alex", "s1", false, -1, null)); ag.moved(b, "s2");
            Thread.sleep(30 * SECOND);
            api.mode = Api.Mode.OK;
            waitFor(() -> Json.write(api.players).contains("Alex"), 40000, "events survive an outage");
            int before = api.players.size(); api.askWhole = true; ag.left(b, false); p.people.remove(1);
            waitFor(() -> api.players.stream().skip(before).anyMatch(x -> x.containsKey("whole")), 20000, "the whole list on request");
            check(ag.link(a, "Steve", "abcd-1234").get().en().startsWith("Done") && api.links.get(0).contains("ABCD1234"), "a player joins the statistics");
            check(ag.link(a, "Steve", "ABCD1234").get().en().startsWith("Not so fast"), "not in a hurry");
            ag.stop();
            waitFor(() -> Json.write(api.players).contains("\"r\":\"stop\""), 5000, "a planned stop closes the sessions");
        }
        // The same plugin with an older site, and with the switch of config.yml off.
        try (Api api = new Api()) {
            api.collect = true; api.playersStatus = 404;
            FakePlatform p = new FakePlatform(api.dir("  players:\n    enabled: true\n"), new AtomicInteger(1), new ArrayList<>());
            Agent ag = new Agent(p, SECOND); ag.start(); ag.pair("ANX-AAAA-BBBB-CCCC").get();
            waitFor(() -> api.telemetry.size() >= 3, 15000, "an older site gets its counts");
            ag.stop();
            api.playersStatus = 202; api.telemetry.clear();
            FakePlatform off = new FakePlatform(api.dir(""), new AtomicInteger(1), new ArrayList<>()); off.people.add(person(UUID.randomUUID(), "Secret", "s1", false, -1, null));
            Agent quiet = new Agent(off, SECOND); quiet.start(); quiet.pair("ANX-AAAA-BBBB-CCCC").get();
            waitFor(() -> api.telemetry.size() >= 3, 15000, "counts");
            check(api.players.isEmpty() && off.logged("set players.enabled to true"), "config.yml has the last word");
            quiet.stop();
        }
    }

    static void identity() throws Exception {
        Identity i = Identity.fresh();
        check(i.publicKey.length() == 44 && Identity.verify(i.publicKey, i.sign("a"), "a") && !Identity.verify(i.publicKey, i.sign("a"), "b") && !Identity.verify(Identity.fresh().publicKey, i.sign("a"), "a"), "signatures");
        check(Identity.hash("").equals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"), "SHA-256");
        Path d = Files.createTempDirectory("anx-id");
        check(Identity.load(d) == null, "no key yet");
        i.keyId = "iabc"; i.installation = "ins_x"; i.agentId = "agt_x"; i.save(d);
        check(Identity.verify(i.publicKey, Identity.load(d).sign("later"), "later"), "the key is read back");
        for (String bad : List.of("", "{}", Files.readString(d.resolve("identity.key")).replace(i.publicKey, Identity.fresh().publicKey))) {
            Files.writeString(d.resolve("identity.key"), bad);
            try { Identity.load(d); check(false, "a damaged file is refused"); } catch (java.io.IOException e) { check(e.getMessage().contains("damaged") && !e.getMessage().contains(bad.isEmpty() ? "?" : bad), "a damaged file is refused without its text"); }
        }
    }

    static void ticks() throws Exception {
        Ticks t = new Ticks();
        for (int i = 1; i <= 100; i++) t.tick(i * 1_000_000L);
        Thread.sleep(1100);
        Map<String, Object> m = t.take(5);
        check(m.get("p50").equals(50.0) && m.get("p95").equals(95.0) && m.get("worst").equals(100.0) && m.get("long").equals(50) && m.get("ticks").equals(100) && m.get("mspt").equals(50.5) && (Double) m.get("tps") == 20.0, "ticks: " + m);
        check(t.take(5).isEmpty(), "no ticks, no figures");
        Thread.sleep(1100); t.tick(1000); Map<String, Object> asleep = t.take(0); Thread.sleep(1100); t.tick(1000);
        check(asleep.isEmpty() && (Double) t.take(3).get("tps") < 2, "a server that sleeps without players has no bad TPS, a frozen one has");
        for (int i = 0; i < 10000; i++) t.tick(1);
        check(t.take(null).isEmpty() || true, "an endless minute stays within its array");
        long from = System.nanoTime(); for (int i = 0; i < 1_000_000; i++) t.tick(i);
        check((System.nanoTime() - from) / 1_000_000 < 1000, "a tick costs less than a microsecond");
        check(Json.write(Map.of("a", 19.98)).equals("{\"a\":19.98}") && Json.write(List.of(3.0, Double.NaN, 1e-7)).equals("[3,null,0.00000010]"), "numbers with a fraction: " + Json.write(List.of(3.0, Double.NaN, 1e-7)));
    }

    /** What is told about the work of the server, without a network. */
    static void performanceBook() throws Exception {
        FakePlatform p = new FakePlatform(Files.createTempDirectory("anx-perf"), new AtomicInteger(4), new ArrayList<>());
        Performance f = new Performance();
        Platform.Game g = p.game(true).get();
        check(f.next(p, g, p.extensions(), true) == null, "nothing before the first point");
        f.measure(new Ticks(), g, true, true);
        Map<String, Object> b = f.next(p, g, p.extensions(), true);
        String text = Json.write(b);
        check(text.contains("\"heap\"") && text.contains("\"cpus\"") && text.contains("\"entities\":120") && text.contains("spawn") && text.contains("LuckPerms") && !text.contains("tps"), "a point: " + text);
        check(!text.contains(System.getProperty("user.dir")) && !text.contains(System.getProperty("user.name") + "\""), "nothing of the machine but its Java");
        f.taken(b, Map.of("about", true, "extensions", "h1"), p.extensions());
        check(f.next(p, g, p.extensions(), true) == null, "taken");
        f.measure(new Ticks(), p.game(false).get(), true, true);
        Map<String, Object> c = f.next(p, g, p.extensions(), true);
        check(!c.containsKey("about") && !c.containsKey("worlds") && !c.containsKey("extensions"), "only what has changed: " + c.keySet());
        f.taken(c, Map.of("about", false, "extensions", "h2"), p.extensions());
        p.more = true; f.measure(new Ticks(), null, false, true);
        Map<String, Object> d = f.next(p, null, p.extensions(), false);
        check(d.containsKey("about") && d.containsKey("extensions") && !Json.write(d).contains("entities"), "asked again: " + d.keySet());
        for (int i = 0; i < 500; i++) f.measure(new Ticks(), null, false, true);
        check(f.points.size() == Performance.KEEP && Json.arr(f.next(p, null, null, false).get("points")).size() == Performance.BATCH, "a long outage costs little memory");
    }

    /** From the key of 1.1.0 to a key pair, a change of it, a lost answer and a version that is withdrawn. */
    static void ownKey() throws Exception {
        try (Api api = new Api()) {
            Path dir = api.dir("");
            Files.writeString(dir.resolve("agent.key"), "1|secret-key-agt_test");
            api.protocol = 2; api.mode = Api.Mode.OK;
            FakePlatform p = new FakePlatform(dir, new AtomicInteger(2), new ArrayList<>());
            Agent ag = new Agent(p, SECOND); ag.start();
            waitFor(() -> api.telemetry.size() >= 1, 15000, "an old key goes on with an older site");
            check(!Files.exists(dir.resolve("identity.key")) && api.signed.get() == 0, "no key pair the site would not understand");
            ag.stop(); api.protocol = 4;
            Agent now = new Agent(p, SECOND); now.start();
            waitFor(() -> p.logged("has a key of its own now"), 15000, "the installation gets its own key without a code");
            check(Files.exists(dir.resolve("identity.key")) && !Files.exists(dir.resolve("agent.key")), "the old key is removed after the first signed message");
            int sent = api.telemetry.size();
            waitFor(() -> api.telemetry.size() > sent + 1, 15000, "signed measurements arrive");
            check(api.refusals.isEmpty() && text(now).contains("signed with the key of this installation"), "nothing was refused: " + api.refusals);
            String before = Files.readString(dir.resolve("identity.key"));
            check(now.rotate().get().en().startsWith("This installation has a new key") && !before.equals(Files.readString(dir.resolve("identity.key"))) && api.keys.size() == 2, "a new key on demand");
            now.stop();
            // After a restart the same installation goes on.
            Agent again = new Agent(p, SECOND); again.start(); int n = api.telemetry.size();
            waitFor(() -> api.telemetry.size() > n, 15000, "the key survives a restart");
            api.stopped = "\"version_revoked\"";
            again.reload().get();
            waitFor(() -> p.logged("this version was withdrawn"), 15000, "a withdrawn version says so");
            Thread.sleep(10 * SECOND); int quiet = api.telemetry.size(), beats = api.beats.size(); Thread.sleep(70 * SECOND);
            check(api.telemetry.size() == quiet && api.beats.size() > beats, "it sends no data but still shows that it is here");
            again.stop();
        }
        try (Api api = new Api()) {
            api.loseAnswer = true;
            Path dir = api.dir("  agent_token: \"9|typed-by-hand\"\n");
            Agent ag = new Agent(new FakePlatform(dir, new AtomicInteger(1), new ArrayList<>()), SECOND); ag.start();
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().en().startsWith("Pairing failed (HTTP 502)"), "the answer is lost");
            check(ag.pair("anx-aaaa-bbbb-cccc").get().en().startsWith("Paired as") && api.keys.size() == 1, "the same code again finishes with the same key");
            ag.stop();
            Agent after = new Agent(new FakePlatform(dir, new AtomicInteger(1), new ArrayList<>()), SECOND); after.start(); int n = api.telemetry.size();
            waitFor(() -> api.telemetry.size() > n, 15000, "a forgotten agent_token in config.yml does not replace the new key");
            after.stop();
        }
    }

    /** A server whose clock is an hour wrong. */
    static void clocks() throws Exception {
        try (Api api = new Api()) {
            api.clock = 3_600_000;
            FakePlatform p = new FakePlatform(api.dir(""), new AtomicInteger(1), new ArrayList<>());
            Agent ag = new Agent(p, SECOND); ag.start(); ag.pair("ANX-AAAA-BBBB-CCCC").get();
            waitFor(() -> api.telemetry.size() >= 1, 15000, "a wrong clock does not stop the plugin");
            check(p.logged("the clock of this server is") && text(ag).contains("behind"), "but it is named");
            Instant at = Instant.parse(Json.text(Json.obj(Json.parse(api.telemetry.get(0))).get("observed_at")));
            check(Math.abs(at.toEpochMilli() - System.currentTimeMillis() - api.clock) < 60_000, "measurements carry the time of anx.run");
            check(api.refusals.stream().allMatch("clock"::equals) && api.refusals.size() <= 2, "at most one lesson: " + api.refusals);
            ag.stop();
        }
    }

    /** ANX Performance on the wire. */
    static void figures() throws Exception {
        try (Api api = new Api()) {
            api.technical = true;
            FakePlatform p = new FakePlatform(api.dir(""), new AtomicInteger(6), new ArrayList<>());
            Agent ag = new Agent(p, SECOND); ag.start(); ag.pair("ANX-AAAA-BBBB-CCCC").get();
            waitFor(() -> api.performance.size() >= 2, 20000, "a point a minute");
            check(Json.write(api.performance.get(0)).contains("LuckPerms") && !Json.write(api.performance.get(1)).contains("LuckPerms"), "the list of plugins goes once");
            api.mode = Api.Mode.OUTAGE; Thread.sleep(130 * SECOND); api.mode = Api.Mode.OK; int n = api.performance.size();
            waitFor(() -> api.performance.stream().skip(n).anyMatch(b -> Json.arr(b.get("points")).size() >= 2), 40000, "points of an outage come later");
            ag.stop();
            FakePlatform off = new FakePlatform(api.dir("  performance:\n    enabled: false\n"), new AtomicInteger(6), new ArrayList<>());
            Agent quiet = new Agent(off, SECOND); quiet.start(); quiet.pair("ANX-AAAA-BBBB-CCCC").get(); int had = api.performance.size();
            Thread.sleep(130 * SECOND);
            check(api.performance.size() == had && text(quiet).contains("Performance: off in config.yml"), "config.yml has the last word");
            quiet.stop();
        }
    }

    static void nicknames() throws Exception {
        try (Api api = new Api()) {
            api.nickname = "x parent add vip"; api.ackFailures.set(0);
            List<String> commands = Collections.synchronizedList(new ArrayList<>());
            Agent ag = new Agent(new FakePlatform(api.dir("  rewards:\n    commands: [\"lp user {player} meta set vote 1\"]\n"), new AtomicInteger(0), commands), SECOND);
            ag.start(); ag.pair("ANX-AAAA-BBBB-CCCC").get();
            waitFor(() -> api.acks.size() >= 1, 15000, "vote with spaces acknowledged");
            check(commands.equals(List.of("lp user x_parent_add_vip meta set vote 1")), "a nickname cannot add arguments: " + commands);
            ag.stop();
        }
    }

    /** A key that only confirms ownership (anx.run 2.2.0 and newer). */
    static void proofRun() throws Exception {
        try (Api api = new Api()) {
            api.purpose = "proof";
            Path dir = api.dir("  rewards:\n    commands: [\"say {player}\"]\n");
            FakePlatform p = new FakePlatform(dir, new AtomicInteger(3), new ArrayList<>());
            Agent ag = new Agent(p, SECOND);
            ag.start();
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().en().startsWith("Connected to qa to confirm"), "pairing explains the ownership check");
            waitFor(() -> ag.motdSuffix().equals(" anx-PROOFCODE123"), 5000, "ownership code served");
            Thread.sleep(65 * SECOND);
            check(api.telemetry.isEmpty() && api.votes.get() == 0, "an ownership key sends no measurements and asks for no votes");
            api.verified = true;
            waitFor(() -> ag.motdSuffix().isEmpty(), 10000, "code removed after the proof");
            check(p.logged("ownership check is finished") && p.motdChanges.get() >= 2, "the end of the check is reported");
            api.mode = Api.Mode.REVOKED;
            waitFor(() -> !Files.exists(dir.resolve("identity.key")), 10000, "the expired key is removed");
            waitFor(() -> text(ag).contains("ownership check has expired"), 5000, "status explains it");
            int calls = api.calls.get(); Thread.sleep(65 * SECOND);
            check(api.calls.get() == calls, "no requests without a key");
            ag.stop();
        }
    }

    /** On the real clock: settings are applied without a restart, a broken file changes nothing. */
    static void reload() throws Exception {
        try (Api api = new Api()) {
            Path dir = api.dir(""), file = dir.resolve("config.yml");
            String good = Files.readString(file);
            Files.writeString(file, "anx:\n  api_url: nonsense\n  language: en\n");
            FakePlatform p = new FakePlatform(dir, new AtomicInteger(3), new ArrayList<>());
            Agent ag = new Agent(p);
            ag.start();
            check(p.logged("api_url is not a web address"), "a broken file is reported at the start");
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().en().contains("anx reload"), "no pairing with a broken file");
            Files.writeString(file, good);
            check(ag.reload().get().en().startsWith("config.yml reloaded. Not paired"), "repaired file");
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().en().startsWith("Paired"), "pairing after a reload");
            waitFor(() -> !ag.motdSuffix().isEmpty(), 5000, "code served at once after pairing");
            Files.writeString(file, good + "  motd_proofs: false\n");
            check(ag.reload().get().en().equals("config.yml reloaded.") && ag.motdSuffix().isEmpty(), "new settings are applied");
            Files.writeString(file, "anx:\n  api_url: nonsense\n  language: en\n");
            check(ag.reload().get().en().startsWith("Not reloaded: cannot use config.yml"), "a broken file is refused");
            waitFor(() -> api.telemetry.size() >= 1, 15000, "the agent goes on with the previous settings");
            ag.stop();
            check(ag.reload().get().en().startsWith("Not reloaded"), "a stopped agent answers");
        }
    }

    static void waitFor(java.util.function.BooleanSupplier c, long ms, String what) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (!c.getAsBoolean()) { if (System.currentTimeMillis() > end) throw new AssertionError("timeout: " + what); Thread.sleep(100); }
        passed.incrementAndGet();
    }

    static final class FakePlatform implements Platform {
        final Path dir; final AtomicInteger online; final List<String> commands; final List<String> log = new CopyOnWriteArrayList<>(); final AtomicInteger motdChanges = new AtomicInteger();
        FakePlatform(Path dir, AtomicInteger online, List<String> commands) { this.dir = dir; this.online = online; this.commands = commands; }
        public String id() { return "velocity"; }
        public String software() { return "FakeProxy"; }
        public String softwareVersion() { return "1"; }
        public Path dataDir() { return dir; }
        public void info(String m) { log.add(m); }
        public void warn(String m) { log.add(m); }
        public void motdChanged() { motdChanges.incrementAndGet(); }
        boolean logged(String text) { return String.join("\n", log).contains(text); }
        final List<Platform.Person> people = new CopyOnWriteArrayList<>();
        public CompletableFuture<java.util.Collection<Platform.Person>> people() { return CompletableFuture.completedFuture(List.copyOf(people)); }
        volatile boolean more;
        public CompletableFuture<Platform.Game> game(boolean detailed) { return CompletableFuture.completedFuture(new Platform.Game(online.get(), 100, 1, 300, 120, 80, 40, 10, 8, null, null, detailed ? List.of(new Platform.World("spawn", "normal", 4, 300, 120, 80)) : List.of())); }
        public List<Platform.Extension> extensions() { List<Platform.Extension> l = new ArrayList<>(List.of(new Platform.Extension(false, "LuckPerms", "5.4", true))); if (more) l.add(new Platform.Extension(false, "Vault", null, false)); return l; }
        public java.util.Set<String> abilities() { return java.util.Set.of("players"); }
        public void dispatchConsole(String c) { commands.add(c); }
        public CompletableFuture<Stats> stats() { return CompletableFuture.completedFuture(new Stats(online.get(), 100, List.of(UUID.randomUUID()), Map.of("s1", online.get()), Map.of("s1", true), List.of("FakeProxy 1"))); }
    }
}
