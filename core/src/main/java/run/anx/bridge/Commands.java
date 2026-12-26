package run.anx.bridge;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** "anx status", "anx pair <code>", "anx reload", "anx update" and "anx rotate" shared by all platforms. Console or anx.admin only (checked by the adapter). */
public final class Commands {
    private Commands() {}

    /** @param console the answer goes to the console of the server, which may be unable to show Russian letters */
    public static void run(Agent agent, String[] args, boolean console, Consumer<String> reply) {
        Consumer<Say> say = m -> reply.accept(text(agent, console, m));
        if (args.length >= 2 && args[0].equalsIgnoreCase("pair")) {
            if (!args[1].matches("(?i)ANX-[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}")) { say.accept(Say.of("Expected a code like ANX-XXXX-XXXX-XXXX from your server or network page on anx.run.", "Нужен код вида ANX-XXXX-XXXX-XXXX со страницы вашего сервера или сети на anx.run.")); return; }
            say.accept(Say.of("Pairing with anx.run…", "Подключаем к anx.run…"));
            agent.pair(args[1]).thenAccept(say);
            return;
        }
        if (args.length == 0 || args[0].equalsIgnoreCase("status")) { agent.status().forEach(say); return; }
        if (args[0].equalsIgnoreCase("reload")) { agent.reload().thenAccept(say); return; }
        if (args[0].equalsIgnoreCase("update")) { agent.update().thenAccept(say); return; }
        if (args[0].equalsIgnoreCase("rotate")) { agent.rotate().thenAccept(say); return; }
        say.accept(Say.of("Usage: anx status | anx pair <code> | anx reload | anx update | anx rotate", "Команды: anx status | anx pair <код> | anx reload | anx update | anx rotate"));
    }

    /** "anxlink <code>" is for every player: it joins the own statistics to an account of anx.run. */
    public static void link(Agent agent, java.util.UUID player, String name, String[] args, Consumer<String> reply) {
        Consumer<Say> say = m -> reply.accept(text(agent, false, m));
        if (args.length != 1 || !args[0].matches("(?i)[A-Z0-9]{4}-?[A-Z0-9]{4}")) { say.accept(Say.of("Take a code on anx.run, in your account, and type: /anxlink <code>", "Возьмите код на anx.run в своём аккаунте и введите: /anxlink <код>")); return; }
        agent.link(player, name, args[0]).thenAccept(say);
    }

    /** What the console is told when it types a command of a player. */
    public static String playersOnly(Agent agent) { return text(agent, true, Say.of("Only a player can use this command.", "Эту команду вводит игрок.")); }

    /** Mods register their commands before the server has started. */
    public static String notYet() { return text(null, true, Say.of("ANX Network Bridge starts together with the server. Try again in a moment.", "ANX Network Bridge запускается вместе с сервером. Повторите через минуту.")); }

    /** Before there is an agent the language of the owner is not known yet: both are shown. */
    private static String text(Agent agent, boolean console, Say m) { return agent != null ? m.in(agent.russian(console)) : console && !Say.consoleShowsRussian() ? m.en() : m.en() + " / " + m.ru(); }

    public static List<String> complete(String[] args) {
        if (args.length > 1) return List.of();
        String typed = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        return Stream.of("status", "pair", "reload", "update", "rotate").filter(name -> name.startsWith(typed)).toList();
    }
}
