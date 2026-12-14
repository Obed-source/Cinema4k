package io.github.obedsource.cinema4k.playback;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.sun.net.httpserver.HttpServer;

/**
 * Serves per-room audio resource packs over HTTP using the JDK's built-in server.
 * Each pack contains one streamed sound, so clients never have to load the whole movie at once.
 */
public final class ResourcePackServer implements AutoCloseable {

    /** Pack format 46 is Minecraft 1.21.4. */
    private static final int PACK_FORMAT = 46;

    /**
     * @param soundKey     the whole movie's sound
     * @param segmentCount how many fixed-length segment sounds the pack has (for late joiners)
     */
    public record Pack(String url, String sha1, String soundKey, int segmentCount) {
        /** Sound key of audio segment {@code index}. */
        public String segmentKey(int index) {
            return soundKey + "_s" + index;
        }
    }

    private final HttpServer server;
    private final String publicBaseUrl;
    private final Map<String, byte[]> packs = new ConcurrentHashMap<>();

    public ResourcePackServer(int port, String publicBaseUrl) throws IOException {
        this.publicBaseUrl = publicBaseUrl.endsWith("/") ? publicBaseUrl.substring(0, publicBaseUrl.length() - 1)
                : publicBaseUrl;
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server.createContext("/packs/", exchange -> {
            String name = exchange.getRequestURI().getPath().substring("/packs/".length());
            byte[] data = packs.get(name);
            if (data == null) {
                exchange.sendResponseHeaders(404, -1);
            } else {
                exchange.getResponseHeaders().add("Content-Type", "application/zip");
                exchange.sendResponseHeaders(200, data.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(data);
                }
            }
            exchange.close();
        });
        // Several players download at once when a room starts; the default executor serves one at a time.
        this.server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "Cinema4k-PackHttp");
            t.setDaemon(true);
            return t;
        }));
        this.server.start();
    }

    /** Audio only (kept for callers that do not need the rest). */
    public Pack publish(String roomId, Path audioFile) throws IOException {
        return publish(roomId, audioFile, List.of(), Map.of());
    }

    /**
     * Builds a room's pack and makes it downloadable.
     *
     * <ul>
     *   <li>{@code cinema4k:room_<id>}: the whole movie, streamed</li>
     *   <li>{@code cinema4k:room_<id>_s<n>}: segment n, streamed (a late joiner starts at a boundary)</li>
     *   <li>{@code extra}: any other files, path inside the zip to bytes (for example the screen font)</li>
     * </ul>
     * The room id must use [a-z0-9_-].
     */
    public Pack publish(String roomId, Path audioFile, List<Path> segments, Map<String, byte[]> extra)
            throws IOException {
        String key = "room_" + roomId;
        byte[] zip = buildZip(key, roomId, audioFile, segments, extra);
        String sha1 = sha1Hex(zip);
        String name = key + "-" + sha1.substring(0, 12) + ".zip";
        packs.put(name, zip);
        return new Pack(publicBaseUrl + "/packs/" + name, sha1, "cinema4k:" + key, segments.size());
    }

    private static byte[] buildZip(String key, String roomId, Path audioFile, List<Path> segments,
                                   Map<String, byte[]> extra) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            // pack_format/supported_formats for 1.20.2-1.21.8 clients, min/max_format for 1.21.9+.
            put(zip, "pack.mcmeta", "{\"pack\":{\"pack_format\":" + PACK_FORMAT
                    + ",\"supported_formats\":[" + PACK_FORMAT + ",999]"
                    + ",\"min_format\":" + PACK_FORMAT + ",\"max_format\":999"
                    + ",\"description\":\"Cinema4k playback\"}}");
            StringBuilder sounds = new StringBuilder("{");
            sounds.append('"').append(key).append("\":{\"sounds\":[{\"name\":\"cinema4k:room/")
                    .append(roomId).append("\",\"stream\":true}]}");
            for (int i = 0; i < segments.size(); i++) {
                sounds.append(",\"").append(key).append("_s").append(i)
                        .append("\":{\"sounds\":[{\"name\":\"cinema4k:room/").append(roomId).append("_s").append(i)
                        // Segments are only for late joiners (one segment, then the rest of the film is
                        // not chained), so they stream: no client memory is held for them.
                        .append("\",\"stream\":true}]}");
            }
            sounds.append('}');
            put(zip, "assets/cinema4k/sounds.json", sounds.toString());
            zip.putNextEntry(new ZipEntry("assets/cinema4k/sounds/room/" + roomId + ".ogg"));
            Files.copy(audioFile, zip);
            zip.closeEntry();
            for (int i = 0; i < segments.size(); i++) {
                zip.putNextEntry(new ZipEntry("assets/cinema4k/sounds/room/" + roomId + "_s" + i + ".ogg"));
                Files.copy(segments.get(i), zip);
                zip.closeEntry();
            }
            for (Map.Entry<String, byte[]> e : extra.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String sha1Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
