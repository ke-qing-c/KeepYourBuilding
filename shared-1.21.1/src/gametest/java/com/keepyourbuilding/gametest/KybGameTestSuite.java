package com.keepyourbuilding.gametest;

import com.keepyourbuilding.core.config.PackOnSaveMode;
import com.keepyourbuilding.core.config.ServerConfig;
import com.keepyourbuilding.core.crypto.ClientCredential;
import com.keepyourbuilding.core.crypto.ClientCredentialStore;
import com.keepyourbuilding.core.crypto.CredentialCrypto;
import com.keepyourbuilding.core.model.BlockStateEntry;
import com.keepyourbuilding.core.model.MirrorMode;
import com.keepyourbuilding.core.model.RotationStep;
import com.keepyourbuilding.core.model.SchematicData;
import com.keepyourbuilding.core.model.SchematicTransform;
import com.keepyourbuilding.core.storage.LockedRegion;
import com.keepyourbuilding.core.storage.SchematicMetadata;
import com.keepyourbuilding.core.storage.SchematicRepository;
import com.keepyourbuilding.core.storage.SchematicState;
import com.keepyourbuilding.server.KybServerManager;
import com.keepyourbuilding.server.WorldSchematicEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.phys.AABB;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Shared MC 1.21.1 in-game GameTest suite for both Fabric and NeoForge.
 * Verifies full save -> .kybkey crypto -> rotated/mirrored batched placement ->
 * single-use lock -> 7-day anti-dupe live-recapture Undo -> unknown modded block skip ->
 * cross-loader & cross-version handoff export/import.
 */
public final class KybGameTestSuite {
    public static final String ARENA_STRUCTURE = "keepyourbuilding_gametest:arena_16x8x16";
    private static final UUID TEST_PLAYER_UUID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final String TEST_PLAYER_NAME = "KybTester";

    private KybGameTestSuite() {
    }

