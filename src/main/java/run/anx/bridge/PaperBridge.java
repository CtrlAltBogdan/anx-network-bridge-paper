package run.anx.bridge;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerListPingEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Paper and Folia adapter. Game state and command dispatch stay on the server thread (the global region on Folia). */
public final class PaperBridge extends JavaPlugin implements Platform, Listener {
    private Agent agent;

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
    }

    @Override public void onDisable() { if (agent != null) agent.stop(); }

    /** Runs last, so the code is kept when another plugin sets the MOTD; colours and gradients of that MOTD stay. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPing(ServerListPingEvent event) {
        if (agent == null) return;
        String suffix = agent.motdSuffix();
        if (!suffix.isEmpty()) event.motd(Component.empty().append(event.motd()).append(Component.text(suffix)));
    }

    private void onServer(Runnable task) {
        if (isEnabled()) Bukkit.getGlobalRegionScheduler().execute(this, task);
    }

    @Override public boolean singleServer() { return true; }
    @Override public String id() { return "paper"; }
    @Override public String software() { return Bukkit.getName(); }
    @Override public String softwareVersion() { return Bukkit.getMinecraftVersion(); }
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
