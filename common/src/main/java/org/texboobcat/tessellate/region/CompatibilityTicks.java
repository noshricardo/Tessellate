package org.texboobcat.tessellate.region;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.texboobcat.tessellate.Config;
import org.texboobcat.tessellate.LearnedCompatibility;
import org.texboobcat.tessellate.api.TessellateApi;

import javax.annotation.Nullable;
import java.util.function.Consumer;

/** Internal routing for whole-tick compatibility fallbacks. */
public final class CompatibilityTicks {

    private static final Object ENTITY_TICK_LOCK = new Object();
    private static final ThreadLocal<TickContext> TICK_CONTEXT =
            ThreadLocal.withInitial(TickContext::new);
    private static volatile boolean remoteEntitySerialization;

    private CompatibilityTicks() {
    }

    public static void tickEntity(Entity entity, Consumer<Entity> consumer) {
        Runnable tick = () -> runEntityTick(() -> {
            boolean ownsContext = beginTick(entity.getType(), null);
            try {
                consumer.accept(entity);
            } catch (RuntimeException | Error failure) {
                if (RegionWorkers.isWorkerThread()) {
                    if (failure instanceof RuntimeException && currentTickMissedChunk()) {
                        return;
                    }
                    String entityTypeId = BuiltInRegistries.ENTITY_TYPE.getKey(
                        entity.getType()).toString();
                    throw entityTickFailure(entityTypeId, failure);
                }
                throw failure;
            } finally {
                endTick(ownsContext);
            }
        });
        if (!deferEntity(entity.getType(), tick)) {
            tick.run();
        }
    }

    public static RuntimeException entityTickFailure(String entityTypeId, Throwable failure) {
        return new TickFailure(entityTypeId, null, failure);
    }

    public static RuntimeException blockEntityTickFailure(String blockEntityTypeId,
                                                          Throwable failure) {
        return new TickFailure(null, blockEntityTypeId, failure);
    }

    @Nullable
    public static String failedEntityTypeId(@Nullable Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof TickFailure tickFailure) {
                return tickFailure.entityTypeId;
            }
        }
        return null;
    }

    @Nullable
    public static String failedBlockEntityTypeId(@Nullable Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof TickFailure tickFailure) {
                return tickFailure.blockEntityTypeId;
            }
        }
        return null;
    }

    public static void configureRemoteEntitySerialization(boolean enabled) {
        remoteEntitySerialization = enabled;
    }

    static void runEntityTick(Runnable tick) {
        if (!Config.serializeEntityTicks && !remoteEntitySerialization) {
            tick.run();
            return;
        }
        // A single lock is intentionally global because compatibility state may be shared by
        // unrelated entity types and regions.
        synchronized (ENTITY_TICK_LOCK) {
            tick.run();
        }
    }

    static boolean deferEntity(EntityType<?> type, Runnable tick) {
        if (!TessellateApi.requiresMainThreadEntityTick(type)
            || !RegionWorkers.isWorkerThread()) {
            return false;
        }
        DeferredMainThreadWork.deferGlobal(MainThreadBoundaries.Boundary.MOD_COMPATIBILITY, tick);
        return true;
    }

    public static boolean deferBlockEntity(BlockEntityType<?> type, Runnable tick) {
        if (!TessellateApi.requiresMainThreadBlockEntityTick(type)
            || !RegionWorkers.isWorkerThread()) {
            return false;
        }
        DeferredMainThreadWork.deferGlobal(MainThreadBoundaries.Boundary.MOD_COMPATIBILITY, tick);
        return true;
    }

    public static void tickBlockEntity(BlockEntityType<?> type, Runnable tick) {
        boolean ownsContext = beginTick(null, type);
        try {
            tick.run();
        } catch (RuntimeException | Error failure) {
            if (RegionWorkers.isWorkerThread()) {
                if (failure instanceof RuntimeException && currentTickMissedChunk()) {
                    return;
                }
                String blockEntityTypeId = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type)
                    .toString();
                throw blockEntityTickFailure(blockEntityTypeId, failure);
            }
            throw failure;
        } finally {
            endTick(ownsContext);
        }
    }

    public static boolean pinCurrentSubjectForUnavailableChunk(int chunkX, int chunkZ,
                                                               Object status) {
        if (!Config.mainThreadOnChunkMiss || !RegionWorkers.isWorkerThread()) {
            return false;
        }
        TickContext context = TICK_CONTEXT.get();
        if (!context.active) {
            return false;
        }
        if (context.missedChunk) {
            return true;
        }

        String typeId;
        LearnedCompatibility.Kind kind;
        if (context.entityType != null) {
            kind = LearnedCompatibility.Kind.ENTITY;
            typeId = BuiltInRegistries.ENTITY_TYPE.getKey(context.entityType).toString();
        } else if (context.blockEntityType != null) {
            kind = LearnedCompatibility.Kind.BLOCK_ENTITY;
            typeId = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(context.blockEntityType).toString();
        } else {
            return false;
        }

        if (!LearnedCompatibility.handleChunkMiss(kind, typeId, chunkX, chunkZ, status)) {
            return false;
        }
        context.missedChunk = true;
        RegionTracker.recordUnavailableChunk();
        return true;
    }

    private static boolean beginTick(@Nullable EntityType<?> entityType,
                                     @Nullable BlockEntityType<?> blockEntityType) {
        if (!Config.mainThreadOnChunkMiss || !RegionWorkers.isWorkerThread()) {
            return false;
        }
        TickContext context = TICK_CONTEXT.get();
        if (context.active) {
            return false;
        }
        context.entityType = entityType;
        context.blockEntityType = blockEntityType;
        context.missedChunk = false;
        context.active = true;
        return true;
    }

    private static void endTick(boolean ownsContext) {
        if (!ownsContext) {
            return;
        }
        TickContext context = TICK_CONTEXT.get();
        context.entityType = null;
        context.blockEntityType = null;
        context.missedChunk = false;
        context.active = false;
    }

    private static boolean currentTickMissedChunk() {
        return TICK_CONTEXT.get().active && TICK_CONTEXT.get().missedChunk;
    }

    private static final class TickContext {

        @Nullable private EntityType<?> entityType;
        @Nullable private BlockEntityType<?> blockEntityType;
        private boolean missedChunk;
        private boolean active;
    }

    private static final class TickFailure extends RuntimeException {

        @Nullable private final String entityTypeId;
        @Nullable private final String blockEntityTypeId;

        private TickFailure(@Nullable String entityTypeId, @Nullable String blockEntityTypeId,
                            Throwable cause) {
            super("tick failed for " + (entityTypeId == null ? blockEntityTypeId : entityTypeId),
                cause);
            this.entityTypeId = entityTypeId;
            this.blockEntityTypeId = blockEntityTypeId;
        }
    }
}
