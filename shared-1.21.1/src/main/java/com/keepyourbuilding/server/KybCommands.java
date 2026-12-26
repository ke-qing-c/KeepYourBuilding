package com.keepyourbuilding.server;

import com.keepyourbuilding.KybCommon;
import com.keepyourbuilding.core.config.PackOnSaveMode;
import com.keepyourbuilding.core.storage.LockedRegion;
import com.keepyourbuilding.core.storage.SchematicMetadata;
import com.keepyourbuilding.core.storage.SchematicRepository;
import com.keepyourbuilding.network.KybPayloads;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.level.ServerPlayer;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

public final class KybCommands {
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private static final SuggestionProvider<CommandSourceStack> SUGGEST_IDS = (ctx, builder) -> {
        KybServerManager mgr = KybServerManager.get();
        if (mgr != null) {
            String rem = builder.getRemainingLowerCase();
            for (SchematicMetadata m : mgr.repository().listAllMetadata()) {
                if (m.id != null && m.id.toLowerCase(Locale.ROOT).startsWith(rem)) {
                    builder.suggest(m.id);
                }
            }
        }
        return builder.buildFuture();
    };

    private KybCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("kyb")
                .then(Commands.literal("admin")
                        .requires(src -> src.hasPermission(2))
                        .then(Commands.literal("list")
                                .executes(ctx -> listSchematics(ctx.getSource(), null))
                                .then(Commands.argument("creator", StringArgumentType.word())
                                        .executes(ctx -> listSchematics(ctx.getSource(), StringArgumentType.getString(ctx, "creator")))))
                        .then(Commands.literal("info")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests(SUGGEST_IDS)
                                        .executes(ctx -> infoSchematic(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                        .then(Commands.literal("reset")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests(SUGGEST_IDS)
                                        .executes(ctx -> resetSchematic(ctx.getSource(), StringArgumentType.getString(ctx, "id"), false))
                                        .then(Commands.literal("active")
                                                .executes(ctx -> resetSchematic(ctx.getSource(), StringArgumentType.getString(ctx, "id"), false)))
                                        .then(Commands.literal("original")
                                                .executes(ctx -> resetSchematic(ctx.getSource(), StringArgumentType.getString(ctx, "id"), true)))))
                        .then(Commands.literal("reissue")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests(SUGGEST_IDS)
                                        .then(Commands.argument("target", EntityArgument.player())
                                                .executes(ctx -> reissueKey(
                                                        ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "id"),
                                                        EntityArgument.getPlayer(ctx, "target"))))))
                        .then(Commands.literal("undo")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests(SUGGEST_IDS)
                                        .executes(ctx -> forceUndo(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                        .then(Commands.literal("finalize")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests(SUGGEST_IDS)
                                        .executes(ctx -> forceFinalize(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                        .then(Commands.literal("locked")
                                .executes(ctx -> listLockedRegions(ctx.getSource(), false))
                                .then(Commands.literal("here")
                                        .executes(ctx -> listLockedRegions(ctx.getSource(), true))))
                        .then(Commands.literal("unlock")
                                .then(Commands.literal("here")
                                        .executes(ctx -> unlockRegionsHere(ctx.getSource())))
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests(SUGGEST_IDS)
                                        .executes(ctx -> unlockRegion(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                        .then(Commands.literal("revoke")
                                .then(Commands.argument("id", StringArgumentType.word())
                                        .suggests(SUGGEST_IDS)
                                        .executes(ctx -> forceRevoke(ctx.getSource(), StringArgumentType.getString(ctx, "id"), true))
                                        .then(Commands.literal("unpack")
                                                .executes(ctx -> forceRevoke(ctx.getSource(), StringArgumentType.getString(ctx, "id"), true)))
                                        .then(Commands.literal("no-unpack")
                                                .executes(ctx -> forceRevoke(ctx.getSource(), StringArgumentType.getString(ctx, "id"), false)))))
                        .then(Commands.literal("config")
                                .then(Commands.literal("allowSaving")
                                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                .executes(ctx -> setConfigFlag(ctx.getSource(), "allowSaving", BoolArgumentType.getBool(ctx, "enabled")))))
                                .then(Commands.literal("allowPlacing")
                                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                .executes(ctx -> setConfigFlag(ctx.getSource(), "allowPlacing", BoolArgumentType.getBool(ctx, "enabled")))))
                                .then(Commands.literal("preventOverlap")
                                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                .executes(ctx -> setConfigFlag(ctx.getSource(), "preventOverlap", BoolArgumentType.getBool(ctx, "enabled")))))
                                .then(Commands.literal("packOnSave")
                                        .then(Commands.argument("mode", StringArgumentType.word())
                                                .suggests((ctx, builder) -> {
                                                    for (PackOnSaveMode mode : PackOnSaveMode.values()) {
                                                        builder.suggest(mode.name());
                                                    }
                                                    return builder.buildFuture();
                                                })
                                                .executes(ctx -> setPackOnSave(ctx.getSource(), StringArgumentType.getString(ctx, "mode"))))))
                        .then(Commands.literal("reload")
                                .executes(ctx -> reloadConfig(ctx.getSource())))
                )
        );
    }

    private static int listSchematics(CommandSourceStack source, String creatorFilter) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        try {
            List<SchematicMetadata> all = mgr.repository().listAllMetadata();
            List<SchematicMetadata> filtered = creatorFilter == null
                    ? all
                    : all.stream().filter(m -> m.creatorName != null && m.creatorName.equalsIgnoreCase(creatorFilter)).toList();

            source.sendSuccess(() -> Component.literal("=== KeepYourBuilding Archives (" + filtered.size() + ") ===")
                    .withStyle(ChatFormatting.AQUA), false);
            for (SchematicMetadata m : filtered) {
                ChatFormatting stateColor = switch (m.state) {
                    case UNUSED -> ChatFormatting.GREEN;
                    case USED -> ChatFormatting.GOLD;
                    case REVOKED -> ChatFormatting.RED;
                    default -> ChatFormatting.YELLOW;
                };
                String line = String.format("[%s] %s | by %s | %dx%dx%d | %s%s",
                        m.id, m.name, m.creatorName, m.sizeX, m.sizeY, m.sizeZ,
                        m.state.name(), m.hasActiveRevision ? " (Rev)" : "");
                source.sendSuccess(() -> Component.literal(line).withStyle(style -> style
                        .withColor(stateColor)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, m.id))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                Component.literal("Click to copy full ID: " + m.id)))), false);
            }
            return filtered.size();
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error listing schematics: " + e.getMessage()));
            return 0;
        }
    }

    private static int infoSchematic(CommandSourceStack source, String idPrefix) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        Optional<String> fullId = mgr.repository().resolvePrefixId(idPrefix);
        if (fullId.isEmpty()) {
            source.sendFailure(Component.literal("Schematic ID not found or ambiguous: " + idPrefix));
            return 0;
        }
        try {
            SchematicMetadata m = mgr.repository().getMetadata(fullId.get()).orElseThrow();
            source.sendSuccess(() -> Component.literal("=== Schematic Info: " + m.name + " ===").withStyle(ChatFormatting.AQUA), false);
            source.sendSuccess(() -> Component.literal("ID: " + m.id).withStyle(style -> style
                    .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, m.id))
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                            Component.literal("Click to copy full ID: " + m.id)))), false);
            source.sendSuccess(() -> Component.literal("Creator: " + m.creatorName + " (" + m.creatorUuid + ")"), false);
            source.sendSuccess(() -> Component.literal("Saved: " + TIME_FMT.format(Instant.ofEpochMilli(m.createdAt)) + " | MC " + m.mcVersion + " (DV " + m.dataVersion + ")"), false);
            source.sendSuccess(() -> Component.literal("Size: " + m.sizeX + "x" + m.sizeY + "x" + m.sizeZ + " | Blocks: " + m.nonAirBlockCount + " | BE: " + m.blockEntityCount + " | Entities: " + m.entityCount), false);
            source.sendSuccess(() -> Component.literal("State: " + m.state + " | Uses: " + m.useCount + " | Undos: " + m.undoCount + " | ActiveRevision: " + m.hasActiveRevision), false);
            if (m.hasNonVanillaBlocks) {
                source.sendSuccess(() -> Component.literal("Non-Vanilla Blocks: " + m.nonVanillaBlockCount + " " + m.nonVanillaBlockSamples).withStyle(ChatFormatting.RED), false);
            }
            if (m.sourceDimension != null && !m.sourceDimension.isBlank()) {
                source.sendSuccess(() -> Component.literal("Source Region: " + m.sourceDimension
                        + " (" + m.sourceMinX + "," + m.sourceMinY + "," + m.sourceMinZ + ") ~ ("
                        + m.sourceMaxX + "," + m.sourceMaxY + "," + m.sourceMaxZ + ")"
                        + " | RegionLocked=" + m.sourceRegionLocked
                        + " | PackMode=" + m.packModeUsed
                        + " | PackedCleared=" + m.packedCleared), false);
            }
            if (m.revokedAt > 0) {
                source.sendSuccess(() -> Component.literal("Revoked: " + TIME_FMT.format(Instant.ofEpochMilli(m.revokedAt))
                        + " by " + m.revokedByName).withStyle(ChatFormatting.RED), false);
            }
            if (m.lastPlacedAt > 0) {
                source.sendSuccess(() -> Component.literal("Last Placed: by " + m.lastPlacedByName + " at " + m.lastPlacedDimension
                        + " (" + m.lastPlacedX + "," + m.lastPlacedY + "," + m.lastPlacedZ + ")"
                        + (m.undoDeadline > 0 ? " | Undo until: " + TIME_FMT.format(Instant.ofEpochMilli(m.undoDeadline)) : "")), false);
            }
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Failed to read info: " + e.getMessage()));
            return 0;
        }
    }

    private static int resetSchematic(CommandSourceStack source, String idPrefix, boolean revertToOriginal) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        Optional<String> fullId = mgr.repository().resolvePrefixId(idPrefix);
        if (fullId.isEmpty()) {
            source.sendFailure(Component.literal("Schematic ID not found or ambiguous: " + idPrefix));
            return 0;
        }
        try {
            Optional<SchematicMetadata> updated = mgr.repository().adminReset(fullId.get(), revertToOriginal, source.getTextName());
            if (updated.isEmpty()) {
                source.sendFailure(Component.literal("Schematic not found."));
                return 0;
            }
            mgr.invalidatePreviewCache(fullId.get());
            mgr.broadcastLockedRegionsToAllPlayers();
            source.sendSuccess(() -> Component.literal("Reset schematic '" + updated.get().name + "' to UNUSED (revertToOriginal=" + revertToOriginal + ").")
                    .withStyle(ChatFormatting.GREEN), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Reset failed: " + e.getMessage()));
            return 0;
        }
    }

    private static int reissueKey(CommandSourceStack source, String idPrefix, ServerPlayer target) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        Optional<String> fullId = mgr.repository().resolvePrefixId(idPrefix);
        if (fullId.isEmpty()) {
            source.sendFailure(Component.literal("Schematic ID not found or ambiguous: " + idPrefix));
            return 0;
        }
        try {
            Optional<SchematicRepository.SaveResult> reissued = mgr.repository().adminReissueCredential(fullId.get(), source.getTextName());
            if (reissued.isEmpty()) {
                source.sendFailure(Component.literal("Schematic not found."));
                return 0;
            }
            SchematicRepository.SaveResult res = reissued.get();
            KybCommon.platform().sendToPlayer(target, new KybPayloads.S2CCredentialIssuedPayload(
                    res.metadata().id,
                    res.metadata().name,
                    res.encodedEnvelope(),
                    res.metadata().hasNonVanillaBlocks,
                    res.metadata().nonVanillaBlockCount
            ));
            source.sendSuccess(() -> Component.literal("Reissued credential for '" + res.metadata().name
                    + "' (old key invalidated) and delivered to " + target.getGameProfile().getName() + ".")
                    .withStyle(ChatFormatting.GREEN), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Reissue failed: " + e.getMessage()));
            return 0;
        }
    }

    private static int forceUndo(CommandSourceStack source, String idPrefix) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        Optional<String> fullId = mgr.repository().resolvePrefixId(idPrefix);
        if (fullId.isEmpty()) {
            source.sendFailure(Component.literal("Schematic ID not found or ambiguous: " + idPrefix));
            return 0;
        }
        ServerPlayer player = source.getPlayer();
        boolean ok = mgr.adminForceUndo(fullId.get(), player, source.getTextName());
        if (ok) {
            source.sendSuccess(() -> Component.literal("Started forced Undo + live state recapture for " + fullId.get())
                    .withStyle(ChatFormatting.GREEN), true);
            return 1;
        } else {
            source.sendFailure(Component.literal("Cannot undo schematic (not in USED state or snapshot missing)."));
            return 0;
        }
    }

    private static int forceFinalize(CommandSourceStack source, String idPrefix) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        Optional<String> fullId = mgr.repository().resolvePrefixId(idPrefix);
        if (fullId.isEmpty()) {
            source.sendFailure(Component.literal("Schematic ID not found or ambiguous: " + idPrefix));
            return 0;
        }
        boolean ok = mgr.adminForceFinalize(fullId.get(), source.getPlayer(), source.getTextName());
        if (ok) {
            source.sendSuccess(() -> Component.literal("Finalized placement and unlocked Undo region for " + fullId.get())
                    .withStyle(ChatFormatting.GREEN), true);
            return 1;
        } else {
            source.sendFailure(Component.literal("Cannot finalize schematic (not in USED state, busy, or no active Undo window)."));
            return 0;
        }
    }

    private static int listLockedRegions(CommandSourceStack source, boolean onlyHere) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        try {
            List<LockedRegion> regions;
            String header;
            if (onlyHere) {
                ServerPlayer player = source.getPlayer();
                if (player == null) {
                    source.sendFailure(Component.literal("This command must be run by a player. Use '/kyb admin locked' from console."));
                    return 0;
                }
                String dimId = player.serverLevel().dimension().location().toString();
                BlockPos feet = player.blockPosition();
                regions = mgr.repository().findAllOverlappingRegions(
                        mgr.worldId(), dimId,
                        feet.getX(), feet.getY(), feet.getZ(),
                        feet.getX(), feet.getY() + 1, feet.getZ(),
                        System.currentTimeMillis());
                header = "=== KeepYourBuilding Locked Regions Here (" + regions.size() + ") ===";
            } else {
                regions = mgr.repository().listLockedRegions(mgr.worldId(), null, System.currentTimeMillis());
                header = "=== KeepYourBuilding Locked Regions (" + regions.size() + ") ===";
            }
            source.sendSuccess(() -> Component.literal(header).withStyle(ChatFormatting.AQUA), false);
            if (regions.isEmpty()) {
                source.sendSuccess(() -> Component.literal("No active locked regions found.")
                        .withStyle(ChatFormatting.GRAY), false);
                return 0;
            }
            for (LockedRegion r : regions) {
                boolean isUndo = r.kind() == LockedRegion.Kind.ACTIVE_UNDO;
                ChatFormatting color = isUndo ? ChatFormatting.GOLD : ChatFormatting.RED;
                String tag = isUndo ? "[UNDO]" : "[SOURCE]";
                String line = String.format("%s [%s] %s | by %s | %s %s",
                        tag, r.schematicId(), r.name(), r.ownerName(), r.dimensionId(), r.formatBounds());
                source.sendSuccess(() -> Component.literal(line).withStyle(style -> style
                        .withColor(color)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, r.schematicId()))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                Component.literal("Click to copy full ID: " + r.schematicId())))), false);
            }
            return regions.size();
        } catch (Exception e) {
            source.sendFailure(Component.literal("Error listing locked regions: " + e.getMessage()));
            return 0;
        }
    }

    private static int unlockRegionsHere(CommandSourceStack source) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("This command must be run by a player. Use '/kyb admin locked' and '/kyb admin unlock <id>' from console."));
            return 0;
        }
        String dimId = player.serverLevel().dimension().location().toString();
        BlockPos feet = player.blockPosition();
        List<LockedRegion> hits = mgr.repository().findAllOverlappingRegions(
                mgr.worldId(), dimId,
                feet.getX(), feet.getY(), feet.getZ(),
                feet.getX(), feet.getY() + 1, feet.getZ(),
                System.currentTimeMillis());
        if (hits.isEmpty()) {
            source.sendFailure(Component.literal("No locked region intersects your position ("
                    + feet.getX() + "," + feet.getY() + "," + feet.getZ() + ") in " + dimId
                    + ". Stand inside the box or run '/kyb admin locked'."));
            return 0;
        }
        try {
            Set<String> ids = new LinkedHashSet<>();
            for (LockedRegion r : hits) {
                ids.add(r.schematicId());
            }
            int unlockedCount = 0;
            for (String id : ids) {
                Optional<SchematicMetadata> updated = mgr.repository().adminUnlockRegion(id, source.getTextName());
                if (updated.isPresent()) {
                    unlockedCount++;
                    SchematicMetadata m = updated.get();
                    source.sendSuccess(() -> Component.literal("Unlocked all region locks (source & undo) for '"
                            + m.name + "' [" + m.id + "].").withStyle(ChatFormatting.GREEN), true);
                }
            }
            mgr.broadcastLockedRegionsToAllPlayers();
            return unlockedCount;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Unlock here failed: " + e.getMessage()));
            return 0;
        }
    }

    private static int unlockRegion(CommandSourceStack source, String idPrefix) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        Optional<String> fullId = mgr.repository().resolvePrefixId(idPrefix);
        if (fullId.isEmpty()) {
            source.sendFailure(Component.literal("Schematic ID not found or ambiguous: " + idPrefix));
            return 0;
        }
        try {
            Optional<SchematicMetadata> updated = mgr.repository().adminUnlockRegion(fullId.get(), source.getTextName());
            if (updated.isEmpty()) {
                source.sendFailure(Component.literal("Schematic not found."));
                return 0;
            }
            SchematicMetadata m = updated.get();
            mgr.broadcastLockedRegionsToAllPlayers();
            int remaining = mgr.repository().listLockedRegions(mgr.worldId(), null, System.currentTimeMillis()).size();
            source.sendSuccess(() -> Component.literal("Unlocked all region locks (source & undo) for '"
                    + m.name + "' [" + m.id + "]. Active locks remaining in this world: " + remaining
                    + (remaining > 0 ? " (use '/kyb admin locked' to inspect)" : "") + ".")
                    .withStyle(ChatFormatting.GREEN), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Unlock failed: " + e.getMessage()));
            return 0;
        }
    }

    private static int forceRevoke(CommandSourceStack source, String idPrefix, boolean unpack) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        Optional<String> fullId = mgr.repository().resolvePrefixId(idPrefix);
        if (fullId.isEmpty()) {
            source.sendFailure(Component.literal("Schematic ID not found or ambiguous: " + idPrefix));
            return 0;
        }
        ServerPlayer player = source.getPlayer();
        boolean ok = mgr.adminForceRevoke(fullId.get(), player, source.getTextName(), unpack);
        if (ok) {
            source.sendSuccess(() -> Component.literal("Revoked schematic " + fullId.get() + " (unpack=" + unpack + ").")
                    .withStyle(ChatFormatting.GREEN), true);
            return 1;
        } else {
            source.sendFailure(Component.literal("Cannot revoke schematic (not in UNUSED state, busy, or unpack unavailable). Try '/kyb admin revoke <id> no-unpack' or '/kyb admin unlock <id>'."));
            return 0;
        }
    }

    private static int setConfigFlag(CommandSourceStack source, String flag, boolean enabled) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        if ("allowSaving".equals(flag)) {
            mgr.config().allowSaving = enabled;
        } else if ("allowPlacing".equals(flag)) {
            mgr.config().allowPlacing = enabled;
        } else if ("preventOverlap".equals(flag)) {
            mgr.config().preventOverlappingSelections = enabled;
        }
        try {
            mgr.saveConfig();
            if ("preventOverlap".equals(flag)) {
                mgr.broadcastLockedRegionsToAllPlayers();
            }
            source.sendSuccess(() -> Component.literal("Updated KeepYourBuilding " + flag + " = " + enabled)
                    .withStyle(ChatFormatting.GREEN), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Failed to save config: " + e.getMessage()));
            return 0;
        }
    }

    private static int setPackOnSave(CommandSourceStack source, String rawMode) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        PackOnSaveMode parsed;
        try {
            parsed = PackOnSaveMode.valueOf(rawMode.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            source.sendFailure(Component.literal("Invalid packOnSave mode: " + rawMode
                    + ". Expected FULL_CLEAR, CLEAR_CONTAINERS_AND_ENTITIES, or NONE."));
            return 0;
        }
        mgr.config().packOnSaveMode = parsed;
        try {
            mgr.saveConfig();
            source.sendSuccess(() -> Component.literal("Updated KeepYourBuilding packOnSaveMode = " + parsed.name())
                    .withStyle(ChatFormatting.GREEN), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Failed to save config: " + e.getMessage()));
            return 0;
        }
    }

    private static int reloadConfig(CommandSourceStack source) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) return 0;
        try {
            mgr.reloadConfig();
            source.sendSuccess(() -> Component.literal("Reloaded KeepYourBuilding server config & archive index ("
                    + mgr.repository().storageRoot() + ")").withStyle(ChatFormatting.GREEN), true);
            return 1;
        } catch (Exception e) {
            source.sendFailure(Component.literal("Reload failed: " + e.getMessage()));
            return 0;
        }
    }
}
