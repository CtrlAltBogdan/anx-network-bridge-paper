package run.anx.bridge;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The agent. All network I/O runs on one daemon thread and the JDK HTTP client, never on a game thread.
 * Measurements are kept in a bounded queue (10 entries, at most 4 minutes old) and sent in order after an outage;
 * messages are signed with the key in identity.key, which never leaves this folder and is never written to the log.
 */
public final class Agent {
    public static final String VERSION = "1.2.0-rc.1";
    /** What is said to anx.run: 1 counts, 2 also what this plugin is, 3 also players, 4 also signatures and performance. */
    public static final int PROTOCOL = 4;
    static final int QUEUE_MAX = 10;
    static final Duration QUEUE_MAX_AGE = Duration.ofMinutes(4);

    private final Platform platform;
    private final ScheduledExecutorService exec;
    private final HttpClient http;
    private volatile Config config;
    /** The key of a version before 1.2.0 or of config.yml. It is exchanged for a key pair of this installation. */
    private volatile String token;
    private volatile Identity signer;
    /** The new key has signed nothing yet: until then the old way is kept. */
    private volatile boolean untried;
    private boolean migrationTried;
    private final AtomicLong signed = new AtomicLong();
    private final SecureRandom random = new SecureRandom();
    /** Difference to the clock of anx.run in milliseconds: a server with a wrong clock can still speak. */
    private volatile long skew;
    /** anx.run does not take data of this version any more; it is still asked whether that has changed. */
    private volatile String stopped;
    private final Ticks ticks = new Ticks();
    private final Performance performance = new Performance();
    private volatile List<Object> technical = List.of();
    private int minutes;
    private volatile String agentId;
    private final String instanceId;
    private final AtomicLong sequence = new AtomicLong();
    final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private volatile List<String> motdCodes = List.of();
    private volatile boolean rewardsEnabled;
    private volatile String disabledReason;
    /** The key only proves ownership of an address: anx.run takes no measurements with it and revokes it about a day after the proof. */
    private volatile boolean proofOnly;
    private volatile Instant lastSuccess, lastError, backoffUntil = Instant.EPOCH, lastConfig = Instant.EPOCH, watchProofsUntil = Instant.EPOCH;
    private volatile String lastErrorText = "";
    private int failures;
    private boolean modesChecked;
    private final List<ScheduledFuture<?>> jobs = new ArrayList<>();
    /** Length of one second of the schedule; the self-test runs the same agent on a faster clock. */
    private final long second;
    private final LinkedHashSet<String> rewarded = new LinkedHashSet<>();
    private final Players players = new Players();
    private volatile boolean collect, linking;
    private final long[] lastAlive = {0};
    private volatile Map<String, Object> newer;
    private String toldVersion = "";
    private final Map<UUID, Instant> linkTries = new java.util.concurrent.ConcurrentHashMap<>();

    record Pending(long seq, Instant created, Map<String, Object> body) {}

    public Agent(Platform platform) { this(platform, 1000); }

