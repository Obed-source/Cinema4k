package io.github.obedsource.cinema4k.video;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import org.bukkit.plugin.Plugin;

import io.github.obedsource.cinema4k.room.Room;
import io.github.obedsource.cinema4k.room.WallValidator;

/**
 * Runs video jobs in the background: download with yt-dlp, then decode and dither with
 * {@link VideoPipeline}. One job runs at a time, so a busy server is not flooded with ffmpeg processes.
 */
public final class VideoService {

    public enum Status { PROCESSING, READY, FAILED }

    /** Outcome reported back to the owner. {@code reason} is set only on failure. */
    public record Job(Status status, String reason) {
    }

    private final Plugin plugin;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Cinema4k-Video");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    public VideoService(Plugin plugin) {
        this.plugin = plugin;
    }

    public Job status(String roomId) {
        return jobs.get(roomId);
    }

    /** Folder where a room's processed video lives. */
    public Path outputDir(String roomId) {
        return plugin.getDataFolder().toPath().resolve("videos").resolve(roomId);
    }

    /** Queues a job. {@code onDone} runs on the video thread when the job ends. */
    public void submit(Room room, String url, Consumer<Job> onDone) {
        jobs.put(room.id(), new Job(Status.PROCESSING, null));
        executor.submit(() -> {
            Job result;
            try {
                result = run(room, url);
            } catch (Exception e) {
                plugin.getLogger().warning("Video job for room " + room.id() + " failed: " + e);
                result = new Job(Status.FAILED, e.getMessage() == null ? e.toString() : e.getMessage());
            }
            jobs.put(room.id(), result);
            onDone.accept(result);
        });
    }

    private Job run(Room room, String url) throws IOException, InterruptedException {
        var config = plugin.getConfig();
        if (!config.getBoolean("video.source.youtube", true)) {
            return new Job(Status.FAILED, "YouTube source is disabled in config.");
        }

        WallValidator.Result wall = WallValidator.validate(room.corner1(), room.corner2(),
                1, 1, 1, 1, Integer.MAX_VALUE, Integer.MAX_VALUE, false);
        if (!wall.valid()) {
            return new Job(Status.FAILED, "The room's screen is no longer valid.");
        }

        Path out = outputDir(room.id());
        deleteTree(out.toFile());
        Path work = out.resolve("work");

        // A small wall does not need a 1080p source: decoding 1080p costs several times more than 480p.
        int sourceHeight = sourceHeightFor(wall.height() * WallValidator.MAP_PIXELS,
                config.getInt("video.max-source-height", 1080));
        Path source = YoutubeDownloader.download(
                config.getString("video.ytdlp-path", "yt-dlp"),
                url,
                sourceHeight,
                work);

        var options = new VideoPipeline.Options(
                config.getString("video.ffmpeg-path", "ffmpeg"),
                wall.width() * WallValidator.MAP_PIXELS,
                wall.height() * WallValidator.MAP_PIXELS,
                config.getInt("video.fps", 20),
                config.getInt("audio.segment-seconds", 5),
                "crop".equalsIgnoreCase(config.getString("video.fit-mode", "letterbox")),
                config.getInt("video.storage.max-duration-minutes", 180) * 60,
                !"floyd".equalsIgnoreCase(config.getString("video.dither", "ordered")));

        // Keep the source file: frames are decoded from it when the room plays.
        Path kept = Files.move(source, out.resolve(source.getFileName()), StandardCopyOption.REPLACE_EXISTING);
        new VideoPipeline().prepare(kept, out, options);
        deleteTree(work.toFile());
        return new Job(Status.READY, null);
    }

    /**
     * The smallest standard source height that is at least the wall's pixel height, never above {@code cap}.
     * If the wall is taller than the cap allows, the cap is used.
     */
    static int sourceHeightFor(int wallPixelHeight, int cap) {
        for (int standard : new int[] {360, 480, 720, 1080}) {
            if (standard >= wallPixelHeight && standard <= cap) {
                return standard;
            }
        }
        return cap;
    }

    private static void deleteTree(File file) {
        if (!file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteTree(child);
            }
        }
        file.delete();
    }
}
