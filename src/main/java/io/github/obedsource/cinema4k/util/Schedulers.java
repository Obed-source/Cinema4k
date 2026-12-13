package io.github.obedsource.cinema4k.util;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Runs player-bound work on the thread that owns the player.
 * On Folia this is the player's region thread; elsewhere it is the main thread.
 */
public final class Schedulers {

    private static final boolean FOLIA = detectFolia();

    private Schedulers() {
    }

    private static boolean detectFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    public static boolean isFolia() {
        return FOLIA;
    }

    /** Runs a task once after the given delay, on the global/main thread. */
    public static void runLater(Plugin plugin, long millis, Runnable task) {
        long ticks = Math.max(1L, millis / 50L);
        if (FOLIA) {
            Bukkit.getGlobalRegionScheduler().runDelayed(plugin, t -> task.run(), ticks);
        } else {
            Bukkit.getScheduler().runTaskLater(plugin, task, ticks);
        }
    }

    /**
     * Runs the supplier on the player's owning thread and completes the returned future with its result.
     * If the player went offline before it could run, the future completes exceptionally.
     */
    public static <T> CompletableFuture<T> onPlayer(Plugin plugin, Player player, Supplier<T> work) {
        CompletableFuture<T> future = new CompletableFuture<>();
        Runnable body = () -> {
            try {
                future.complete(work.get());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        };
        if (FOLIA) {
            boolean scheduled = player.getScheduler().run(plugin, task -> body.run(), () ->
                    future.completeExceptionally(new IllegalStateException("Player went offline")))
                    != null;
            if (!scheduled) {
                future.completeExceptionally(new IllegalStateException("Could not schedule on player thread"));
            }
        } else {
            Bukkit.getScheduler().runTask(plugin, body);
        }
        return future;
    }
}
