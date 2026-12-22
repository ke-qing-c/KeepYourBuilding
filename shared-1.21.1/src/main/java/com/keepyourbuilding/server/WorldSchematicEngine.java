package com.keepyourbuilding.server;

import com.keepyourbuilding.KybCommon;
import com.keepyourbuilding.core.config.ServerConfig;
import com.keepyourbuilding.core.model.BlockEntityRecord;
import com.keepyourbuilding.core.model.BlockStateEntry;
import com.keepyourbuilding.core.model.EntityRecord;
import com.keepyourbuilding.core.model.MirrorMode;
import com.keepyourbuilding.core.model.RotationStep;
import com.keepyourbuilding.core.model.SchematicData;
import com.keepyourbuilding.core.model.SchematicTransform;
import com.keepyourbuilding.core.model.UndoSnapshotData;
import com.keepyourbuilding.core.model.VoxelOpList;
import com.mojang.datafixers.DSL;
import com.mojang.serialization.Dynamic;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.Clearable;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * High-performance world capture, single-pass placement preparation, DataFixer migration, and undo restoration engine.
 * Uses direct LevelChunkSection reads, O(1) empty-air section skipping, IdentityHashMap BlockState palette caching,
 * and direct chunk BlockEntity map traversal to eliminate per-voxel overhead.
 */
public final class WorldSchematicEngine {
    public static final int PLACE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    private static final List<String> CONTAINER_NBT_KEYS = List.of(
            "Items", "Inventory", "item", "Book", "RecordItem", "Flower", "Sherds"
    );

    private WorldSchematicEngine() {
    }

    public record CaptureResult(SchematicData data, int skippedBlacklistedBlocks) {
    }

    public record PreparedPlacement(
            UndoSnapshotData undoSnapshot,
            VoxelOpList pass1Solid,
            VoxelOpList pass2Support,
            int skippedProtectedOrUnknown
    ) {
    }

    public static int currentDataVersion() {
        return SharedConstants.getCurrentVersion().getDataVersion().getVersion();
    }

    public static String currentMcVersion() {
        return SharedConstants.getCurrentVersion().getName();
    }

