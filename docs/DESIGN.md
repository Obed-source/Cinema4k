# Cinema4k — Design decisions

Target: Paper first, with Purpur and Folia support. Minecraft 1.8 through 26.4.
Language: Java 21 for the 1.20.5+ modules, Java 8 compatible core for 1.8–1.16 (see Compatibility).

## Decisions (from owner)

| Topic | Decision |
|---|---|
| YouTube download | Accepted by owner (yt-dlp + ffmpeg). Config flag `video.source.youtube` on by default. |
| Wall shape | A wall must be a flat plane (one axis fixed). A 3D cuboid selection is rejected. |
| Public rooms | Both modes supported: scheduled showtimes and vote. Owner chooses per room. |
| Room capacity | Set by the owner per room. The renter may lower it, never raise it. |
| Countdown | Starts when the room is full, or when a moderator forces it. |
| Teleport rule | Nobody is exempt, not even ops. |
| Public repo | Public, free download. No selling of ranks in the project. |
| Platforms | Paper (primary), Purpur, Folia. Spigot works as a fallback where it does not break. |

## Compatibility strategy

One jar, one Bukkit/Paper API, and version-range modules that are loaded at runtime.

- `core`: rooms, inventory journal, rules, GUI, commands. Uses only the Bukkit API.
- `compat-legacy` (1.8–1.12): no PersistentDataContainer (items tagged with NBT via a small adapter), no Paper-only API.
- `compat-modern` (1.13–1.19.3): PDC, custom model data (1.14+), Paper where available.
- `compat-display` (1.19.4+): display entities for video output.
- `compat-26` (26.x): verified separately before release.

Features that do not exist on a version are switched off in config and logged once at startup.

Packets go through **PacketEvents** (sending map data and resource-pack prompts). No NMS.

### Feature availability

| Feature | 1.8 | 1.13+ | 1.19.4+ | 26.x |
|---|---|---|---|---|
| Rooms, visibility, inventory, rules, teleport guard | yes | yes | yes | yes (verify) |
| Video on maps (128×128, 52-color palette, dithering) | yes | yes | yes | yes |
| Video on display entities | no | no | yes | yes |
| Hat models | head with texture | custom model data (1.14+) | yes | yes |
| Pop corn (cookie) | yes | yes | yes | yes |
| Drink (water bottle) | yes | yes | yes | yes |
| Seats | ArmorStand or invisible minecart (verify mounting) | ArmorStand | ArmorStand | cushions or ArmorStand (owner chooses) |
| Baby pets | yes (`setAge` negative; baby animals exist in vanilla) | yes | yes | yes |
| Eat at full hunger | simulated | simulated | simulated (until 1.20.4) | native component (verify) |

## Video pipeline

1. Owner submits a URL. Queue job is created with status `PROCESSING`.
2. yt-dlp downloads a bounded-quality stream. ffmpeg extracts audio (Ogg Vorbis, mono) and frames.
3. Frames are cropped or letterboxed to the wall aspect ratio (config: `fit-mode: crop | letterbox`).
4. Frames are converted to the map palette with dithering, then delta-encoded and LZ4-compressed into **5-second segments** on disk.
5. Playback loads two segments ahead in memory, asynchronously.
6. Output rate is capped at 20 fps by default (server tick rate). 30 fps is an opt-in that sends packets off the main thread.
7. Disk budget is enforced: max duration, max resolution, TTL for unused videos.

`strong` mode in config limits the wall resolution the owner may create. A warning is shown when the wall is too small for the chosen quality.

## Audio pipeline

- Ogg Vorbis mono, 5-second segments, registered in a per-video resource pack.
- Pack is generated per video and hosted over HTTP. Rooms sharing a video share a pack.
- Players in a room must accept the pack. Rejecting it removes them from the room.
- Playback is scheduled by timestamp. Drift is corrected by restarting the current segment every N seconds.

## Room model

