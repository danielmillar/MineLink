package dev.minelink.velocity.relay;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

public final class ProfileValidator {

    // Mojang's session server uses an undashed 32-hex UUID. Velocity's GameProfile parser rejects any other length.
    private static final Pattern UNDASHED_UUID = Pattern.compile("^[0-9a-fA-F]{32}$");

    public record ValidatedProfile(UUID uuid, String name) {
        public ValidatedProfile {
            Objects.requireNonNull(uuid, "uuid");
            Objects.requireNonNull(name, "name");
        }
    }

    private ProfileValidator() {}

    public static boolean isValid(byte[] rawBytes) {
        return parse(rawBytes) != null;
    }

    public static ValidatedProfile parse(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return null;
        }
        String decoded = new String(rawBytes, StandardCharsets.UTF_8);

        JsonElement root;
        try {
            root = JsonParser.parseString(decoded);
        } catch (JsonParseException | IllegalStateException | StackOverflowError e) {
            return null;
        }
        if (root == null || !root.isJsonObject()) {
            return null;
        }

        JsonObject obj = root.getAsJsonObject();
        String id = strictString(obj.get("id"));
        if (id == null || !UNDASHED_UUID.matcher(id).matches()) {
            return null;
        }

        String name = strictString(obj.get("name"));
        if (name == null || name.isEmpty() || name.length() > 64) {
            return null;
        }

        JsonElement properties = obj.get("properties");
        if (properties == null || !properties.isJsonArray()) {
            return null;
        }
        for (JsonElement element : properties.getAsJsonArray()) {
            if (!isValidProperty(element)) {
                return null;
            }
        }
        return new ValidatedProfile(parseUndashedUuid(id), name);
    }

    private static UUID parseUndashedUuid(String hex) {
        long msb = Long.parseUnsignedLong(hex, 0, 16, 16);
        long lsb = Long.parseUnsignedLong(hex, 16, 32, 16);
        return new UUID(msb, lsb);
    }

    // Velocity copies properties into an ImmutableList (no nulls) and requires string name and value.
    // ProtocolUtils.writeProperties writes "unsigned" for both an absent signature and a null one.
    private static boolean isValidProperty(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            return false;
        }
        JsonObject prop = element.getAsJsonObject();
        if (strictString(prop.get("name")) == null || strictString(prop.get("value")) == null) {
            return false;
        }
        JsonElement sig = prop.get("signature");
        return sig == null || sig.isJsonNull() || strictString(sig) != null;
    }

    private static String strictString(JsonElement element) {
        if (element == null || !element.isJsonPrimitive()) {
            return null;
        }
        var prim = element.getAsJsonPrimitive();
        return prim.isString() ? prim.getAsString() : null;
    }
}
