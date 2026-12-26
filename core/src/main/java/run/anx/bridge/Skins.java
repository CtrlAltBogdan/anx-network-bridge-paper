package run.anx.bridge;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Skins the players wear on this very server, taken from their profiles: whatever the server or a skin plugin has put there, never looked
 * up by a name or a licence. A texture is decoded once and again as soon as the profile has another one.
 */
public final class Skins {
    private record Known(String value, Platform.Skin skin) {}

    private final Map<UUID, Known> known = new ConcurrentHashMap<>();

    /** @param textures the "textures" property of the profile as it is now, or null; the answer is null when there is no skin in it */
    public Platform.Skin of(UUID id, String textures) {
        if (textures == null) { known.remove(id); return null; }
        Known k = known.get(id);
        if (k == null || !k.value.equals(textures)) known.put(id, k = new Known(textures, Platform.skinOf(textures)));
        return k.skin;
    }

    public void forget(UUID id) { known.remove(id); }
}