- A room is: four wall corners (flat plane), one entry point (x, y, z, yaw, pitch), a bounding region.
- Physical overlap ("overwrite"): room entities are hidden per viewer with `hideEntity` / `showEntity`. Packet-level block overrides are off by default.
- Room visibility: `PRIVATE` (default) or `PUBLIC`. Private rooms accept join requests from invited players or open requests when the owner allows it.
- Lifecycle: `SETUP → READY → WAITING → COUNTDOWN → PLAYING → ENDED`. After `ENDED` the owner chooses: keep open for late joins, or close forever.

## Inventory journal

SQLite table `inventory_journal`, written **before** any teleport into a room.

- Snapshot: inventory, armor, offhand, XP, health, food, saturation, effects, gamemode, location.
- Status: `PENDING` → `DONE`.
- Disconnect or crash: on next login, pending snapshots are restored.
- Clean shutdown: all active snapshots are flushed.
- Owners and moderators always have save-inventory forced on.

## Teleport guard

- `PlayerTeleportEvent` (all causes: pearls, chorus, commands, plugins), `PlayerPortalEvent`, plus a `PlayerMoveEvent` backstop.
- Registered at `HIGHEST`, `ignoreCancelled = false`.
- The plugin's own entry teleport uses an internal, short-lived bypass flag.
- Nobody is exempt.

## Rules (config)

`no-pvp`, `no-drop`, `no-pickup`, `no-potions`, `no-food`, `no-block-break`, `no-block-place`, `no-fly`, `no-damage`, `no-mob-spawn`, `no-commands`, `no-chat-outside`, `no-vehicle`, `no-ender-pearls`.

Control items are exempt from `no-drop` for owner and moderators, and are protected from everyone else.

## Folia notes

- No global scheduler for entity or world operations. Use the region and entity schedulers.
- Teleports must go through the entity scheduler.
- Room state is kept in a thread-safe store, not in region-bound objects.

## Build and publish

- Gradle Kotlin DSL, Paper API as `compileOnly`, PacketEvents as a shaded dependency.
- Languages: `lang/en.yml` and `lang/es.yml`. Everything in the code is English.
- Public repo: https://github.com/Obed-source/Cinema4k

## Glyph screen (video at 60 fps)

Maps send one byte per pixel per frame, which caps fps by bandwidth. Glyph mode sends references
to images the client already has:

1. On the first play of a video, `GlyphTrainer` decodes only keyframes and learns a dictionary of
   4096 full-colour 8x8 tiles (two-level k-means). It is cached in `videos/<room>/glyph/`.
2. The tiles become glyphs of a font in the room's resource pack (`cinema4k:screen_<room>`), mapped
   to characters from U+4E00. A spacer `!` with advance -1 closes the 1-unit gap bitmap glyphs leave.
3. The screen is one virtual `text_display` per row of tiles (packets only, nothing in the world).
   Each frame, `GlyphEncoder` picks the closest tile for every 8x8 block (tiles that barely moved
   keep their glyph), and only changed rows are sent, all in one bundle per viewer.

Quality without more glyphs (the client draws every glyph each frame, so the glyph count is set by
what the client can render):

- **16x16 glyph textures** (`glyph-pixels: 16`): each glyph still covers 8x8 font units, so the
  picture is twice as sharp in each direction with the same glyph count and bytes per frame.
- **Perceptual matching**: tiles are compared in YCbCr with luma weighted 4x.
- **One dictionary per scene** (`scenes`, `min-scene-seconds`): the video is split by time, each part
  gets its own dictionary and font (`cinema4k:screen_<room>_s<n>`). The next one is loaded while the
  current one plays; at the boundary every row is sent once with the new font.

A 512x288 screen costs ~10 KB per frame at most (~0.6 MB/s at 60 fps) versus ~295 KB for maps.
If the server internals differ (Spigot, changed packets), the room falls back to maps.

Audio: frame 0 is held until viewers have the pack (or `audio.max-pack-wait-ms`), then sound and
picture start from one clock `t0`. Late pack loads join at the next audio segment boundary.
