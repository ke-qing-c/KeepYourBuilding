package com.keepyourbuilding.core;

import com.keepyourbuilding.core.config.PackOnSaveMode;
import com.keepyourbuilding.core.config.ServerConfig;
import com.keepyourbuilding.core.crypto.ClientCredential;
import com.keepyourbuilding.core.crypto.ClientCredentialStore;
import com.keepyourbuilding.core.crypto.CredentialCrypto;
import com.keepyourbuilding.core.io.SchematicCodec;
import com.keepyourbuilding.core.io.UndoSnapshotCodec;
import com.keepyourbuilding.core.model.BlockEntityRecord;
import com.keepyourbuilding.core.model.BlockStateEntry;
import com.keepyourbuilding.core.model.EntityRecord;
import com.keepyourbuilding.core.model.MirrorMode;
import com.keepyourbuilding.core.model.RotationStep;
import com.keepyourbuilding.core.model.SchematicData;
import com.keepyourbuilding.core.model.SchematicTransform;
import com.keepyourbuilding.core.model.UndoSnapshotData;
import com.keepyourbuilding.core.model.VoxelOpList;
import com.keepyourbuilding.core.net.ChunkedTransfer;
import com.keepyourbuilding.core.net.PreviewCache;
import com.keepyourbuilding.core.storage.LockedRegion;
import com.keepyourbuilding.core.storage.RegionOverlapException;
import com.keepyourbuilding.core.storage.SchematicMetadata;
import com.keepyourbuilding.core.storage.SchematicRepository;
import com.keepyourbuilding.core.storage.SchematicState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CoreModuleTest {

    @Test
    void schematicCodecRoundTripAndNonVanillaDetection() throws IOException {
        List<BlockStateEntry> palette = List.of(
                BlockStateEntry.air(),
                new BlockStateEntry("minecraft:oak_stairs", Map.of("facing", "north", "half", "bottom")),
                new BlockStateEntry("create:cogwheel", Map.of("axis", "y"))
        );
        int[] indices = new int[2 * 2 * 2];
        indices[0] = 1;
        indices[3] = 2;
        indices[7] = 2;

        SchematicData original = new SchematicData(
                3955, "1.21.1", 2, 2, 2, palette, indices,
                List.of(new BlockEntityRecord(0, 0, 0, "minecraft:chest", "dummy-nbt".getBytes(StandardCharsets.UTF_8))),
                List.of(new EntityRecord(1.5, 1.0, 0.5, "minecraft:armor_stand", "ent-nbt".getBytes(StandardCharsets.UTF_8)))
        );

        assertTrue(original.hasNonVanillaBlocks());
        assertEquals(2, original.nonVanillaBlockCount());
        assertEquals(List.of("create:cogwheel"), original.nonVanillaBlockIds());
        assertEquals(3, original.nonAirBlockCount());

        byte[] encoded = SchematicCodec.encode(original);
        SchematicData decoded = SchematicCodec.decode(encoded);
        assertEquals(3955, decoded.dataVersion());
        assertEquals("1.21.1", decoded.mcVersion());
        assertEquals(original.palette(), decoded.palette());
        assertArrayEquals(original.blockIndices(), decoded.blockIndices());
        assertEquals(1, decoded.blockEntities().size());
        assertEquals(1, decoded.entities().size());
        assertTrue(decoded.hasNonVanillaBlocks());

        byte[] previewBytes = SchematicCodec.encodePreviewOnly(original);
        SchematicData preview = SchematicCodec.decode(previewBytes);
        assertEquals(0, preview.blockEntities().size());
        assertEquals(0, preview.entities().size());
        assertArrayEquals(original.blockIndices(), preview.blockIndices());
    }

    @Test
    void transformBijectionAndEntityCenterConsistency() {
        int sx = 5, sy = 3, sz = 7;
        for (MirrorMode mirror : MirrorMode.values()) {
            for (RotationStep rot : RotationStep.values()) {
                SchematicTransform.IntVec3 outSize = SchematicTransform.transformedSize(sx, sy, sz, rot);
                Set<String> seen = new HashSet<>();
                for (int y = 0; y < sy; y++) {
                    for (int z = 0; z < sz; z++) {
                        for (int x = 0; x < sx; x++) {
                            SchematicTransform.IntVec3 b = SchematicTransform.transformBlock(x, y, z, sx, sz, mirror, rot);
                            assertTrue(b.x() >= 0 && b.x() < outSize.x());
                            assertTrue(b.y() == y);
                            assertTrue(b.z() >= 0 && b.z() < outSize.z());
                            assertTrue(seen.add(b.x() + "," + b.y() + "," + b.z()), "Duplicate mapped coordinate");

                            SchematicTransform.DoubleVec3 e = SchematicTransform.transformEntityPos(
                                    x + 0.5, y + 0.5, z + 0.5, sx, sz, mirror, rot);
                            assertEquals(b.x() + 0.5, e.x(), 1e-9);
                            assertEquals(b.y() + 0.5, e.y(), 1e-9);
                            assertEquals(b.z() + 0.5, e.z(), 1e-9);
                        }
                    }
                }
                assertEquals(sx * sy * sz, seen.size());
            }
        }
    }

    @Test
    void inverseTransformBlockIndexMatchesForwardTransform() {
        int sx = 7, sy = 4, sz = 11;
        for (MirrorMode mirror : MirrorMode.values()) {
            for (RotationStep rot : RotationStep.values()) {
                for (int y = 0; y < sy; y++) {
                    for (int z = 0; z < sz; z++) {
                        for (int x = 0; x < sx; x++) {
                            int expectedSrcIdx = (y * sz + z) * sx + x;
                            SchematicTransform.IntVec3 b = SchematicTransform.transformBlock(x, y, z, sx, sz, mirror, rot);
                            int recoveredIdx = SchematicTransform.inverseTransformBlockIndex(
                                    b.x(), b.y(), b.z(), sx, sz, mirror, rot);
                            assertEquals(expectedSrcIdx, recoveredIdx,
                                    "Inverse mismatch for mirror=" + mirror + " rot=" + rot + " pos=" + x + "," + y + "," + z);
                        }
                    }
                }
            }
        }
    }

    @Test
    void undoSnapshotCodecRoundTripWithPlacedMask() throws IOException {
        int vol = 3 * 2 * 4;
        int[] indices = new int[vol];
        byte[] mask = new byte[(vol + 7) >>> 3];
        UndoSnapshotData.setBit(mask, 0);
        UndoSnapshotData.setBit(mask, 9);
        UndoSnapshotData.setBit(mask, vol - 1);

        UndoSnapshotData snap = new UndoSnapshotData(
                "abc123", 3955, "1.21.1", "minecraft:overworld",
                100, 64, -200, 3, 2, 4,
                RotationStep.CW_90, MirrorMode.LEFT_RIGHT, true,
                1000L, 1000L + 7 * KybConstants.MILLIS_PER_DAY,
                "uuid-1", "Steve",
                List.of(BlockStateEntry.air(), new BlockStateEntry("minecraft:stone", Map.of())),
                indices, mask, List.of(), List.of()
        );

        UndoSnapshotData decoded = UndoSnapshotCodec.decode(UndoSnapshotCodec.encode(snap));
        assertEquals("abc123", decoded.schematicId());
        assertEquals(RotationStep.CW_90, decoded.rotation());
        assertEquals(MirrorMode.LEFT_RIGHT, decoded.mirror());
        assertTrue(decoded.ignoreAir());
        assertTrue(decoded.wasPlacedAt(0));
        assertFalse(decoded.wasPlacedAt(1));
        assertTrue(decoded.wasPlacedAt(9));
        assertTrue(decoded.wasPlacedAt(vol - 1));
    }

    @Test
    void repositoryLifecycleSingleUseAndAntiDupeUndo(@TempDir Path tempDir) throws IOException {
        Path serverRoot = tempDir.resolve("server_schematics");
        Path clientCredDir = tempDir.resolve("client_creds");

        SchematicRepository repo = new SchematicRepository(serverRoot);
        ClientCredentialStore clientStore = new ClientCredentialStore(clientCredDir);

        SchematicData originalBuild = new SchematicData(
                3955, "1.21.1", 2, 1, 1,
                List.of(new BlockStateEntry("minecraft:chest", Map.of()), new BlockStateEntry("minecraft:diamond_block", Map.of())),
                new int[]{0, 1},
                List.of(new BlockEntityRecord(0, 0, 0, "minecraft:chest", "full_of_diamonds".getBytes(StandardCharsets.UTF_8))),
                List.of()
        );

        // 1. Save schematic
        SchematicRepository.SaveResult saved = repo.saveNewSchematic("Diamond House", "uuid-alice", "Alice", originalBuild);
        assertEquals(SchematicState.UNUSED, saved.metadata().state);
        assertFalse(saved.metadata().hasActiveRevision);

        // 2. Client persists and exports/imports credential
        ClientCredentialStore.StoredCredential stored = clientStore.saveEnvelope(saved.encodedEnvelope());
        assertEquals(saved.metadata().id, stored.credential().schematicId);

        // Tamper detection on credential string
        String tampered = saved.encodedEnvelope().substring(0, saved.encodedEnvelope().length() - 4) + "AAAA";
        assertThrows(IOException.class, () -> CredentialCrypto.decodeEnvelope(tampered));

        // 3. Pure key verification succeeds
        SchematicRepository.VerificationResult verify = repo.verifyCredential(
                stored.credential().schematicId, stored.credential().token, stored.credential().signature, true);
        assertTrue(verify.valid());
        assertEquals(SchematicState.UNUSED, verify.metadata().state);

        // 4. Atomic single-use placement
        assertTrue(repo.beginPlacement(saved.metadata().id, stored.credential().token, stored.credential().signature, true));
        // Second concurrent / replayed attempt MUST fail!
        assertFalse(repo.beginPlacement(saved.metadata().id, stored.credential().token, stored.credential().signature, true));

        long now = System.currentTimeMillis();
        byte[] mask = new byte[1];
        UndoSnapshotData.setBit(mask, 0);
        UndoSnapshotData.setBit(mask, 1);
        UndoSnapshotData undoSnap = new UndoSnapshotData(
                saved.metadata().id, 3955, "1.21.1", "minecraft:overworld",
                0, 64, 0, 2, 1, 1, RotationStep.NONE, MirrorMode.NONE, false,
                now, now + 7 * KybConstants.MILLIS_PER_DAY,
                "uuid-bob", "Bob",
                List.of(BlockStateEntry.air()), new int[]{0, 0}, mask, List.of(), List.of()
        );
        SchematicMetadata afterPlace = repo.completePlacement(saved.metadata().id, undoSnap, "uuid-bob", "Bob");
        assertEquals(SchematicState.USED, afterPlace.state);
        assertTrue(afterPlace.isUndoWindowOpen(now + 1000));
        // Cannot place again after USED
        assertFalse(repo.beginPlacement(saved.metadata().id, stored.credential().token, stored.credential().signature, true));

        // 5. Undo within 7 days recaptures live state (empty chest!) while preserving untouched original.kyb
        Optional<UndoSnapshotData> begunUndo = repo.beginUndo(
                saved.metadata().id, stored.credential().token, stored.credential().signature, true, false);
        assertTrue(begunUndo.isPresent());

        SchematicData recapturedEmptyChest = new SchematicData(
                3955, "1.21.1", 2, 1, 1,
                List.of(new BlockStateEntry("minecraft:chest", Map.of()), new BlockStateEntry("minecraft:stone", Map.of())),
                new int[]{0, 1},
                List.of(new BlockEntityRecord(0, 0, 0, "minecraft:chest", "empty_chest".getBytes(StandardCharsets.UTF_8))),
                List.of()
        );
        SchematicMetadata afterUndo = repo.completeUndo(saved.metadata().id, recapturedEmptyChest, "Bob");
        assertEquals(SchematicState.UNUSED, afterUndo.state);
        assertTrue(afterUndo.hasActiveRevision);
        assertEquals(1, afterUndo.undoCount);

        // Active schematic now has the recaptured empty chest (anti-dupe!)
        SchematicData loadedActive = repo.loadActiveSchematic(saved.metadata().id);
        assertEquals("empty_chest", new String(loadedActive.blockEntities().get(0).nbtBytes(), StandardCharsets.UTF_8));
        assertEquals("minecraft:stone", loadedActive.blockAt(1, 0, 0).blockId());

        // Original archive is STILL intact and unmodified!
        SchematicData loadedOriginal = repo.loadOriginalSchematic(saved.metadata().id);
        assertEquals("full_of_diamonds", new String(loadedOriginal.blockEntities().get(0).nbtBytes(), StandardCharsets.UTF_8));
        assertEquals("minecraft:diamond_block", loadedOriginal.blockAt(1, 0, 0).blockId());

        // 6. Admin reissue invalidates old credential and authorizes new credential
        SchematicRepository.SaveResult reissued = repo.adminReissueCredential(saved.metadata().id, "Admin").orElseThrow();
        assertFalse(repo.verifyCredential(saved.metadata().id, stored.credential().token, stored.credential().signature, true).valid());
        assertTrue(repo.verifyCredential(saved.metadata().id, reissued.credential().token, reissued.credential().signature, true).valid());

        // 7. ServerConfig defaults match specification
        ServerConfig cfg = ServerConfig.loadOrCreate(tempDir.resolve("server.json"));
        assertEquals(128, cfg.maxSizeX);
        assertEquals(128, cfg.maxSizeZ);
        assertEquals(256, cfg.maxSizeY);
        assertEquals(7, cfg.undoWindowDays);
        assertEquals(0, cfg.maxSchematicsPerPlayer);
        assertTrue(cfg.preserveContainerItems);
        assertTrue(cfg.preserveEntities);
    }

    @Test
    void chunkedTransferOutOfOrderReassembly() {
        byte[] payload = new byte[100_000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        List<ChunkedTransfer.Chunk> chunks = ChunkedTransfer.split(42, payload);
        assertTrue(chunks.size() > 3);

        List<ChunkedTransfer.Chunk> shuffled = new java.util.ArrayList<>(chunks);
        Collections.reverse(shuffled);

        ChunkedTransfer.Assembler assembler = new ChunkedTransfer.Assembler();
        Optional<byte[]> done = Optional.empty();
        for (ChunkedTransfer.Chunk chunk : shuffled) {
            done = assembler.accept(chunk);
        }
        assertTrue(done.isPresent());
        assertArrayEquals(payload, done.get());
    }

    @Test
    void voxelOpListAndPreviewCacheBehavior() {
        VoxelOpList ops = new VoxelOpList(4);
        for (int i = 0; i < 500; i++) {
            ops.add(i % 128, i % 256, (i * 3) % 128, i);
        }
        assertEquals(500, ops.size());
        assertEquals(499 % 128, ops.x(499));
        assertEquals(499 % 256, ops.y(499));
        assertEquals((499 * 3) % 128, ops.z(499));
        assertEquals(499, ops.paletteIndex(499));

        PreviewCache cache = new PreviewCache(2, 128 * 1024);
        byte[] a = new byte[1024];
        byte[] b = new byte[1024];
        byte[] c = new byte[1024];
        cache.put("id1:false:0", a);
        cache.put("id2:false:0", b);
        assertSame(a, cache.get("id1:false:0")); // touches id1, making id2 LRU
        cache.put("id3:false:0", c);
        assertNull(cache.get("id2:false:0"));
        assertSame(a, cache.get("id1:false:0"));
        cache.invalidateByPrefix("id1");
        assertNull(cache.get("id1:false:0"));
    }

    @Test
    void regionOverlapLockActiveUndoAndRevokeLifecycle(@TempDir Path tempDir) throws IOException {
        SchematicRepository repo = new SchematicRepository(tempDir.resolve("repo"));
        SchematicData data = new SchematicData(
                3955, "1.21.1", 5, 4, 5,
                List.of(BlockStateEntry.air(), new BlockStateEntry("minecraft:oak_planks", Map.of())),
                new int[5 * 4 * 5], List.of(), List.of()
        );

        // Save region A in world1 / overworld at (0,64,0)..(4,67,4)
        SchematicRepository.SaveResult a = repo.saveNewSchematicInRegion(
                "HouseA", "u1", "Alice", data,
                "world1", "minecraft:overworld", 0, 64, 0, 4, 67, 4,
                true, PackOnSaveMode.FULL_CLEAR
        );
        assertTrue(a.metadata().sourceRegionLocked);
        assertTrue(a.metadata().packedCleared);
        assertEquals(PackOnSaveMode.FULL_CLEAR, a.metadata().packModeUsed);

        // Overlapping corner (4,67,4) in same world+dimension MUST fail
        RegionOverlapException ex = assertThrows(RegionOverlapException.class, () -> repo.saveNewSchematicInRegion(
                "HouseB", "u2", "Bob", data,
                "world1", "minecraft:overworld", 4, 67, 4, 8, 70, 8,
                true, PackOnSaveMode.FULL_CLEAR
        ));
        assertEquals(a.metadata().id, ex.conflict().schematicId());
        assertEquals(LockedRegion.Kind.SAVED_SOURCE, ex.conflict().kind());

        // Same coords in a DIFFERENT world (next season!) or DIFFERENT dimension MUST succeed
        SchematicRepository.SaveResult season2 = repo.saveNewSchematicInRegion(
                "HouseA-S2", "u1", "Alice", data,
                "world2", "minecraft:overworld", 0, 64, 0, 4, 67, 4,
                true, PackOnSaveMode.FULL_CLEAR
        );
        assertTrue(season2.metadata().sourceRegionLocked);
        repo.saveNewSchematicInRegion(
                "HouseA-Nether", "u1", "Alice", data,
                "world1", "minecraft:the_nether", 0, 64, 0, 4, 67, 4,
                true, PackOnSaveMode.FULL_CLEAR
        );

        // Place season2 at (20,64,20) in world1 with open 7-day Undo window -> locks (20..24, 64..67, 20..24)
        assertTrue(repo.beginPlacement(season2.metadata().id, season2.credential().token, season2.credential().signature, true));
        long now = System.currentTimeMillis();
        UndoSnapshotData snap = new UndoSnapshotData(
                season2.metadata().id, 3955, "1.21.1", "minecraft:overworld",
                20, 64, 20, 5, 4, 5, RotationStep.NONE, MirrorMode.NONE, false,
                now, now + 7 * KybConstants.MILLIS_PER_DAY,
                "u1", "Alice",
                List.of(BlockStateEntry.air()), new int[5 * 4 * 5], new byte[13], List.of(), List.of()
        );
        SchematicMetadata placedSeason2 = repo.completePlacement(season2.metadata().id, snap, "u1", "Alice", "world1");
        // FULL_CLEAR source region in world2 must auto-unlock immediately after placement!
        assertFalse(placedSeason2.sourceRegionLocked);
        assertFalse(placedSeason2.packedCleared);
        repo.saveNewSchematicInRegion(
                "ReuseS2Source", "u2", "Bob", data,
                "world2", "minecraft:overworld", 0, 64, 0, 4, 67, 4,
                true, PackOnSaveMode.NONE
        );

        RegionOverlapException undoEx = assertThrows(RegionOverlapException.class, () -> repo.saveNewSchematicInRegion(
                "OverlapUndo", "u2", "Bob", data,
                "world1", "minecraft:overworld", 22, 65, 22, 26, 68, 26,
                true, PackOnSaveMode.FULL_CLEAR
        ));
        assertEquals(LockedRegion.Kind.ACTIVE_UNDO, undoEx.conflict().kind());

        // Finalizing placement closes the 7-day Undo window early and unlocks ACTIVE_UNDO immediately!
        SchematicMetadata finalized = repo.finalizePlacement(
                season2.metadata().id, season2.credential().token, season2.credential().signature,
                true, false, "Alice"
        ).orElseThrow();
        assertEquals(SchematicState.USED, finalized.state);
        assertEquals(0L, finalized.undoDeadline);
        assertFalse(repo.hasUndoSnapshot(season2.metadata().id));
        assertTrue(repo.beginUndo(
                season2.metadata().id, season2.credential().token, season2.credential().signature, true, false
        ).isEmpty());
        repo.saveNewSchematicInRegion(
                "AfterFinalize", "u2", "Bob", data,
                "world1", "minecraft:overworld", 20, 64, 20, 24, 67, 24,
                true, PackOnSaveMode.NONE
        );

        // NONE mode schematic must KEEP its sourceRegionLocked even after placement (anti-dupe)!
        SchematicRepository.SaveResult noneSch = repo.saveNewSchematicInRegion(
                "NoneMode", "u2", "Bob", data,
                "world3", "minecraft:overworld", 0, 64, 0, 4, 67, 4,
                true, PackOnSaveMode.NONE
        );
        assertTrue(repo.beginPlacement(noneSch.metadata().id, noneSch.credential().token, noneSch.credential().signature, true));
        SchematicMetadata placedNone = repo.completePlacement(noneSch.metadata().id, null, "u2", "Bob", "world3");
        assertTrue(placedNone.sourceRegionLocked);
        assertThrows(RegionOverlapException.class, () -> repo.saveNewSchematicInRegion(
                "NoneModeOverlap", "u2", "Bob", data,
                "world3", "minecraft:overworld", 0, 64, 0, 4, 67, 4,
                true, PackOnSaveMode.NONE
        ));

        // Revoke HouseA -> invalidates key, unlocks region, preserves original.kyb, frees creator quota
        assertEquals(3, repo.countByCreator("u1"));
        assertTrue(repo.beginRevoke(a.metadata().id, a.credential().token, a.credential().signature, true, false).isPresent());
        SchematicMetadata revoked = repo.completeRevoke(a.metadata().id, "Alice", true);
        assertEquals(SchematicState.REVOKED, revoked.state);
        assertFalse(revoked.sourceRegionLocked);
        assertEquals(2, repo.countByCreator("u1"));
        SchematicRepository.VerificationResult ver = repo.verifyCredential(
                a.metadata().id, a.credential().token, a.credential().signature, true);
        assertFalse(ver.valid());
        assertEquals("revoked", ver.reason());
        assertNotNull(repo.loadOriginalSchematic(a.metadata().id));

        // Re-saving at (0,64,0)..(4,67,4) in world1 MUST now succeed!
        SchematicRepository.SaveResult resaved = repo.saveNewSchematicInRegion(
                "HouseA-Fixed", "u1", "Alice", data,
                "world1", "minecraft:overworld", 0, 64, 0, 4, 67, 4,
                true, PackOnSaveMode.FULL_CLEAR
        );
        assertTrue(resaved.metadata().sourceRegionLocked);

        // adminUnlockRegion releases lock without revoking key
        SchematicMetadata unlocked = repo.adminUnlockRegion(resaved.metadata().id, "Admin").orElseThrow();
        assertFalse(unlocked.sourceRegionLocked);
        assertTrue(repo.verifyCredential(resaved.metadata().id, resaved.credential().token, resaved.credential().signature, true).valid());
        repo.saveNewSchematicInRegion(
                "AfterUnlock", "u2", "Bob", data,
                "world1", "minecraft:overworld", 0, 64, 0, 4, 67, 4,
                true, PackOnSaveMode.NONE
        );

        // adminUnlockRegion must also clear ACTIVE_UNDO lock (7-day undo window)
        SchematicRepository.SaveResult undoUnlockTarget = repo.saveNewSchematicInRegion(
                "UndoUnlockTarget", "u1", "Alice", data,
                "world4", "minecraft:overworld", 0, 64, 0, 4, 67, 4,
                true, PackOnSaveMode.FULL_CLEAR
        );
        assertTrue(repo.beginPlacement(undoUnlockTarget.metadata().id, undoUnlockTarget.credential().token, undoUnlockTarget.credential().signature, true));
        long now2 = System.currentTimeMillis();
        UndoSnapshotData undoSnap = new UndoSnapshotData(
                undoUnlockTarget.metadata().id, 3955, "1.21.1", "minecraft:overworld",
                40, 64, 40, 5, 4, 5, RotationStep.NONE, MirrorMode.NONE, false,
                now2, now2 + 7 * KybConstants.MILLIS_PER_DAY,
                "u1", "Alice",
                List.of(BlockStateEntry.air()), new int[5 * 4 * 5], new byte[13], List.of(), List.of()
        );
        repo.completePlacement(undoUnlockTarget.metadata().id, undoSnap, "u1", "Alice", "world1");
        List<LockedRegion> hits = repo.findAllOverlappingRegions(
                "world1", "minecraft:overworld", 40, 64, 40, 44, 67, 44, now2);
        assertEquals(1, hits.size());
        assertEquals(LockedRegion.Kind.ACTIVE_UNDO, hits.get(0).kind());
        assertThrows(RegionOverlapException.class, () -> repo.saveNewSchematicInRegion(
                "BlockedByUndo", "u2", "Bob", data,
                "world1", "minecraft:overworld", 40, 64, 40, 44, 67, 44,
                true, PackOnSaveMode.NONE
        ));
        SchematicMetadata undoCleared = repo.adminUnlockRegion(undoUnlockTarget.metadata().id, "Admin").orElseThrow();
        assertEquals(0L, undoCleared.undoDeadline);
        assertFalse(repo.hasUndoSnapshot(undoUnlockTarget.metadata().id));
        assertTrue(repo.findAllOverlappingRegions(
                "world1", "minecraft:overworld", 40, 64, 40, 44, 67, 44, now2).isEmpty());
        repo.saveNewSchematicInRegion(
                "AfterUndoUnlock", "u2", "Bob", data,
                "world1", "minecraft:overworld", 40, 64, 40, 44, 67, 44,
                true, PackOnSaveMode.NONE
        );
    }
}
