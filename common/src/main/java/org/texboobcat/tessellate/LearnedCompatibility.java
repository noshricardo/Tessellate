package org.texboobcat.tessellate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.GsonBuilder;
import com.mojang.logging.LogUtils;
import dev.architectury.platform.Platform;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportDetail;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.texboobcat.tessellate.region.CompatibilityTicks;
import org.texboobcat.tessellate.region.MainThreadTypes;

import javax.annotation.Nullable;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Durable main-thread rules learned from entity and block-entity worker chunk misses.
 */
public final class LearnedCompatibility {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long CONCURRENT_WINDOW_NANOS = 5_000_000_000L;
    private static final long LOADED_FROM_DISK = Long.MIN_VALUE;

    private final Path directory;
    private final Path rulesFile;
    private final Object writeLock = new Object();
    private final Map<String, Long> firstMissNanos = new ConcurrentHashMap<>();
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    LearnedCompatibility(Path directory) {
        this.directory = directory;
        this.rulesFile = directory.resolve("learned-compat.json");
    }

    public static boolean handleChunkMiss(Kind kind, String typeId, int chunkX, int chunkZ,
                                          Object status) {
        if (!Config.mainThreadOnChunkMiss) {
            return false;
        }
        return Holder.INSTANCE.handleMiss(kind, typeId, chunkX, chunkZ, status);
    }

    public static void loadAndRegister() {
        Holder.INSTANCE.loadAndRegisterRules();
    }

    public static void clearRuntimeRules() {
        Holder.INSTANCE.clearRuntimeRulesInternal();
    }

    Decision decideMiss(Kind kind, String typeId, long nowNanos) {
        String key = key(kind, typeId);
        Long first = this.firstMissNanos.putIfAbsent(key, nowNanos);
        if (first == null) {
            return Decision.NEW;
        }
        if (first == LOADED_FROM_DISK) {
            return Decision.REPEAT;
        }
        return nowNanos - first < CONCURRENT_WINDOW_NANOS
                ? Decision.CONCURRENT : Decision.REPEAT;
    }

    private boolean handleMiss(Kind kind, String typeId, int chunkX, int chunkZ, Object status) {
        Decision decision = decideMiss(kind, typeId, System.nanoTime());
        if (decision == Decision.REPEAT) {
            return false;
        }
        if (decision == Decision.CONCURRENT) {
            return true;
        }

        registerLearnedType(kind, typeId);
        String subject = kind == Kind.ENTITY ? "entity " : "block entity ";
        String reason = "marked " + subject + typeId
                + " as main-thread only after a region worker needed chunk [" + chunkX + ", "
                + chunkZ + "] at status " + status + ", which was not loaded. The current tick was skipped.";
        Throwable trace = new Throwable(reason);
        Throwable failure = kind == Kind.ENTITY
                ? CompatibilityTicks.entityTickFailure(typeId, trace)
                : CompatibilityTicks.blockEntityTickFailure(typeId, trace);
        CompatibilityReporter.Report report = CompatibilityReporter.report("region-ticking",
                "main-thread-pin", reason, failure, "unloaded_chunk");
        String reportPath = writeReport(report, reason, failure, kind, typeId);
        Entry entry = new Entry(kind, typeId,
                report == null ? null : report.suspect().modId(),
                report == null ? null : report.suspect().modVersion(), chunkX, chunkZ,
                String.valueOf(status), Instant.now().toString(), reportPath);
        try {
            storeEntry(entry);
        } catch (IOException writeFailure) {
            LOGGER.warn("tessellate: could not save learned compatibility rule for {} {}",
                    kind.name().toLowerCase(), typeId, writeFailure);
        }
        return true;
    }

    String writeReport(@Nullable CompatibilityReporter.Report report, String reason,
                       Throwable failure, Kind kind, String typeId) {
        String reportName = kind.name().toLowerCase() + "-"
                + typeId.replace(':', '-').replace('/', '-') + "-"
                + (report == null ? Long.toUnsignedString(System.nanoTime()) : report.eventId())
                + ".md";
        Path reportsDirectory = this.directory.resolve("compat-reports");
        Path reportFile = reportsDirectory.resolve(reportName);
        String issue = report == null
                ? "### Tessellate compatibility report\n\n" + reason + "\n"
                : CompatibilityReporter.issueReport(report, reason);
        String trace = CrashReport.forThrowable(failure, "Compatibility Tick Failure").getExceptionMessage();
        String contents = issue + "\n### Full stack trace\n\n```text\n"
                + trace + "```\n";
        try {
            writeAtomically(reportFile, contents);
            return this.directory.relativize(reportFile).toString().replace('\\', '/');
        } catch (IOException writeFailure) {
            LOGGER.warn("tessellate: could not write local compatibility report for {}",
                    typeId, writeFailure);
            return null;
        }
    }

