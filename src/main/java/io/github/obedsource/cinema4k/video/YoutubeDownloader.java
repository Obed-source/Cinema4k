package io.github.obedsource.cinema4k.video;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Downloads one YouTube video with yt-dlp. Only YouTube hosts are accepted, and playlists are never
 * downloaded (the room plays one video per showtime). The process is started with an argument array,
 * never through a shell, so the URL cannot inject commands.
 */
public final class YoutubeDownloader {

    private static final Set<String> HOSTS = Set.of("youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be");

    private YoutubeDownloader() {
    }

    public static boolean isAllowed(String url) {
        if (url == null) {
            return false;
        }
        try {
            URI uri = new URI(url.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            return ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                    && host != null && HOSTS.contains(host.toLowerCase(Locale.ROOT));
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /**
     * @param ytDlp     path to the yt-dlp executable
     * @param maxHeight highest vertical resolution to request
     * @return the downloaded file, named {@code source.<ext>} inside {@code dir}
     */
    public static Path download(String ytDlp, String url, int maxHeight, Path dir)
            throws IOException, InterruptedException {
        if (!isAllowed(url)) {
            throw new IllegalArgumentException("Only YouTube URLs are accepted.");
        }
        Files.createDirectories(dir);
        String format = "bv*[height<=" + maxHeight + "]+ba/b[height<=" + maxHeight + "]/b";
        List<String> cmd = List.of(ytDlp, "--no-playlist", "--no-warnings", "--no-part",
                "-f", format, "--merge-output-format", "mp4",
                "-o", dir.resolve("source.%(ext)s").toString(),
                url.trim());
        Process process = new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!process.waitFor(30, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new IOException("yt-dlp timed out");
        }
        if (process.exitValue() != 0) {
            throw new IOException("yt-dlp exited with code " + process.exitValue());
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().startsWith("source."))
                    .findFirst()
                    .orElseThrow(() -> new IOException("yt-dlp produced no file"));
        }
    }
}
