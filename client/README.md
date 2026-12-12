# VibesInDev (Fabric Client Mod)

The official Fabric client companion mod for **VibesInDev** servers.

## Features

- **Direct In-Game Streaming**: High-quality Vorbis audio streamed over standard Minecraft packet channels.
- **Zero Port Forwarding**: No external web servers, VoiceChat plugins, or HTTP ports needed.
- **Synced Playback**: Position and volume stay synchronized with the server and other players.
- **Gapless Preloading**: Smooth transitions between songs with lookahead preloading.
- **Zero Resource Pack Required**: Audio plays directly without storing clutter on your local disk.

## Requirements

- Minecraft `26.3` or `26.4`
- Java `>=25`
- Fabric Loader (`>=0.19.5` for `26.3`, `>=0.20.1` for `26.4`)
- Fabric API

## Installation

1. Install [Fabric Loader](https://fabricmc.net/) for Minecraft `26.3` or `26.4`.
2. Place `fabric-api.jar` and `vibesindev-1.0.5+<mc_version>.jar` (or `VibesInDev-Client-Fabric-1.0.5+<mc_version>.jar` from GitHub Releases) into your `.minecraft/mods` directory.
3. Join any Minecraft server running the companion VibesInDev plugin.

## In-Game Controls & Commands

- `/music`: Open the interactive Music Menu GUI.
- `/music volume <0-100>`: Set your music volume.
- `/music nowplaying`: Show the currently playing track in chat.
- `/music like` / `/music dislike`: Provide feedback on the active song.

## License

Licensed under the MIT License.
