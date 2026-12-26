package com.keepyourbuilding.fabric.gametest;

import com.keepyourbuilding.gametest.KybGameTestSuite;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

public final class KybFabric1211GameTests implements FabricGameTest {

    @GameTest(template = KybGameTestSuite.ARENA_STRUCTURE, timeoutTicks = 200)
    public void fullLifecycleAndAntiDupeUndo(GameTestHelper helper) {
        KybGameTestSuite.runFullLifecycleAndAntiDupeUndo(helper, "fabric-1.21.1");
    }

    @GameTest(template = KybGameTestSuite.ARENA_STRUCTURE, timeoutTicks = 120)
    public void unknownModdedBlockGracefulSkip(GameTestHelper helper) {
        KybGameTestSuite.runUnknownModdedBlockTest(helper, "fabric-1.21.1");
    }

    @GameTest(template = KybGameTestSuite.ARENA_STRUCTURE, timeoutTicks = 120)
    public void exportMigrationArchive(GameTestHelper helper) {
        KybGameTestSuite.runExportMigrationArchive(helper, "fabric-1.21.1");
    }

    @GameTest(template = KybGameTestSuite.ARENA_STRUCTURE, timeoutTicks = 260)
    public void packOnSaveOverlapAndRevokeUnpack(GameTestHelper helper) {
        KybGameTestSuite.runPackOnSaveOverlapAndRevokeUnpack(helper, "fabric-1.21.1");
    }
}
