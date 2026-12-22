package com.keepyourbuilding.core.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.keepyourbuilding.core.KybConstants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class ServerConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public String storageDirectory = "keepyourbuilding_schematics";
    public boolean allowSaving = true;
    public boolean allowPlacing = true;
    public boolean requireServerSignature = true;

    public int maxSizeX = KybConstants.DEFAULT_MAX_SIZE_X;
    public int maxSizeZ = KybConstants.DEFAULT_MAX_SIZE_Z;
    public int maxSizeY = KybConstants.DEFAULT_MAX_SIZE_Y;

    /**
     * 0 or negative = unlimited schematics per player.
     */
    public int maxSchematicsPerPlayer = 0;

    public int blocksPerTick = KybConstants.DEFAULT_BLOCKS_PER_TICK;
    public int undoWindowDays = KybConstants.DEFAULT_UNDO_WINDOW_DAYS;

    public boolean preserveContainerItems = true;
    public boolean preserveEntities = true;

    public boolean preventOverlappingSelections = true;
    public PackOnSaveMode packOnSaveMode = PackOnSaveMode.FULL_CLEAR;
    public boolean allowPlayerRevokeUnused = true;

    public List<String> blacklistedBlocks = new ArrayList<>(List.of(
            "minecraft:bedrock",
            "minecraft:command_block",
            "minecraft:chain_command_block",
            "minecraft:repeating_command_block",
            "minecraft:structure_block",
            "minecraft:structure_void",
            "minecraft:jigsaw",
            "minecraft:barrier",
            "minecraft:light",
            "minecraft:spawner",
            "minecraft:trial_spawner",
            "minecraft:vault",
            "minecraft:end_portal",
            "minecraft:end_portal_frame",
            "minecraft:end_gateway",
            "minecraft:nether_portal",
            "minecraft:reinforced_deepslate"
    ));

    public List<String> blacklistedItems = new ArrayList<>();

    public List<String> blacklistedEntities = new ArrayList<>(List.of(
            "minecraft:ender_dragon",
            "minecraft:wither",
            "minecraft:player"
    ));

    public List<String> protectedTargetBlocks = new ArrayList<>(List.of(
            "minecraft:bedrock",
            "minecraft:end_portal_frame",
            "minecraft:end_portal",
            "minecraft:end_gateway",
            "minecraft:command_block",
            "minecraft:chain_command_block",
            "minecraft:repeating_command_block",
            "minecraft:barrier"
    ));

    public transient Set<String> blacklistedBlockSet = Set.of();
    public transient Set<String> blacklistedItemSet = Set.of();
    public transient Set<String> blacklistedEntitySet = Set.of();
    public transient Set<String> protectedTargetBlockSet = Set.of();

    public void rebuildCaches() {
        if (storageDirectory == null || storageDirectory.isBlank()) {
            storageDirectory = "keepyourbuilding_schematics";
        }
        maxSizeX = Math.max(1, maxSizeX);
        maxSizeZ = Math.max(1, maxSizeZ);
        maxSizeY = Math.max(1, maxSizeY);
        blocksPerTick = Math.max(64, Math.min(65536, blocksPerTick));
        undoWindowDays = Math.max(0, undoWindowDays);
        if (packOnSaveMode == null) packOnSaveMode = PackOnSaveMode.FULL_CLEAR;

        if (blacklistedBlocks == null) blacklistedBlocks = new ArrayList<>();
        if (blacklistedItems == null) blacklistedItems = new ArrayList<>();
        if (blacklistedEntities == null) blacklistedEntities = new ArrayList<>();
        if (protectedTargetBlocks == null) protectedTargetBlocks = new ArrayList<>();

        blacklistedBlockSet = new LinkedHashSet<>(blacklistedBlocks);
        blacklistedItemSet = new LinkedHashSet<>(blacklistedItems);
        blacklistedEntitySet = new LinkedHashSet<>(blacklistedEntities);
        protectedTargetBlockSet = new LinkedHashSet<>(protectedTargetBlocks);
    }

    public Path resolveStoragePath(Path serverRoot) {
        Path p = Path.of(storageDirectory);
        return p.isAbsolute() ? p : serverRoot.resolve(p).normalize();
    }

    public long undoWindowMillis() {
        return undoWindowDays * KybConstants.MILLIS_PER_DAY;
    }

    public static ServerConfig loadOrCreate(Path configFile) throws IOException {
        ServerConfig cfg;
        if (Files.exists(configFile)) {
            String json = Files.readString(configFile, StandardCharsets.UTF_8);
            cfg = GSON.fromJson(json, ServerConfig.class);
            if (cfg == null) {
                cfg = new ServerConfig();
            }
        } else {
            cfg = new ServerConfig();
        }
        cfg.rebuildCaches();
        cfg.save(configFile);
        return cfg;
    }

    public void save(Path configFile) throws IOException {
        rebuildCaches();
        Files.createDirectories(configFile.getParent());
        Files.writeString(configFile, GSON.toJson(this), StandardCharsets.UTF_8);
    }
}
