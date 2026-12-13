package io.github.obedsource.cinema4k.command;

import java.util.Locale;
import java.util.regex.Pattern;

import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import io.github.obedsource.cinema4k.lang.Messages;
import io.github.obedsource.cinema4k.room.Room;
import io.github.obedsource.cinema4k.room.RoomService;
import io.github.obedsource.cinema4k.room.RoomService.ActionResult;
import io.github.obedsource.cinema4k.room.RoomService.JoinResult;
import io.github.obedsource.cinema4k.room.Selections;
import io.github.obedsource.cinema4k.room.WallValidator;
import io.github.obedsource.cinema4k.tool.Tools;
import io.github.obedsource.cinema4k.video.VideoService;
import io.github.obedsource.cinema4k.video.YoutubeDownloader;

/** /cinema subcommands. Every action checks its permission before doing anything. */
public final class CinemaCommand implements CommandExecutor {

    private static final Pattern ROOM_ID = Pattern.compile("[a-z0-9_-]{2,32}");

    private final Plugin plugin;
    private final Messages messages;
    private final RoomService rooms;
    private final Tools tools;
    private final Selections selections;
    private final VideoService videos;

    public CinemaCommand(Plugin plugin, Messages messages, RoomService rooms, Tools tools,
                         Selections selections, VideoService videos) {
        this.plugin = plugin;
        this.messages = messages;
        this.rooms = rooms;
        this.tools = tools;
        this.selections = selections;
        this.videos = videos;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            messages.send(sender, "usage");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "setup" -> setup(sender);
            case "create" -> create(sender, args);
            case "list" -> list(sender);
            case "join", "request" -> join(sender, args);
            case "leave" -> leave(sender);
            case "accept" -> accept(sender, args);
            case "deny" -> deny(sender, args);
            case "start" -> start(sender, args);
            case "delete" -> delete(sender, args);
            case "video" -> video(sender, args);
            default -> messages.send(sender, "usage");
        }
        return true;
    }

    private void setup(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "error.players-only");
            return;
        }
        if (!player.hasPermission("cinema.setup")) {
            messages.send(player, "error.no-permission");
            return;
        }
        player.getInventory().addItem(tools.create(Tools.Type.WAND), tools.create(Tools.Type.ENTRY));
        messages.send(player, "setup.given");
    }

    private void create(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "error.players-only");
            return;
        }
        if (!player.hasPermission("cinema.create")) {
            messages.send(player, "error.no-permission");
            return;
        }
        if (args.length < 2 || !ROOM_ID.matcher(args[1]).matches()) {
            messages.send(player, "create.invalid-name");
            return;
        }
        String id = args[1].toLowerCase(Locale.ROOT);
        int maxCapacity = plugin.getConfig().getInt("rooms.max-capacity", 5);
        int capacity = plugin.getConfig().getInt("rooms.default-capacity", 5);
        if (args.length >= 3) {
            try {
                capacity = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                messages.send(player, "create.invalid-capacity", "%max%", String.valueOf(maxCapacity));
                return;
            }
        }
        if (capacity < 1 || capacity > maxCapacity) {
            messages.send(player, "create.invalid-capacity", "%max%", String.valueOf(maxCapacity));
            return;
        }
        Room.Visibility visibility = Room.Visibility.PRIVATE;
        if (args.length >= 4 && args[3].equalsIgnoreCase("public")) {
            visibility = Room.Visibility.PUBLIC;
        }

        Selections.Selection selection = selections.of(player.getUniqueId());
        if (selection.corner1 == null || selection.corner2 == null || selection.entry == null) {
            messages.send(player, "create.missing");
            return;
        }
        if (rooms.find(id).isPresent()) {
            messages.send(player, "create.exists");
            return;
        }

        var config = plugin.getConfig();
        boolean strict = "strong".equalsIgnoreCase(config.getString("video.quality.mode", "standard"));
        WallValidator.Result wall = WallValidator.validate(
                selection.corner1, selection.corner2,
                config.getInt("wall.min-width", 2), config.getInt("wall.min-height", 2),
                config.getInt("wall.strong-width", 4), config.getInt("wall.strong-height", 3),
                config.getInt("wall.max-width", 15), config.getInt("wall.max-height", 9),
                strict);
        if (!wall.valid()) {
            messages.send(player, wall.error());
            return;
        }
        if (wall.warning() != null) {
            messages.send(player, wall.warning(), "%width%", String.valueOf(wall.width()),
                    "%height%", String.valueOf(wall.height()));
        }

        Location entry = selection.entry;
        rooms.create(id, player.getUniqueId(), selection.corner1, selection.corner2, entry, capacity, visibility);
        selections.clear(player.getUniqueId());
        messages.send(player, "create.done", "%room%", id);
    }

    private void list(CommandSender sender) {
        messages.send(sender, "list.header");
        for (Room room : rooms.rooms()) {
            messages.send(sender, "list.entry",
                    "%room%", room.id(),
                    "%visibility%", room.visibility().name().toLowerCase(Locale.ROOT),
                    "%members%", String.valueOf(rooms.occupancy(room.id())),
                    "%capacity%", String.valueOf(room.capacity()),
                    "%state%", room.state().name().toLowerCase(Locale.ROOT));
        }
    }

    private void join(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "error.players-only");
            return;
        }
        if (args.length < 2) {
            messages.send(player, "usage");
            return;
        }
        String id = args[1].toLowerCase(Locale.ROOT);
        rooms.join(player, id).thenAccept(result -> messages.send(player, joinKey(result), "%room%", id));
    }

    private void leave(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "error.players-only");
            return;
        }
        rooms.leave(player).thenAccept(left -> messages.send(player, left ? "leave.done" : "leave.none"));
    }

    private void accept(CommandSender sender, String[] args) {
        if (args.length < 3) {
            messages.send(sender, "usage");
            return;
        }
        if (!(sender instanceof Player player)) {
            messages.send(sender, "error.players-only");
            return;
        }
        String id = args[1].toLowerCase(Locale.ROOT);
        ActionResult result = rooms.accept(player.getUniqueId(), id, args[2]);
        messages.send(player, actionKey(result, "accept.ok"), "%player%", args[2], "%room%", id);
    }

    private void deny(CommandSender sender, String[] args) {
        if (args.length < 3) {
            messages.send(sender, "usage");
            return;
        }
        if (!(sender instanceof Player player)) {
            messages.send(sender, "error.players-only");
            return;
        }
        String id = args[1].toLowerCase(Locale.ROOT);
        ActionResult result = rooms.deny(player.getUniqueId(), id, args[2]);
        messages.send(player, actionKey(result, "deny.ok"), "%player%", args[2], "%room%", id);
    }

    private void start(CommandSender sender, String[] args) {
        if (args.length < 2 || !(sender instanceof Player player)) {
            messages.send(sender, "usage");
            return;
        }
        String id = args[1].toLowerCase(Locale.ROOT);
        ActionResult result = rooms.start(player.getUniqueId(), id);
        messages.send(player, actionKey(result, "start.ok"), "%room%", id);
    }

    private void delete(CommandSender sender, String[] args) {
        if (args.length < 2 || !(sender instanceof Player player)) {
            messages.send(sender, "usage");
            return;
        }
        String id = args[1].toLowerCase(Locale.ROOT);
        ActionResult result = rooms.delete(player.getUniqueId(), player.hasPermission("cinema.admin"), id);
        messages.send(player, actionKey(result, "delete.ok"), "%room%", id);
    }

    /** /cinema video <room> <url>: owners and moderators queue a YouTube video for their room. */
    private void video(CommandSender sender, String[] args) {
        if (args.length < 3 || !(sender instanceof Player player)) {
            messages.send(sender, "usage");
            return;
        }
        String id = args[1].toLowerCase(Locale.ROOT);
        var room = rooms.find(id);
        if (room.isEmpty()) {
            messages.send(player, "room.not-found");
            return;
        }
        if (!room.get().canManage(player.getUniqueId()) && !player.hasPermission("cinema.admin")) {
            messages.send(player, "error.no-permission");
            return;
        }
        if (!plugin.getConfig().getBoolean("video.source.youtube", true)) {
            messages.send(player, "video.disabled");
            return;
        }
        if (!YoutubeDownloader.isAllowed(args[2])) {
            messages.send(player, "video.invalid-url");
            return;
        }
        messages.send(player, "video.queued", "%room%", id);
        videos.submit(room.get(), args[2], job -> {
            if (job.status() == VideoService.Status.READY) {
                player.sendMessage(messages.format("video.ready", "%room%", id));
            } else {
                player.sendMessage(messages.format("video.failed", "%reason%",
                        job.reason() == null ? "unknown" : job.reason()));
            }
        });
    }

    private String joinKey(JoinResult result) {
        return switch (result) {
            case JOINED -> "join.joined";
            case NOT_FOUND -> "room.not-found";
            case ALREADY_IN_ROOM -> "join.already-in";
            case FULL -> "join.full";
            case ENDED -> "join.ended";
            case REQUEST_SENT -> "request.sent";
            case REQUEST_DISABLED -> "join.request-disabled";
            case ALREADY_REQUESTED -> "join.already-requested";
            case FAILED -> "join.failed";
        };
    }

    private static String actionKey(ActionResult result, String okKey) {
        return switch (result) {
            case OK -> okKey;
            case NOT_FOUND -> "room.not-found";
            case NO_PERMISSION -> "error.no-permission";
            case NO_REQUEST -> "accept.no-request";
            case NOT_ONLINE -> "accept.not-online";
            case EMPTY -> "start.empty";
            case OCCUPIED -> "delete.occupied";
        };
    }
}
