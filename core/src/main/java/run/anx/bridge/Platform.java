package run.anx.bridge;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** What a host platform (Velocity, BungeeCord/Waterfall, Paper, Fabric, NeoForge) provides to the agent. */
public interface Platform {
    /** velocity | bungeecord | paper | fabric | neoforge */
    String id();
    String software();
    String softwareVersion();
    Path dataDir();
    void info(String message);
    void warn(String message);

    /** Counts, collected on whatever thread the platform requires. Player ids are used locally only (Bedrock detection). */
    CompletableFuture<Stats> stats();

    /** Runs a console command on the platform's main thread. */
    void dispatchConsole(String command);

    /** True for a game server that reports itself as the single backend "local"; false for a proxy. */
    default boolean singleServer() { return false; }

    /** Called on the agent thread when {@link Agent#motdSuffix()} has changed. Only platforms that store the MOTD need it. */
    default void motdChanged() {}

    /** The version of Minecraft this server runs, or null for a proxy. */
    default String minecraft() { return null; }

    /** What this platform can tell beyond counts: players, switches, skins, vanish, afk, link. */
    default Set<String> abilities() { return Set.of(); }

    /**
     * Everybody who is present right now, collected on whatever thread the platform requires. Asked only after the owner has switched
     * ANX Players on. Null: this platform cannot tell.
     */
    default CompletableFuture<Collection<Person>> people() { return null; }

    /**
     * One present player.
     *
     * @param place the backend server of a proxy, "local" on a game server, or null when it is not known yet
     * @param since when the player has joined, in milliseconds, or 0 when the platform does not know
     * @param hidden a vanish plugin hides this player from the others
     * @param idleMillis time without any action, or -1 when it cannot be told
     * @param skin address of the texture, or null
     */
    record Person(UUID id, String name, String place, long since, boolean hidden, long idleMillis, String skin, boolean slim) {}

    record Skin(String url, boolean slim) {}

    /** The ticks of a game server are measured by the adapter through {@link Agent#ticks()}; false for proxies and Folia. */
    default boolean ticks() { return false; }

    /** Folia: every region has ticks of its own, so there is no TPS of the whole server and none is invented. */
    default boolean regions() { return false; }

    /**
     * Counters of the game, collected on whatever thread the platform requires. Only what the server already knows: nothing is walked
     * through on every call.
     *
     * @param detailed also the list of worlds, once in five minutes
     */
    default CompletableFuture<Game> game(boolean detailed) { return null; }

    /** Installed plugins or mods. Names and versions only. Called on the agent thread, now and then. */
    default List<Extension> extensions() { return null; }

    /** Null in any place: this platform does not know it. "ping" is the mean of all players. */
    record Game(Integer players, Integer max, Integer worlds, Integer chunks, Integer entities, Integer ticking, Integer ping, Integer view, Integer simulation, Integer backends, Integer backendsUp, List<World> list) {}

    record World(String name, String env, Integer players, Integer chunks, Integer entities, Integer ticking) {}

    record Extension(boolean mod, String name, String version, boolean enabled) {}

    /** Reads the "textures" property of a game profile; null when there is no skin in it. */
    static Skin skinOf(String base64) { return base64 == null ? null : Players.skin(base64); }

    record Stats(int online, Integer maxPlayers, Collection<UUID> playerIds, Map<String, Integer> serverPlayers, Map<String, Boolean> serverOnline, List<String> versions) {}
}
