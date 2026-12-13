# Cinema4k

A Minecraft plugin that turns walls into cinema screens. Owners create rooms, players join them, and videos play with synced audio and video.

**Status:** early foundation. Rooms, video, audio, and inventory features are not implemented yet.

## Supported platforms

- Paper (primary), Purpur, Folia
- Minecraft 1.8 through 26.4 (feature availability depends on version, see [docs/DESIGN.md](docs/DESIGN.md))

## Features (planned)

- Private and public rooms, join requests, and room visibility
- Physical room overwrite (multiple rooms in the same place)
- YouTube video playback with synced audio via resource packs
- Inventory backup and restore, safe across disconnects and crashes
- Configurable rules (no PvP, no drop, no pickup, and more)
- Teleport guard that applies to everyone
- Cosmetics: feet particles, hats, baby pets
- Menu and commands
- Languages: English and Spanish

## Requirements

- Java 21 for building
- `yt-dlp` and `ffmpeg` on the host, for video download and processing

## Legal note

Downloading YouTube content may violate YouTube's Terms of Service and copyright. Operating this plugin is the server owner's responsibility. The YouTube source can be turned off in `config.yml` (`video.source.youtube`).

## Building

```
./gradlew build
```

## License

To be decided by the author.
