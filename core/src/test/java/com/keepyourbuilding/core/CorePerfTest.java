package com.keepyourbuilding.core;

import com.keepyourbuilding.core.io.SchematicCodec;
import com.keepyourbuilding.core.model.BlockStateEntry;
import com.keepyourbuilding.core.model.SchematicData;
import com.keepyourbuilding.core.storage.SchematicRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CorePerfTest {

    @Test
    void benchmarkMaxScaleArchiveAndRepository(@TempDir Path tempDir) throws IOException {
        int sx = 128, sy = 256, sz = 128; // 4,194,304 voxels (max default building size)
        List<BlockStateEntry> palette = new ArrayList<>();
        palette.add(BlockStateEntry.air());
        palette.add(new BlockStateEntry("minecraft:stone_bricks", Map.of()));
        palette.add(new BlockStateEntry("minecraft:oak_planks", Map.of()));
        palette.add(new BlockStateEntry("minecraft:glass", Map.of()));
        palette.add(new BlockStateEntry("minecraft:oak_stairs", Map.of("facing", "north", "half", "bottom")));

        int vol = sx * sy * sz;
        int[] indices = new int[vol];
        // Realistic hollow castle shell (~15% non-air blocks)
        for (int y = 0; y < 80; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    if (y == 0 || y == 79 || x == 0 || x == sx - 1 || z == 0 || z == sz - 1 || (y % 16 == 0)) {
                        int idx = (y * sz + z) * sx + x;
                        indices[idx] = 1 + ((x + y + z) % 4);
                    }
                }
            }
        }

        // Warmup
        SchematicData warm = new SchematicData(3955, "1.21.1", 32, 32, 32, palette, new int[32 * 32 * 32], List.of(), List.of());
        SchematicCodec.decode(SchematicCodec.encode(warm));

        long t0 = System.nanoTime();
        SchematicData data = new SchematicData(3955, "1.21.1", sx, sy, sz, palette, indices, List.of(), List.of());
        int nonAir1 = data.nonAirBlockCount();
        int nonAir2 = data.nonAirBlockCount();
        long tConstruct = System.nanoTime() - t0;
        assertEquals(nonAir1, nonAir2);

        long t1 = System.nanoTime();
        byte[] encoded = SchematicCodec.encode(data);
        long tEncode = System.nanoTime() - t1;

        long t2 = System.nanoTime();
        byte[] preview = SchematicCodec.encodePreviewOnly(data);
        long tPreview = System.nanoTime() - t2;

        long t3 = System.nanoTime();
        SchematicData decoded = SchematicCodec.decode(encoded);
        long tDecode = System.nanoTime() - t3;
        assertEquals(vol, decoded.volume());

        SchematicRepository repo = new SchematicRepository(tempDir.resolve("repo"));
        SchematicRepository.SaveResult saved = repo.saveNewSchematic("Castle", "u1", "Alice", warm);
        long t4 = System.nanoTime();
        for (int i = 0; i < 500; i++) {
            assertTrue(repo.verifyCredential(
                    saved.metadata().id, saved.credential().token, saved.credential().signature, true).valid());
        }
        long tVerify500 = System.nanoTime() - t4;

        System.out.printf(
                "[KYB-PERF] 128x256x128 (4.19M voxels): construct+nonAir=%.1fms | encode=%.1fms (%d KB) | preview=%.1fms (%d KB) | decode=%.1fms | verifyx500=%.1fms%n",
                tConstruct / 1e6,
                tEncode / 1e6, encoded.length / 1024,
                tPreview / 1e6, preview.length / 1024,
                tDecode / 1e6,
                tVerify500 / 1e6
        );
    }
}