    public static boolean areAllChunksLoaded(ServerLevel level, int minX, int minZ, int maxX, int maxZ) {
        int minCx = minX >> 4;
        int maxCx = maxX >> 4;
        int minCz = minZ >> 4;
        int maxCz = maxZ >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (!level.hasChunk(cx, cz)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static Set<Block> resolveBlockIdentitySet(Set<String> blockIds) {
        Set<Block> set = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String id : blockIds) {
            ResourceLocation rl = ResourceLocation.tryParse(id);
            if (rl != null) {
                BuiltInRegistries.BLOCK.getOptional(rl).ifPresent(set::add);
            }
        }
        return set;
    }

    public static CaptureResult captureRegion(
            ServerLevel level,
            BlockPos pos1,
            BlockPos pos2,
            ServerConfig config,
            UndoSnapshotData undoFilterSnapshot
    ) {
        int minX = Math.min(pos1.getX(), pos2.getX());
        int minY = Math.min(pos1.getY(), pos2.getY());
        int minZ = Math.min(pos1.getZ(), pos2.getZ());
        int maxX = Math.max(pos1.getX(), pos2.getX());
        int maxY = Math.max(pos1.getY(), pos2.getY());
        int maxZ = Math.max(pos1.getZ(), pos2.getZ());

        int sizeX = maxX - minX + 1;
        int sizeY = maxY - minY + 1;
        int sizeZ = maxZ - minZ + 1;
        int volume = sizeX * sizeY * sizeZ;

        List<BlockStateEntry> palette = new ArrayList<>(64);
        Map<String, Integer> canonicalToPalette = new LinkedHashMap<>(64);
        IdentityHashMap<BlockState, Integer> stateCache = new IdentityHashMap<>(64);
        BlockStateEntry airEntry = BlockStateEntry.air();
        palette.add(airEntry);
        canonicalToPalette.put(airEntry.canonicalKey(), 0);
        stateCache.put(Blocks.AIR.defaultBlockState(), 0);

        Set<Block> blacklistedBlocks = resolveBlockIdentitySet(config.blacklistedBlockSet);
        int[] blockIndices = new int[volume];
        List<BlockEntityRecord> blockEntities = new ArrayList<>();
        int skippedBlacklisted = 0;

        BlockState lastState = Blocks.AIR.defaultBlockState();
        int lastPaletteIdx = 0;

        int minCx = minX >> 4;
        int maxCx = maxX >> 4;
        int minCz = minZ >> 4;
        int maxCz = maxZ >> 4;
        int minSectionY = level.getMinSection();
        int maxSectionY = level.getMaxSection() - 1;
        int startSec = Math.max(minSectionY, minY >> 4);
        int endSec = Math.min(maxSectionY, maxY >> 4);

        for (int cx = minCx; cx <= maxCx; cx++) {
            int xStart = Math.max(minX, cx << 4);
            int xEnd = Math.min(maxX, (cx << 4) + 15);
            for (int cz = minCz; cz <= maxCz; cz++) {
                int zStart = Math.max(minZ, cz << 4);
                int zEnd = Math.min(maxZ, (cz << 4) + 15);
                LevelChunk chunk = level.getChunk(cx, cz);

                for (int secY = startSec; secY <= endSec; secY++) {
                    LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(secY));
                    // O(1) skip for entirely empty air sections (blockIndices is already 0 = air!)
                    if (section.hasOnlyAir()) {
                        continue;
                    }
                    int yStart = Math.max(minY, secY << 4);
                    int yEnd = Math.min(maxY, (secY << 4) + 15);

                    for (int wy = yStart; wy <= yEnd; wy++) {
                        int ly = wy & 15;
                        int ry = wy - minY;
                        int yBase = ry * sizeZ;
                        for (int wz = zStart; wz <= zEnd; wz++) {
                            int lz = wz & 15;
                            int rz = wz - minZ;
                            int rowBase = (yBase + rz) * sizeX;
                            for (int wx = xStart; wx <= xEnd; wx++) {
                                BlockState state = section.getBlockState(wx & 15, ly, lz);
                                int pIdx;
                                if (state == lastState) {
                                    pIdx = lastPaletteIdx;
                                } else {
                                    Integer cached = stateCache.get(state);
                                    if (cached != null) {
                                        pIdx = cached;
                                    } else if (blacklistedBlocks.contains(state.getBlock())) {
                                        pIdx = -1;
                                        stateCache.put(state, -1);
                                    } else {
                                        BlockStateEntry entry = toBlockStateEntry(state);
                                        pIdx = canonicalToPalette.computeIfAbsent(entry.canonicalKey(), k -> {
                                            int next = palette.size();
                                            palette.add(entry);
                                            return next;
                                        });
                                        stateCache.put(state, pIdx);
                                    }
                                    lastState = state;
                                    lastPaletteIdx = pIdx;
                                }

                                int rx = wx - minX;
                                int idx = rowBase + rx;
                                if (pIdx < 0) {
                                    skippedBlacklisted++;
                                    continue; // blockIndices[idx] already 0 (air)
                                }
                                if (undoFilterSnapshot != null
                                        && idx < undoFilterSnapshot.volume()
                                        && !undoFilterSnapshot.wasPlacedAt(idx)) {
                                    BlockStateEntry origEntry = undoFilterSnapshot.palette()
                                            .get(undoFilterSnapshot.originalBlockIndices()[idx]);
                                    if (palette.get(pIdx).equals(origEntry)) {
                                        continue; // leave as air
                                    }
                                }
                                blockIndices[idx] = pIdx;
                            }
                        }
                    }
                }

                // Direct traversal of only existing BlockEntities in this chunk (skips millions of empty blocks!)
                for (Map.Entry<BlockPos, BlockEntity> beEntry : chunk.getBlockEntities().entrySet()) {
                    BlockPos bp = beEntry.getKey();
                    int wx = bp.getX(), wy = bp.getY(), wz = bp.getZ();
                    if (wx < minX || wx > maxX || wy < minY || wy > maxY || wz < minZ || wz > maxZ) {
                        continue;
                    }
                    int rx = wx - minX, ry = wy - minY, rz = wz - minZ;
                    int idx = (ry * sizeZ + rz) * sizeX + rx;
                    if (blockIndices[idx] == 0) {
                        continue; // Skipped due to blacklist or undoFilter
                    }
                    BlockEntity be = beEntry.getValue();
                    ResourceLocation beKey = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
                    if (beKey != null) {
                        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                        tag.remove("x");
                        tag.remove("y");
                        tag.remove("z");
                        sanitizeBlockEntityTag(tag, config);
                        try {
                            blockEntities.add(new BlockEntityRecord(rx, ry, rz, beKey.toString(), writeCompound(tag)));
                        } catch (IOException e) {
                            KybCommon.LOGGER.warn("Failed to serialize BlockEntity at {}", bp, e);
                        }
                    }
                }
            }
        }

        List<EntityRecord> entities = new ArrayList<>();
        if (config.preserveEntities) {
            AABB box = new AABB(minX, minY, minZ, maxX + 1.0, maxY + 1.0, maxZ + 1.0);
            List<Entity> found = level.getEntitiesOfClass(Entity.class, box, e -> !(e instanceof Player) && e.isAlive());
            for (Entity entity : found) {
                ResourceLocation entKey = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
                if (entKey == null || config.blacklistedEntitySet.contains(entKey.toString())) {
                    continue;
                }
                CompoundTag tag = new CompoundTag();
                if (!entity.save(tag)) {
                    continue;
                }
                tag.remove("UUID");
                tag.remove("Pos");
                tag.remove("Motion");
                if (!config.preserveContainerItems) {
                    stripInventoryTags(tag);
                } else if (!config.blacklistedItemSet.isEmpty()) {
                    filterBlacklistedItems(tag, config.blacklistedItemSet);
                }
                double rx = entity.getX() - minX;
                double ry = entity.getY() - minY;
                double rz = entity.getZ() - minZ;
                if (tag.contains("TileX") && tag.contains("TileY") && tag.contains("TileZ")) {
                    tag.putInt("KybRelTileX", tag.getInt("TileX") - minX);
                    tag.putInt("KybRelTileY", tag.getInt("TileY") - minY);
                    tag.putInt("KybRelTileZ", tag.getInt("TileZ") - minZ);
                    tag.remove("TileX");
                    tag.remove("TileY");
                    tag.remove("TileZ");
                }
                try {
                    entities.add(new EntityRecord(rx, ry, rz, entKey.toString(), writeCompound(tag)));
                } catch (IOException e) {
                    KybCommon.LOGGER.warn("Failed to serialize Entity {}", entKey, e);
                }
            }
        }

        SchematicData data = new SchematicData(
                currentDataVersion(), currentMcVersion(),
                sizeX, sizeY, sizeZ,
                palette, blockIndices, blockEntities, entities
        );
        return new CaptureResult(data, skippedBlacklisted);
    }