    Agent(Platform platform, long millisPerSecond) {
        this.platform = platform;
        this.second = millisPerSecond;
        this.exec = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "anx-network-bridge"); t.setDaemon(true); return t; });
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        byte[] b = new byte[6]; random.nextBytes(b);
        this.instanceId = "boot_" + HexFormat.of().formatHex(b);
    }

    /** Where the adapter of a game server writes the length of every tick. */
    public Ticks ticks() { return ticks; }

    private boolean ready() { return token != null || signer != null; }

    public void start() {
        loadRewarded();
        String problem = applyConfig();
        if (problem != null) platform.warn("ANX: " + problem);
        else if (!ready()) platform.warn("ANX: not paired yet. Create a pairing code on anx.run and run: anx pair <code>");
    }

    public void stop() {
        // A planned end: sessions close exactly now, not when anx.run notices the silence.
        if (collecting()) try { exec.submit(() -> { players.stopped(Players.now()); sendPlayers(); }).get(3, TimeUnit.SECONDS); } catch (Exception ignored) { /* it is noticed later */ }
        exec.shutdownNow(); http.shutdownNow();
    }

    /** Reads config.yml again and applies it without a restart. A key refused earlier gets another chance. */
    public CompletableFuture<String> reload() {
        try {
            return CompletableFuture.supplyAsync(() -> {
                String problem = applyConfig();
                return problem != null ? "Not reloaded: " + problem : !ready() ? "config.yml reloaded. Not paired yet: anx pair <code>" : "config.yml reloaded.";
            }, exec).exceptionally(e -> "Not reloaded: " + rootMessage(e));
        } catch (RejectedExecutionException e) { return CompletableFuture.completedFuture("Not reloaded: the plugin is stopping."); }
    }

    /** Loads config.yml and (re)starts the schedule. Returns what is wrong, or null; on a problem the previous settings stay. */
    private String applyConfig() {
        Config c;
        try { c = Config.load(platform.dataDir().resolve("config.yml"), platform.singleServer()); }
        catch (IOException | IllegalArgumentException e) { return "cannot use config.yml: " + e.getMessage() + ". Fix the file and run: anx reload"; }
        for (String w : c.warnings) platform.warn("ANX: config.yml: " + w);
        String key = readKey(c);
        Identity own = readIdentity();
        // A key typed into config.yml after this installation got its own one is a wish of the owner: it wins.
        if (own != null && c.hasConfiguredToken() && !Identity.hash(key).equals(own.replaces)) own = null;
        String was = signer != null ? signer.keyId : token, now = own != null ? own.keyId : key;
        if (now == null || !now.equals(was)) forgetAgent();
        config = c; signer = own; token = key; untried = own != null && key != null; migrationTried = false; stopped = null;
        if (own != null) { agentId = own.agentId; proofOnly = own.proof; }
        disabledReason = null; modesChecked = false;
        watchProofs();
        for (ScheduledFuture<?> j : jobs) j.cancel(false);
        jobs.clear();
        every(this::heartbeat, 3, c.heartbeatSeconds);
        every(this::telemetry, 5, c.telemetrySeconds);
        every(this::configWhenDue, 1, 60);
        every(this::rewards, 20, 30);
        every(this::comparePlayers, 4, 15);
        every(this::sendPlayers, 6, 5);
        every(this::performance, 60, 60);
        return null;
    }

    private void every(Runnable r, int delay, int period) { jobs.add(exec.scheduleWithFixedDelay(() -> guard(r), delay * second, period * second, TimeUnit.MILLISECONDS)); }

    /** Nothing of the previous agent may be sent with another key. */
    private void forgetAgent() {
        synchronized (queue) { queue.clear(); }
        collect = false; linking = false; players.clear();
        performance.clear(); technical = List.of(); stopped = null;
        agentId = null; proofOnly = false; rewardsEnabled = false; failures = 0; backoffUntil = Instant.EPOCH;
        serveCodes(List.of());
    }

    /** Text to append to the ping answer of this server or proxy while anx.run waits for a proof; empty otherwise. */
    public String motdSuffix() { List<String> c = motdCodes; return c.isEmpty() || config == null || !config.motdProofs ? "" : " " + String.join(" ", c); }

    // ---------------------------------------------------------------- pairing

    private volatile String lastCode;
    private volatile Identity lastTry;

    /**
     * Connects this server with a code of its owner. A key pair is made here and only its public half is sent; anx.run answers with a
     * riddle, and the signature under it shows that the private half is really here. Typing the same code again after a lost answer is safe.
     */
    public CompletableFuture<String> pair(String code) {
        if (config == null) return CompletableFuture.completedFuture("Pairing is not possible yet: fix config.yml and run: anx reload");
        String c = code.trim().toUpperCase(java.util.Locale.ROOT);
        Identity mine;
        try { mine = c.equals(lastCode) && lastTry != null ? lastTry : Identity.fresh(); } catch (java.security.GeneralSecurityException e) { return CompletableFuture.completedFuture("Pairing is not possible: this Java has no Ed25519 (" + e.getMessage() + ")."); }
        lastCode = c; lastTry = mine;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", c); body.put("platform", platform.id()); body.put("version", VERSION); body.put("protocol", PROTOCOL); body.put("public_key", mine.publicKey);
        return send("POST", "/agents/activate", Json.write(body), false).thenCompose(r -> {
            if (r.statusCode() != 200) return CompletableFuture.completedFuture("Pairing failed (HTTP " + r.statusCode() + "): " + message(r.body()));
            Map<String, Object> d = Json.obj(answer(r).get("data"));
            String challenge = Json.text(d.get("challenge"));
            if (challenge == null || !challenge.matches("[a-z0-9]{16,64}")) return CompletableFuture.completedFuture("Pairing failed: anx.run gave an answer this version does not understand");
            String proof = mine.sign(String.join("\n", "anx-activation-v1", challenge, String.valueOf(d.get("nonce")), mine.publicKey, platform.id(), VERSION));
            return send("POST", "/agents/activate/" + challenge, Json.write(Map.of("signature", proof)), false).thenApplyAsync(x -> paired(mine, x), exec);
        }).exceptionally(e -> "Pairing failed: " + rootMessage(e));
    }

    private String paired(Identity mine, HttpResponse<String> r) {
        if (r.statusCode() != 201) return "Pairing failed (HTTP " + r.statusCode() + "): " + message(r.body());
        Map<String, Object> d = Json.obj(answer(r).get("data"));
        mine.keyId = Json.text(d.get("key_id")); mine.installation = Json.text(d.get("installation")); mine.agentId = Json.text(d.get("agent_id")); mine.proof = "proof".equals(d.get("purpose"));
        if (mine.keyId == null || mine.installation == null) return "Pairing failed: anx.run sent no name for the key";
        mine.replaces = config.hasConfiguredToken() ? Identity.hash(config.agentToken.trim()) : null;
        forgetAgent();
        lastCode = null; lastTry = null;
        signer = mine; token = null; untried = false; agentId = mine.agentId; proofOnly = mine.proof; disabledReason = null;
        watchProofs();
        exec.execute(() -> guard(this::refreshConfig));
        try { mine.save(platform.dataDir()); Files.deleteIfExists(platform.dataDir().resolve("agent.key")); } catch (IOException e) { return "Paired, but " + Identity.FILE + " could not be written (" + e.getMessage() + "): the key will be lost at the next restart."; }
        return proofOnly
                ? "Connected to " + d.get("network") + " to confirm that you own it. Keep the server running: anx.run looks for the code in the server list by itself."
                : "Paired as " + agentId + " for " + d.get("network") + ". The key of this installation is stored in " + Identity.FILE + ".";
    }

    /** A plugin that was connected before 1.2.0 gets a key of its own without a new code. The old key works until the new one has signed something. */
    private void migrate() {
        migrationTried = true;
        try {
            Identity mine = Identity.fresh();
            HttpResponse<String> r = await(send("POST", "/agents/keys", keyBody(mine), true));
            if (r == null) { migrationTried = false; return; }
            if (r.statusCode() != 201 || !named(mine, r)) { fail("own key (" + r.statusCode() + "): " + message(r.body())); return; }
            if (config.hasConfiguredToken()) mine.replaces = Identity.hash(config.agentToken.trim());
            mine.save(platform.dataDir());
            signer = mine; untried = true;
            heartbeat();
        } catch (IOException | java.security.GeneralSecurityException e) { fail("own key: " + rootMessage(e)); }
    }

    private String keyBody(Identity mine) {
        long time = seconds();
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("public_key", mine.publicKey); b.put("time", time); b.put("version", VERSION); b.put("proof", mine.sign(String.join("\n", "anx-key-v1", agentId, mine.publicKey, String.valueOf(time))));
        return Json.write(b);
    }

    private boolean named(Identity mine, HttpResponse<String> r) {
        Map<String, Object> d = Json.obj(answer(r).get("data"));
        mine.keyId = Json.text(d.get("key_id")); mine.installation = Json.text(d.get("installation")); mine.agentId = agentId;
        return mine.keyId != null && mine.installation != null;
    }

    /** "anx rotate": a new key for this installation. The former one stops working within an hour. */
    public CompletableFuture<String> rotate() {
        if (signer == null || disabledReason != null || config == null) return CompletableFuture.completedFuture("There is no key of this installation to change. Pair it first: anx pair <code>");
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    Identity mine = Identity.fresh();
                    HttpResponse<String> r = await(send("POST", "/agents/keys", keyBody(mine), true));
                    if (r == null) return "The key was not changed: " + lastErrorText;
                    if (r.statusCode() != 201 || !named(mine, r)) return "The key was not changed (HTTP " + r.statusCode() + "): " + message(r.body());
                    mine.replaces = signer.replaces; mine.proof = signer.proof;
                    mine.save(platform.dataDir());
                    signer = mine;
                    heartbeat();
                    return "This installation has a new key. The former one stops working within an hour.";
                } catch (IOException | java.security.GeneralSecurityException e) { return "The key was not changed: " + rootMessage(e); }
            }, exec);
        } catch (RejectedExecutionException e) { return CompletableFuture.completedFuture("The plugin is stopping."); }
    }

    public List<String> status() {
        List<String> l = new ArrayList<>();
        l.add("ANX Network Bridge " + VERSION + " on " + platform.software() + " " + platform.softwareVersion());
        l.add("Agent: " + (agentId != null ? agentId : !ready() ? "not paired" : "key loaded, waiting for anx.run") + (proofOnly ? " (confirms ownership only)" : "") + "   instance " + instanceId);
        l.add("Last success: " + (lastSuccess == null ? "never" : lastSuccess) + "   queued measurements: " + queue.size());
        if (lastError != null) l.add("Last error: " + lastError + " — " + lastErrorText);
        l.add("Messages: " + (signer != null ? "signed with the key of this installation (" + signer.keyId + ")" : token != null ? "sent with an old key, not signed yet" : "nothing is sent"));
        if (disabledReason != null) l.add("Sending stopped: " + disabledReason);
        if (stopped != null) l.add("Data is not taken: " + stopped);
        if (Math.abs(skew) > 0) l.add("The clock of this server is " + Math.abs(skew / 1000) + " s " + (skew > 0 ? "behind" : "ahead of") + " anx.run. Switch on time synchronisation.");
        l.add("Players: " + (!config().players ? "off in config.yml" : !collect ? "on here, off on anx.run" : "sending, " + players.count() + " present"));
        l.add("Performance: " + (!config().performance ? "off in config.yml" : technical.isEmpty() ? "off on anx.run or not asked yet" : "sending " + technical));
        Map<String, Object> n = newer;
        if (n != null) l.add(updateLine(n));
        if (!motdCodes.isEmpty()) l.add("Serving " + motdCodes.size() + " anx.run proof code(s) in the server list" + (config.motdProofs ? "." : ": switched off by motd_proofs in config.yml."));
        return l;
    }

    // ---------------------------------------------------------------- scheduled work

    private void guard(Runnable r) { try { if (ready() && disabledReason == null) r.run(); } catch (Throwable t) { fail("internal: " + t); } }

    /** After pairing, a restart or a reload new proof codes are looked for every minute, later every five minutes. */
    private void watchProofs() { lastConfig = Instant.EPOCH; watchProofsUntil = Instant.now().plusMillis(900 * second); }

    private void configWhenDue() {
        Instant now = Instant.now();
        if (now.isBefore(backoffUntil)) return;
        if (!motdCodes.isEmpty() || now.isBefore(watchProofsUntil) || !now.isBefore(lastConfig.plusMillis(295 * second))) refreshConfig();
    }

    private void refreshConfig() {
        HttpResponse<String> r = await(send("GET", "/agents/config", null, true));
        if (r == null || !accepted(r) || r.statusCode() != 200) return;
        lastConfig = Instant.now();
        Map<String, Object> d = Json.obj(Json.obj(Json.parse(r.body())).get("data"));
        agentId = Json.text(d.get("agent_id"));
        List<String> codes = new ArrayList<>();
        for (Object p : Json.arr(d.get("motd_proofs"))) { String c = Json.text(Json.obj(p).get("motd_code")); if (c != null && c.matches("[A-Za-z0-9_-]{8,64}")) codes.add(c); }
        proofOnly = "proof".equals(d.get("purpose"));
        serveCodes(List.copyOf(codes));
        rewardsEnabled = Boolean.TRUE.equals(Json.obj(d.get("rewards")).get("enabled"));
        Map<String, Object> pl = Json.obj(d.get("players"));
        boolean on = Boolean.TRUE.equals(pl.get("collect"));
        if (on != collect) { players.clear(); collect = on; if (on && !config.players) platform.info("ANX: players are switched on on anx.run. To send them, set players.enabled to true in config.yml and run: anx reload"); }
        linking = Boolean.TRUE.equals(pl.get("link"));
        hear(d.get("update"));
        clock(Json.text(d.get("server_time")));
        Map<String, Object> pf = Json.obj(d.get("performance"));
        technical = Boolean.TRUE.equals(pf.get("collect")) ? List.copyOf(Json.arr(pf.get("categories"))) : List.of();
        String halt = Json.text(d.get("stopped"));
        if (halt == null) stopped = null;
        else if (stopped == null) halt("version_revoked".equals(halt) ? "this version was withdrawn because of a dangerous error. Install a new one: https://anx.run/downloads" : "this version is no longer supported. Install a new one: https://anx.run/downloads");
        ok();
        if (signer == null && !migrationTried && !proofOnly && agentId != null && d.get("protocol") instanceof Number p && p.intValue() >= 4) migrate();
    }

    private void halt(String why) { stopped = why; platform.warn("ANX: " + why); }

    /** A small difference is usual. A large one would make every signature look old, so it is taken into account and named. */
    private void clock(String serverTime) {
        if (serverTime == null) return;
        try { clock(Instant.parse(serverTime).toEpochMilli() - System.currentTimeMillis()); } catch (java.time.DateTimeException ignored) { /* an unknown form */ }
    }

    private void clock(long difference) {
        boolean wrong = Math.abs(difference) > 20_000;
        if (wrong && skew == 0) platform.warn("ANX: the clock of this server is " + Math.abs(difference / 1000) + " s " + (difference > 0 ? "behind" : "ahead") + ". Switch on time synchronisation.");
        skew = wrong ? difference : 0;
    }

    private long seconds() { return (System.currentTimeMillis() + skew) / 1000; }

    private void serveCodes(List<String> codes) {
        if (codes.equals(motdCodes)) return;
        motdCodes = codes;
        try { platform.motdChanged(); } catch (RuntimeException e) { fail("server list: " + rootMessage(e)); }
    }

    private void heartbeat() {
        if (agentId == null) { refreshConfig(); if (agentId == null) return; }
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("agent_id", agentId); b.put("instance_id", instanceId); b.put("version", VERSION); b.put("platform", platform.id());
        about(b);
        HttpResponse<String> r = await(send("POST", "/agents/heartbeat", Json.write(b), true));
        if (r == null || !accepted(r) || r.statusCode() != 200) return;
        if (untried && signer != null) settled();
        if (!Json.arr(Json.obj(Json.obj(Json.parse(r.body())).get("data")).get("verified_endpoints")).isEmpty()) {
            platform.info(proofOnly ? "ANX: the ownership check is finished, see the result on anx.run. This key is no longer needed." : "ANX: a public address was proven through this plugin.");
            refreshConfig();
        }
        ok();
    }

    /** The first signed message was taken: the old key has ended on anx.run and is removed here too. */
    private void settled() {
        untried = false; token = null;
        try { Files.deleteIfExists(platform.dataDir().resolve("agent.key")); } catch (IOException e) { fail("agent.key: " + rootMessage(e)); }
        platform.info("ANX: this installation has a key of its own now, everything it sends is signed." + (config.hasConfiguredToken() ? " agent_token in config.yml is not used any more." : ""));
    }

    private void telemetry() {
        if (agentId == null || proofOnly || stopped != null) return;
        Platform.Stats s;
        try { s = platform.stats().get(10, TimeUnit.SECONDS); } catch (Exception e) { fail("stats: " + rootMessage(e)); return; }
        checkModes(s);
        enqueue(Telemetry.build(agentId, instanceId, sequence.incrementAndGet(), Instant.now().plusMillis(skew), s, config, Bedrock.count(s.playerIds())));
        flush();
    }

    /** Once per loaded config.yml: a mode that points to servers this platform does not have is a common mistake. */
    private void checkModes(Platform.Stats s) {
        if (modesChecked || !config.includeModes) return;
        modesChecked = true;
        config.modes.forEach((mode, servers) -> {
            List<String> missing = servers.stream().filter(name -> !s.serverPlayers().containsKey(name)).toList();
            if (!missing.isEmpty()) platform.warn("ANX: config.yml: mode \"" + mode + "\" lists unknown servers " + missing + "; known: " + s.serverPlayers().keySet());
        });
    }

    void enqueue(Map<String, Object> body) {
        Instant now = Instant.now();
        synchronized (queue) {
            queue.addLast(new Pending(((Number) body.get("sequence")).longValue(), now, body));
            while (queue.size() > QUEUE_MAX) queue.removeFirst();
            queue.removeIf(p -> p.created().isBefore(now.minusMillis(QUEUE_MAX_AGE.toSeconds() * second)));
        }
    }

    private void flush() {
        if (Instant.now().isBefore(backoffUntil)) return;
        while (true) {
            Pending p;
            synchronized (queue) { p = queue.peekFirst(); }
            if (p == null) return;
            HttpResponse<String> r = await(send("POST", "/agents/telemetry", Json.write(p.body()), true));
            if (r == null) return; // network error: keep the queue, retry later
            int c = r.statusCode();
            if (c == 202 || c == 409 || c == 422 || c == 413 || c == 400 || (c == 403 && "agent_mismatch".equals(answer(r).get("code")))) {
                synchronized (queue) { queue.remove(p); }
                if (c == 202) ok(); else fail("telemetry rejected (" + c + "): " + message(r.body()));
                continue;
            }
            if (!accepted(r)) return;
            backoff("telemetry HTTP " + c);
            return;
        }
    }

    // ---------------------------------------------------------------- players

    private Config config() { return config; }

    private boolean collecting() { return config != null && config.players && collect && ready() && stopped == null && !proofOnly && disabledReason == null && agentId != null; }

    /** Called by the platform on any thread; the work is done on the agent thread. */
    public void joined(Platform.Person p) { later(() -> players.joined(p, Players.now(), config)); }
    public void left(UUID id, boolean kicked) { later(() -> players.left(id, kicked ? "kick" : "quit", Players.now())); }
    public void moved(UUID id, String server) { later(() -> players.moved(id, server, Players.now(), config)); }

    private void later(Runnable r) {
        if (!collecting()) return;
        try { exec.execute(() -> { try { if (collecting()) r.run(); } catch (Throwable t) { fail("players: " + t); } }); } catch (RejectedExecutionException ignored) { /* stopping */ }
    }

    private void comparePlayers() {
        if (!collecting()) return;
        CompletableFuture<java.util.Collection<Platform.Person>> f = platform.people();
        if (f == null) return;
        try { players.compare(f.get(10, TimeUnit.SECONDS), Players.now(), config); } catch (Exception e) { fail("players: " + rootMessage(e)); }
    }

    private void sendPlayers() {
        if (!collecting() || Instant.now().isBefore(backoffUntil)) return;
        for (int round = 0; round < 8; round++) {
            List<Map<String, Object>> out = players.next(Players.now(), 60 * second, 600 * second, lastAlive, config);
            if (out.isEmpty()) return;
            for (Map<String, Object> part : out) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("agent_id", agentId); b.put("instance_id", instanceId); b.put("sent_at", Players.now()); b.putAll(part);
                HttpResponse<String> r = await(send("POST", "/agents/players", Json.write(b), true));
                if (r == null) { if (part.containsKey("whole")) players.askWhole(); return; }
                int c = r.statusCode();
                if (c == 202) {
                    players.taken(part);
                    Map<String, Object> d = Json.obj(answer(r).get("data"));
                    if (Boolean.TRUE.equals(d.get("whole"))) players.askWhole();
                    ok();
                } else if (c == 403 && "players_off".equals(answer(r).get("code"))) { collect = false; players.clear(); return; }
                else if (c == 404) { collect = false; return; } // an older site
                else if (c == 422 || c == 413 || c == 400 || c == 409) { fail("players rejected (" + c + "): " + message(r.body())); players.clear(); return; }
                else { if (accepted(r)) backoff("players HTTP " + c); players.askWhole(); return; }
            }
        }
    }

    /** Joins the own statistics of a player to an account of anx.run. The player types a code taken there. */
    public CompletableFuture<String> link(UUID id, String name, String code) {
        if (agentId == null || !ready() || proofOnly || !linking) return CompletableFuture.completedFuture("This server does not join accounts with anx.run.");
        Instant now = Instant.now(), last = linkTries.put(id, now);
        if (linkTries.size() > 5000) linkTries.clear();
        if (last != null && last.plusMillis(5 * second).isAfter(now)) return CompletableFuture.completedFuture("Not so fast: try again in a few seconds.");
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("agent_id", agentId); b.put("code", code.replace("-", "").toUpperCase(java.util.Locale.ROOT)); b.put("u", id.toString()); b.put("n", name);
        return send("POST", "/agents/players/link", Json.write(b), true).thenApply(r -> r.statusCode() == 201 ? "Done: your statistics of this server are in your account on anx.run. Nobody sees them unless you allow it." : r.statusCode() == 404 || r.statusCode() == 422 ? "This code does not fit. Codes work once and for 10 minutes." : "anx.run does not answer now. Try again later.").exceptionally(e -> "anx.run does not answer now. Try again later.");
    }

    // ---------------------------------------------------------------- performance

    private void performance() {
        Config c = config;
        if (!c.performance || technical.isEmpty() || proofOnly || stopped != null || agentId == null || signer == null) { ticks.take(null); return; }
        boolean game = technical.contains("game"), list = c.worlds && technical.contains("worlds"), ext = c.extensions && technical.contains("extensions");
        Platform.Game g = null;
        CompletableFuture<Platform.Game> f = game || list ? platform.game(list && minutes % 5 == 0) : null;
        if (f != null) try { g = f.get(10, TimeUnit.SECONDS); } catch (Exception e) { fail("performance: " + rootMessage(e)); }
        performance.measure(ticks, g, game, platform.ticks() && !platform.regions());
        List<Platform.Extension> now = ext && minutes % 10 == 0 ? platform.extensions() : null;
        minutes++;
        if (Instant.now().isBefore(backoffUntil)) return;
        for (int round = 0; round < 4; round++) {
            Map<String, Object> part = performance.next(platform, g, now, list);
            if (part == null) return;
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("agent_id", agentId); b.put("instance_id", instanceId); b.put("sent_at", Players.now()); b.putAll(part);
            HttpResponse<String> r = await(send("POST", "/agents/performance", Json.write(b), true));
            if (r == null) return;
            int s = r.statusCode();
            if (s == 202) { performance.taken(part, Json.obj(answer(r).get("data")), now); ok(); if (performance.points.isEmpty()) return; }
            else if (s == 403 || s == 404) { String code = Json.text(answer(r).get("code")); if (code != null && code.startsWith("version_")) accepted(r); technical = List.of(); performance.clear(); return; } // switched off
            else if (s == 422 || s == 413 || s == 400 || s == 409) { fail("performance rejected (" + s + "): " + message(r.body())); performance.clear(); return; }
            else { if (accepted(r)) backoff("performance HTTP " + s); return; }
        }
    }

    // ---------------------------------------------------------------- what this plugin is

    private void about(Map<String, Object> b) {
        b.put("protocol", PROTOCOL); b.put("software", cut(platform.software(), 48)); b.put("software_version", cut(platform.softwareVersion(), 80));
        String mc = platform.minecraft();
        if (mc != null) b.put("minecraft", cut(mc, 48));
        java.util.Set<String> can = new java.util.TreeSet<>(platform.abilities());
        can.addAll(List.of("counts", "motd", "rewards", "updates", "signed", "performance"));
        if (Bedrock.floodgatePresent()) can.add("editions");
        if (!platform.singleServer()) can.add("servers");
        if (!config.modes.isEmpty()) can.add("modes");
        b.put("capabilities", new ArrayList<Object>(can));
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("http", config.apiUrl.startsWith("http://")); s.put("key_in_config", config.hasConfiguredToken()); s.put("players", config.players); s.put("hidden", config.sendHidden); s.put("rewards", !config.rewardCommands.isEmpty()); s.put("performance", config.performance);
        b.put("setup", s);
    }

    private static String cut(String s, int n) { return s == null ? "" : s.length() > n ? s.substring(0, n) : s; }

    /** A newer version is only named. Nothing is downloaded or replaced by this plugin. */
    private void hear(Object update) {
        Map<String, Object> u = Json.obj(update);
        String v = Json.text(u.get("version"));
        if (v == null || !v.matches("[0-9A-Za-z.+-]{1,24}")) { newer = null; return; }
        newer = u;
        if (!v.equals(toldVersion)) { toldVersion = v; String line = "ANX: " + updateLine(u); if ("critical".equals(u.get("level")) || Boolean.FALSE.equals(u.get("supported"))) platform.warn(line); else platform.info(line); }
    }

    private static String updateLine(Map<String, Object> u) {
        String level = Json.text(u.get("level")), url = Json.text(u.get("url"));
        return "Version " + u.get("version") + " is available" + ("critical".equals(level) ? " (critical)" : "security".equals(level) ? " (security fixes)" : "") + (Boolean.FALSE.equals(u.get("supported")) ? "; the installed " + VERSION + " is no longer supported" : "") + (url != null && url.matches("https://[\\w./#-]{4,120}") ? ": " + url : "") + ". Nothing is installed by itself.";
    }

    public CompletableFuture<String> update() {
        if (!ready() || config == null) return CompletableFuture.completedFuture("Pair this server first, or look at https://anx.run/downloads");
        try {
            return CompletableFuture.supplyAsync(() -> { refreshConfig(); Map<String, Object> n = newer; return n == null ? "ANX Network Bridge " + VERSION + " is the latest version offered for this server." : updateLine(n); }, exec).exceptionally(e -> "Cannot ask anx.run now: " + rootMessage(e));
        } catch (RejectedExecutionException e) { return CompletableFuture.completedFuture("The plugin is stopping."); }
    }

    // ---------------------------------------------------------------- rewards

    private void rewards() {
        if (!rewardsEnabled || proofOnly || stopped != null || config.rewardCommands.isEmpty() || Instant.now().isBefore(backoffUntil)) return;
        HttpResponse<String> r = await(send("GET", "/agents/votes", null, true));
        if (r == null || r.statusCode() == 403 || !accepted(r)) return;
        for (Object o : Json.arr(Json.obj(Json.parse(r.body())).get("data"))) {
            Map<String, Object> v = Json.obj(o);
            String id = Json.text(v.get("vote_id")), nick = Json.text(v.get("nickname")), mode = Json.text(v.get("mode"));
            if (id == null || !id.matches("[0-9a-fA-F-]{36}")) continue;
            if (nick != null && nick.matches("[A-Za-z0-9_ .\\-]{1,32}") && rememberRewarded(id)) {
                // remembered before running: a lost acknowledgement never gives the reward twice
                // a nickname is typed by the voter: a space in it would add arguments to the command
                String player = nick.trim().replace(' ', '_');
                for (String cmd : config.rewardCommands) platform.dispatchConsole(cmd.replace("{player}", player).replace("{nick}", player).replace("{mode}", mode == null ? "" : mode));
            }
            await(send("POST", "/agents/votes/" + id + "/ack", "{}", true));
        }
    }

    private synchronized boolean rememberRewarded(String id) {
        if (rewarded.contains(id)) return false;
        rewarded.add(id);
        while (rewarded.size() > 2000) rewarded.remove(rewarded.iterator().next());
        try { Files.writeString(platform.dataDir().resolve("rewarded.txt"), String.join("\n", rewarded), StandardCharsets.UTF_8); } catch (IOException e) { platform.warn("ANX: cannot write rewarded.txt: " + e.getMessage()); }
        return true;
    }

    private void loadRewarded() {
        try { Path f = platform.dataDir().resolve("rewarded.txt"); if (Files.exists(f)) rewarded.addAll(Files.readAllLines(f)); } catch (IOException ignored) {}
    }

    // ---------------------------------------------------------------- HTTP

    private CompletableFuture<HttpResponse<String>> send(String method, String path, String body, boolean known) {
        URI to = URI.create(config.apiUrl + path);
        HttpRequest.Builder b = HttpRequest.newBuilder(to).timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json").header("User-Agent", "ANX-Network-Bridge/" + VERSION + " (" + platform.id() + ")");
        Identity by = signer; String old = token;
        if (known && by != null) {
            // The signature covers what is sent, where, when and by whom; the nonce makes every message a single one.
            byte[] n = new byte[16]; random.nextBytes(n);
            String nonce = HexFormat.of().formatHex(n), time = String.valueOf(seconds()), number = String.valueOf(signed.incrementAndGet());
            b.header("X-Anx-Key", by.keyId).header("X-Anx-Time", time).header("X-Anx-Sequence", number).header("X-Anx-Boot", instanceId).header("X-Anx-Nonce", nonce)
                    .header("X-Anx-Signature", by.sign(String.join("\n", "anx-bridge-v1", by.installation, method, to.getRawPath(), Identity.hash(body == null ? "" : body), time, number, instanceId, nonce)));
        } else if (known && old != null) b.header("Authorization", "Bearer " + old);
        if (body != null) b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        else b.method(method, HttpRequest.BodyPublishers.noBody());
        return http.sendAsync(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> await(CompletableFuture<HttpResponse<String>> f) {
        try { return f.get(20, TimeUnit.SECONDS); } catch (Exception e) { backoff("network: " + rootMessage(e)); return null; }
    }

    /**
     * True when the answer can be used. A 401/403 of the API on our own key means it was revoked or replaced: stop and tell the
     * owner instead of hammering. The same codes without the API's JSON come from a firewall in between and are only retried.
     */
    private boolean accepted(HttpResponse<String> r) {
        int c = r.statusCode();
        if (c == 401 || c == 403) {
            if (answer(r).get("message") == null) { backoff("HTTP " + c + " from a filter in front of anx.run"); return false; }
            String code = Json.text(answer(r).get("code"));
            if ("clock".equals(code) && answer(r).get("time") instanceof Number t) {
                if (failures >= 3) { backoff("clock"); return false; }
                failures++; clock(t.longValue() * 1000 - System.currentTimeMillis()); fail("the clock of this server is wrong"); return false; // the next message is signed with the corrected time
            }
            if (code != null && code.startsWith("version_")) { if (stopped == null) halt(message(r.body())); return false; }
            if (untried && signer != null && token != null && ("signature".equals(code) || "revoked".equals(code))) {
                // The new key did not arrive: the old one still works.
                signer = null; untried = false;
                try { Files.deleteIfExists(platform.dataDir().resolve(Identity.FILE)); } catch (IOException e) { fail(Identity.FILE + ": " + rootMessage(e)); }
                return false;
            }
            if (proofOnly) finishProof();
            else {
                disabledReason = "anx.run no longer accepts this key (HTTP " + c + "). If it only confirmed ownership, nothing else is needed. For statistics create a new pairing code and run: anx pair <code>";
                platform.warn("ANX: " + disabledReason);
            }
            return false;
        }
        if (c == 429 || c >= 500) { backoff("HTTP " + c, r.headers().firstValue("Retry-After").orElse("")); return false; }
        return c < 400 || c == 409 || c == 422;
    }

    /** The key of a finished ownership check has expired as planned, so its file is of no use any more. */
    private void finishProof() {
        forgetAgent();
        if (!config.hasConfiguredToken()) {
            token = null; signer = null;
            try { Files.deleteIfExists(platform.dataDir().resolve("agent.key")); Files.deleteIfExists(platform.dataDir().resolve(Identity.FILE)); } catch (IOException e) { fail("key file: " + rootMessage(e)); }
        }
        disabledReason = "the key for the ownership check has expired. To send statistics create a pairing code on anx.run and run: anx pair <code>";
        platform.info("ANX: " + disabledReason);
    }

    private void ok() {
        if (failures >= 3) platform.info("ANX: anx.run is reachable again.");
        lastSuccess = Instant.now(); failures = 0; backoffUntil = Instant.EPOCH;
    }
    private void fail(String text) { lastError = Instant.now(); lastErrorText = text; }
    private void backoff(String text) { backoff(text, ""); }
    private void backoff(String text, String retryAfter) {
        fail(text);
        failures = Math.min(failures + 1, 8);
        long wait = Math.min(300, 5L << failures);
        if (retryAfter.matches("\\d{1,4}")) wait = Math.min(600, Math.max(wait, Long.parseLong(retryAfter)));
        backoffUntil = Instant.now().plusMillis(wait * second);
        if (failures == 3) platform.warn("ANX: anx.run is not reachable (" + text + "); measurements are queued and will be sent later.");
    }

    // ---------------------------------------------------------------- key storage

    private String readKey(Config c) {
        if (c.hasConfiguredToken()) return c.agentToken.trim();
        try {
            Path f = platform.dataDir().resolve("agent.key");
            String key = Files.exists(f) ? Files.readString(f).trim() : "";
            return key.isEmpty() ? null : key;
        } catch (IOException e) { platform.warn("ANX: cannot read agent.key: " + e.getMessage()); return null; }
    }

    private Identity readIdentity() {
        try { return Identity.load(platform.dataDir()); } catch (IOException e) { platform.warn("ANX: cannot read " + Identity.FILE + ": " + e.getMessage() + ". Create a pairing code on anx.run and run: anx pair <code>"); return null; }
    }

    private static Map<String, Object> answer(HttpResponse<String> r) { try { return Json.obj(Json.parse(r.body())); } catch (RuntimeException e) { return Map.of(); } }

    private static String message(String body) { try { return String.valueOf(Json.obj(Json.parse(body)).getOrDefault("message", "")); } catch (RuntimeException e) { return ""; } }
    private static String rootMessage(Throwable e) { while (e.getCause() != null) e = e.getCause(); return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()); }
}
