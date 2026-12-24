package run.anx.bridge;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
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
 * the key is read from agent.key and never written to the log.
 */
public final class Agent {
    public static final String VERSION = "1.1.0";
    static final int QUEUE_MAX = 10;
    static final Duration QUEUE_MAX_AGE = Duration.ofMinutes(4);

    private final Platform platform;
    private final ScheduledExecutorService exec;
    private final HttpClient http;
    private volatile Config config;
    private volatile String token;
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

    record Pending(long seq, Instant created, Map<String, Object> body) {}

    public Agent(Platform platform) { this(platform, 1000); }

    Agent(Platform platform, long millisPerSecond) {
        this.platform = platform;
        this.second = millisPerSecond;
        this.exec = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "anx-network-bridge"); t.setDaemon(true); return t; });
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        byte[] b = new byte[6]; new SecureRandom().nextBytes(b);
        this.instanceId = "boot_" + HexFormat.of().formatHex(b);
    }

    public void start() {
        loadRewarded();
        String problem = applyConfig();
        if (problem != null) platform.warn("ANX: " + problem);
        else if (token == null) platform.warn("ANX: not paired yet. Create a pairing code on anx.run and run: anx pair <code>");
    }

    public void stop() { exec.shutdownNow(); http.shutdownNow(); }

    /** Reads config.yml again and applies it without a restart. A key refused earlier gets another chance. */
    public CompletableFuture<String> reload() {
        try {
            return CompletableFuture.supplyAsync(() -> {
                String problem = applyConfig();
                return problem != null ? "Not reloaded: " + problem : token == null ? "config.yml reloaded. Not paired yet: anx pair <code>" : "config.yml reloaded.";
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
        if (key == null || !key.equals(token)) forgetAgent();
        config = c; token = key; disabledReason = null; modesChecked = false;
        watchProofs();
        for (ScheduledFuture<?> j : jobs) j.cancel(false);
        jobs.clear();
        every(this::heartbeat, 3, c.heartbeatSeconds);
        every(this::telemetry, 5, c.telemetrySeconds);
        every(this::configWhenDue, 1, 60);
        every(this::rewards, 20, 30);
        return null;
    }

    private void every(Runnable r, int delay, int period) { jobs.add(exec.scheduleWithFixedDelay(() -> guard(r), delay * second, period * second, TimeUnit.MILLISECONDS)); }

    /** Nothing of the previous agent may be sent with another key. */
    private void forgetAgent() {
        synchronized (queue) { queue.clear(); }
        agentId = null; proofOnly = false; rewardsEnabled = false; failures = 0; backoffUntil = Instant.EPOCH;
        serveCodes(List.of());
    }

    /** Text to append to the ping answer of this server or proxy while anx.run waits for a proof; empty otherwise. */
    public String motdSuffix() { List<String> c = motdCodes; return c.isEmpty() || config == null || !config.motdProofs ? "" : " " + String.join(" ", c); }

    // ---------------------------------------------------------------- pairing

    public CompletableFuture<String> pair(String code) {
        if (config == null) return CompletableFuture.completedFuture("Pairing is not possible yet: fix config.yml and run: anx reload");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code.trim()); body.put("platform", platform.id()); body.put("version", VERSION);
        return send("POST", "/agents/pair", Json.write(body), null).thenApplyAsync(r -> {
            if (r.statusCode() != 201) return "Pairing failed (HTTP " + r.statusCode() + "): " + message(r.body());
            Map<String, Object> d = Json.obj(Json.obj(Json.parse(r.body())).get("data"));
            String key = Json.text(d.get("token"));
            if (key == null) return "Pairing failed: anx.run sent no key";
            forgetAgent();
            token = key; agentId = Json.text(d.get("agent_id")); disabledReason = null;
            proofOnly = "proof".equals(d.get("purpose"));
            watchProofs();
            exec.execute(() -> guard(this::refreshConfig));
            try { writeKey(key); } catch (IOException e) { return "Paired, but agent.key could not be written (" + e.getMessage() + "): the key will be lost at the next restart."; }
            String done = proofOnly
                    ? "Connected to " + d.get("network") + " to confirm that you own it. Keep the server running: anx.run looks for the code in the server list by itself."
                    : "Paired as " + agentId + " for " + d.get("network") + ". The key is stored in agent.key.";
            return config.hasConfiguredToken() ? done + " Remove agent_token from config.yml, or it replaces this key after a restart or reload." : done;
        }, exec).exceptionally(e -> "Pairing failed: " + rootMessage(e));
    }

    public List<String> status() {
        List<String> l = new ArrayList<>();
        l.add("ANX Network Bridge " + VERSION + " on " + platform.software() + " " + platform.softwareVersion());
        l.add("Agent: " + (agentId != null ? agentId : token == null ? "not paired" : "key loaded, waiting for anx.run") + (proofOnly ? " (confirms ownership only)" : "") + "   instance " + instanceId);
        l.add("Last success: " + (lastSuccess == null ? "never" : lastSuccess) + "   queued measurements: " + queue.size());
        if (lastError != null) l.add("Last error: " + lastError + " — " + lastErrorText);
        if (disabledReason != null) l.add("Sending stopped: " + disabledReason);
        if (!motdCodes.isEmpty()) l.add("Serving " + motdCodes.size() + " anx.run proof code(s) in the server list" + (config.motdProofs ? "." : ": switched off by motd_proofs in config.yml."));
        return l;
    }

    // ---------------------------------------------------------------- scheduled work

    private void guard(Runnable r) { try { if (token != null && disabledReason == null) r.run(); } catch (Throwable t) { fail("internal: " + t); } }

    /** After pairing, a restart or a reload new proof codes are looked for every minute, later every five minutes. */
    private void watchProofs() { lastConfig = Instant.EPOCH; watchProofsUntil = Instant.now().plusMillis(900 * second); }

    private void configWhenDue() {
        Instant now = Instant.now();
        if (now.isBefore(backoffUntil)) return;
        if (!motdCodes.isEmpty() || now.isBefore(watchProofsUntil) || !now.isBefore(lastConfig.plusMillis(295 * second))) refreshConfig();
    }

    private void refreshConfig() {
        HttpResponse<String> r = await(send("GET", "/agents/config", null, token));
        if (r == null || !accepted(r)) return;
        lastConfig = Instant.now();
        Map<String, Object> d = Json.obj(Json.obj(Json.parse(r.body())).get("data"));
        agentId = Json.text(d.get("agent_id"));
        List<String> codes = new ArrayList<>();
        for (Object p : Json.arr(d.get("motd_proofs"))) { String c = Json.text(Json.obj(p).get("motd_code")); if (c != null && c.matches("[A-Za-z0-9_-]{8,64}")) codes.add(c); }
        proofOnly = "proof".equals(d.get("purpose"));
        serveCodes(List.copyOf(codes));
        rewardsEnabled = Boolean.TRUE.equals(Json.obj(d.get("rewards")).get("enabled"));
        ok();
    }

    private void serveCodes(List<String> codes) {
        if (codes.equals(motdCodes)) return;
        motdCodes = codes;
        try { platform.motdChanged(); } catch (RuntimeException e) { fail("server list: " + rootMessage(e)); }
    }

    private void heartbeat() {
        if (agentId == null) { refreshConfig(); if (agentId == null) return; }
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("agent_id", agentId); b.put("instance_id", instanceId); b.put("version", VERSION); b.put("platform", platform.id());
        HttpResponse<String> r = await(send("POST", "/agents/heartbeat", Json.write(b), token));
        if (r == null || !accepted(r)) return;
        if (!Json.arr(Json.obj(Json.obj(Json.parse(r.body())).get("data")).get("verified_endpoints")).isEmpty()) {
            platform.info(proofOnly ? "ANX: the ownership check is finished, see the result on anx.run. This key is no longer needed." : "ANX: a public address was proven through this plugin.");
            refreshConfig();
        }
        ok();
    }

    private void telemetry() {
        if (agentId == null || proofOnly) return;
        Platform.Stats s;
        try { s = platform.stats().get(10, TimeUnit.SECONDS); } catch (Exception e) { fail("stats: " + rootMessage(e)); return; }
        checkModes(s);
        enqueue(Telemetry.build(agentId, instanceId, sequence.incrementAndGet(), Instant.now(), s, config, Bedrock.count(s.playerIds())));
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
            HttpResponse<String> r = await(send("POST", "/agents/telemetry", Json.write(p.body()), token));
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

    // ---------------------------------------------------------------- rewards

    private void rewards() {
        if (!rewardsEnabled || proofOnly || config.rewardCommands.isEmpty() || Instant.now().isBefore(backoffUntil)) return;
        HttpResponse<String> r = await(send("GET", "/agents/votes", null, token));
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
            await(send("POST", "/agents/votes/" + id + "/ack", "{}", token));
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

    private CompletableFuture<HttpResponse<String>> send(String method, String path, String body, String key) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(config.apiUrl + path)).timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json").header("User-Agent", "ANX-Network-Bridge/" + VERSION + " (" + platform.id() + ")");
        if (key != null) b.header("Authorization", "Bearer " + key);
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
            token = null;
            try { Files.deleteIfExists(platform.dataDir().resolve("agent.key")); } catch (IOException e) { fail("agent.key: " + rootMessage(e)); }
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

    private void writeKey(String key) throws IOException {
        // The new file is private from the start and replaces the old one only when it is complete.
        Path f = platform.dataDir().resolve("agent.key"), tmp = platform.dataDir().resolve("agent.key.tmp");
        Files.deleteIfExists(tmp);
        try { Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); } catch (UnsupportedOperationException e) { Files.createFile(tmp); }
        Files.writeString(tmp, key, StandardCharsets.UTF_8);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
    }

    private static Map<String, Object> answer(HttpResponse<String> r) { try { return Json.obj(Json.parse(r.body())); } catch (RuntimeException e) { return Map.of(); } }

    private static String message(String body) { try { return String.valueOf(Json.obj(Json.parse(body)).getOrDefault("message", "")); } catch (RuntimeException e) { return ""; } }
    private static String rootMessage(Throwable e) { while (e.getCause() != null) e = e.getCause(); return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()); }
}
