package run.anx.bridge;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.destroystokyo.paper.profile.ProfileProperty;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerListPingEvent;
import org.bukkit.metadata.MetadataValue;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Paper and Folia adapter. Game state and command dispatch stay on the server thread (the global region on Folia). */
public final class PaperBridge extends JavaPlugin implements Platform, Listener {
    private Agent agent;
    private final boolean folia = exists("io.papermc.paper.threadedregions.RegionizedServer");
    /** A texture is decoded once for a player, and once more every few minutes. */
    private final Map<UUID, Skin> skins = new ConcurrentHashMap<>();
    private int rounds;

    @Override
    public void onEnable() {
        agent = new Agent(this);
        agent.start();
        getServer().getPluginManager().registerEvents(this, this);
        var command = getCommand("anx");
        if (command != null) {
            command.setExecutor((sender, ignored, label, args) -> {
                Commands.run(agent, args, message -> onServer(() -> sender.sendMessage(message)));
                return true;
            });
            command.setTabCompleter((sender, ignored, label, args) -> Commands.complete(args));
        }
        var link = getCommand("anxlink");
        if (link != null) link.setExecutor((sender, ignored, label, args) -> {
            if (sender instanceof Player p) Commands.link(agent, p.getUniqueId(), p.getName(), args, message -> p.getScheduler().run(this, t -> p.sendMessage(message), null));
            else sender.sendMessage("Only a player can use this command.");
            return true;
        });
        if (!folia) getServer().getPluginManager().registerEvents(new Clock(), this);
    }

    @Override public void onDisable() { if (agent != null) agent.stop(); }

    /** Runs last, so the code is kept when another plugin sets the MOTD; colours and gradients of that MOTD stay. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPing(ServerListPingEvent event) {
        if (agent == null) return;
        String suffix = agent.motdSuffix();
        if (!suffix.isEmpty()) event.motd(Component.empty().append(event.motd()).append(Component.text(suffix)));
    }

    /** Apart from the other events: Folia has no common tick. */
    private final class Clock implements Listener {
        @EventHandler public void onTick(ServerTickEndEvent event) { agent.ticks().tick((long) (event.getTickDuration() * 1_000_000)); }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) { if (agent != null) agent.joined(person(event.getPlayer())); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        skins.remove(event.getPlayer().getUniqueId());
        if (agent != null) agent.left(event.getPlayer().getUniqueId(), event.getReason() == PlayerQuitEvent.QuitReason.KICKED);
    }

    private Person person(Player p) {
        Skin skin = skins.computeIfAbsent(p.getUniqueId(), id -> {
            for (ProfileProperty x : p.getPlayerProfile().getProperties()) if (x.getName().equals("textures")) { Skin s = Platform.skinOf(x.getValue()); if (s != null) return s; }
            return NO_SKIN;
        });
        return new Person(p.getUniqueId(), p.getName(), Config.LOCAL, p.getLastLogin(), vanished(p), p.getIdleDuration().toMillis(), skin == NO_SKIN ? null : skin.url(), skin.slim());
    }

    private static final Skin NO_SKIN = new Skin("", false);

    /** The mark that vanish plugins (SuperVanish, PremiumVanish, EssentialsX, CMI) leave for others. */
    private static boolean vanished(Player p) {
        for (MetadataValue v : p.getMetadata("vanished")) if (v.asBoolean()) return true;
        return false;
    }

    private static boolean exists(String name) { try { Class.forName(name, false, PaperBridge.class.getClassLoader()); return true; } catch (ClassNotFoundException e) { return false; } }

    @Override public Set<String> abilities() { return Set.of("players", "skins", "vanish", "afk", "link"); }
    @Override public boolean ticks() { return !folia; }
    @Override public boolean regions() { return folia; }
    @Override public String minecraft() { return Bukkit.getMinecraftVersion(); }

    @Override
    public CompletableFuture<Collection<Person>> people() {
        CompletableFuture<Collection<Person>> future = new CompletableFuture<>();
        onServer(() -> {
            if (++rounds % 20 == 0) skins.clear();
            List<Person> all = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) all.add(person(p));
            future.complete(all);
        });
        return future;
    }

    @Override
    public CompletableFuture<Game> game(boolean detailed) {
        CompletableFuture<Game> future = new CompletableFuture<>();
        onServer(() -> {
            int online = 0, ping = 0;
            for (Player p : Bukkit.getOnlinePlayers()) { online++; ping += p.getPing(); }
            Integer chunks = 0, entities = 0;
            List<Platform.World> list = new ArrayList<>();
            for (org.bukkit.World w : Bukkit.getWorlds()) {
                Integer c = null, e = null;
                try { c = w.getChunkCount(); e = w.getEntityCount(); } catch (RuntimeException ignored) { /* Folia: the regions keep it to themselves */ }
                chunks = c == null || chunks == null ? null : chunks + c; entities = e == null || entities == null ? null : entities + e;
                if (detailed) list.add(new Platform.World(w.getName(), w.getEnvironment().name().toLowerCase(java.util.Locale.ROOT), w.getPlayers().size(), c, e, null));
            }
            future.complete(new Game(online, Bukkit.getMaxPlayers(), Bukkit.getWorlds().size(), chunks, entities, null, online == 0 ? null : ping / online, Bukkit.getViewDistance(), Bukkit.getSimulationDistance(), null, null, list));
        });
        return future;
    }

    @Override
    public List<Extension> extensions() {
        List<Extension> all = new ArrayList<>();
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) all.add(new Extension(false, p.getName(), p.getPluginMeta().getVersion(), p.isEnabled()));
        return all;
    }

    private void onServer(Runnable task) {
        if (isEnabled()) Bukkit.getGlobalRegionScheduler().execute(this, task);
    }

    @Override public boolean singleServer() { return true; }
    @Override public String id() { return "paper"; }
    @Override public String software() { return Bukkit.getName(); }
    @Override public String softwareVersion() { return Bukkit.getVersion().replaceFirst(" \\(MC: [^)]*\\)$", ""); }
    @Override public Path dataDir() { return getDataFolder().toPath(); }
    @Override public void info(String message) { getLogger().info(message); }
    @Override public void warn(String message) { getLogger().warning(message); }
    @Override public void dispatchConsole(String command) {
        onServer(() -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command));
    }

    @Override
    public CompletableFuture<Stats> stats() {
        CompletableFuture<Stats> future = new CompletableFuture<>();
        onServer(() -> {
            List<UUID> ids = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) ids.add(player.getUniqueId());
            future.complete(new Stats(ids.size(), Bukkit.getMaxPlayers(), ids, Map.of("local", ids.size()),
                    Map.of("local", true), List.of(software() + " " + softwareVersion())));
        });
        return future;
    }
}