    public static Path handoffBaseDir() {
        String prop = System.getProperty("kyb.handoff.dir");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop);
        }
        return Path.of("kyb-migration-handoff").toAbsolutePath();
    }

    // ==================== TEST 1: FULL LIFECYCLE + ANTI-DUPE 7-DAY UNDO ====================

    public static void runFullLifecycleAndAntiDupeUndo(GameTestHelper helper, String loaderTag) {
        ServerLevel level = helper.getLevel();
        KybServerManager mgr = requireManager(helper);

        BlockPos srcOrigin = helper.absolutePos(new BlockPos(1, 1, 1));
        BlockPos dstOrigin = helper.absolutePos(new BlockPos(9, 1, 1));
        ensureBoxChunksLoaded(level, srcOrigin, 5, 5);
        ensureBoxChunksLoaded(level, dstOrigin, 5, 5);

        clearBox(level, srcOrigin, 5, 5, 5);
        clearBox(level, dstOrigin, 5, 5, 5);

        // 1. Build rich 5x4x5 structure at srcOrigin (with blacklisted bedrock at (4,0,4))
        buildFixtureStructure(level, srcOrigin, true, "Season1 Relic", "Guard");

        Path tempRoot;
        SchematicRepository repo;
        SchematicRepository.SaveResult saved;
        ClientCredential credential;
        try {
            tempRoot = Files.createTempDirectory("kyb-gt-lifecycle-" + loaderTag + "-");
            repo = new SchematicRepository(tempRoot.resolve("keepyourbuilding_schematics"));

            WorldSchematicEngine.CaptureResult captured = WorldSchematicEngine.captureRegion(
                    level, srcOrigin, srcOrigin.offset(4, 3, 4), mgr.config(), null);
            assertEq(helper, 1, captured.skippedBlacklistedBlocks(), "Expected exactly 1 blacklisted bedrock skipped on capture");
            assertTrue(helper, !captured.data().hasNonVanillaBlocks(), "Vanilla fixture must not report non-vanilla blocks");
            assertEq(helper, 1, captured.data().blockEntities().size(), "Expected 1 chest BlockEntity");
            assertEq(helper, 1, captured.data().entities().size(), "Expected 1 ArmorStand entity");

            saved = repo.saveNewSchematic("Lifecycle-" + loaderTag, TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME, captured.data());

            // Verify client .kybkey encrypted envelope + file round-trip
            ClientCredentialStore clientStore = new ClientCredentialStore(tempRoot.resolve("client_credentials"));
            ClientCredential imported = clientStore.saveEnvelope(saved.encodedEnvelope()).credential();
            clientStore.reload();
            List<ClientCredentialStore.StoredCredential> reloaded = clientStore.listAll();
            assertEq(helper, 1, reloaded.size(), "ClientCredentialStore should persist 1 .kybkey file");
            credential = reloaded.get(0).credential();
            assertEq(helper, saved.metadata().id, credential.schematicId, "Credential schematicId mismatch");
            assertEq(helper, imported.token, credential.token, "Credential token mismatch");
            assertEq(helper, imported.signature, credential.signature, "Credential signature mismatch");

            // Verify valid credential passes, tampered token/signature fail
            SchematicRepository.VerificationResult ok = repo.verifyCredential(
                    credential.schematicId, credential.token, credential.signature, true);
            assertTrue(helper, ok.valid(), "Valid credential must pass verification");
            SchematicRepository.VerificationResult badTok = repo.verifyCredential(
                    credential.schematicId, "tampered-token", credential.signature, true);
            assertTrue(helper, !badTok.valid(), "Tampered token must fail verification");
            SchematicRepository.VerificationResult badSig = repo.verifyCredential(
                    credential.schematicId, credential.token, "tampered-signature", true);
            assertTrue(helper, !badSig.valid(), "Tampered signature must fail verification");
        } catch (Exception e) {
            helper.fail("Setup/Save failed: " + e.getMessage());
            return;
        }

        // 2. Prepare target terrain at dstOrigin (dirt floor + glass marker + protected bedrock at (0,0,0))
        prepareTargetTerrain(level, dstOrigin, true);

        RotationStep rot = RotationStep.CW_90;
        MirrorMode mirror = MirrorMode.LEFT_RIGHT;
        String schId = credential.schematicId;

        boolean started = mgr.startPlacementWithRepo(
                repo, schId, credential.token, credential.signature,
                level, dstOrigin, rot, mirror, false, TEST_PLAYER_UUID, TEST_PLAYER_NAME
        );
        assertTrue(helper, started, "Initial placement must start");

        // Multi-phase tick state machine: 0=waitPlace, 1=waitUndo, 2=waitRePlace
        AtomicInteger stage = new AtomicInteger(0);
        AtomicBoolean finished = new AtomicBoolean(false);
        Path finalTempRoot = tempRoot;
        SchematicRepository finalRepo = repo;
        ClientCredential finalCred = credential;

        helper.onEachTick(() -> {
            if (finished.get()) return;
            try {
                if (mgr.isJobActive(schId)) {
                    return;
                }
                int s = stage.get();
                if (s == 0) {
                    // Verify placement completed & single-use lock enforced
                    SchematicMetadata meta = finalRepo.getMetadata(schId).orElseThrow();
                    assertEq(helper, SchematicState.USED, meta.state, "State must be USED after placement");
                    assertTrue(helper, meta.isUndoWindowOpen(System.currentTimeMillis()), "7-day undo window must be open");
                    assertTrue(helper, finalRepo.hasUndoSnapshot(schId), "Persistent .kybundo file must exist");

                    // 2nd placement with same credential MUST be rejected!
                    boolean secondAttempt = mgr.startPlacementWithRepo(
                            finalRepo, schId, finalCred.token, finalCred.signature,
                            level, dstOrigin, RotationStep.NONE, MirrorMode.NONE, false, TEST_PLAYER_UUID, TEST_PLAYER_NAME
                    );
                    assertTrue(helper, !secondAttempt, "Second placement with used credential MUST be rejected");

                    // Verify protected bedrock at dstOrigin+(0,0,0) was NOT overwritten!
                    assertEq(helper, Blocks.BEDROCK, level.getBlockState(dstOrigin).getBlock(),
                            "Protected target bedrock at (0,0,0) must not be overwritten");

                    // Verify all transformed blocks, chest items/enchantments, and ArmorStand
                    verifyPlacedFixture(helper, level, dstOrigin, rot, mirror, 64, "Season1 Relic", "Guard", 180.0f);

                    // Anti-dupe test: loot 32 diamonds out of the placed chest before Undo!
                    BlockPos chestPos = transformedWorldPos(dstOrigin, 1, 1, 3, 5, 5, mirror, rot);
                    ChestBlockEntity chest = (ChestBlockEntity) level.getBlockEntity(chestPos);
                    assertTrue(helper, chest != null, "Placed chest BE missing before loot");
                    chest.setItem(0, new ItemStack(Items.DIAMOND, 32));
                    chest.setChanged();

                    // Start Undo with player credential (not admin bypass!)
                    boolean undoStarted = mgr.startUndoWithRepo(
                            finalRepo, schId, finalCred.token, finalCred.signature, TEST_PLAYER_NAME);
                    assertTrue(helper, undoStarted, "7-day Undo must start with valid credential");
                    stage.set(1);
                } else if (s == 1) {
                    // Verify Undo restored original terrain with ZERO ground drops
                    assertEq(helper, Blocks.BEDROCK, level.getBlockState(dstOrigin).getBlock(), "Protected bedrock intact after undo");
                    assertEq(helper, Blocks.DIRT, level.getBlockState(dstOrigin.offset(1, 0, 1)).getBlock(), "Original dirt floor must be restored");
                    assertEq(helper, Blocks.GLASS, level.getBlockState(dstOrigin.offset(2, 1, 2)).getBlock(), "Original glass marker must be restored");

                    AABB dstBox = new AABB(dstOrigin.getX() - 1, dstOrigin.getY() - 1, dstOrigin.getZ() - 1,
                            dstOrigin.getX() + 6, dstOrigin.getY() + 6, dstOrigin.getZ() + 6);
                    List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, dstBox);
                    assertEq(helper, 0, drops.size(), "Undo must leave ZERO dropped ItemEntities (anti-dupe)");
                    List<ArmorStand> standsAfterUndo = level.getEntitiesOfClass(ArmorStand.class, dstBox);
                    assertEq(helper, 0, standsAfterUndo.size(), "Undo must clear placed ArmorStand");

                    SchematicMetadata metaAfterUndo = finalRepo.getMetadata(schId).orElseThrow();
                    assertEq(helper, SchematicState.UNUSED, metaAfterUndo.state, "State must return to UNUSED after Undo");
                    assertTrue(helper, metaAfterUndo.hasActiveRevision, "hasActiveRevision must be true after Undo");
                    assertEq(helper, 1, metaAfterUndo.undoCount, "undoCount must be 1");
                    assertTrue(helper, !finalRepo.hasUndoSnapshot(schId), "Undo snapshot should be consumed");

                    // Verify original.kyb is NEVER overwritten (still has 64 diamonds in chest!)
                    SchematicData originalData = finalRepo.loadOriginalSchematic(schId);
                    assertEq(helper, 5, originalData.sizeX(), "original.kyb must remain intact");
                    assertEq(helper, 1, originalData.blockEntities().size(), "original.kyb BE intact");

                    // Re-place recaptured active.kyb (already in placed orientation -> NONE/NONE)
                    boolean rePlaced = mgr.startPlacementWithRepo(
                            finalRepo, schId, finalCred.token, finalCred.signature,
                            level, dstOrigin, RotationStep.NONE, MirrorMode.NONE, false, TEST_PLAYER_UUID, TEST_PLAYER_NAME
                    );
                    assertTrue(helper, rePlaced, "Re-placement after Undo must succeed");
                    stage.set(2);
                } else if (s == 2) {
                    // Recaptured active.kyb must contain ONLY 32 diamonds (anti-dupe!) + enchanted named sword + ArmorStand
                    BlockPos chestPos = transformedWorldPos(dstOrigin, 1, 1, 3, 5, 5, mirror, rot);
                    verifyChestContents(helper, level, chestPos, 32, "Season1 Relic");

                    AABB dstBox = new AABB(dstOrigin.getX(), dstOrigin.getY(), dstOrigin.getZ(),
                            dstOrigin.getX() + 5, dstOrigin.getY() + 4, dstOrigin.getZ() + 5);
                    List<ArmorStand> stands = level.getEntitiesOfClass(ArmorStand.class, dstBox);
                    assertEq(helper, 1, stands.size(), "Re-placed building must still have 1 ArmorStand");
                    assertEq(helper, Items.GOLDEN_HELMET, stands.get(0).getItemBySlot(EquipmentSlot.HEAD).getItem(),
                            "Re-placed ArmorStand must still wear golden helmet");

                    finished.set(true);
                    deleteQuietly(finalTempRoot);
                    helper.succeed();
                }
            } catch (Throwable t) {
                finished.set(true);
                deleteQuietly(finalTempRoot);
                if (t instanceof RuntimeException re) throw re;
                helper.fail("Lifecycle test error: " + t.getMessage());
            }
        });
    }

    // ==================== TEST 2: UNKNOWN MODDED BLOCK DETECTION & GRACEFUL SKIP ====================

    public static void runUnknownModdedBlockTest(GameTestHelper helper, String loaderTag) {
        ServerLevel level = helper.getLevel();
        KybServerManager mgr = requireManager(helper);

        BlockPos dstOrigin = helper.absolutePos(new BlockPos(2, 1, 2));
        ensureBoxChunksLoaded(level, dstOrigin, 3, 3);
        clearBox(level, dstOrigin, 3, 3, 3);

        Path tempRoot;
        SchematicRepository repo;
        ClientCredential cred;
        try {
            tempRoot = Files.createTempDirectory("kyb-gt-modded-" + loaderTag + "-");
            repo = new SchematicRepository(tempRoot.resolve("keepyourbuilding_schematics"));

            List<BlockStateEntry> palette = List.of(
                    BlockStateEntry.air(),
                    new BlockStateEntry("minecraft:diamond_block", Map.of()),
                    new BlockStateEntry("nonexistent_mod:arcane_pillar", Map.of("lit", "true"))
            );
            int[] indices = new int[3 * 2 * 3];
            indices[0] = 1; // (0,0,0) = diamond_block
            indices[1] = 2; // (1,0,0) = nonexistent_mod:arcane_pillar

            SchematicData data = new SchematicData(
                    WorldSchematicEngine.currentDataVersion(),
                    WorldSchematicEngine.currentMcVersion(),
                    3, 2, 3, palette, indices, List.of(), List.of()
            );
            assertTrue(helper, data.hasNonVanillaBlocks(), "SchematicData must detect non-vanilla block");
            assertEq(helper, 1, data.nonVanillaBlockCount(), "Expected nonVanillaBlockCount == 1");

            SchematicRepository.SaveResult saved = repo.saveNewSchematic(
                    "ModdedWarningTest", TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME, data);
            assertTrue(helper, saved.metadata().hasNonVanillaBlocks, "Metadata must record hasNonVanillaBlocks=true");
            assertEq(helper, 1, saved.metadata().nonVanillaBlockCount, "Metadata nonVanillaBlockCount must be 1");

            cred = CredentialCrypto.decodeEnvelope(saved.encodedEnvelope());
        } catch (Exception e) {
            helper.fail("Modded block setup failed: " + e.getMessage());
            return;
        }

        boolean started = mgr.startPlacementWithRepo(
                repo, cred.schematicId, cred.token, cred.signature,
                level, dstOrigin, RotationStep.NONE, MirrorMode.NONE, false, TEST_PLAYER_UUID, TEST_PLAYER_NAME
        );
        assertTrue(helper, started, "Placement with unknown modded block must start gracefully");

        AtomicBoolean finished = new AtomicBoolean(false);
        Path finalTempRoot = tempRoot;
        String schId = cred.schematicId;
        helper.onEachTick(() -> {
            if (finished.get() || mgr.isJobActive(schId)) return;
            try {
                assertEq(helper, Blocks.DIAMOND_BLOCK, level.getBlockState(dstOrigin).getBlock(),
                        "Known vanilla diamond_block must be placed");
                assertTrue(helper, level.getBlockState(dstOrigin.offset(1, 0, 0)).isAir(),
                        "Unknown modded block must be skipped as air without crashing");
                finished.set(true);
                deleteQuietly(finalTempRoot);
                helper.succeed();
            } catch (Throwable t) {
                finished.set(true);
                deleteQuietly(finalTempRoot);
                if (t instanceof RuntimeException re) throw re;
                helper.fail(t.getMessage());
            }
        });
    }

    // ==================== TEST 3: EXPORT MIGRATION HANDOFF ARCHIVE ====================

    public static void runExportMigrationArchive(GameTestHelper helper, String sourceId) {
        ServerLevel level = helper.getLevel();
        KybServerManager mgr = requireManager(helper);

        BlockPos srcOrigin = helper.absolutePos(new BlockPos(1, 1, 1));
        ensureBoxChunksLoaded(level, srcOrigin, 5, 5);
        clearBox(level, srcOrigin, 5, 5, 5);

        buildFixtureStructure(level, srcOrigin, false, "Migration Relic", "CrossGuard");

        try {
            Path handoffDir = handoffBaseDir().resolve("from-" + sourceId);
            deleteQuietly(handoffDir);
            Path storageDir = handoffDir.resolve("keepyourbuilding_schematics");
            SchematicRepository repo = new SchematicRepository(storageDir);

            WorldSchematicEngine.CaptureResult captured = WorldSchematicEngine.captureRegion(
                    level, srcOrigin, srcOrigin.offset(4, 3, 4), mgr.config(), null);
            assertEq(helper, 0, captured.skippedBlacklistedBlocks(), "Migration fixture should have 0 blacklisted blocks");
            assertEq(helper, 1, captured.data().blockEntities().size(), "Migration fixture must capture chest BE");
            assertEq(helper, 1, captured.data().entities().size(), "Migration fixture must capture ArmorStand");

            SchematicRepository.SaveResult saved = repo.saveNewSchematic(
                    "Migration-" + sourceId, TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME, captured.data());

            // Save client encrypted .kybkey file alongside storage folder
            Files.writeString(handoffDir.resolve("credential.kybkey"), saved.encodedEnvelope(), StandardCharsets.UTF_8);

            Properties props = new Properties();
            props.setProperty("sourceId", sourceId);
            props.setProperty("mcVersion", WorldSchematicEngine.currentMcVersion());
            props.setProperty("dataVersion", String.valueOf(WorldSchematicEngine.currentDataVersion()));
            props.setProperty("schematicId", saved.metadata().id);
            try (OutputStream out = Files.newOutputStream(handoffDir.resolve("handoff_meta.properties"))) {
                props.store(out, "KeepYourBuilding Cross-Version / Cross-Loader Migration Handoff");
            }

            assertTrue(helper, Files.exists(storageDir.resolve("server_secret.key")), "server_secret.key must exist");
            assertTrue(helper, Files.exists(handoffDir.resolve("credential.kybkey")), "credential.kybkey must exist");
            helper.succeed();
        } catch (Exception e) {
            helper.fail("Failed to export migration archive for " + sourceId + ": " + e.getMessage());
        }
    }

    // ==================== TEST 4: IMPORT & VERIFY MIGRATED ARCHIVE ====================

    public static void runVerifyMigratedArchive(GameTestHelper helper, String sourceId, String targetId) {
        ServerLevel level = helper.getLevel();
        KybServerManager mgr = requireManager(helper);

        Path handoffDir = handoffBaseDir().resolve("from-" + sourceId);
        Path srcStorage = handoffDir.resolve("keepyourbuilding_schematics");
        Path credFile = handoffDir.resolve("credential.kybkey");

        if (!Files.isDirectory(srcStorage) || !Files.exists(credFile)) {
            helper.fail("Missing upstream migration handoff from-" + sourceId + " at " + handoffDir
                    + " (run upstream GameTest first!)");
            return;
        }

        BlockPos dstOrigin = helper.absolutePos(new BlockPos(5, 1, 5));
        ensureBoxChunksLoaded(level, dstOrigin, 5, 5);
        clearBox(level, dstOrigin, 5, 5, 5);
        prepareTargetTerrain(level, dstOrigin, false);

        Path tempRoot;
        SchematicRepository migratedRepo;
        ClientCredential cred;
        try {
            tempRoot = Files.createTempDirectory("kyb-gt-migrate-" + sourceId + "-to-" + targetId + "-");
            Path copiedStorage = tempRoot.resolve("keepyourbuilding_schematics");
            copyDirectory(srcStorage, copiedStorage);

            // Opening SchematicRepository on the copied folder tests full disk reload + server_secret.key HMAC!
            migratedRepo = new SchematicRepository(copiedStorage);

            String envelope = Files.readString(credFile, StandardCharsets.UTF_8).trim();
            cred = CredentialCrypto.decodeEnvelope(envelope);

            SchematicRepository.VerificationResult verify = migratedRepo.verifyCredential(
                    cred.schematicId, cred.token, cred.signature, true);
            assertTrue(helper, verify.valid() && verify.metadata() != null,
                    "Migrated .kybkey must verify against copied server_secret.key (" + sourceId + " -> " + targetId + ")");
            assertEq(helper, SchematicState.UNUSED, verify.metadata().state, "Migrated schematic must be UNUSED");
        } catch (Exception e) {
            helper.fail("Failed to load migrated handoff " + sourceId + " -> " + targetId + ": " + e.getMessage());
            return;
        }

        RotationStep rot = RotationStep.CW_90;
        MirrorMode mirror = MirrorMode.NONE;
        String schId = cred.schematicId;
        boolean started = mgr.startPlacementWithRepo(
                migratedRepo, schId, cred.token, cred.signature,
                level, dstOrigin, rot, mirror, false, TEST_PLAYER_UUID, TEST_PLAYER_NAME
        );
        assertTrue(helper, started, "Migrated placement (" + sourceId + " -> " + targetId + ") must start");

        AtomicInteger stage = new AtomicInteger(0);
        AtomicBoolean finished = new AtomicBoolean(false);
        Path finalTempRoot = tempRoot;
        SchematicRepository finalRepo = migratedRepo;
        ClientCredential finalCred = cred;

        helper.onEachTick(() -> {
            if (finished.get() || mgr.isJobActive(schId)) return;
            try {
                int s = stage.get();
                if (s == 0) {
                    verifyPlacedFixture(helper, level, dstOrigin, rot, mirror, 64, "Migration Relic", "CrossGuard", 180.0f);

                    // Single-use check after migrated placement
                    boolean again = mgr.startPlacementWithRepo(
                            finalRepo, schId, finalCred.token, finalCred.signature,
                            level, dstOrigin, RotationStep.NONE, MirrorMode.NONE, false, TEST_PLAYER_UUID, TEST_PLAYER_NAME
                    );
                    assertTrue(helper, !again, "Migrated credential must enforce single-use");

                    // Anti-dupe Undo on migrated building (loot 20 diamonds -> 44 remaining)
                    BlockPos chestPos = transformedWorldPos(dstOrigin, 1, 1, 3, 5, 5, mirror, rot);
                    ChestBlockEntity chest = (ChestBlockEntity) level.getBlockEntity(chestPos);
                    assertTrue(helper, chest != null, "Migrated chest BE missing");
                    chest.setItem(0, new ItemStack(Items.DIAMOND, 44));
                    chest.setChanged();

                    assertTrue(helper, mgr.startUndoWithRepo(finalRepo, schId, finalCred.token, finalCred.signature, TEST_PLAYER_NAME),
                            "Undo on migrated building must start");
                    stage.set(1);
                } else if (s == 1) {
                    assertEq(helper, Blocks.DIRT, level.getBlockState(dstOrigin.offset(1, 0, 1)).getBlock(), "Terrain restored after migrated Undo");
                    AABB box = new AABB(dstOrigin.getX() - 1, dstOrigin.getY() - 1, dstOrigin.getZ() - 1,
                            dstOrigin.getX() + 6, dstOrigin.getY() + 6, dstOrigin.getZ() + 6);
                    assertEq(helper, 0, level.getEntitiesOfClass(ItemEntity.class, box).size(), "Zero item drops after migrated Undo");

                    assertTrue(helper, mgr.startPlacementWithRepo(
                            finalRepo, schId, finalCred.token, finalCred.signature,
                            level, dstOrigin, RotationStep.NONE, MirrorMode.NONE, false, TEST_PLAYER_UUID, TEST_PLAYER_NAME
                    ), "Re-placement after migrated Undo must start");
                    stage.set(2);
                } else if (s == 2) {
                    BlockPos chestPos = transformedWorldPos(dstOrigin, 1, 1, 3, 5, 5, mirror, rot);
                    verifyChestContents(helper, level, chestPos, 44, "Migration Relic");
                    finished.set(true);
                    deleteQuietly(finalTempRoot);
                    helper.succeed();
                }
            } catch (Throwable t) {
                finished.set(true);
                deleteQuietly(finalTempRoot);
                if (t instanceof RuntimeException re) throw re;
                helper.fail("Migration (" + sourceId + " -> " + targetId + ") failed: " + t.getMessage());
            }
        });
    }

    // ==================== TEST 5: PACK-ON-SAVE, OVERLAP LOCK & REVOKE/UNPACK ====================

    public static void runPackOnSaveOverlapAndRevokeUnpack(GameTestHelper helper, String loaderTag) {
        ServerLevel level = helper.getLevel();
        KybServerManager mgr = requireManager(helper);

        BlockPos srcOrigin = helper.absolutePos(new BlockPos(1, 1, 1));
        BlockPos dstOrigin = helper.absolutePos(new BlockPos(9, 1, 1));
        BlockPos tempSrc = helper.absolutePos(new BlockPos(12, 1, 8));
        ensureBoxChunksLoaded(level, srcOrigin, 5, 5);
        ensureBoxChunksLoaded(level, dstOrigin, 3, 3);
        ensureBoxChunksLoaded(level, tempSrc, 2, 2);

        clearBox(level, srcOrigin, 5, 5, 5);
        clearBox(level, dstOrigin, 3, 3, 3);
        clearBox(level, tempSrc, 2, 2, 2);

        buildFixtureStructure(level, srcOrigin, true, "Pack Relic", "PackGuard");
        level.setBlock(tempSrc, Blocks.EMERALD_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS);

        String worldA = "world-alpha-" + loaderTag;
        String worldB = "world-beta-" + loaderTag;
        Path tempRoot;
        SchematicRepository repo;
        ClientCredential cred;
        try {
            tempRoot = Files.createTempDirectory("kyb-gt-pack-" + loaderTag + "-");
            repo = new SchematicRepository(tempRoot.resolve("keepyourbuilding_schematics"));
        } catch (Exception e) {
            helper.fail("Pack test temp dir failed: " + e.getMessage());
            return;
        }

        // 1. Save with FULL_CLEAR + overlap enforcement in worldA
        KybServerManager.ProgrammaticSaveResult saveRes = mgr.startSaveWithRepo(
                repo, worldA, "PackTest-" + loaderTag, level,
                srcOrigin, srcOrigin.offset(4, 3, 4),
                TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME,
                PackOnSaveMode.FULL_CLEAR, true
        );
        assertTrue(helper, saveRes.success() && saveRes.saveResult() != null,
                "Initial FULL_CLEAR save must succeed: " + saveRes.errorReason());

        String schId = saveRes.saveResult().metadata().id;
        try {
            cred = CredentialCrypto.decodeEnvelope(saveRes.saveResult().encodedEnvelope());
        } catch (Exception e) {
            deleteQuietly(tempRoot);
            helper.fail("Failed to decode pack credential: " + e.getMessage());
            return;
        }

        // 2. Tick-0 immediate BE & entity clearing (zero drops!)
        assertTrue(helper, level.getBlockEntity(srcOrigin.offset(1, 1, 3)) == null,
                "FULL_CLEAR must clear/remove captured chest BE synchronously on tick 0");
        AABB srcBox = new AABB(srcOrigin.getX(), srcOrigin.getY(), srcOrigin.getZ(),
                srcOrigin.getX() + 5, srcOrigin.getY() + 4, srcOrigin.getZ() + 5);
        assertEq(helper, 0, level.getEntitiesOfClass(ArmorStand.class, srcBox).size(),
                "FULL_CLEAR must discard captured ArmorStand synchronously on tick 0");
        assertEq(helper, 0, level.getEntitiesOfClass(ItemEntity.class, srcBox).size(),
                "FULL_CLEAR tick 0 must leave zero dropped ItemEntities");

        // 3. Same-world overlap rejection
        KybServerManager.ProgrammaticSaveResult overlapRes = mgr.startSaveWithRepo(
                repo, worldA, "OverlapAttempt", level,
                srcOrigin.offset(2, 0, 2), srcOrigin.offset(6, 3, 6),
                TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME,
                PackOnSaveMode.NONE, true
        );
        assertTrue(helper, !overlapRes.success(), "Overlapping save in same world must be rejected");
        assertEq(helper, "overlap", overlapRes.errorReason(), "Expected overlap rejection reason");
        assertTrue(helper, overlapRes.conflict() != null && overlapRes.conflict().kind() == LockedRegion.Kind.SAVED_SOURCE,
                "Conflict kind must be SAVED_SOURCE");

        AtomicInteger stage = new AtomicInteger(0);
        AtomicBoolean finished = new AtomicBoolean(false);
        AtomicBoolean tempPlacedOk = new AtomicBoolean(false);
        String[] tempIdHolder = new String[1];
        String[] schId2Holder = new String[1];
        ClientCredential[] cred2Holder = new ClientCredential[1];
        Path finalTempRoot = tempRoot;
        SchematicRepository finalRepo = repo;
        ClientCredential finalCred = cred;

        helper.onEachTick(() -> {
            if (finished.get()) return;
            try {
                int s = stage.get();
                if (s == 0) {
                    if (mgr.isJobActive(schId)) return;

                    // Verify batched FULL_CLEAR removed all captured blocks with zero drops while keeping blacklisted bedrock!
                    assertEq(helper, Blocks.AIR, level.getBlockState(srcOrigin).getBlock(), "Oak plank floor must be cleared");
                    assertEq(helper, Blocks.AIR, level.getBlockState(srcOrigin.offset(2, 1, 2)).getBlock(), "Stone bricks must be cleared");
                    assertEq(helper, Blocks.AIR, level.getBlockState(srcOrigin.offset(1, 1, 1)).getBlock(), "Stairs must be cleared");
                    assertEq(helper, Blocks.AIR, level.getBlockState(srcOrigin.offset(3, 1, 2)).getBlock(), "Wall torch must be cleared");
                    assertEq(helper, Blocks.AIR, level.getBlockState(srcOrigin.offset(2, 2, 2)).getBlock(), "Redstone wire must be cleared");
                    assertEq(helper, Blocks.AIR, level.getBlockState(srcOrigin.offset(1, 1, 3)).getBlock(), "Chest block must be cleared");
                    assertEq(helper, Blocks.BEDROCK, level.getBlockState(srcOrigin.offset(4, 0, 4)).getBlock(),
                            "Blacklisted bedrock must remain untouched by FULL_CLEAR");
                    assertEq(helper, 0, level.getEntitiesOfClass(ItemEntity.class, srcBox).size(),
                            "FULL_CLEAR must leave zero dropped ItemEntities after batched clear");

                    // Same coordinates in a different world (new season) must succeed!
                    KybServerManager.ProgrammaticSaveResult diffWorld = mgr.startSaveWithRepo(
                            finalRepo, worldB, "NewSeasonSameCoords", level,
                            srcOrigin, srcOrigin.offset(4, 3, 4),
                            TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME,
                            PackOnSaveMode.NONE, true
                    );
                    assertTrue(helper, diffWorld.success(), "Same coordinates in a different worldId must be allowed");

                    // Save 1x1x1 emerald block from tempSrc and place at dstOrigin in worldA to open a 7-day Undo window
                    KybServerManager.ProgrammaticSaveResult tempSave = mgr.startSaveWithRepo(
                            finalRepo, worldA, "UndoLockFixture", level,
                            tempSrc, tempSrc,
                            TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME,
                            PackOnSaveMode.NONE, true
                    );
                    assertTrue(helper, tempSave.success() && tempSave.saveResult() != null, "Temp fixture save must succeed");
                    ClientCredential tempCred = CredentialCrypto.decodeEnvelope(tempSave.saveResult().encodedEnvelope());
                    tempIdHolder[0] = tempCred.schematicId;

                    boolean placed = mgr.startPlacementWithRepo(
                            finalRepo, worldA, tempCred.schematicId, tempCred.token, tempCred.signature,
                            level, dstOrigin, RotationStep.NONE, MirrorMode.NONE, false,
                            TEST_PLAYER_UUID, TEST_PLAYER_NAME
                    );
                    assertTrue(helper, placed, "Temp fixture placement at dstOrigin must start");
                    tempPlacedOk.set(true);
                    stage.set(1);
                } else if (s == 1) {
                    if (mgr.isJobActive(tempIdHolder[0])) return;
                    assertTrue(helper, tempPlacedOk.get(), "Temp placement flag must be set");

                    // Active 7-day Undo box overlap rejection at dstOrigin in worldA
                    KybServerManager.ProgrammaticSaveResult undoOverlap = mgr.startSaveWithRepo(
                            finalRepo, worldA, "UndoOverlapAttempt", level,
                            dstOrigin, dstOrigin,
                            TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME,
                            PackOnSaveMode.NONE, true
                    );
                    assertTrue(helper, !undoOverlap.success(), "Saving over an active 7-day Undo box must be rejected");
                    assertEq(helper, "overlap", undoOverlap.errorReason(), "Expected overlap error on active Undo box");
                    assertTrue(helper, undoOverlap.conflict() != null && undoOverlap.conflict().kind() == LockedRegion.Kind.ACTIVE_UNDO,
                            "Conflict kind must be ACTIVE_UNDO");

                    // Revoke & Unpack schId in worldA using player credential
                    boolean revokeStarted = mgr.startRevokeWithRepo(
                            finalRepo, worldA, schId, finalCred.token, finalCred.signature, TEST_PLAYER_NAME, true);
                    assertTrue(helper, revokeStarted, "Revoke & unpack must start in same world");
                    stage.set(2);
                } else if (s == 2) {
                    if (mgr.isJobActive(schId)) return;

                    // Verify full in-place restoration at srcOrigin
                    assertEq(helper, Blocks.OAK_PLANKS, level.getBlockState(srcOrigin).getBlock(), "Oak plank floor must be unpacked");
                    assertEq(helper, Blocks.BEDROCK, level.getBlockState(srcOrigin.offset(4, 0, 4)).getBlock(), "Bedrock must stay bedrock");
                    verifyPlacedFixture(helper, level, srcOrigin, RotationStep.NONE, MirrorMode.NONE,
                            64, "Pack Relic", "PackGuard", 90.0f);

                    SchematicMetadata meta = finalRepo.getMetadata(schId).orElseThrow();
                    assertEq(helper, SchematicState.REVOKED, meta.state, "State must be REVOKED after revoke & unpack");
                    assertTrue(helper, !meta.sourceRegionLocked, "Region must be unlocked after revoke");
                    assertTrue(helper, !meta.packedCleared, "packedCleared must be false after unpack");

                    SchematicRepository.VerificationResult oldVerify = finalRepo.verifyCredential(
                            finalCred.schematicId, finalCred.token, finalCred.signature, true);
                    assertTrue(helper, !oldVerify.valid(), "Old credential must fail after revoke");
                    assertEq(helper, "revoked", oldVerify.reason(), "Verification reason must be revoked");

                    SchematicData origData = finalRepo.loadOriginalSchematic(schId);
                    assertEq(helper, 1, origData.blockEntities().size(), "original.kyb BE must stay preserved on disk");
                    assertEq(helper, 1, origData.entities().size(), "original.kyb entity must stay preserved on disk");

                    // Re-saving at srcOrigin in worldA must now succeed because region is unlocked!
                    // Save with FULL_CLEAR so we can test re-placing right back at srcOrigin -> auto source unlock -> finalize unlock!
                    KybServerManager.ProgrammaticSaveResult reSave = mgr.startSaveWithRepo(
                            finalRepo, worldA, "ResaveAfterRevoke", level,
                            srcOrigin, srcOrigin.offset(4, 3, 4),
                            TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME,
                            PackOnSaveMode.FULL_CLEAR, true
                    );
                    assertTrue(helper, reSave.success() && reSave.saveResult() != null,
                            "Re-save at unlocked region after revoke must succeed: " + reSave.errorReason());
                    ClientCredential cred2 = CredentialCrypto.decodeEnvelope(reSave.saveResult().encodedEnvelope());
                    schId2Holder[0] = cred2.schematicId;
                    cred2Holder[0] = cred2;
                    stage.set(3);
                } else if (s == 3) {
                    String schId2 = schId2Holder[0];
                    if (mgr.isJobActive(schId2)) return;

                    ClientCredential cred2 = cred2Holder[0];
                    boolean rePlacedInPlace = mgr.startPlacementWithRepo(
                            finalRepo, worldA, schId2, cred2.token, cred2.signature,
                            level, srcOrigin, RotationStep.NONE, MirrorMode.NONE, false,
                            TEST_PLAYER_UUID, TEST_PLAYER_NAME
                    );
                    assertTrue(helper, rePlacedInPlace, "Re-placing FULL_CLEAR schematic back at srcOrigin must start");
                    stage.set(4);
                } else if (s == 4) {
                    String schId2 = schId2Holder[0];
                    if (mgr.isJobActive(schId2)) return;

                    ClientCredential cred2 = cred2Holder[0];
                    SchematicMetadata meta2 = finalRepo.getMetadata(schId2).orElseThrow();
                    assertTrue(helper, !meta2.sourceRegionLocked, "FULL_CLEAR sourceRegionLocked must auto-unlock on placement");
                    assertTrue(helper, !meta2.packedCleared, "FULL_CLEAR packedCleared must clear on placement");

                    // Saving at srcOrigin is now blocked ONLY by ACTIVE_UNDO (not SAVED_SOURCE!)
                    KybServerManager.ProgrammaticSaveResult undoOnlyLock = mgr.startSaveWithRepo(
                            finalRepo, worldA, "CheckActiveUndoOnly", level,
                            srcOrigin, srcOrigin.offset(4, 3, 4),
                            TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME,
                            PackOnSaveMode.NONE, true
                    );
                    assertTrue(helper, !undoOnlyLock.success(), "Active 7-day Undo box must block overlapping save before finalize");
                    assertTrue(helper, undoOnlyLock.conflict() != null && undoOnlyLock.conflict().kind() == LockedRegion.Kind.ACTIVE_UNDO,
                            "Conflict after FULL_CLEAR placement must be ACTIVE_UNDO, not SAVED_SOURCE");

                    // NONE-mode tempSave at tempSrc must STILL keep its SAVED_SOURCE lock even after placement (anti-dupe!)
                    SchematicMetadata tempMeta = finalRepo.getMetadata(tempIdHolder[0]).orElseThrow();
                    assertTrue(helper, tempMeta.sourceRegionLocked, "NONE-mode source region must remain locked after placement");

                    // Finalizing placement closes the 7-day Undo window early and unlocks srcOrigin immediately!
                    boolean finalized = mgr.startFinalizeWithRepo(
                            finalRepo, worldA, schId2, cred2.token, cred2.signature, TEST_PLAYER_NAME);
                    assertTrue(helper, finalized, "startFinalizeWithRepo must succeed");
                    SchematicMetadata afterFin = finalRepo.getMetadata(schId2).orElseThrow();
                    assertEq(helper, SchematicState.USED, afterFin.state, "State must remain USED after finalize");
                    assertEq(helper, 0L, afterFin.undoDeadline, "undoDeadline must be 0 after finalize");
                    assertTrue(helper, !finalRepo.hasUndoSnapshot(schId2), "Undo snapshot must be deleted after finalize");
                    assertTrue(helper, !mgr.startUndoWithRepo(finalRepo, schId2, cred2.token, cred2.signature, TEST_PLAYER_NAME),
                            "Undo must be rejected after finalize");

                    KybServerManager.ProgrammaticSaveResult saveAfterFinalize = mgr.startSaveWithRepo(
                            finalRepo, worldA, "SaveAfterFinalize", level,
                            srcOrigin, srcOrigin.offset(4, 3, 4),
                            TEST_PLAYER_UUID.toString(), TEST_PLAYER_NAME,
                            PackOnSaveMode.NONE, true
                    );
                    assertTrue(helper, saveAfterFinalize.success(),
                            "Re-saving at srcOrigin after finalize must succeed: " + saveAfterFinalize.errorReason());

                    finished.set(true);
                    deleteQuietly(finalTempRoot);
                    helper.succeed();
                }
            } catch (Throwable t) {
                finished.set(true);
                deleteQuietly(finalTempRoot);
                if (t instanceof RuntimeException re) throw re;
                helper.fail("Pack/Overlap/Revoke test error: " + t.getMessage());
            }
        });
    }

    // ==================== SHARED FIXTURE BUILD & VERIFICATION ====================

    private static void buildFixtureStructure(
            ServerLevel level, BlockPos origin, boolean includeBlacklistedBedrock, String swordName, String standName
    ) {
        for (int x = 0; x < 5; x++) {
            for (int z = 0; z < 5; z++) {
                level.setBlock(origin.offset(x, 0, z), Blocks.OAK_PLANKS.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
        }
        if (includeBlacklistedBedrock) {
            level.setBlock(origin.offset(4, 0, 4), Blocks.BEDROCK.defaultBlockState(), Block.UPDATE_CLIENTS);
        }

        // Solid stone brick pillar at (2, 1, 2)
        level.setBlock(origin.offset(2, 1, 2), Blocks.STONE_BRICKS.defaultBlockState(), Block.UPDATE_CLIENTS);

        // Directional stairs at (1, 1, 1) facing EAST, bottom half
        BlockState stairs = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(StairBlock.FACING, Direction.EAST)
                .setValue(StairBlock.HALF, Half.BOTTOM);
        level.setBlock(origin.offset(1, 1, 1), stairs, Block.UPDATE_CLIENTS);

        // Support-dependent wall torch at (3, 1, 2) attached to stone bricks at (2, 1, 2)
        BlockState wallTorch = Blocks.WALL_TORCH.defaultBlockState()
                .setValue(WallTorchBlock.FACING, Direction.EAST);
        level.setBlock(origin.offset(3, 1, 2), wallTorch, Block.UPDATE_CLIENTS);

        // Support-dependent redstone wire on top of stone bricks at (2, 2, 2)
        level.setBlock(origin.offset(2, 2, 2), Blocks.REDSTONE_WIRE.defaultBlockState(), Block.UPDATE_CLIENTS);

        // Chest at (1, 1, 3) facing SOUTH with 64 diamonds + Sharpness V custom-named diamond sword + 16 emeralds
        BlockPos chestPos = origin.offset(1, 1, 3);
        level.setBlock(chestPos, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.SOUTH), Block.UPDATE_CLIENTS);
        ChestBlockEntity chest = (ChestBlockEntity) level.getBlockEntity(chestPos);
        if (chest != null) {
            chest.setItem(0, new ItemStack(Items.DIAMOND, 64));
            ItemStack sword = new ItemStack(Items.DIAMOND_SWORD, 1);
            Holder<Enchantment> sharpness = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SHARPNESS);
            sword.enchant(sharpness, 5);
            sword.set(DataComponents.CUSTOM_NAME, Component.literal(swordName));
            chest.setItem(1, sword);
            chest.setItem(2, new ItemStack(Items.EMERALD, 16));
            chest.setChanged();
        }

        // ArmorStand at (3.5, 1.0, 1.5) facing West (yaw=90), wearing golden helmet, named standName
        ArmorStand stand = new ArmorStand(level, origin.getX() + 3.5, origin.getY() + 1.0, origin.getZ() + 1.5);
        stand.setYRot(90.0f);
        stand.setYHeadRot(90.0f);
        stand.setYBodyRot(90.0f);
        stand.setCustomName(Component.literal(standName));
        stand.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.GOLDEN_HELMET));
        level.addFreshEntity(stand);
    }

    private static void verifyPlacedFixture(
            GameTestHelper helper,
            ServerLevel level,
            BlockPos dstOrigin,
            RotationStep rot,
            MirrorMode mirror,
            int expectedDiamonds,
            String expectedSwordName,
            String expectedStandName,
            float expectedYaw
    ) {
        // 1. Stone brick pillar
        BlockPos stonePos = transformedWorldPos(dstOrigin, 2, 1, 2, 5, 5, mirror, rot);
        assertEq(helper, Blocks.STONE_BRICKS, level.getBlockState(stonePos).getBlock(), "Stone bricks missing at " + stonePos);

        // 2. Rotated/mirrored stairs
        BlockPos stairsPos = transformedWorldPos(dstOrigin, 1, 1, 1, 5, 5, mirror, rot);
        BlockState expectedStairs = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(StairBlock.FACING, Direction.EAST)
                .setValue(StairBlock.HALF, Half.BOTTOM)
                .mirror(WorldSchematicEngine.toMcMirror(mirror))
                .rotate(WorldSchematicEngine.toMcRotation(rot));
        BlockState actualStairs = level.getBlockState(stairsPos);
        assertEq(helper, Blocks.OAK_STAIRS, actualStairs.getBlock(), "Oak stairs missing at " + stairsPos);
        assertEq(helper, expectedStairs.getValue(StairBlock.FACING), actualStairs.getValue(StairBlock.FACING), "Stairs facing mismatch");
        assertEq(helper, Half.BOTTOM, actualStairs.getValue(StairBlock.HALF), "Stairs half mismatch");

        // 3. Support-dependent wall torch survived Pass 2 with exact facing
        BlockPos torchPos = transformedWorldPos(dstOrigin, 3, 1, 2, 5, 5, mirror, rot);
        BlockState expectedTorch = Blocks.WALL_TORCH.defaultBlockState()
                .setValue(WallTorchBlock.FACING, Direction.EAST)
                .mirror(WorldSchematicEngine.toMcMirror(mirror))
                .rotate(WorldSchematicEngine.toMcRotation(rot));
        BlockState actualTorch = level.getBlockState(torchPos);
        assertEq(helper, Blocks.WALL_TORCH, actualTorch.getBlock(), "Wall torch missing (popped off?) at " + torchPos);
        assertEq(helper, expectedTorch.getValue(WallTorchBlock.FACING), actualTorch.getValue(WallTorchBlock.FACING), "Wall torch facing mismatch");

        // 4. Redstone wire survived Pass 2
        BlockPos redstonePos = transformedWorldPos(dstOrigin, 2, 2, 2, 5, 5, mirror, rot);
        assertEq(helper, Blocks.REDSTONE_WIRE, level.getBlockState(redstonePos).getBlock(), "Redstone wire missing at " + redstonePos);

        // 5. Chest contents + enchantments + custom name
        BlockPos chestPos = transformedWorldPos(dstOrigin, 1, 1, 3, 5, 5, mirror, rot);
        verifyChestContents(helper, level, chestPos, expectedDiamonds, expectedSwordName);

        // 6. ArmorStand position, equipment, custom name, and transformed yaw
        SchematicTransform.DoubleVec3 expRel = SchematicTransform.transformEntityPos(3.5, 1.0, 1.5, 5, 5, mirror, rot);
        AABB box = new AABB(dstOrigin.getX(), dstOrigin.getY(), dstOrigin.getZ(),
                dstOrigin.getX() + 5, dstOrigin.getY() + 4, dstOrigin.getZ() + 5);
        List<ArmorStand> stands = level.getEntitiesOfClass(ArmorStand.class, box);
        assertEq(helper, 1, stands.size(), "Expected exactly 1 ArmorStand in placed box");
        ArmorStand stand = stands.get(0);
        double distSq = stand.distanceToSqr(dstOrigin.getX() + expRel.x(), dstOrigin.getY() + expRel.y(), dstOrigin.getZ() + expRel.z());
        assertTrue(helper, distSq < 0.25, "ArmorStand position mismatch, distSq=" + distSq);
        assertEq(helper, Items.GOLDEN_HELMET, stand.getItemBySlot(EquipmentSlot.HEAD).getItem(),
                "ArmorStand golden helmet missing");
        assertTrue(helper, stand.getCustomName() != null && expectedStandName.equals(stand.getCustomName().getString()),
                "ArmorStand custom name mismatch: " + stand.getCustomName());
        float yawDiff = Math.abs(Mth.degreesDifference(stand.getYRot(), expectedYaw));
        assertTrue(helper, yawDiff < 1.5f, "ArmorStand yaw mismatch: actual=" + stand.getYRot() + " expected=" + expectedYaw);
    }

    private static void verifyChestContents(
            GameTestHelper helper, ServerLevel level, BlockPos chestPos, int expectedDiamonds, String expectedSwordName
    ) {
        assertEq(helper, Blocks.CHEST, level.getBlockState(chestPos).getBlock(), "Chest block missing at " + chestPos);
        ChestBlockEntity chest = (ChestBlockEntity) level.getBlockEntity(chestPos);
        assertTrue(helper, chest != null, "Chest BlockEntity null at " + chestPos);

        ItemStack slot0 = chest.getItem(0);
        assertEq(helper, Items.DIAMOND, slot0.getItem(), "Slot 0 must be diamond");
        assertEq(helper, expectedDiamonds, slot0.getCount(), "Slot 0 diamond count mismatch");

        ItemStack slot1 = chest.getItem(1);
        assertEq(helper, Items.DIAMOND_SWORD, slot1.getItem(), "Slot 1 must be diamond_sword");
        Holder<Enchantment> sharpness = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SHARPNESS);
        int lvl = EnchantmentHelper.getItemEnchantmentLevel(sharpness, slot1);
        assertEq(helper, 5, lvl, "Diamond sword must have Sharpness V (got " + lvl + ")");
        assertEq(helper, expectedSwordName, slot1.getHoverName().getString(), "Diamond sword custom name mismatch");

        ItemStack slot2 = chest.getItem(2);
        assertEq(helper, Items.EMERALD, slot2.getItem(), "Slot 2 must be emerald");
        assertEq(helper, 16, slot2.getCount(), "Slot 2 emerald count mismatch");
    }

    private static void prepareTargetTerrain(ServerLevel level, BlockPos origin, boolean placeProtectedBedrock) {
        for (int x = 0; x < 5; x++) {
            for (int z = 0; z < 5; z++) {
                level.setBlock(origin.offset(x, 0, z), Blocks.DIRT.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
        }
        level.setBlock(origin.offset(2, 1, 2), Blocks.GLASS.defaultBlockState(), Block.UPDATE_CLIENTS);
        if (placeProtectedBedrock) {
            level.setBlock(origin, Blocks.BEDROCK.defaultBlockState(), Block.UPDATE_CLIENTS);
        }
    }

    private static BlockPos transformedWorldPos(
            BlockPos dstOrigin, int rx, int ry, int rz, int sizeX, int sizeZ, MirrorMode mirror, RotationStep rot
    ) {
        SchematicTransform.IntVec3 t = SchematicTransform.transformBlock(rx, ry, rz, sizeX, sizeZ, mirror, rot);
        return dstOrigin.offset(t.x(), t.y(), t.z());
    }

    private static void clearBox(ServerLevel level, BlockPos origin, int sx, int sy, int sz) {
        WorldSchematicEngine.discardNonPlayerEntitiesInBox(level, origin, sx, sy, sz);
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    BlockPos p = origin.offset(x, y, z);
                    WorldSchematicEngine.clearBlockEntitySafely(level, p);
                    level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            }
        }
    }

    private static void ensureBoxChunksLoaded(ServerLevel level, BlockPos origin, int sx, int sz) {
        int minCx = origin.getX() >> 4;
        int maxCx = (origin.getX() + sx) >> 4;
        int minCz = origin.getZ() >> 4;
        int maxCz = (origin.getZ() + sz) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                level.getChunk(cx, cz);
            }
        }
    }

    private static KybServerManager requireManager(GameTestHelper helper) {
        KybServerManager mgr = KybServerManager.get();
        if (mgr == null) {
            helper.fail("KybServerManager.get() is null — server startup hook did not initialize");
            throw new IllegalStateException("KybServerManager not initialized");
        }
        return mgr;
    }

    private static void assertTrue(GameTestHelper helper, boolean cond, String msg) {
        if (!cond) {
            helper.fail(msg);
        }
    }

    private static void assertEq(GameTestHelper helper, Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            helper.fail(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void copyDirectory(Path src, Path dst) throws IOException {
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : walk.toList()) {
                Path target = dst.resolve(src.relativize(p));
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
