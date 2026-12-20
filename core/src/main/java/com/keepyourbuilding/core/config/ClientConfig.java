package com.keepyourbuilding.core.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ClientConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public float hologramAlpha = 0.55f;
    public boolean renderSelectionBox = true;
    public boolean renderPreviewOutline = true;
    public int maxPreviewRenderBlocks = 150000;
    public boolean showPlacementOverlayHud = true;

    public void clamp() {
        hologramAlpha = Math.max(0.15f, Math.min(0.95f, hologramAlpha));
        maxPreviewRenderBlocks = Math.max(4096, Math.min(2_000_000, maxPreviewRenderBlocks));
    }

    public static ClientConfig loadOrCreate(Path configFile) throws IOException {
        ClientConfig cfg;
        if (Files.exists(configFile)) {
            String json = Files.readString(configFile, StandardCharsets.UTF_8);
            cfg = GSON.fromJson(json, ClientConfig.class);
            if (cfg == null) {
                cfg = new ClientConfig();
            }
        } else {
            cfg = new ClientConfig();
        }
        cfg.clamp();
        cfg.save(configFile);
        return cfg;
    }

    public void save(Path configFile) throws IOException {
        clamp();
        Files.createDirectories(configFile.getParent());
        Files.writeString(configFile, GSON.toJson(this), StandardCharsets.UTF_8);
    }
}
