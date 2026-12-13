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

    public record Pack(String url, String sha1, String soundKey) {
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
        this.server.start();
    }

    /**
     * Builds the pack for a room's audio file and makes it downloadable.
     * The sound key is {@code cinema4k:room_<id>}; the room id must use [a-z0-9_-].
     */
    public Pack publish(String roomId, Path audioFile) throws IOException {
        String key = "room_" + roomId;
        byte[] zip = buildZip(key, audioFile);
        String sha1 = sha1Hex(zip);
        String name = key + "-" + sha1.substring(0, 12) + ".zip";
        packs.put(name, zip);
        return new Pack(publicBaseUrl + "/packs/" + name, sha1, "cinema4k:" + key);
    }

    private static byte[] buildZip(String key, Path audioFile) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            put(zip, "pack.mcmeta", "{\"pack\":{\"pack_format\":" + PACK_FORMAT
                    + ",\"description\":\"Cinema4k playback\"}}");
            put(zip, "assets/cinema4k/sounds.json", "{\"" + key + "\":{\"sounds\":[{\"name\":\"cinema4k:room/"
                    + key.substring("room_".length()) + "\",\"stream\":true}]}}");
            zip.putNextEntry(new ZipEntry("assets/cinema4k/sounds/room/" + key.substring("room_".length()) + ".ogg"));
            Files.copy(audioFile, zip);
            zip.closeEntry();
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
