package io.github.obedsource.cinema4k;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;

import org.bukkit.plugin.java.JavaPlugin;

import io.github.obedsource.cinema4k.command.CinemaCommand;
import io.github.obedsource.cinema4k.inventory.InventoryService;
import io.github.obedsource.cinema4k.lang.Messages;
import io.github.obedsource.cinema4k.listener.SessionListener;
import io.github.obedsource.cinema4k.listener.RulesListener;
import io.github.obedsource.cinema4k.listener.SetupListener;
import io.github.obedsource.cinema4k.listener.TeleportGuard;
import io.github.obedsource.cinema4k.playback.PlaybackService;
import io.github.obedsource.cinema4k.playback.ResourcePackServer;
import io.github.obedsource.cinema4k.room.RoomRepository;
import io.github.obedsource.cinema4k.room.RoomService;
import io.github.obedsource.cinema4k.room.RoomSessions;
import io.github.obedsource.cinema4k.room.Selections;
import io.github.obedsource.cinema4k.storage.InventoryJournal;
import io.github.obedsource.cinema4k.tool.Tools;
import io.github.obedsource.cinema4k.video.VideoService;

/**
 * Entry point. Kept free of global scheduler calls so it stays Folia-safe.
 * Video and audio are added on top of this.
 */
public final class Cinema4kPlugin extends JavaPlugin {

    private InventoryJournal journal;
    private PlaybackService playback;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Messages messages = new Messages(this);
        RoomSessions sessions = new RoomSessions();
        Selections selections = new Selections();
        Tools tools = new Tools(this);

        try {
            journal = new InventoryJournal(new File(getDataFolder(), "inventory.db"), getLogger());
        } catch (SQLException e) {
            getLogger().severe("Could not open the inventory journal. Disabling Cinema4k: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        InventoryService inventory = new InventoryService(this, journal, sessions);
        RoomRepository repository = new RoomRepository(new File(getDataFolder(), "rooms.yml"), getLogger());
        RoomService rooms = new RoomService(this, repository, sessions, inventory, messages);
        rooms.load();

        journal.pendingCount().thenAccept(count -> {
            if (count > 0) {
                getLogger().info(count + " inventory snapshot(s) pending restore; applied on join.");
            }
        });

        getServer().getPluginManager().registerEvents(new TeleportGuard(sessions, messages), this);
        getServer().getPluginManager().registerEvents(new SessionListener(inventory, rooms), this);
        getServer().getPluginManager().registerEvents(new SetupListener(tools, selections, messages), this);
        getServer().getPluginManager().registerEvents(new RulesListener(this, rooms, messages), this);

        VideoService videos = new VideoService(this);

        PlaybackService playback = null;
        try {
            ResourcePackServer packs = new ResourcePackServer(
                    getConfig().getInt("video.pack-port", 25580),
                    getConfig().getString("video.pack-public-url", "http://127.0.0.1:25580"));
            playback = new PlaybackService(this, messages, packs);
            playback.setMemberSource(rooms::onlineMembers);
            rooms.setPlaybackHooks(playback::sendPack, playback::start);
        } catch (IOException e) {
            getLogger().warning("Playback disabled: the resource pack server could not start (" + e.getMessage() + ").");
        }
        this.playback = playback;
        CinemaCommand command = new CinemaCommand(this, messages, rooms, tools, selections, videos);
        getCommand("cinema").setExecutor(command);

        getLogger().info("Cinema4k " + getDescription().getVersion() + " enabled.");
    }

    @Override
    public void onDisable() {
        if (playback != null) {
            playback.shutdown();
        }
        if (journal != null) {
            journal.close();
        }
        getLogger().info("Cinema4k disabled.");
    }
}
