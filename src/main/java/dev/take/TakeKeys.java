package dev.take;

import java.io.IOException;
import java.nio.file.*;
import java.util.Properties;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.util.InputUtil;
import org.lwjgl.glfw.GLFW;

/** Client-only configurable keybindings without requiring Fabric API. */
public final class TakeKeys {
    private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("take-client.properties");
    private static volatile int menuKey = GLFW.GLFW_KEY_F8;
    private static volatile int clipKey = GLFW.GLFW_KEY_F9;
    private static volatile boolean loaded;

    private TakeKeys() {}

    private static void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        if (!Files.isRegularFile(FILE)) return;
        var props = new Properties();
        try (var reader = Files.newBufferedReader(FILE)) {
            props.load(reader);
            menuKey = parseKey(props.getProperty("menuKey"), GLFW.GLFW_KEY_F8);
            clipKey = parseKey(props.getProperty("clipKey"), GLFW.GLFW_KEY_F9);
        } catch (IOException ex) {
            Take.LOG.warn("Cannot read {}", FILE, ex);
        }
    }

    private static int parseKey(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int code = Integer.parseInt(raw.trim());
            return code == GLFW.GLFW_KEY_UNKNOWN || (code >= 32 && code <= GLFW.GLFW_KEY_LAST) ? code : fallback;
        } catch (NumberFormatException ignored) { return fallback; }
    }

    public static int menuKey() { ensureLoaded(); return menuKey; }
    public static int clipKey() { ensureLoaded(); return clipKey; }

    public static void setMenuKey(int code) {
        ensureLoaded();
        menuKey = code;
        save();
    }

    public static void setClipKey(int code) {
        ensureLoaded();
        clipKey = code;
        save();
    }

    public static String name(int code) {
        if (code == GLFW.GLFW_KEY_UNKNOWN) return "—";
        return InputUtil.fromKeyCode(code, 0).getLocalizedText().getString();
    }

    private static void save() {
        int m = menuKey, c = clipKey;
        Thread.startVirtualThread(() -> {
            try {
                var props = new Properties();
                props.setProperty("menuKey", Integer.toString(m));
                props.setProperty("clipKey", Integer.toString(c));
                Files.createDirectories(FILE.getParent());
                Path tmp = Files.createTempFile(FILE.getParent(), "take-client-", ".tmp");
                try {
                    try (var writer = Files.newBufferedWriter(tmp)) { props.store(writer, "Take Client"); }
                    Policy.moveReplace(tmp, FILE);
                } finally { Files.deleteIfExists(tmp); }
            } catch (IOException ex) {
                Take.LOG.warn("Cannot save {}", FILE, ex);
            }
        });
    }
}
