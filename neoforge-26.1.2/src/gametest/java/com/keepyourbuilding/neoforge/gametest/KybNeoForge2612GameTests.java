package com.keepyourbuilding.neoforge.gametest;

import com.keepyourbuilding.gametest.KybGameTestSuite;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.function.Consumer;

@Mod("keepyourbuilding_gametest")
public final class KybNeoForge2612GameTests {
    public static final DeferredRegister<Consumer<GameTestHelper>> TEST_FUNCTIONS =
            DeferredRegister.create(Registries.TEST_FUNCTION, "keepyourbuilding_gametest");

    static {
        TEST_FUNCTIONS.register("full_lifecycle_and_anti_dupe_undo",
                () -> helper -> KybGameTestSuite.runFullLifecycleAndAntiDupeUndo(helper, "neoforge-26.1.2"));
        TEST_FUNCTIONS.register("unknown_modded_block_graceful_skip",
                () -> helper -> KybGameTestSuite.runUnknownModdedBlockTest(helper, "neoforge-26.1.2"));
        TEST_FUNCTIONS.register("migrate_from_fabric_1211",
                () -> helper -> KybGameTestSuite.runVerifyMigratedArchive(helper, "fabric-1.21.1", "neoforge-26.1.2"));
        TEST_FUNCTIONS.register("migrate_from_neoforge_1211",
                () -> helper -> KybGameTestSuite.runVerifyMigratedArchive(helper, "neoforge-1.21.1", "neoforge-26.1.2"));
        TEST_FUNCTIONS.register("export_migration_archive",
                () -> helper -> KybGameTestSuite.runExportMigrationArchive(helper, "neoforge-26.1.2"));
        TEST_FUNCTIONS.register("pack_on_save_overlap_and_revoke_unpack",
                () -> helper -> KybGameTestSuite.runPackOnSaveOverlapAndRevokeUnpack(helper, "neoforge-26.1.2"));
    }

    public KybNeoForge2612GameTests(IEventBus modEventBus) {
        TEST_FUNCTIONS.register(modEventBus);
    }
}
