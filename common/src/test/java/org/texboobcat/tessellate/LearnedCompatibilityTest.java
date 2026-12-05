package org.texboobcat.tessellate;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.texboobcat.tessellate.api.TessellateApi;
import org.texboobcat.tessellate.api.TessellateApiInternal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LearnedCompatibilityTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void restoreDefaults() {
        Config.reset();
        TessellateApiInternal.clearLearnedMainThreadTypes();
    }

    @Test
    void classifiesFirstConcurrentAndRepeatedMisses() {
        LearnedCompatibility learned = new LearnedCompatibility(Path.of("unused"));

        assertEquals(LearnedCompatibility.Decision.NEW,
                learned.decideMiss(LearnedCompatibility.Kind.ENTITY, "example:critter", 100));
        assertEquals(LearnedCompatibility.Decision.CONCURRENT,
                learned.decideMiss(LearnedCompatibility.Kind.ENTITY, "example:critter", 200));
        assertEquals(LearnedCompatibility.Decision.REPEAT,
                learned.decideMiss(LearnedCompatibility.Kind.ENTITY, "example:critter",
                        5_000_000_101L));
    }

    @Test
    void persistsReportAndReloadsRulesAsRepeatMisses(@TempDir Path root) throws Exception {
        Path directory = root.resolve("tessellate");
        LearnedCompatibility learned = new LearnedCompatibility(directory);
        CompatibilityReporter.Report report = new CompatibilityReporter.Report(
                "event", "1.2.10", "1.21.1", "fabric", "region-ticking", "main-thread-pin",
                "unloaded_chunk", "java.lang.IllegalStateException", "minecraft:pig", null,
                new CompatibilityReporter.Suspect("example", "2.0", "example.Mod.tick(Mod.java:4)"),
                List.of(new CompatibilityReporter.InstalledMod("example", "2.0")));
        String reportPath = learned.writeReport(report, "chunk miss", new IllegalStateException(
                "full trace marker"), LearnedCompatibility.Kind.ENTITY, "minecraft:pig");
        LearnedCompatibility.Entry entry = new LearnedCompatibility.Entry(
                LearnedCompatibility.Kind.ENTITY, "minecraft:pig", "example", "2.0", 25, -52,
                "full", "2026-12-05T14:56:00Z", reportPath);
        learned.storeEntry(entry);

        Config.configureMainThreadOnChunkMiss(true);
        LearnedCompatibility reloaded = new LearnedCompatibility(directory);
        reloaded.loadAndRegisterRules();

        assertEquals(entry, reloaded.entry(LearnedCompatibility.Kind.ENTITY, "minecraft:pig"));
        assertEquals(LearnedCompatibility.Decision.REPEAT,
                reloaded.decideMiss(LearnedCompatibility.Kind.ENTITY, "minecraft:pig", 1));
        assertTrue(TessellateApi.requiresMainThreadEntityTick(
                BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("minecraft:pig"))));
        String savedReport = Files.readString(directory.resolve(reportPath));
        assertTrue(savedReport.contains("compatibility type as main-thread only"));
        assertTrue(savedReport.contains("full trace marker"));
        assertTrue(savedReport.contains("example.Mod.tick(Mod.java:4)"));

        Config.configureMainThreadOnChunkMiss(false);
        assertFalse(TessellateApi.requiresMainThreadEntityTick(
                BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("minecraft:pig"))));
        assertTrue(Files.readString(directory.resolve("learned-compat.json"))
                .contains("minecraft:pig"));
    }
}
