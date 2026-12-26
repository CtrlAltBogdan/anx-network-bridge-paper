package run.anx.bridge;

import java.nio.charset.Charset;

/** One message in both languages. The owner chooses with anx.language in config.yml which of them is shown. */
public record Say(String en, String ru) {
    static final Say NOTHING = new Say("", "");

    /** Fills every %s; an argument that is a message itself is taken in the same language. */
    static Say of(String en, String ru, Object... args) { return args.length == 0 ? new Say(en, ru) : new Say(String.format(en, pick(args, false)), String.format(ru, pick(args, true))); }

    /** The same in both languages: names, codes, answers of anx.run. */
    static Say same(Object text) { String s = String.valueOf(text); return new Say(s, s); }

    private static Object[] pick(Object[] args, boolean russian) {
        Object[] out = args.clone();
        for (int i = 0; i < out.length; i++) if (out[i] instanceof Say s) out[i] = s.in(russian);
        return out;
    }

    Say then(Say more) { return new Say(en + more.en, ru + more.ru); }

    public String in(boolean russian) { return russian ? ru : en; }

    /** A console that knows only Latin letters would print a question mark for every Russian one. */
    static boolean consoleShowsRussian() {
        String e = System.getProperty("stdout.encoding");
        if (e == null) e = System.getProperty("sun.stdout.encoding");
        return showsRussian(e == null ? System.getProperty("native.encoding") : e);
    }

    static boolean showsRussian(String encoding) {
        try { return encoding == null || encoding.isBlank() || Charset.forName(encoding).newEncoder().canEncode('Я'); } catch (IllegalArgumentException | UnsupportedOperationException e) { return true; }
    }
}
