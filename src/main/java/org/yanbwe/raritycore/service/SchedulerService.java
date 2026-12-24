package org.yanbwe.raritycore.service;

import net.minecraft.server.MinecraftServer;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.network.DelayedSyncManager;

import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 调度器服务：只负责计时，所有注册表读取、同步刷新与自动计算都投递到服务端线程执行。
 */
public class SchedulerService {
    private ScheduledExecutorService syncScheduler;
    private final ServiceFactory serviceFactory;
    private final AtomicLong schedulerGeneration = new AtomicLong(0L);
    private final AtomicBoolean tickPosted = new AtomicBoolean(false);

    public SchedulerService(ServiceFactory serviceFactory) {
        this.serviceFactory = serviceFactory;
    }

    public void startScheduledTasks() {
        stopScheduledTasks();
        long generation = schedulerGeneration.incrementAndGet();
        tickPosted.set(false);
        syncScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "RarityCore-Incremental-Sync");
            thread.setDaemon(true);
            return thread;
        });

        syncScheduler.schedule(() -> postToServer(generation, () -> {
            try {
                serviceFactory.getCompatibilityChecker().notifyPlayersOfCompatibilityIssue();
            } catch (Exception e) {
                RarityCore.LOGGER.debug("Failed to send compatibility notification", e);
            }
        }), 5L, TimeUnit.SECONDS);

        syncScheduler.schedule(() -> postToServer(generation, () -> {
            try {
                checkAndStartAutoCalculation();
            } catch (Exception e) {
                RarityCore.LOGGER.error("Failed to start auto rarity calculation", e);
            }
        }), 5L, TimeUnit.SECONDS);

        // Fallback drain: registry commits flush immediately, this catches any leftover batch.
        syncScheduler.scheduleAtFixedRate(() -> {
            if (serviceFactory.getSyncBatchManager().getPendingOperationCount() > 0) {
                postToServer(generation, () -> {
                    if (serviceFactory.getSyncBatchManager().getPendingOperationCount() > 0) {
                        DelayedSyncManager.flushPendingOperations();
                    }
                });
            }
        }, 0L, 2000L, TimeUnit.MILLISECONDS);

        syncScheduler.scheduleWithFixedDelay(() -> {
            var calculator = serviceFactory.getAutoRarityCalculator();
            if (!calculator.isCalculating()) {
                return;
            }
            if (!tickPosted.compareAndSet(false, true)) {
                return;
            }
            boolean posted = postToServer(generation, () -> {
                try {
                    if (calculator.isCalculating()) {
                        calculator.tick();
                    }
                } catch (Exception e) {
                    RarityCore.LOGGER.error("Error occurred during auto rarity calculation tick", e);
                } finally {
                    if (generation == schedulerGeneration.get()) {
                        tickPosted.set(false);
                    }
                }
            });
            if (!posted && generation == schedulerGeneration.get()) {
                tickPosted.set(false);
            }
        }, 100L, 100L, TimeUnit.MILLISECONDS);
    }

    /** Schedules work onto the current server thread only if this scheduler generation is live. */
    private boolean postToServer(long generation, Runnable action) {
        if (generation != schedulerGeneration.get()) {
            return false;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) {
            return false;
        }
        try {
            server.execute(() -> {
                if (generation != schedulerGeneration.get()) {
                    return;
                }
                if (ServerLifecycleHooks.getCurrentServer() != server) {
                    return;
                }
                try {
                    action.run();
                } catch (Exception e) {
                    RarityCore.LOGGER.error("Scheduled rarity server task failed", e);
                }
            });
            return true;
        } catch (RejectedExecutionException e) {
            RarityCore.LOGGER.debug("Server executor rejected scheduled rarity task (stopping)");
            return false;
        }
    }

    /** Cancels timers without blocking the server thread. */
    public void stopScheduledTasks() {
        schedulerGeneration.incrementAndGet();
        tickPosted.set(false);
        ScheduledExecutorService executor = syncScheduler;
        syncScheduler = null;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private void checkAndStartAutoCalculation() {
        java.nio.file.Path autoRarityFile = serviceFactory.getAutoRarityConfigManager().getAutoRarityFilePath();
        if (!java.nio.file.Files.exists(autoRarityFile)) {
            serviceFactory.getAutoRarityCalculator().startAutoCalculation();
        } else {
            RarityCore.LOGGER.debug("自动稀有度配置已存在,跳过计算: {}", autoRarityFile);
        }
    }
}
