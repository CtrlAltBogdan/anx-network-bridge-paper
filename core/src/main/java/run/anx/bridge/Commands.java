package run.anx.bridge;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** "anx status", "anx pair <code>", "anx reload", "anx update" and "anx rotate" shared by all platforms. Console or anx.admin only (checked by the adapter). */
public final class Commands {
    private Commands() {}

    public static void run(Agent agent, String[] args, Consumer<String> reply) {
        if (args.length >= 2 && args[0].equalsIgnoreCase("pair")) {
            if (!args[1].matches("(?i)ANX-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}")) { reply.accept("Expected a code like ANX-XXXX-XXXX-XXXX from your server or network page on anx.run."); return; }
            reply.accept("Pairing with anx.run…");
            agent.pair(args[1]).thenAccept(reply);
            return;
        }
        if (args.length == 0 || args[0].equalsIgnoreCase("status")) { agent.status().forEach(reply); return; }
        if (args[0].equalsIgnoreCase("reload")) { agent.reload().thenAccept(reply); return; }
        if (args[0].equalsIgnoreCase("update")) { agent.update().thenAccept(reply); return; }
        if (args[0].equalsIgnoreCase("rotate")) { agent.rotate().thenAccept(reply); return; }
        reply.accept("Usage: anx status | anx pair <code> | anx reload | anx update | anx rotate");
    }

    /** "anxlink <code>" is for every player: it joins the own statistics to an account of anx.run. */
    public static void link(Agent agent, java.util.UUID player, String name, String[] args, Consumer<String> reply) {
        if (args.length != 1 || !args[0].matches("(?i)[A-Z0-9]{4}-?[A-Z0-9]{4}")) { reply.accept("Take a code on anx.run, in your account, and type: /anxlink <code>"); return; }
        agent.link(player, name, args[0]).thenAccept(reply);
    }

    public static List<String> complete(String[] args) {
        if (args.length > 1) return List.of();
        String typed = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        return Stream.of("status", "pair", "reload", "update", "rotate").filter(name -> name.startsWith(typed)).toList();
    }
}
