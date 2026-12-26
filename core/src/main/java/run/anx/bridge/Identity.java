package run.anx.bridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The key of this installation: an Ed25519 pair made here at the first pairing. The private half stays in identity.key and is never sent
 * or logged; anx.run knows the public one. Nothing of the machine is read or sent: the key moves together with the folder of the plugin.
 */
final class Identity {
    static final String FILE = "identity.key";
    /** What stands before the 32 bytes of an Ed25519 key in the form Java writes it (X.509). */
    private static final byte[] HEAD = HexFormat.of().parseHex("302a300506032b6570032100");

    final String publicKey;
    private final PrivateKey secret;
    String keyId, installation, agentId;
    boolean proof;
    /** Hash of the old key from config.yml that this one has replaced, so an owner may still paste a different one there. */
    String replaces;

    private Identity(String publicKey, PrivateKey secret) { this.publicKey = publicKey; this.secret = secret; }

    static Identity fresh() throws GeneralSecurityException {
        KeyPair k = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] x = k.getPublic().getEncoded();
        return new Identity(Base64.getEncoder().encodeToString(Arrays.copyOfRange(x, x.length - 32, x.length)), k.getPrivate());
    }

    String sign(String text) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(secret);
            s.update(text.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(s.sign());
        } catch (GeneralSecurityException e) { throw new IllegalStateException("Ed25519 is not available: " + e.getMessage(), e); }
    }

    /** For the self-test, which plays the part of anx.run. */
    static boolean verify(String publicKey, String signature, String text) {
        try {
            byte[] raw = Base64.getDecoder().decode(publicKey), all = Arrays.copyOf(HEAD, HEAD.length + raw.length);
            System.arraycopy(raw, 0, all, HEAD.length, raw.length);
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new java.security.spec.X509EncodedKeySpec(all)));
            s.update(text.getBytes(StandardCharsets.UTF_8));
            return s.verify(Base64.getDecoder().decode(signature));
        } catch (GeneralSecurityException | IllegalArgumentException e) { return false; }
    }

    static String hash(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    static Identity load(Path dir) throws IOException {
        Path f = dir.resolve(FILE);
        if (!Files.exists(f)) return null;
        try {
            Map<String, Object> m = Json.obj(Json.parse(Files.readString(f, StandardCharsets.UTF_8)));
            Identity i = new Identity(Json.text(m.get("public")), KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(String.valueOf(m.get("private"))))));
            i.keyId = Json.text(m.get("key_id")); i.installation = Json.text(m.get("installation")); i.agentId = Json.text(m.get("agent_id")); i.replaces = Json.text(m.get("replaces"));
            i.proof = Boolean.TRUE.equals(m.get("proof"));
            if (i.publicKey == null || i.keyId == null || i.installation == null || !verify(i.publicKey, i.sign("anx"), "anx")) throw new IOException("the file is damaged");
            return i;
        } catch (GeneralSecurityException | RuntimeException e) { throw new IOException("the file is damaged"); }
    }

    void save(Path dir) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("about", "The private key of this ANX Network Bridge. Keep it secret. A copy of this server needs a pairing code of its own. / Закрытый ключ этого ANX Network Bridge. Никому его не показывайте. Копии сервера нужен свой код подключения.");
        m.put("public", publicKey); m.put("private", Base64.getEncoder().encodeToString(secret.getEncoded()));
        m.put("key_id", keyId); m.put("installation", installation); m.put("agent_id", agentId); m.put("proof", proof); m.put("replaces", replaces);
        write(dir, FILE, Json.write(m));
    }

    /** The new file is private from the start and replaces the old one only when it is complete. */
    static void write(Path dir, String name, String text) throws IOException {
        Path f = dir.resolve(name), tmp = dir.resolve(name + ".tmp");
        Files.deleteIfExists(tmp);
        try { Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))); } catch (UnsupportedOperationException e) { Files.createFile(tmp); }
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
    }
}
