package run.anx.bridge;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** "anx status", "anx pair <code>" and "anx reload" shared by all platforms. Console or anx.admin only (checked by the adapter). */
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
        reply.accept("Usage: anx status | anx pair <code> | anx reload");
    }

    public static List<String> complete(String[] args) {
        if (args.length > 1) return List.of();
        String typed = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        return Stream.of("status", "pair", "reload").filter(name -> name.startsWith(typed)).toList();
    }
}
