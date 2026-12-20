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
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.Clearable;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

public final class WorldSchematicEngine {
    public static final int PLACE_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    private static final List<String> CONTAINER_NBT_KEYS = List.of(
            "Items", "Inventory", "item", "Book", "RecordItem", "Flower", "Sherds"
    );

    private WorldSchematicEngine() {
    }

    public record CaptureResult(SchematicData data, int skippedBlacklistedBlocks) {
    }

    public static int currentDataVersion() {
        return SharedConstants.getCurrentVersion().dataVersion().version();
    }

    public static String currentMcVersion() {
        return SharedConstants.getCurrentVersion().name();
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

        List<BlockStateEntry> palette = new ArrayList<>();
        Map<String, Integer> paletteIndex = new LinkedHashMap<>();
        BlockStateEntry airEntry = BlockStateEntry.air();
        palette.add(airEntry);
        paletteIndex.put(airEntry.canonicalKey(), 0);

        int[] blockIndices = new int[volume];
        List<BlockEntityRecord> blockEntities = new ArrayList<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int skippedBlacklisted = 0;

        for (int y = 0; y < sizeY; y++) {
            for (int z = 0; z < sizeZ; z++) {
                for (int x = 0; x < sizeX; x++) {
                    int idx = (y * sizeZ + z) * sizeX + x;
                    cursor.set(minX + x, minY + y, minZ + z);
                    BlockState state = level.getBlockState(cursor);
                    BlockStateEntry entry = toBlockStateEntry(state);

                    if (undoFilterSnapshot != null
                            && idx < undoFilterSnapshot.volume()
                            && !undoFilterSnapshot.wasPlacedAt(idx)) {
                        BlockStateEntry origEntry = undoFilterSnapshot.palette().get(undoFilterSnapshot.originalBlockIndices()[idx]);
                        if (entry.equals(origEntry)) {
                            blockIndices[idx] = 0;
                            continue;
                        }
                    }

                    if (config.blacklistedBlockSet.contains(entry.blockId())) {
                        blockIndices[idx] = 0;
                        skippedBlacklisted++;
                        continue;
                    }

                    int pIdx = paletteIndex.computeIfAbsent(entry.canonicalKey(), k -> {
                        int next = palette.size();
                        palette.add(entry);
                        return next;
                    });
                    blockIndices[idx] = pIdx;

                    BlockEntity be = level.getBlockEntity(cursor);
                    if (be != null) {
                        Identifier beKey = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
                        if (beKey != null) {
                            CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                            tag.remove("x");
                            tag.remove("y");
                            tag.remove("z");
                            sanitizeBlockEntityTag(tag, config);
                            try {
                                blockEntities.add(new BlockEntityRecord(x, y, z, beKey.toString(), writeCompound(tag)));
                            } catch (IOException e) {
                                KybCommon.LOGGER.warn("Failed to serialize BlockEntity at {}", cursor, e);
                            }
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
                Identifier entKey = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
                if (entKey == null || config.blacklistedEntitySet.contains(entKey.toString())) {
                    continue;
                }
                TagValueOutput valueOut = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
                if (!entity.save(valueOut)) {
                    continue;
                }
                CompoundTag tag = valueOut.buildResult();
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
                    tag.putInt("KybRelTileX", tag.getIntOr("TileX", minX) - minX);
                    tag.putInt("KybRelTileY", tag.getIntOr("TileY", minY) - minY);
                    tag.putInt("KybRelTileZ", tag.getIntOr("TileZ", minZ) - minZ);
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

    public static UndoSnapshotData captureOriginalTerrainForUndo(
            ServerLevel level,
            String schematicId,
            BlockPos origin,
            int sizeX,
            int sizeY,
            int sizeZ,
            RotationStep rotation,
            MirrorMode mirror,
            boolean ignoreAir,
            byte[] placedMask,
            long placedAtMillis,
            long undoDeadlineMillis,
            String actorUuid,
            String actorName
    ) {
        int volume = sizeX * sizeY * sizeZ;
        List<BlockStateEntry> palette = new ArrayList<>();
        Map<String, Integer> paletteIndex = new LinkedHashMap<>();
        BlockStateEntry air = BlockStateEntry.air();
        palette.add(air);
        paletteIndex.put(air.canonicalKey(), 0);

        int[] originalIndices = new int[volume];
        List<BlockEntityRecord> originalBEs = new ArrayList<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        for (int y = 0; y < sizeY; y++) {
            for (int z = 0; z < sizeZ; z++) {
                for (int x = 0; x < sizeX; x++) {
                    int idx = (y * sizeZ + z) * sizeX + x;
                    cursor.set(origin.getX() + x, origin.getY() + y, origin.getZ() + z);
                    BlockState state = level.getBlockState(cursor);
                    BlockStateEntry entry = toBlockStateEntry(state);
                    int pIdx = paletteIndex.computeIfAbsent(entry.canonicalKey(), k -> {
                        int next = palette.size();
                        palette.add(entry);
                        return next;
                    });
                    originalIndices[idx] = pIdx;

                    BlockEntity be = level.getBlockEntity(cursor);
                    if (be != null) {
                        Identifier beKey = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
                        if (beKey != null) {
                            CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                            tag.remove("x");
                            tag.remove("y");
                            tag.remove("z");
                            try {
                                originalBEs.add(new BlockEntityRecord(x, y, z, beKey.toString(), writeCompound(tag)));
                            } catch (IOException ignored) {
                            }
                        }
                    }
                }
            }
        }

        List<EntityRecord> originalEntities = new ArrayList<>();
        AABB box = new AABB(
                origin.getX(), origin.getY(), origin.getZ(),
                origin.getX() + sizeX, origin.getY() + sizeY, origin.getZ() + sizeZ
        );
        for (Entity entity : level.getEntitiesOfClass(Entity.class, box, e -> !(e instanceof Player) && e.isAlive())) {
            Identifier entKey = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
            if (entKey == null) continue;
            TagValueOutput valueOut = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
            if (!entity.save(valueOut)) continue;
            CompoundTag tag = valueOut.buildResult();
            tag.remove("UUID");
            tag.remove("Pos");
            tag.remove("Motion");
            if (tag.contains("TileX") && tag.contains("TileY") && tag.contains("TileZ")) {
                tag.putInt("KybRelTileX", tag.getIntOr("TileX", origin.getX()) - origin.getX());
                tag.putInt("KybRelTileY", tag.getIntOr("TileY", origin.getY()) - origin.getY());
                tag.putInt("KybRelTileZ", tag.getIntOr("TileZ", origin.getZ()) - origin.getZ());
                tag.remove("TileX");
                tag.remove("TileY");
                tag.remove("TileZ");
            }
            try {
                originalEntities.add(new EntityRecord(
                        entity.getX() - origin.getX(),
                        entity.getY() - origin.getY(),
                        entity.getZ() - origin.getZ(),
                        entKey.toString(),
                        writeCompound(tag)
                ));
            } catch (IOException ignored) {
            }
        }

        return new UndoSnapshotData(
                schematicId, currentDataVersion(), currentMcVersion(),
                level.dimension().identifier().toString(),
                origin.getX(), origin.getY(), origin.getZ(),
                sizeX, sizeY, sizeZ,
                rotation, mirror, ignoreAir,
                placedAtMillis, undoDeadlineMillis,
                actorUuid, actorName,
                palette, originalIndices, placedMask,
                originalBEs, originalEntities
        );
    }

    public static BlockStateEntry toBlockStateEntry(BlockState state) {
        Identifier key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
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
            blockId = upgraded.getStringOr("Name", blockId);
            CompoundTag upProps = upgraded.getCompoundOrEmpty("Properties");
            if (!upProps.isEmpty()) {
                Map<String, String> newProps = new TreeMap<>();
                for (String k : upProps.keySet()) {
                    newProps.put(k, upProps.getStringOr(k, ""));
                }
                props = newProps;
            }
        }

        Identifier rl = Identifier.tryParse(blockId);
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
        Identifier rl = Identifier.tryParse(entry.blockId());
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
        if (record.nbtBytes().length == 0) {
            return;
        }
        BlockEntity be = level.getBlockEntity(worldPos);
        if (be == null) {
            return;
        }
        try {
            CompoundTag tag = readCompound(record.nbtBytes());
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
            be.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag));
            be.setChanged();
            level.sendBlockUpdated(worldPos, level.getBlockState(worldPos), level.getBlockState(worldPos), Block.UPDATE_CLIENTS);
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
        Identifier entId = Identifier.tryParse(record.entityId());
        if (entId == null || BuiltInRegistries.ENTITY_TYPE.getOptional(entId).isEmpty()) {
            return;
        }
        try {
            CompoundTag tag = readCompound(record.nbtBytes());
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
                int rtx = tag.getIntOr("KybRelTileX", 0);
                int rty = tag.getIntOr("KybRelTileY", 0);
                int rtz = tag.getIntOr("KybRelTileZ", 0);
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

            Entity created = EntityType.loadEntityRecursive(tag, level, EntitySpawnReason.LOAD, ent -> {
                float yaw = ent.mirror(mcMirror);
                yaw = yaw + (ent.getYRot() - ent.rotate(mcRot));
                ent.snapTo(wx, wy, wz, yaw, ent.getXRot());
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
        BlockEntity oldBe = level.getBlockEntity(pos);
        if (oldBe != null) {
            if (oldBe instanceof Clearable clearable) {
                clearable.clearContent();
            }
            level.removeBlockEntity(pos);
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

    public static boolean isSupportDependent(BlockState state, ServerLevel level, BlockPos pos) {
        if (state.isAir()) {
            return false;
        }
        return !state.isCollisionShapeFullBlock(level, pos);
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
        for (String key : new ArrayList<>(tag.keySet())) {
            Tag child = tag.get(key);
            if (child instanceof CompoundTag childCompound) {
                String id = childCompound.getStringOr("id", "");
                if (!id.isEmpty() && blacklistedItems.contains(id)) {
                    tag.remove(key);
                } else {
                    filterBlacklistedItems(childCompound, blacklistedItems);
                }
            } else if (child instanceof ListTag listTag) {
                for (int i = listTag.size() - 1; i >= 0; i--) {
                    Tag elem = listTag.get(i);
                    if (elem instanceof CompoundTag elemCompound) {
                        String id = elemCompound.getStringOr("id", "");
                        if (!id.isEmpty() && blacklistedItems.contains(id)) {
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

    public static CompoundTag readCompound(byte[] bytes) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes))) {
            return NbtIo.read(dis, NbtAccounter.unlimitedHeap());
        }
    }
}
