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
        json(); config(); singleServer(); telemetry(); queue(); commands();
        // the agent runs mostly wait for the clock and use separate servers and folders
        ExecutorService runs = Executors.newFixedThreadPool(4);
        List<Callable<Void>> parts = List.of(() -> { agentRun(); return null; }, () -> { nicknames(); return null; }, () -> { proofRun(); return null; }, () -> { reload(); return null; });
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
    }

    static void commands() {
        check(Commands.complete(new String[0]).equals(List.of("status", "pair", "reload")) && Commands.complete(new String[]{"RE"}).equals(List.of("reload")) && Commands.complete(new String[]{"pair", ""}).isEmpty(), "completion");
        List<String> out = new ArrayList<>();
        Commands.run(null, new String[]{"pair", "123"}, out::add); Commands.run(null, new String[]{"what"}, out::add);
        check(out.size() == 2 && out.get(0).startsWith("Expected a code") && out.get(1).startsWith("Usage"), "wrong arguments are explained");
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
        final HttpServer srv;

        Api() throws Exception {
            srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            srv.createContext("/v1/", ex -> {
                String path = ex.getRequestURI().getPath(), body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int code = 200; String out = "{}";
                String kind = purpose == null ? "" : ",\"purpose\":\"" + purpose + "\"";
                if (path.endsWith("/agents/pair")) {
                    code = Json.obj(Json.parse(body)).get("code").equals("ANX-AAAA-BBBB-CCCC") ? 201 : 404;
                    out = code == 201 ? "{\"data\":{\"agent_id\":\"" + agent + "\",\"token\":\"1|secret-key-" + agent + "\",\"network\":\"qa\"" + kind + "}}" : "{\"message\":\"no\"}";
                    if (code == 201) mode = Mode.OK;
                } else {
                    calls.incrementAndGet();
                    if (!("Bearer 1|secret-key-" + agent).equals(ex.getRequestHeaders().getFirst("Authorization"))) { code = 401; out = "{\"message\":\"Unauthenticated.\"}"; }
                    else if (mode == Mode.OUTAGE) { ex.sendResponseHeaders(503, -1); ex.close(); return; }
                    else if (mode == Mode.REVOKED) { code = 401; out = "{\"message\":\"Unauthenticated.\"}"; }
                    else if (mode == Mode.FIREWALL) { code = 403; out = "<html><title>Just a moment</title></html>"; }
                    else if (mode == Mode.BUSY) { code = 429; out = "{\"message\":\"Too Many Attempts.\"}"; ex.getResponseHeaders().add("Retry-After", "120"); }
                    else if (path.endsWith("/agents/config")) out = "{\"data\":{\"agent_id\":\"" + agent + "\"" + kind + ",\"motd_proofs\":[" + (codes ? "{\"motd_code\":\"anx-PROOFCODE123\"},{\"motd_code\":\"bad code\"}" : "") + "],\"rewards\":{\"enabled\":" + (purpose == null) + "}}}";
                    else if (path.endsWith("/agents/heartbeat")) { out = "{\"data\":{\"ok\":true,\"verified_endpoints\":" + (verified ? "[0]" : "[]") + "}}"; if (verified) codes = false; verified = false; }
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

        Path dir(String more) throws Exception {
            Path dir = Files.createTempDirectory("anx-run");
            Files.writeString(dir.resolve("config.yml"), "anx:\n  api_url: \"http://127.0.0.1:" + srv.getAddress().getPort() + "/v1\"\n" + more);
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
            check(ag.pair("ANX-ZZZZ-ZZZZ-ZZZZ").get().startsWith("Pairing failed"), "unknown code refused");
            String res = ag.pair("ANX-AAAA-BBBB-CCCC").get();
            check(res.startsWith("Paired as agt_test") && !res.contains("secret-key"), "paired without printing the key");
            Path key = dir.resolve("agent.key");
            check(Files.readString(key).equals("1|secret-key-agt_test"), "key stored in agent.key");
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
            waitFor(() -> String.join("\n", ag.status()).contains("filter in front of anx.run"), 15000, "firewall page recognised");
            check(!String.join("\n", ag.status()).contains("Sending stopped"), "a firewall page does not stop the agent");
            api.mode = Api.Mode.BUSY;
            waitFor(() -> String.join("\n", ag.status()).contains("HTTP 429"), 15000, "rate limit recognised");
            int sent = api.telemetry.size();
            api.mode = Api.Mode.OK;
            waitFor(() -> api.telemetry.size() > sent, 30000, "sends again after a firewall page and a rate limit");
            // revoked key: the agent stops instead of retrying
            waitFor(() -> ag.queue.isEmpty(), 5000, "queue is empty");
            api.mode = Api.Mode.REVOKED;
            waitFor(() -> String.join("\n", ag.status()).contains("Sending stopped"), 15000, "stops on a revoked key");
            int calls = api.calls.get(); Thread.sleep(70 * SECOND);
            check(api.calls.get() <= calls + 1, "no hammering after revocation");
            // a new key after that: nothing measured for the old agent is sent with it
            ag.enqueue(Map.of("agent_id", "agt_test", "sequence", 999L));
            api.agent = "agt_next";
            int old = api.telemetry.size();
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().startsWith("Paired as agt_next"), "paired again without a restart");
            waitFor(() -> api.telemetry.size() > old, 15000, "telemetry of the new agent");
            check(api.foreign.isEmpty() && !String.join("\n", ag.status()).contains("Sending stopped"), "the queue of the old agent is dropped");
            check(!String.join("\n", p.log).contains("secret-key"), "key never logged");
            ag.stop();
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
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().startsWith("Connected to qa to confirm"), "pairing explains the ownership check");
            waitFor(() -> ag.motdSuffix().equals(" anx-PROOFCODE123"), 5000, "ownership code served");
            Thread.sleep(65 * SECOND);
            check(api.telemetry.isEmpty() && api.votes.get() == 0, "an ownership key sends no measurements and asks for no votes");
            api.verified = true;
            waitFor(() -> ag.motdSuffix().isEmpty(), 10000, "code removed after the proof");
            check(p.logged("ownership check is finished") && p.motdChanges.get() >= 2, "the end of the check is reported");
            api.mode = Api.Mode.REVOKED;
            waitFor(() -> !Files.exists(dir.resolve("agent.key")), 10000, "the expired key is removed");
            waitFor(() -> String.join("\n", ag.status()).contains("ownership check has expired"), 5000, "status explains it");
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
            Files.writeString(file, "anx:\n  api_url: nonsense\n");
            FakePlatform p = new FakePlatform(dir, new AtomicInteger(3), new ArrayList<>());
            Agent ag = new Agent(p);
            ag.start();
            check(p.logged("api_url is not a web address"), "a broken file is reported at the start");
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().contains("anx reload"), "no pairing with a broken file");
            Files.writeString(file, good);
            check(ag.reload().get().startsWith("config.yml reloaded. Not paired"), "repaired file");
            check(ag.pair("ANX-AAAA-BBBB-CCCC").get().startsWith("Paired"), "pairing after a reload");
            waitFor(() -> !ag.motdSuffix().isEmpty(), 5000, "code served at once after pairing");
            Files.writeString(file, good + "  motd_proofs: false\n");
            check(ag.reload().get().equals("config.yml reloaded.") && ag.motdSuffix().isEmpty(), "new settings are applied");
            Files.writeString(file, "anx:\n  api_url: nonsense\n");
            check(ag.reload().get().startsWith("Not reloaded: cannot use config.yml"), "a broken file is refused");
            waitFor(() -> api.telemetry.size() >= 1, 15000, "the agent goes on with the previous settings");
            ag.stop();
            check(ag.reload().get().startsWith("Not reloaded"), "a stopped agent answers");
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
        public void dispatchConsole(String c) { commands.add(c); }
        public CompletableFuture<Stats> stats() { return CompletableFuture.completedFuture(new Stats(online.get(), 100, List.of(UUID.randomUUID()), Map.of("s1", online.get()), Map.of("s1", true), List.of("FakeProxy 1"))); }
    }
}