    void storeEntry(Entry entry) throws IOException {
        this.entries.put(key(entry.kind(), entry.typeId()), entry);
        synchronized (this.writeLock) {
            JsonObject root = new JsonObject();
            JsonArray savedEntries = new JsonArray();
            this.entries.values().stream()
                    .sorted(Comparator.comparing((Entry value) -> value.kind().name())
                            .thenComparing(Entry::typeId))
                    .forEach(value -> savedEntries.add(toJson(value)));
            root.add("entries", savedEntries);
            writeAtomically(this.rulesFile,
                    new GsonBuilder().setPrettyPrinting().create().toJson(root) + "\n");
        }
    }

    void loadAndRegisterRules() {
        clearRuntimeRulesInternal();
        if (!Config.mainThreadOnChunkMiss || !Files.isRegularFile(this.rulesFile)) {
            return;
        }
        try {
            JsonElement parsed = JsonParser.parseString(Files.readString(this.rulesFile));
            if (!parsed.isJsonObject()) {
                throw new IllegalStateException("learned compatibility root must be an object");
            }
            JsonArray savedEntries = parsed.getAsJsonObject().getAsJsonArray("entries");
            if (savedEntries == null) {
                return;
            }
            registerRules(savedEntries);
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("tessellate: could not load learned compatibility rules from {}",
                    this.rulesFile, failure);
        }
    }

    void registerRules(JsonArray entries) {
        for (JsonElement element : entries) {
            if (!element.isJsonObject()) {
                continue;
            }
            Entry entry = fromJson(element.getAsJsonObject());
            if (entry == null) {
                continue;
            }
            String key = key(entry.kind(), entry.typeId());
            this.entries.put(key, entry);
            this.firstMissNanos.put(key, LOADED_FROM_DISK);
            registerLearnedType(entry.kind(), entry.typeId());
        }
    }

    private void clearRuntimeRulesInternal() {
        this.firstMissNanos.clear();
        this.entries.clear();
        MainThreadTypes.clearLearned();
    }

    @Nullable
    Entry entry(Kind kind, String typeId) {
        return this.entries.get(key(kind, typeId));
    }

    private static void registerLearnedType(Kind kind, String typeId) {
        ResourceLocation id = ResourceLocation.tryParse(typeId);
        if (id == null) {
            return;
        }
        if (kind == Kind.ENTITY) {
            BuiltInRegistries.ENTITY_TYPE.getOptional(id)
                    .ifPresent(MainThreadTypes::registerLearnedEntity);
        } else {
            BuiltInRegistries.BLOCK_ENTITY_TYPE.getOptional(id)
                    .ifPresent(MainThreadTypes::registerLearnedBlockEntity);
        }
    }

    private static JsonObject toJson(Entry entry) {
        JsonObject json = new JsonObject();
        json.addProperty("kind", entry.kind().name().toLowerCase());
        json.addProperty("type_id", entry.typeId());
        addNullable(json, "suspected_mod_id", entry.suspectedModId());
        addNullable(json, "suspected_mod_version", entry.suspectedModVersion());
        json.addProperty("chunk_x", entry.chunkX());
        json.addProperty("chunk_z", entry.chunkZ());
        json.addProperty("status", entry.status());
        json.addProperty("first_seen", entry.firstSeen());
        addNullable(json, "report_file", entry.reportFile());
        return json;
    }

    @Nullable
    private static Entry fromJson(JsonObject json) {
        try {
            Kind kind = Kind.valueOf(json.get("kind").getAsString().toUpperCase());
            String typeId = json.get("type_id").getAsString();
            if (ResourceLocation.tryParse(typeId) == null) {
                return null;
            }
            return new Entry(kind, typeId, nullableString(json, "suspected_mod_id"),
                    nullableString(json, "suspected_mod_version"), json.get("chunk_x").getAsInt(),
                    json.get("chunk_z").getAsInt(), json.get("status").getAsString(),
                    json.get("first_seen").getAsString(), nullableString(json, "report_file"));
        } catch (RuntimeException invalidEntry) {
            return null;
        }
    }

    private static void addNullable(JsonObject json, String key, @Nullable String value) {
        if (value == null) {
            json.add(key, null);
        } else {
            json.addProperty(key, value);
        }
    }

    @Nullable
    private static String nullableString(JsonObject json, String key) {
        JsonElement element = json.get(key);
        return element == null || element.isJsonNull() ? null : element.getAsString();
    }

    private static String key(Kind kind, String typeId) {
        return kind.name() + ':' + typeId;
    }

    private static void writeAtomically(Path target, String contents) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(temporary, contents, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public enum Kind {
        ENTITY,
        BLOCK_ENTITY
    }

    enum Decision {
        NEW,
        CONCURRENT,
        REPEAT
    }

    record Entry(Kind kind, String typeId, @Nullable String suspectedModId,
                 @Nullable String suspectedModVersion, int chunkX, int chunkZ, String status,
                 String firstSeen, @Nullable String reportFile) {
    }

    private static final class Holder {

        private static final LearnedCompatibility INSTANCE = new LearnedCompatibility(
                Platform.getConfigFolder().resolve("tessellate"));
    }
}
