package dev.minefriend.skin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import dev.minefriend.Constants;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Allows the AI companion to design, paint, and hot-swap its own 64x64 Minecraft skin
 * (both locally with client texture reload and optionally via signed Mojang textures).
 */
public final class SkinWorkshopService {
    private static final int MAX_BASE64_SKIN_CHARS = 2 * 1024 * 1024;
    private static final Pattern MOJANG_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_]{1,16}$");
    private static final Map<String, Boolean> SLIM_MODEL_BY_NAME = new ConcurrentHashMap<>();
    private static volatile Path skinsDirectory;

    public record SignedTextureProperty(String value, String signature) {}

    private SkinWorkshopService() {}

    public static void init(Path baseDir) {
        skinsDirectory = baseDir.resolve("skins");
        try {
            Files.createDirectories(skinsDirectory);
        } catch (IOException e) {
            Constants.LOG.warn("Failed creating skins directory", e);
        }
    }

    public static void registerModelPreference(String playerName, boolean slim) {
        if (playerName != null && !playerName.isBlank()) {
            SLIM_MODEL_BY_NAME.put(playerName.trim().toLowerCase(Locale.ROOT), slim);
        }
    }

    public static boolean isSlimModel(String playerName) {
        if (playerName == null) return false;
        return SLIM_MODEL_BY_NAME.getOrDefault(playerName.trim().toLowerCase(Locale.ROOT), false);
    }

    public static Path getSkinFileFor(String playerName) {
        if (skinsDirectory == null || playerName == null || playerName.isBlank()) return null;
        String safe = playerName.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "_");
        return skinsDirectory.resolve(safe + ".png");
    }

    /**
     * Procedurally composes a 64x64 Minecraft skin with shading, hair/hat 3D outer layer,
     * jacket/sleeve 3D outer layer, eye styles, and optional custom pixel/rectangle edits.
     */
    public static Path composeProceduralSkin(String targetName, boolean slim, JsonObject spec) throws IOException {
        if (skinsDirectory == null) {
            throw new IllegalStateException("SkinWorkshopService is not initialized.");
        }
        registerModelPreference(targetName, slim);

        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        Random rng = new Random(targetName.hashCode() ^ 0x9E3779B9L);

        Color skinColor = parseHex(spec, "skin_color", "#F1C29B");
        Color hairColor = parseHex(spec, "hair_color", "#3B2820");
        Color eyeColor = parseHex(spec, "eye_color", "#2E86DE");
        Color topColor = parseHex(spec, "top_color", "#2E5B88");
        Color accentColor = parseHex(spec, "accent_color", "#E67E22");
        Color pantsColor = parseHex(spec, "pants_color", "#2C3E50");
        Color bootsColor = parseHex(spec, "boots_color", "#1E2226");
        String hairStyle = str(spec, "hair_style", "short_messy");
        String jacketStyle = str(spec, "jacket_style", "open_jacket");
        String eyeStyle = str(spec, "eye_style", "normal");

        // 1. Head base (8x8x8 at UV 0,0)
        fillTexturedBox(img, 0, 0, 8, 8, 8, skinColor, rng, 0.04f);

        // 2. Face details on Front of Head (UV x:8..15, y:8..15)
        drawFace(img, skinColor, eyeColor, hairColor, eyeStyle);

        // 3. Hair on base head + 3D Hat outer layer (UV 32,0)
        drawHairAndHat(img, hairColor, accentColor, hairStyle, rng);

        // 4. Torso base (8x12x4 at UV 16,16)
        fillTexturedBox(img, 16, 16, 8, 12, 4, topColor, rng, 0.06f);
        // Neckline skin peek
        setPx(img, 23, 20, skinColor.darker());
        setPx(img, 24, 20, skinColor.darker());

        // 5. Arms (Right Arm at UV 40,16; Left Arm at UV 32,48)
        int armW = slim ? 3 : 4;
        fillTexturedBox(img, 40, 16, armW, 12, 4, topColor, rng, 0.05f);
        fillTexturedBox(img, 32, 48, armW, 12, 4, topColor, rng, 0.05f);
        // Hands (bottom 3 rows of arms = skin tone)
        fillShadedRect(img, 40, 29, 4 + armW + 4 + armW, 3, skinColor, rng, 0.04f);
        fillShadedRect(img, 32, 61, 4 + armW + 4 + armW, 3, skinColor, rng, 0.04f);

        // 6. 3D Outer Jacket / Hoodie / Scarf Layer (Body outer UV 16,32; RArm outer 40,32; LArm outer 48,48)
        drawOuterOutfit(img, topColor, accentColor, jacketStyle, armW, rng);

        // 7. Legs & Boots (Right Leg UV 0,16; Left Leg UV 16,48)
        fillTexturedBox(img, 0, 16, 4, 12, 4, pantsColor, rng, 0.05f);
        fillTexturedBox(img, 16, 48, 4, 12, 4, pantsColor, rng, 0.05f);
        // Boots (bottom 3px of legs + outer pant cuff)
        fillShadedRect(img, 0, 29, 16, 3, bootsColor, rng, 0.04f);
        fillShadedRect(img, 16, 61, 16, 3, bootsColor, rng, 0.04f);
        // Boot soles
        fillRect(img, 8, 16, 4, 4, bootsColor.darker());
        fillRect(img, 24, 48, 4, 4, bootsColor.darker());

        // 8. Apply custom rectangle & pixel art edits from AI!
        if (spec.has("rects") && spec.get("rects").isJsonArray()) {
            JsonArray rects = spec.getAsJsonArray("rects");
            if (rects.size() > 256) {
                throw new IllegalArgumentException("Too many skin rects (max 256).");
            }
            for (JsonElement el : rects) {
                if (!el.isJsonObject()) continue;
                JsonObject r = el.getAsJsonObject();
                Color c = parseHex(r, "color", "#FFFFFF");
                fillRect(img, intVal(r, "x", 0), intVal(r, "y", 0), intVal(r, "w", 1), intVal(r, "h", 1), c);
            }
        }
        if (spec.has("pixels") && spec.get("pixels").isJsonArray()) {
            JsonArray pixels = spec.getAsJsonArray("pixels");
            if (pixels.size() > 4096) {
                throw new IllegalArgumentException("Too many skin pixels (max 4096).");
            }
            for (JsonElement el : pixels) {
                if (!el.isJsonObject()) continue;
                JsonObject p = el.getAsJsonObject();
                Color c = parseHex(p, "color", "#FFFFFF");
                setPx(img, intVal(p, "x", 0), intVal(p, "y", 0), c);
            }
        }

        Path out = getSkinFileFor(targetName);
        writeSkinPngAtomically(img, out);
        return out;
    }

    public static Path saveRawPngSkin(String targetName, boolean slim, String base64Png) throws IOException {
        if (skinsDirectory == null) {
            throw new IllegalStateException("SkinWorkshopService is not initialized.");
        }
        if (base64Png == null || base64Png.isBlank() || base64Png.length() > MAX_BASE64_SKIN_CHARS) {
            throw new IllegalArgumentException("base64_png must be non-empty and <= 2MB.");
        }
        byte[] bytes = Base64.getDecoder().decode(base64Png.trim());
        validatePngIhdrDimensions(bytes);
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
        if (img == null || img.getWidth() != 64 || (img.getHeight() != 64 && img.getHeight() != 32)) {
            throw new IllegalArgumentException("Skin PNG must be 64x64 pixels.");
        }
        registerModelPreference(targetName, slim);
        Path out = getSkinFileFor(targetName);
        writeSkinPngAtomically(img, out);
        return out;
    }

    private static void validatePngIhdrDimensions(byte[] bytes) {
        if (bytes == null || bytes.length < 24) {
            throw new IllegalArgumentException("Invalid PNG skin payload.");
        }
        int[] sig = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < sig.length; i++) {
            if ((bytes[i] & 0xFF) != sig[i]) {
                throw new IllegalArgumentException("Skin payload must be a valid PNG image.");
            }
        }
        if (bytes[12] != 'I' || bytes[13] != 'H' || bytes[14] != 'D' || bytes[15] != 'R') {
            throw new IllegalArgumentException("Skin PNG missing IHDR header.");
        }
        int width = ((bytes[16] & 0xFF) << 24)
                | ((bytes[17] & 0xFF) << 16)
                | ((bytes[18] & 0xFF) << 8)
                | (bytes[19] & 0xFF);
        int height = ((bytes[20] & 0xFF) << 24)
                | ((bytes[21] & 0xFF) << 16)
                | ((bytes[22] & 0xFF) << 8)
                | (bytes[23] & 0xFF);
        if (width != 64 || (height != 64 && height != 32)) {
            throw new IllegalArgumentException("Skin PNG must be 64x64 or 64x32 (got " + width + "x" + height + ").");
        }
    }

    private static void writeSkinPngAtomically(BufferedImage img, Path out) throws IOException {
        if (out == null) {
            throw new IllegalStateException("Skin path is null.");
        }
        Files.createDirectories(out.getParent());
        Path tmp = out.resolveSibling(out.getFileName().toString() + ".tmp");
        ImageIO.write(img, "png", tmp.toFile());
        try {
            Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Fetches official Mojang signed texture property for a licensed Minecraft username,
     * allowing unmodded clients on multiplayer servers to see the skin too.
     */
    public static SignedTextureProperty fetchMojangSignedSkin(String mojangUsername) {
        if (mojangUsername == null || mojangUsername.isBlank()) return null;
        String cleanUser = mojangUsername.trim();
        if (!MOJANG_NAME_PATTERN.matcher(cleanUser).matches()) return null;
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpResponse<String> profResp = http.send(
                    HttpRequest.newBuilder(URI.create("https://api.mojang.com/users/profiles/minecraft/" + cleanUser))
                            .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );
            if (profResp.statusCode() != 200) return null;
            JsonObject profJson = JsonParser.parseString(profResp.body()).getAsJsonObject();
            String id = profJson.get("id").getAsString();

            HttpResponse<String> sessResp = http.send(
                    HttpRequest.newBuilder(URI.create("https://sessionserver.mojang.com/session/minecraft/profile/" + id + "?unsigned=false"))
                            .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );
            if (sessResp.statusCode() != 200) return null;
            JsonObject sessJson = JsonParser.parseString(sessResp.body()).getAsJsonObject();
            JsonArray props = sessJson.getAsJsonArray("properties");
            for (JsonElement el : props) {
                JsonObject p = el.getAsJsonObject();
                if ("textures".equals(str(p, "name", "")) && p.has("value") && p.has("signature")) {
                    return new SignedTextureProperty(p.get("value").getAsString(), p.get("signature").getAsString());
                }
            }
        } catch (Exception e) {
            Constants.LOG.warn("Failed fetching Mojang skin for {}: {}", mojangUsername, e.toString());
        }
        return null;
    }

    public static void applySignedProperty(GameProfile profile, SignedTextureProperty prop) {
        if (profile == null || prop == null) return;
        profile.getProperties().removeAll("textures");
        profile.getProperties().put("textures", new Property("textures", prop.value(), prop.signature()));
    }

    // ==================== UV DRAWING HELPERS ====================

    private static void drawFace(BufferedImage img, Color skin, Color eye, Color hair, String eyeStyle) {
        // Eyebrows
        Color brow = shade(hair, 0.85f);
        setPx(img, 9, 10, brow);
        setPx(img, 10, 10, brow);
        setPx(img, 13, 10, brow);
        setPx(img, 14, 10, brow);

        if ("visor".equalsIgnoreCase(eyeStyle)) {
            fillRect(img, 8, 11, 8, 2, eye);
            fillRect(img, 9, 11, 6, 1, shade(eye, 1.3f));
        } else if ("anime_big".equalsIgnoreCase(eyeStyle)) {
            fillRect(img, 9, 11, 2, 2, Color.WHITE);
            fillRect(img, 13, 11, 2, 2, Color.WHITE);
            fillRect(img, 10, 11, 1, 2, eye);
            fillRect(img, 13, 11, 1, 2, eye);
            setPx(img, 10, 11, shade(eye, 1.35f));
            setPx(img, 13, 11, shade(eye, 1.35f));
        } else {
            // Classic expressive 2px eyes
            setPx(img, 9, 12, Color.WHITE);
            setPx(img, 10, 12, eye);
            setPx(img, 13, 12, eye);
            setPx(img, 14, 12, Color.WHITE);
        }
        // Subtle nose/mouth shadow
        setPx(img, 11, 14, shade(skin, 0.82f));
        setPx(img, 12, 14, shade(skin, 0.82f));
    }

    private static void drawHairAndHat(BufferedImage img, Color hair, Color accent, String style, Random rng) {
        // Top of head (UV 8,0..15,7), Back of head (UV 24,8..31,15), Sides (UV 0,8..7,15 & 16,8..23,15)
        fillShadedRect(img, 8, 0, 8, 8, hair, rng, 0.07f);
        fillShadedRect(img, 24, 8, 8, 6, hair, rng, 0.07f);
        fillShadedRect(img, 0, 8, 8, 4, hair, rng, 0.07f);
        fillShadedRect(img, 16, 8, 8, 4, hair, rng, 0.07f);
        // Front bangs
        fillShadedRect(img, 8, 8, 8, 2, hair, rng, 0.06f);
        setPx(img, 8, 10, hair);
        setPx(img, 15, 10, hair);

        if ("long".equalsIgnoreCase(style)) {
            fillShadedRect(img, 24, 8, 8, 8, hair, rng, 0.07f);
            fillShadedRect(img, 0, 8, 4, 8, hair, rng, 0.07f);
            fillShadedRect(img, 20, 8, 4, 8, hair, rng, 0.07f);
        }

        // Outer 3D Hat layer (UV offset +32, 0) for depth!
        if ("crown".equalsIgnoreCase(style)) {
            Color gold = new Color(0xF1C40F);
            fillRect(img, 32, 10, 32, 2, gold);
            for (int x = 32; x < 64; x += 2) setPx(img, x, 9, shade(gold, 1.15f));
            setPx(img, 43, 10, accent);
            setPx(img, 44, 10, accent);
        } else if ("bandana".equalsIgnoreCase(style)) {
            fillRect(img, 32, 9, 32, 2, accent);
            setPx(img, 59, 11, accent.darker());
            setPx(img, 60, 12, accent.darker());
        } else if ("hoodie_up".equalsIgnoreCase(style)) {
            fillTexturedBox(img, 32, 0, 8, 8, 8, accent, rng, 0.05f);
            // Cut open the face window on front of outer hat (UV 40..47, 9..15)
            clearRect(img, 41, 9, 6, 7);
        } else {
            // Fluffy 3D hair tufts on outer layer
            setPx(img, 41, 9, shade(hair, 1.08f));
            setPx(img, 42, 9, hair);
            setPx(img, 45, 9, shade(hair, 1.08f));
        }
    }

    private static void drawOuterOutfit(BufferedImage img, Color top, Color accent, String style, int armW, Random rng) {
        if ("none".equalsIgnoreCase(style)) return;

        if ("scarf".equalsIgnoreCase(style)) {
            // 3D Scarf around upper chest & back (Body Outer UV 16,32 -> front is 20..27, 36..47)
            fillShadedRect(img, 16, 36, 24, 3, accent, rng, 0.05f);
            fillShadedRect(img, 21, 39, 2, 5, accent.darker(), rng, 0.05f);
        } else if ("open_jacket".equalsIgnoreCase(style) || "hoodie".equalsIgnoreCase(style)) {
            Color jCol = "hoodie".equalsIgnoreCase(style) ? shade(top, 1.12f) : accent;
            fillTexturedBox(img, 16, 32, 8, 12, 4, jCol, rng, 0.05f);
            if ("open_jacket".equalsIgnoreCase(style)) {
                // Open center front revealing inner shirt!
                clearRect(img, 22, 36, 4, 12);
            }
            // Outer sleeves (short rolled cuffs)
            fillShadedRect(img, 40, 36, 4 + armW + 4 + armW, 8, jCol, rng, 0.05f);
            fillShadedRect(img, 48, 52, 4 + armW + 4 + armW, 8, jCol, rng, 0.05f);
        }
    }

    private static void fillTexturedBox(BufferedImage img, int u, int v, int w, int h, int d, Color base, Random rng, float noise) {
        // Top (u+d, v, w, d)
        fillShadedRect(img, u + d, v, w, d, shade(base, 1.08f), rng, noise);
        // Bottom (u+d+w, v, w, d)
        fillShadedRect(img, u + d + w, v, w, d, shade(base, 0.78f), rng, noise);
        // Right (u, v+d, d, h)
        fillShadedRect(img, u, v + d, d, h, shade(base, 0.90f), rng, noise);
        // Front (u+d, v+d, w, h)
        fillShadedRect(img, u + d, v + d, w, h, base, rng, noise);
        // Left (u+d+w, v+d, d, h)
        fillShadedRect(img, u + d + w, v + d, d, h, shade(base, 0.92f), rng, noise);
        // Back (u+d+w+d, v+d, w, h)
        fillShadedRect(img, u + d + w + d, v + d, w, h, shade(base, 0.86f), rng, noise);
    }

    private static void fillShadedRect(BufferedImage img, int x0, int y0, int w, int h, Color base, Random rng, float noise) {
        for (int y = y0; y < y0 + h; y++) {
            for (int x = x0; x < x0 + w; x++) {
                float factor = 1.0f + ((rng.nextFloat() * 2.0f - 1.0f) * noise);
                setPx(img, x, y, shade(base, factor));
            }
        }
    }

    private static void fillRect(BufferedImage img, int x0, int y0, int w, int h, Color c) {
        int xs = Math.max(0, x0);
        int ys = Math.max(0, y0);
        int xe = Math.min(64, x0 + Math.max(0, w));
        int ye = Math.min(64, y0 + Math.max(0, h));
        for (int y = ys; y < ye; y++) {
            for (int x = xs; x < xe; x++) {
                img.setRGB(x, y, c.getRGB());
            }
        }
    }

    private static void clearRect(BufferedImage img, int x0, int y0, int w, int h) {
        for (int y = y0; y < y0 + h; y++) {
            for (int x = x0; x < x0 + w; x++) {
                if (x >= 0 && x < 64 && y >= 0 && y < 64) {
                    img.setRGB(x, y, 0x00000000);
                }
            }
        }
    }

    private static void setPx(BufferedImage img, int x, int y, Color c) {
        if (x >= 0 && x < 64 && y >= 0 && y < 64) {
            img.setRGB(x, y, c.getRGB());
        }
    }

    private static Color shade(Color c, float factor) {
        int r = Math.max(0, Math.min(255, Math.round(c.getRed() * factor)));
        int g = Math.max(0, Math.min(255, Math.round(c.getGreen() * factor)));
        int b = Math.max(0, Math.min(255, Math.round(c.getBlue() * factor)));
        return new Color(r, g, b, c.getAlpha());
    }

    private static Color parseHex(JsonObject obj, String key, String fallback) {
        String raw = str(obj, key, fallback).trim();
        if (raw.startsWith("#")) raw = raw.substring(1);
        try {
            if (raw.length() == 8) {
                long v = Long.parseLong(raw, 16);
                return new Color((int) v, true);
            }
            int rgb = Integer.parseInt(raw, 16);
            return new Color((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF, 255);
        } catch (Exception ignored) {
            int fb = Integer.parseInt(fallback.substring(1), 16);
            return new Color(fb);
        }
    }

    private static String str(JsonObject obj, String key, String def) {
        return obj != null && obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : def;
    }

    private static int intVal(JsonObject obj, String key, int def) {
        return obj != null && obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : def;
    }
}