    /**
     * Single-pass placement preparation: reads target terrain ONCE via LevelChunkSection to simultaneously
     * capture the 7-day Undo snapshot, enforce protectedTargetBlocks, populate placedMask, and enqueue ONLY
     * actually changing voxels into compact primitive {@link VoxelOpList} queues.
     */
    public static PreparedPlacement preparePlacementSinglePass(
            ServerLevel level,
            String schematicId,
            SchematicData data,
            BlockState[] resolvedPalette,
            boolean[] isUnknownBlock,
            boolean[] paletteSupportDependent,
            BlockPos origin,
            int outSizeX,
            int outSizeY,
            int outSizeZ,
            RotationStep rotation,
            MirrorMode mirror,
            boolean ignoreAir,
            Set<Block> protectedBlocks,
            long placedAtMillis,
            long undoDeadlineMillis,
            String actorUuid,
            String actorName
    ) {
        int outVolume = outSizeX * outSizeY * outSizeZ;
        byte[] placedMask = new byte[(outVolume + 7) >>> 3];

        // Pre-map source schematic block palette indices into output space (fast direct array lookup per target voxel)
        int[] targetPaletteIndices = new int[outVolume];
        int srcSizeX = data.sizeX();
        int srcSizeY = data.sizeY();
        int srcSizeZ = data.sizeZ();
        int[] srcIndices = data.blockIndices();
        for (int y = 0; y < srcSizeY; y++) {
            int srcYBase = y * srcSizeZ;
            int dstYBase = y * outSizeZ;
            for (int z = 0; z < srcSizeZ; z++) {
                int srcRow = (srcYBase + z) * srcSizeX;
                for (int x = 0; x < srcSizeX; x++) {
                    int pIdx = srcIndices[srcRow + x];
                    SchematicTransform.IntVec3 t = SchematicTransform.transformBlock(x, y, z, srcSizeX, srcSizeZ, mirror, rotation);
                    targetPaletteIndices[(dstYBase + t.z()) * outSizeX + t.x()] = pIdx;
                }
            }
        }

        List<BlockStateEntry> srcPal = data.palette();
        boolean[] srcIsAir = new boolean[srcPal.size()];
        for (int i = 0; i < srcPal.size(); i++) {
            srcIsAir[i] = srcPal.get(i).isAir();
        }

        // Original terrain snapshot builders
        List<BlockStateEntry> origPalette = new ArrayList<>(64);
        Map<String, Integer> origCanonical = new LinkedHashMap<>(64);
        IdentityHashMap<BlockState, Integer> origStateCache = new IdentityHashMap<>(64);
        BlockStateEntry airEntry = BlockStateEntry.air();
        origPalette.add(airEntry);
        origCanonical.put(airEntry.canonicalKey(), 0);
        origStateCache.put(Blocks.AIR.defaultBlockState(), 0);
        int[] origIndices = new int[outVolume];
        List<BlockEntityRecord> origBEs = new ArrayList<>();

        int estOps = Math.max(256, Math.min(outVolume, data.nonAirBlockCount() + 256));
        VoxelOpList pass1Solid = new VoxelOpList(estOps);
        VoxelOpList pass2Support = new VoxelOpList(Math.max(64, estOps / 6));

        int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
        int maxX = ox + outSizeX - 1;
        int maxY = oy + outSizeY - 1;
        int maxZ = oz + outSizeZ - 1;
        int minCx = ox >> 4, maxCx = maxX >> 4;
        int minCz = oz >> 4, maxCz = maxZ >> 4;
        int minSectionY = level.getMinSection();
        int maxSectionY = level.getMaxSection() - 1;
        int startSec = Math.max(minSectionY, oy >> 4);
        int endSec = Math.min(maxSectionY, maxY >> 4);

        BlockState lastOrigState = Blocks.AIR.defaultBlockState();
        int lastOrigIdx = 0;
        int skippedProtectedOrUnknown = 0;

        for (int cx = minCx; cx <= maxCx; cx++) {
            int xStart = Math.max(ox, cx << 4);
            int xEnd = Math.min(maxX, (cx << 4) + 15);
            for (int cz = minCz; cz <= maxCz; cz++) {
                int zStart = Math.max(oz, cz << 4);
                int zEnd = Math.min(maxZ, (cz << 4) + 15);
                LevelChunk chunk = level.getChunk(cx, cz);

                for (int secY = startSec; secY <= endSec; secY++) {
                    LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(secY));
                    boolean sectionAirOnly = section.hasOnlyAir();
                    int yStart = Math.max(oy, secY << 4);
                    int yEnd = Math.min(maxY, (secY << 4) + 15);

                    for (int wy = yStart; wy <= yEnd; wy++) {
                        int ly = wy & 15;
                        int ry = wy - oy;
                        int yBase = ry * outSizeZ;
                        for (int wz = zStart; wz <= zEnd; wz++) {
                            int lz = wz & 15;
                            int rz = wz - oz;
                            int rowBase = (yBase + rz) * outSizeX;
                            for (int wx = xStart; wx <= xEnd; wx++) {
                                int rx = wx - ox;
                                int dstIdx = rowBase + rx;
                                int pIdx = targetPaletteIndices[dstIdx];

                                BlockState existing;
                                if (sectionAirOnly) {
                                    existing = Blocks.AIR.defaultBlockState();
                                    // origIndices[dstIdx] is already 0 (air)
                                } else {
                                    existing = section.getBlockState(wx & 15, ly, lz);
                                    int oIdx;
                                    if (existing == lastOrigState) {
                                        oIdx = lastOrigIdx;
                                    } else {
                                        Integer cached = origStateCache.get(existing);
                                        if (cached != null) {
                                            oIdx = cached;
                                        } else {
                                            BlockStateEntry e = toBlockStateEntry(existing);
                                            oIdx = origCanonical.computeIfAbsent(e.canonicalKey(), k -> {
                                                int next = origPalette.size();
                                                origPalette.add(e);
                                                return next;
                                            });
                                            origStateCache.put(existing, oIdx);
                                        }
                                        lastOrigState = existing;
                                        lastOrigIdx = oIdx;
                                    }
                                    origIndices[dstIdx] = oIdx;
                                }

                                if (ignoreAir && srcIsAir[pIdx]) {
                                    continue;
                                }
                                if (!sectionAirOnly && protectedBlocks.contains(existing.getBlock())) {
                                    skippedProtectedOrUnknown++;
                                    continue;
                                }
                                if (isUnknownBlock[pIdx]) {
                                    skippedProtectedOrUnknown++;
                                    if (ignoreAir) {
                                        continue;
                                    }
                                }

                                UndoSnapshotData.setBit(placedMask, dstIdx);

                                BlockState targetState = resolvedPalette[pIdx];
                                // No-op skip: identical block without BlockEntity (e.g. Air -> Air) skips setBlock!
                                if (targetState == existing && !existing.hasBlockEntity()) {
                                    continue;
                                }
                                if (paletteSupportDependent[pIdx]) {
                                    pass2Support.add(rx, ry, rz, pIdx);
                                } else {
                                    pass1Solid.add(rx, ry, rz, pIdx);
                                }
                            }
                        }
                    }
                }

                // Direct traversal of original terrain BlockEntities in chunk
                for (Map.Entry<BlockPos, BlockEntity> beEntry : chunk.getBlockEntities().entrySet()) {
                    BlockPos bp = beEntry.getKey();
                    int wx = bp.getX(), wy = bp.getY(), wz = bp.getZ();
                    if (wx < ox || wx > maxX || wy < oy || wy > maxY || wz < oz || wz > maxZ) {
                        continue;
                    }
                    BlockEntity be = beEntry.getValue();
                    ResourceLocation beKey = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
                    if (beKey != null) {
                        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                        tag.remove("x");
                        tag.remove("y");
                        tag.remove("z");
                        try {
                            origBEs.add(new BlockEntityRecord(wx - ox, wy - oy, wz - oz, beKey.toString(), writeCompound(tag)));
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
        }

        List<EntityRecord> originalEntities = new ArrayList<>();
        AABB box = new AABB(ox, oy, oz, ox + outSizeX, oy + outSizeY, oz + outSizeZ);
        for (Entity entity : level.getEntitiesOfClass(Entity.class, box, e -> !(e instanceof Player) && e.isAlive())) {
            ResourceLocation entKey = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
            if (entKey == null) continue;
            CompoundTag tag = new CompoundTag();
            if (!entity.save(tag)) continue;
            tag.remove("UUID");
            tag.remove("Pos");
            tag.remove("Motion");
            if (tag.contains("TileX") && tag.contains("TileY") && tag.contains("TileZ")) {
                tag.putInt("KybRelTileX", tag.getInt("TileX") - ox);
                tag.putInt("KybRelTileY", tag.getInt("TileY") - oy);
                tag.putInt("KybRelTileZ", tag.getInt("TileZ") - oz);
                tag.remove("TileX");
                tag.remove("TileY");
                tag.remove("TileZ");
            }
            try {
                originalEntities.add(new EntityRecord(
                        entity.getX() - ox, entity.getY() - oy, entity.getZ() - oz,
                        entKey.toString(), writeCompound(tag)
                ));
            } catch (IOException ignored) {
            }
        }

        UndoSnapshotData undoSnapshot = new UndoSnapshotData(
                schematicId, currentDataVersion(), currentMcVersion(),
                level.dimension().location().toString(),
                ox, oy, oz, outSizeX, outSizeY, outSizeZ,
                rotation, mirror, ignoreAir,
                placedAtMillis, undoDeadlineMillis,
                actorUuid, actorName,
                origPalette, origIndices, placedMask,
                origBEs, originalEntities
        );
        return new PreparedPlacement(undoSnapshot, pass1Solid, pass2Support, skippedProtectedOrUnknown);
    }

    public static BlockStateEntry toBlockStateEntry(BlockState state) {
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        String id = key.toString();
        Map<String, String> props = new TreeMap<>();
        for (Property<?> property : state.getProperties()) {
            props.put(property.getName(), getPropertyValueName(state, property));
        }
        return new BlockStateEntry(id, props);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String getPropertyValueName(BlockState state, Property property) {
        return property.getName(state.getValue(property));
    }

    public static BlockState resolveBlockState(
            ServerLevel level,
            BlockStateEntry entry,
            int savedDataVersion,
            MirrorMode mirror,
            RotationStep rotation,
            Set<String> missingOut
    ) {
        String blockId = entry.blockId();
        Map<String, String> props = entry.properties();

        int currentDv = currentDataVersion();
        if (level != null && savedDataVersion > 0 && savedDataVersion < currentDv) {
            CompoundTag stateTag = new CompoundTag();
            stateTag.putString("Name", blockId);
            if (!props.isEmpty()) {
                CompoundTag propsTag = new CompoundTag();
                props.forEach(propsTag::putString);
                stateTag.put("Properties", propsTag);
            }
            CompoundTag upgraded = upgradeTag(level, References.BLOCK_STATE, stateTag, savedDataVersion, currentDv);
            blockId = upgraded.getString("Name");
            if (upgraded.contains("Properties", Tag.TAG_COMPOUND)) {
                CompoundTag upProps = upgraded.getCompound("Properties");
                Map<String, String> newProps = new TreeMap<>();
                for (String k : upProps.getAllKeys()) {
                    newProps.put(k, upProps.getString(k));
                }
                props = newProps;
            }
        }

        ResourceLocation rl = ResourceLocation.tryParse(blockId);
        if (rl == null) {
            if (missingOut != null) missingOut.add(blockId);
            return Blocks.AIR.defaultBlockState();
        }
        Optional<Block> blockOpt = BuiltInRegistries.BLOCK.getOptional(rl);
        if (blockOpt.isEmpty()) {
            if (missingOut != null) missingOut.add(blockId);
            return Blocks.AIR.defaultBlockState();
        }
        BlockState state = blockOpt.get().defaultBlockState();
        for (Map.Entry<String, String> e : props.entrySet()) {
            Property<?> prop = state.getBlock().getStateDefinition().getProperty(e.getKey());
            if (prop != null) {
                state = applyProperty(state, prop, e.getValue());
            }
        }
        return state.mirror(toMcMirror(mirror)).rotate(toMcRotation(rotation));
    }

    public static BlockState resolveBlockStateClient(BlockStateEntry entry, MirrorMode mirror, RotationStep rotation) {
        ResourceLocation rl = ResourceLocation.tryParse(entry.blockId());
        if (rl == null) {
            return Blocks.AIR.defaultBlockState();
        }
        Optional<Block> blockOpt = BuiltInRegistries.BLOCK.getOptional(rl);
        if (blockOpt.isEmpty()) {
            return Blocks.AIR.defaultBlockState();
        }
        BlockState state = blockOpt.get().defaultBlockState();
        for (Map.Entry<String, String> e : entry.properties().entrySet()) {
            Property<?> prop = state.getBlock().getStateDefinition().getProperty(e.getKey());
            if (prop != null) {
                state = applyProperty(state, prop, e.getValue());
            }
        }
        return state.mirror(toMcMirror(mirror)).rotate(toMcRotation(rotation));
    }

    private static <T extends Comparable<T>> BlockState applyProperty(BlockState state, Property<T> prop, String valueStr) {
        Optional<T> parsed = prop.getValue(valueStr);
        return parsed.map(t -> state.setValue(prop, t)).orElse(state);
    }

    public static void applyBlockEntity(
            ServerLevel level,
            BlockPos worldPos,
            BlockEntityRecord record,
            int savedDataVersion,
            ServerConfig config
    ) {
        if (!record.hasNbt()) {
            return;
        }
        BlockEntity be = level.getBlockEntity(worldPos);
        if (be == null) {
            return;
        }
        try {
            CompoundTag tag = readCompound(record.nbtInputStream());
            int currentDv = currentDataVersion();
            if (savedDataVersion > 0 && savedDataVersion < currentDv) {
                tag = upgradeTag(level, References.BLOCK_ENTITY, tag, savedDataVersion, currentDv);
            }
            if (config != null) {
                sanitizeBlockEntityTag(tag, config);
            }
            tag.putInt("x", worldPos.getX());
            tag.putInt("y", worldPos.getY());
            tag.putInt("z", worldPos.getZ());
            be.loadWithComponents(tag, level.registryAccess());
            be.setChanged();
            BlockState st = level.getBlockState(worldPos);
            level.sendBlockUpdated(worldPos, st, st, Block.UPDATE_CLIENTS);
        } catch (Exception e) {
            KybCommon.LOGGER.warn("Failed to restore BlockEntity {} at {}", record.blockEntityId(), worldPos, e);
        }
    }

    public static void spawnEntity(
            ServerLevel level,
            BlockPos origin,
            int origSizeX,
            int origSizeZ,
            EntityRecord record,
            int savedDataVersion,
            MirrorMode mirror,
            RotationStep rotation,
            ServerConfig config
    ) {
        if (config != null && (!config.preserveEntities || config.blacklistedEntitySet.contains(record.entityId()))) {
            return;
        }
        ResourceLocation entId = ResourceLocation.tryParse(record.entityId());
        if (entId == null || BuiltInRegistries.ENTITY_TYPE.getOptional(entId).isEmpty()) {
            return;
        }
        try {
            CompoundTag tag = readCompound(record.nbtInputStream());
            int currentDv = currentDataVersion();
            if (savedDataVersion > 0 && savedDataVersion < currentDv) {
                tag = upgradeTag(level, References.ENTITY, tag, savedDataVersion, currentDv);
            }
            if (config != null) {
                if (!config.preserveContainerItems) {
                    stripInventoryTags(tag);
                } else if (!config.blacklistedItemSet.isEmpty()) {
                    filterBlacklistedItems(tag, config.blacklistedItemSet);
                }
            }

            SchematicTransform.DoubleVec3 rel = SchematicTransform.transformEntityPos(
                    record.x(), record.y(), record.z(), origSizeX, origSizeZ, mirror, rotation);
            double wx = origin.getX() + rel.x();
            double wy = origin.getY() + rel.y();
            double wz = origin.getZ() + rel.z();

            tag.remove("UUID");
            ListTag posList = new ListTag();
            posList.add(DoubleTag.valueOf(wx));
            posList.add(DoubleTag.valueOf(wy));
            posList.add(DoubleTag.valueOf(wz));
            tag.put("Pos", posList);

            if (tag.contains("KybRelTileX") && tag.contains("KybRelTileY") && tag.contains("KybRelTileZ")) {
                int rtx = tag.getInt("KybRelTileX");
                int rty = tag.getInt("KybRelTileY");
                int rtz = tag.getInt("KybRelTileZ");
                SchematicTransform.IntVec3 tTile = SchematicTransform.transformBlock(
                        rtx, rty, rtz, origSizeX, origSizeZ, mirror, rotation);
                tag.putInt("TileX", origin.getX() + tTile.x());
                tag.putInt("TileY", origin.getY() + tTile.y());
                tag.putInt("TileZ", origin.getZ() + tTile.z());
                tag.remove("KybRelTileX");
                tag.remove("KybRelTileY");
                tag.remove("KybRelTileZ");
            }

            Mirror mcMirror = toMcMirror(mirror);
            Rotation mcRot = toMcRotation(rotation);

            Entity created = EntityType.loadEntityRecursive(tag, level, ent -> {
                float yaw = ent.rotate(mcRot);
                yaw += ent.mirror(mcMirror) - ent.getYRot();
                ent.moveTo(wx, wy, wz, yaw, ent.getXRot());
                ent.setYBodyRot(yaw);
                ent.setYHeadRot(yaw);
                return ent;
            });
            if (created != null) {
                level.addFreshEntity(created);
            }
        } catch (Exception e) {
            KybCommon.LOGGER.warn("Failed to spawn entity {}", record.entityId(), e);
        }
    }

    public static void clearBlockEntitySafely(ServerLevel level, BlockPos pos) {
        if (!level.getBlockState(pos).hasBlockEntity()) {
            return;
        }
        BlockEntity oldBe = level.getBlockEntity(pos);
        if (oldBe != null) {
            Clearable.tryClear(oldBe);
            level.removeBlockEntity(pos);
        }
    }

    public static void clearBlockEntityContentOnly(ServerLevel level, BlockPos pos) {
        if (!level.getBlockState(pos).hasBlockEntity()) {
            return;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (be != null) {
            Clearable.tryClear(be);
            be.setChanged();
            BlockState st = level.getBlockState(pos);
            level.sendBlockUpdated(pos, st, st, Block.UPDATE_CLIENTS);
        }
    }

    public static void clearCapturedBlockEntitiesImmediately(
            ServerLevel level, BlockPos origin, SchematicData data, boolean removeBlockEntity
    ) {
        for (BlockEntityRecord beRec : data.blockEntities()) {
            BlockPos pos = origin.offset(beRec.x(), beRec.y(), beRec.z());
            if (removeBlockEntity) {
                clearBlockEntitySafely(level, pos);
                if (level.getBlockState(pos).hasBlockEntity()) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), PLACE_FLAGS);
                }
            } else {
                clearBlockEntityContentOnly(level, pos);
            }
        }
    }

    public static void discardCapturedNonPlayerEntitiesInBox(
            ServerLevel level, BlockPos origin, int sizeX, int sizeY, int sizeZ, ServerConfig config
    ) {
        if (config != null && !config.preserveEntities) {
            return;
        }
        AABB box = new AABB(
                origin.getX(), origin.getY(), origin.getZ(),
                origin.getX() + sizeX, origin.getY() + sizeY, origin.getZ() + sizeZ
        );
        List<Entity> entities = level.getEntitiesOfClass(Entity.class, box, e -> !(e instanceof Player) && e.isAlive());
        for (Entity entity : entities) {
            ResourceLocation entKey = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
            if (entKey == null || (config != null && config.blacklistedEntitySet.contains(entKey.toString()))) {
                continue;
            }
            if (entity instanceof Clearable clearable) {
                clearable.clearContent();
            }
            entity.discard();
        }
    }

    public static void discardNonPlayerEntitiesInBox(ServerLevel level, BlockPos origin, int sizeX, int sizeY, int sizeZ) {
        AABB box = new AABB(
                origin.getX(), origin.getY(), origin.getZ(),
                origin.getX() + sizeX, origin.getY() + sizeY, origin.getZ() + sizeZ
        );
        List<Entity> entities = level.getEntitiesOfClass(Entity.class, box, e -> !(e instanceof Player));
        for (Entity entity : entities) {
            if (entity instanceof Clearable clearable) {
                clearable.clearContent();
            }
            entity.discard();
        }
    }

    public static boolean isSupportDependentPalette(BlockState state) {
        if (state.isAir()) {
            return false;
        }
        try {
            return !state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        } catch (Exception e) {
            return true;
        }
    }

    public static Mirror toMcMirror(MirrorMode mirror) {
        return switch (mirror) {
            case LEFT_RIGHT -> Mirror.LEFT_RIGHT;
            case FRONT_BACK -> Mirror.FRONT_BACK;
            case NONE -> Mirror.NONE;
        };
    }

    public static Rotation toMcRotation(RotationStep rotation) {
        return switch (rotation) {
            case CW_90 -> Rotation.CLOCKWISE_90;
            case CW_180 -> Rotation.CLOCKWISE_180;
            case CW_270 -> Rotation.COUNTERCLOCKWISE_90;
            case NONE -> Rotation.NONE;
        };
    }

    private static CompoundTag upgradeTag(
            ServerLevel level,
            DSL.TypeReference reference,
            CompoundTag tag,
            int fromVersion,
            int toVersion
    ) {
        try {
            Dynamic<Tag> dyn = new Dynamic<>(NbtOps.INSTANCE, tag);
            Tag updated = level.getServer().getFixerUpper().update(reference, dyn, fromVersion, toVersion).getValue();
            if (updated instanceof CompoundTag compound) {
                return compound;
            }
        } catch (Exception e) {
            KybCommon.LOGGER.warn("DataFixer upgrade {} ({} -> {}) failed, using raw tag", reference, fromVersion, toVersion, e);
        }
        return tag;
    }

    private static void sanitizeBlockEntityTag(CompoundTag tag, ServerConfig config) {
        if (!config.preserveContainerItems) {
            stripInventoryTags(tag);
        } else if (!config.blacklistedItemSet.isEmpty()) {
            filterBlacklistedItems(tag, config.blacklistedItemSet);
        }
    }

    private static void stripInventoryTags(CompoundTag tag) {
        for (String key : CONTAINER_NBT_KEYS) {
            tag.remove(key);
        }
    }

    private static void filterBlacklistedItems(CompoundTag tag, Set<String> blacklistedItems) {
        for (String key : new ArrayList<>(tag.getAllKeys())) {
            Tag child = tag.get(key);
            if (child instanceof CompoundTag childCompound) {
                if (childCompound.contains("id", Tag.TAG_STRING) && blacklistedItems.contains(childCompound.getString("id"))) {
                    tag.remove(key);
                } else {
                    filterBlacklistedItems(childCompound, blacklistedItems);
                }
            } else if (child instanceof ListTag listTag) {
                for (int i = listTag.size() - 1; i >= 0; i--) {
                    Tag elem = listTag.get(i);
                    if (elem instanceof CompoundTag elemCompound) {
                        if (elemCompound.contains("id", Tag.TAG_STRING) && blacklistedItems.contains(elemCompound.getString("id"))) {
                            listTag.remove(i);
                        } else {
                            filterBlacklistedItems(elemCompound, blacklistedItems);
                        }
                    }
                }
            }
        }
    }

    public static byte[] writeCompound(CompoundTag tag) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(tag, dos);
        }
        return baos.toByteArray();
    }

    public static CompoundTag readCompound(java.io.InputStream in) throws IOException {
        try (DataInputStream dis = new DataInputStream(in)) {
            return NbtIo.read(dis, NbtAccounter.unlimitedHeap());
        }
    }
}
