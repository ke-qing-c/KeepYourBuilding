package com.keepyourbuilding.neoforge.gametest;

import com.keepyourbuilding.gametest.KybGameTestSuite;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@Mod("keepyourbuilding_gametest")
@GameTestHolder("keepyourbuilding_gametest")
@PrefixGameTestTemplate(false)
public final class KybNeoForge1211GameTests {

    @GameTest(template = "arena_16x8x16", templateNamespace = "keepyourbuilding_gametest", timeoutTicks = 200)
    public static void fullLifecycleAndAntiDupeUndo(GameTestHelper helper) {
        KybGameTestSuite.runFullLifecycleAndAntiDupeUndo(helper, "neoforge-1.21.1");
    }

    @GameTest(template = "arena_16x8x16", templateNamespace = "keepyourbuilding_gametest", timeoutTicks = 120)
    public static void unknownModdedBlockGracefulSkip(GameTestHelper helper) {
        KybGameTestSuite.runUnknownModdedBlockTest(helper, "neoforge-1.21.1");
    }

    @GameTest(template = "arena_16x8x16", templateNamespace = "keepyourbuilding_gametest", timeoutTicks = 200)
    public static void migrateFromFabric1211(GameTestHelper helper) {
        KybGameTestSuite.runVerifyMigratedArchive(helper, "fabric-1.21.1", "neoforge-1.21.1");
    }

    @GameTest(template = "arena_16x8x16", templateNamespace = "keepyourbuilding_gametest", timeoutTicks = 120)
    public static void exportMigrationArchive(GameTestHelper helper) {
        KybGameTestSuite.runExportMigrationArchive(helper, "neoforge-1.21.1");
    }

    @GameTest(template = "arena_16x8x16", templateNamespace = "keepyourbuilding_gametest", timeoutTicks = 200)
    public static void packOnSaveOverlapAndRevokeUnpack(GameTestHelper helper) {
        KybGameTestSuite.runPackOnSaveOverlapAndRevokeUnpack(helper, "neoforge-1.21.1");
    }
}
