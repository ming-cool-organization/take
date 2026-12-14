package com.smpcam;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Saved to config/smpcam.json; can be edited by hand. */
public class SmpCamConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Camera distance in third person, in blocks (vanilla is 4). */
    public float thirdPersonDistance = 4.0f;
    /** Camera distance in the distant shot, in blocks. */
    public float distantDistance = 7.0f;
    /** Smooth the camera turn in the distant shot, so head movements don't shake the shot. */
    public boolean distantSmoothing = true;
    /** How fast the smoothed camera catches up, per game tick (0.01 = very slow, 1 = instant). */
    public float smoothingStrength = 0.15f;
    /** Lock the vertical angle in the distant shot instead of following where the player looks. */
    public boolean distantLockPitch = false;
    /** Vertical angle used when distantLockPitch is on (positive = looking down at the player). */
    public float distantPitch = 20.0f;
    /** Show the mode name above the hotbar when switching cameras. */
    public boolean showModeMessages = true;

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("smpcam.json");
    }

    public static SmpCamConfig load() {
        Path p = path();
        SmpCamConfig cfg = null;
        if (Files.exists(p)) {
            try (Reader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
                cfg = GSON.fromJson(r, SmpCamConfig.class);
            } catch (Exception e) {
                SmpCamClient.LOGGER.warn("Could not read {}, using defaults", p, e);
            }
        }
        if (cfg == null) cfg = new SmpCamConfig();
        cfg.clamp();
        cfg.save();
        return cfg;
    }

    public void clamp() {
        thirdPersonDistance = clampDistance(thirdPersonDistance);
        distantDistance = clampDistance(distantDistance);
        smoothingStrength = Math.max(0.01f, Math.min(1.0f, smoothingStrength));
        distantPitch = Math.max(-90f, Math.min(90f, distantPitch));
    }

    public static float clampDistance(float d) {
        return Math.max(1.0f, Math.min(32.0f, d));
    }

    public void save() {
        Path p = path();
        try {
            Files.createDirectories(p.getParent());
            try (Writer w = Files.newBufferedWriter(p, StandardCharsets.UTF_8)) {
                GSON.toJson(this, w);
            }
        } catch (IOException e) {
            SmpCamClient.LOGGER.warn("Could not save {}", p, e);
        }
    }
}
