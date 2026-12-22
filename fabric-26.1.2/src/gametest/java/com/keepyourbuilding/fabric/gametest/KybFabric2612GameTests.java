package com.keepyourbuilding.fabric.gametest;

import com.keepyourbuilding.gametest.KybGameTestSuite;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

public final class KybFabric2612GameTests {

    @GameTest(structure = KybGameTestSuite.ARENA_STRUCTURE, maxTicks = 200)
    public void fullLifecycleAndAntiDupeUndo(GameTestHelper helper) {
        KybGameTestSuite.runFullLifecycleAndAntiDupeUndo(helper, "fabric-26.1.2");
    }

    @GameTest(structure = KybGameTestSuite.ARENA_STRUCTURE, maxTicks = 120)
    public void unknownModdedBlockGracefulSkip(GameTestHelper helper) {
        KybGameTestSuite.runUnknownModdedBlockTest(helper, "fabric-26.1.2");
    }

    @GameTest(structure = KybGameTestSuite.ARENA_STRUCTURE, maxTicks = 200)
    public void migrateFromFabric1211(GameTestHelper helper) {
        KybGameTestSuite.runVerifyMigratedArchive(helper, "fabric-1.21.1", "fabric-26.1.2");
    }

    @GameTest(structure = KybGameTestSuite.ARENA_STRUCTURE, maxTicks = 200)
    public void migrateFromNeoForge1211(GameTestHelper helper) {
        KybGameTestSuite.runVerifyMigratedArchive(helper, "neoforge-1.21.1", "fabric-26.1.2");
    }

    @GameTest(structure = KybGameTestSuite.ARENA_STRUCTURE, maxTicks = 200)
    public void migrateFromNeoForge2612(GameTestHelper helper) {
        KybGameTestSuite.runVerifyMigratedArchive(helper, "neoforge-26.1.2", "fabric-26.1.2");
    }

    @GameTest(structure = KybGameTestSuite.ARENA_STRUCTURE, maxTicks = 200)
    public void packOnSaveOverlapAndRevokeUnpack(GameTestHelper helper) {
        KybGameTestSuite.runPackOnSaveOverlapAndRevokeUnpack(helper, "fabric-26.1.2");
    }
}
