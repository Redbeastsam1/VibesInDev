# VibesInDev

[![Java](https://img.shields.io/badge/Java-25-orange.svg)](https://adoptium.net/)
[![Minecraft](https://img.shields.io/badge/Minecraft-26.3%20%7C%2026.4-brightgreen.svg)](https://www.minecraft.net/)
[![Paper](https://img.shields.io/badge/Platform-Paper%20%2F%20Purpur-blue.svg)](https://papermc.io/)
[![Fabric](https://img.shields.io/badge/Client-Fabric-lightgrey.svg)](https://fabricmc.net/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

**VibesInDev** is a full-featured music streaming and recommendation suite for Minecraft. It pairs a high-performance **Paper/Purpur server plugin** with a lightweight **Fabric client companion mod** to stream real-time audio over standard Minecraft custom packet channels—with **zero voice chat mods, zero external bots, and zero web clients** required for listeners.

[What changed in v1.0.8](docs/v1.0.8.md) · [Recommendation engine guide](docs/recommendation-engine.md) · [Phase 7 replay results](docs/phase-7-evaluation.md)

Powered by **Recommendation Engine v2**, VibesInDev keeps the music playing with intelligent autoplay, personalized Spotify taste profile ingestion, group-listening blending, and gameplay-context environmental awareness.

---

## Architecture Overview

```text
               +-------------------------------------------+
               |  Player In-Game: /music play <Query/URL>  |
               +-------------------------------------------+
                                     |
                                     v
                       +---------------------------+
                       |    MusicSourceManager     |
                       | (YouTube/SoundCloud/Spoti)|
                       +---------------------------+
                                     |
                                     v
                       +---------------------------+
                       |    Audio Pipeline Engine  |
                       |  1. yt-dlp (Audio Stream) |
                       |  2. FFmpeg (PCM / Vorbis) |
                       |  3. Disk LRU Cache        |
                       +---------------------------+
                                     |
                                     v
                       +---------------------------+
                       |   MusicStreamer (Server)  |
                       | Sends chunks over custom  |
                       | Minecraft payload channel |
                       +---------------------------+
                                     |
                 (Minecraft Network Connection: vibesindev:music)
                                     |
                                     v
                       +---------------------------+
                       |   Fabric Mod (Client)     |
                       | PositionTrackingStream    |
                       | In-Game Spatial / Record  |
                       +---------------------------+
```

---

## Features

- 🎵 **Seamless Streaming**: Plays YouTube videos, playlists, SoundCloud tracks, and Spotify albums/tracks/playlists.
- 🎧 **Native Packet Audio**: Audio streams directly into player clients via standard Minecraft networking packets; volume can be adjusted via `/music volume <0-100>` or Minecraft's Jukebox volume slider.
- 👥 **Party System**: Listen together with friends using synchronized playback, shared queues, and voting controls.
- 🧠 **Recommendation Engine v2**:
  - **Dynamic Mode Mixture**: Blends Familiar (30%), Similar (50%), and Explore (20%) tracks when queues run empty.
  - **Least-Misery Group Blending**: Synthesizes taste profiles for parties so everyone enjoys the session.
  - **MMR Diversity**: Penalizes repetition against recent plays using Maximal Marginal Relevance.
  - **Audio transitions** use the current song and up to two recent tracks. FFmpeg analyzes up to 90 seconds of local audio in the background, including older cached songs as they play. Loudness, dynamics and tempo help avoid abrupt changes. Rhythmic activity and brightness help distinguish calm arrangements from driving ones. Explicit genre and version tags can guide mood matching even before audio is cached. When a song lacks audio measurements, the ranker can use weaker evidence from songs by the same or related artists, genre matches, or the current radio list. It uses measurements from the candidate pool and recent completions. These estimates are never stored as audio features. Set `recommendations.estimate-unmeasured-energy` to `false` to disable them. Set `recommendations.energy-transition-weight`, `recommendations.tempo-transition-weight` or `recommendations.mood-transition-weight` to zero to disable that signal.
  - **Station energy** keeps the original selection as a reference after three previous tracks. It redistributes selection probability among measured songs in the shortlist. An unmeasured song keeps its probability during that step. A new manual pick resets the reference. Adjust `recommendations.station-energy-weight` (default 0.12, range 0–0.15) or use zero to disable it.
  - **Unfamiliar artists** get a small preference when they appear on linked radio lists. Independent style evidence is needed for that connection to qualify a song for Explore. The engine also checks how often similar measured tracks would produce an abrupt jump before picking an unmeasured song.
  - **Adaptive variety** gives close matches a more even chance, reduces cache and radio-order bias and spaces artists across up to 12 recent plays when enough artists are available. A station with fewer than six artist credits on its shortlist keeps a five-play window. Larger stations can keep the full window when at least three fresh artists are available. With energy readings for every candidate and the current song, Similar and Explore modes can sample up to 15 tracks instead of 12. An explicit `recommendations.softmax-top-k` value keeps the shortlist size fixed. Set `recommendations.adaptive-variety` to `false` to turn off these adjustments.
  - **Gameplay Context**: Biases energy dynamically based on dimension, combat state, underground depth, and boss fights.
- 🔒 **Zero-Port-Forwarding Spotify OAuth**: Flexible authentication supporting local loopback, Cloudflare Tunnels, and in-game Auth Books.
- 🧭 **Interactive In-Game GUIs**: Chest menus for Now Playing, Queue management, Play History, Liked Songs, Custom Playlists, and Party management via `/music`.

---

## Requirements & Prerequisites

### Server-Side Requirements
* **Server Software**: Paper, Purpur, or Spigot for **Minecraft 26.3 or 26.4** (Java 25 required).
* **System Binaries**: Both `yt-dlp` and `ffmpeg` must be installed on the machine hosting the Minecraft server:
  * **Windows (via winget)**:
    ```powershell
    winget install yt-dlp.yt-dlp
    winget install Gyan.FFmpeg
    ```
  * **Ubuntu / Debian**:
    ```bash
    sudo apt update && sudo apt install -y ffmpeg
    sudo curl -L https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp -o /usr/local/bin/yt-dlp
    sudo chmod a+rx /usr/local/bin/yt-dlp
    ```
  * **Arch Linux**:
    ```bash
    sudo pacman -S yt-dlp ffmpeg
    ```
  * **macOS (via Homebrew)**:
    ```bash
    brew install yt-dlp ffmpeg
    ```

### Client-Side Requirements (For Players)
* **Minecraft**: Java Edition 26.3 or 26.4 (Java 25).
* **Fabric Loader**: [Fabric Loader](https://fabricmc.net/use/installer/) installed on the player's launcher.
* **Fabric API**: Latest [Fabric API](https://modrinth.com/mod/fabric-api) jar in `.minecraft/mods/`.
* **Companion Mod**: `vibesindev-1.0.8+<mc_version>.jar` (or `VibesInDev-Client-Fabric-1.0.8+<mc_version>.jar` from GitHub Releases) placed in `.minecraft/mods/`.

---

## Step-by-Step Setup Guide

### 1. Server Installation
1. Build the server plugin with `bash mvnw package` on Java 25. The JAR is in `target/`. Published builds are available on the [Releases](https://github.com/Redbeastsam1/VibesInDev/releases) page.
2. Place `VibesInDev-1.0.8.jar` into your Minecraft server's `plugins/` directory.
3. Start the server once to generate the default configuration file, then shut down or prepare to edit `plugins/VibesInDev/config.yml`.
4. Verify `tools.yt-dlp` and `tools.ffmpeg` in `config.yml`:
   * If both binaries are in your system's `PATH`, the defaults (`"yt-dlp"` and `"ffmpeg"`) work out of the box.
   * If installed to a custom directory, set absolute paths (e.g., `yt-dlp: "C:/tools/yt-dlp.exe"`).

---

### 2. Spotify Developer Setup (Metadata & Personal Playlists)
Spotify integration enables public track/album resolution, personal playlist import, and Recommendation Engine v2 taste ingestion.

1. Log into the [Spotify Developer Dashboard](https://developer.spotify.com/dashboard) with your Spotify account.
2. Click **Create app**:
   * **App name**: `VibesInDev`
   * **App description**: `Minecraft Music Streaming`
   * **Redirect URIs**: Add `http://127.0.0.1:8888/callback` *(see the Remote Server section below if hosting remotely)*.
   * **APIs used**: Check **Web API**.
   * Agree to terms and save.
3. Go to **Settings** in your new app and copy your **Client ID** and **Client Secret**.
4. Open `plugins/VibesInDev/config.yml` on your server and enter your credentials:
   ```yaml
   spotify:
     enabled: true
     client-id: "YOUR_SPOTIFY_CLIENT_ID"
     client-secret: "YOUR_SPOTIFY_CLIENT_SECRET"
     redirect-uri: "http://127.0.0.1:8888/callback"
   ```
5. Run `/music reload` or restart your server.

---

### 3. How Players Connect Spotify

#### Mode A: Local / Same-Machine Server (1-Click Automatic)
If running a local test server on your own computer:
1. In-game, type `/music spotify login`.
2. Click **`[CLICK HERE TO LOG IN]`** $\rightarrow$ click **Agree** on Spotify's website.
3. The server's internal callback receiver captures the response and connects your account automatically!

#### Mode B: Cloudflare Tunnel (1-Click Automatic for Remote Friends Without Port Forwarding)
To allow friends connecting over the internet to log in automatically without router port forwarding:
1. Download [cloudflared](https://github.com/cloudflare/cloudflared/releases) on the host machine.
2. Run the tunnel:
   ```powershell
   .\cloudflared.exe tunnel --url http://127.0.0.1:8888
   ```
   Cloudflare will output a public HTTPS link, e.g.: `https://random-words.trycloudflare.com`
3. In [Spotify Developer Dashboard](https://developer.spotify.com/dashboard) $\rightarrow$ Settings $\rightarrow$ **Redirect URIs**, add:
   ```text
   https://random-words.trycloudflare.com/callback
   ```
4. In `plugins/VibesInDev/config.yml`:
   ```yaml
   spotify:
     redirect-uri: "https://random-words.trycloudflare.com/callback"
     webserver:
       enabled: true
       bind-address: "127.0.0.1"
   ```
5. Run `/music reload`. Any friend who clicks login now connects **100% automatically**!

#### Mode C: Zero-Port-Forwarding Manual Flow (Chat or Auth Book)
If you do not run a tunnel or reverse proxy:
1. In-game, run `/music spotify login` and click the login link.
2. After clicking **Agree**, your browser will show *"This site can't be reached"*. **This is expected.**
3. Copy the URL from your browser's address bar.
4. In-game:
   * **Direct Command**: Type `/music spotify code <paste_url_or_code>`.
   * **Or Auth Book**: Click **`[CLICK FOR AUTH BOOK]`**, paste with `Ctrl + V`, and click **Done**.

---

### 4. Client Companion Mod Setup (For Players)
1. Install [Fabric Loader](https://fabricmc.net/) for Minecraft **26.3** or **26.4**.
2. Download [Fabric API](https://modrinth.com/mod/fabric-api) and place it in `.minecraft/mods/`.
3. From `client/`, run `./gradlew chiseledBuild`. Copy `versions/<mc_version>/build/libs/vibesindev-1.0.8+<mc_version>.jar` into `.minecraft/mods/`. For published builds, use the matching Fabric JAR from [Releases](https://github.com/Redbeastsam1/VibesInDev/releases).
4. Launch Minecraft and join the server. Audio will stream natively through your client!

---

## Using the /vb menu

- Hover over the center disc to see playback progress, the next song and the source of an autoplay pick. Left-click for detailed controls or right-click to like or unlike the song. When idle, the center jukebox opens playlists.
- Open **History** for recent songs, newest first, or **Liked Songs** for up to 100 likes still in your history. Click a song to play it, Shift-click to queue it, or choose **Queue All**. In a party, the owner controls shared playback and new choices join the queue while a song is playing.
- Use **Start queue** when music is idle and songs are waiting. The next-song preview follows repeat mode. If autoplay will choose the next song, the preview says **Autoplay**.
- **Clear History** requires Shift-click. Likes are stored in play history, so clearing it also clears likes. Older likes can disappear as the configured history limit is reached.

## Commands & Permissions

Root command: `/music` (aliases: `/vmusic`, `/vb`; base permission: `vibesindev.use`, default `true`).

Playback updates appear briefly above the hotbar. Chat keeps queue confirmations, errors, and party notices. Use `/music nowplaying` for the song and duration or `/music why` for the last autoplay choice.

| Command | Permission | Description |
| :--- | :--- | :--- |
| `/music` | `vibesindev.use` | Open the main interactive Music Menu GUI |
| `/music play <URL/Query>` | `vibesindev.play` | Play or queue a song/playlist/album from YouTube, SoundCloud, or Spotify (`vibesindev.spotify` / `vibesindev.spotify.playlist` for Spotify links) |
| `/music nowplaying` | `vibesindev.use` | Show current track info in chat |
| `/music pause` / `/music resume` | `vibesindev.pause` | Pause or resume current playback |
| `/music skip` / `/music previous` | `vibesindev.skip` | Skip forward or play the previous track |
| `/music seek <time>` | `vibesindev.seek` | Seek to a timestamp (seconds, `MM:SS`, or `HH:MM:SS`) |
| `/music stop` | `vibesindev.stop` | Stop playback and clear the active queue |
| `/music queue [add\|remove\|move\|clear]` | `vibesindev.queue` | Open the Queue GUI or manage queued tracks |
| `/music shuffle` / `/music repeat <off\|track\|queue>` | `vibesindev.use` | Toggle shuffle or set repeat mode (party owner only when in a party) |
| `/music history` | `vibesindev.play` or `vibesindev.queue` | Open the persistent Play History GUI |
| `/music playlist [save\|play\|list\|delete]` | `vibesindev.play` / `vibesindev.queue` | Open the Playlists GUI or save/play/list/delete custom playlists |
| `/music volume [0-100]` | `vibesindev.use` | View or set persistent listening volume |
| `/music autoplay [on\|off]` | `vibesindev.use` | Toggle personal continuous autoplay |
| `/music like` / `/music dislike` | `vibesindev.use` | Record explicit feedback (`dislike` also skips) |
| `/music why` | `vibesindev.use` | Inspect why the last autoplay track was chosen |
| `/music party create\|invite\|accept\|leave\|disband\|members\|info` | `vibesindev.party.create` / `vibesindev.party.manage` | Create and manage synchronized listening parties |
| `/music party play\|pause\|resume\|skip\|seek\|stop\|queue\|shuffle\|repeat\|autoplay` | `vibesindev.play` / `vibesindev.pause` / `vibesindev.skip` / `vibesindev.seek` / `vibesindev.stop` / `vibesindev.party.manage` | Control synchronized party playback and queue |
| `/music party kick\|transfer <player>` | `vibesindev.party.kick` / `vibesindev.party.transfer` | Kick a member or transfer party ownership |
| `/music spotify <login\|book\|code\|sync\|status\|logout>` | `vibesindev.use` | Link Spotify account, sync taste profile, or unlink |
| `/music status` / `/music debug [player]` / `/music rec <stats [days]\|train>` | `vibesindev.admin` | View plugin metrics, debug state, and recommendation stats/training |
| `/music reload` | `vibesindev.admin` | Reload `config.yml` and recommendation settings |

---

## Troubleshooting & FAQ

#### Q: yt-dlp fails with "Sign in to confirm you're not a bot" or age-restriction errors.
YouTube frequently blocks requests originating from cloud hosting / datacenter IP addresses.
* **Fix**: Export cookies from your browser using a cookies extension or set:
  ```yaml
  tools:
    cookies-from-browser: "chrome"  # or firefox, edge, brave
  ```
  or export a Netscape-format cookie file and point `tools.cookies-file: "C:/path/to/cookies.txt"`.

#### Q: Players can't hear any music.
1. Ensure the player has installed `vibesindev-1.0.8+<mc_version>.jar` (or `VibesInDev-Client-Fabric-1.0.8+<mc_version>.jar`) and `fabric-api` in their local client `.minecraft/mods/` folder.
2. Ensure their in-game volume for **Jukebox / Note Blocks** and **Master Volume** is turned up.
3. Test running `/music volume 100`.

---

## Legal, Copyright & Terms of Service Disclaimer

### 1. Open Source Software
VibesInDev is open-source software provided under the [MIT License](LICENSE). The repository contains **zero copyrighted music files, audio recordings, or proprietary media**. All software logic consists of networking protocols, recommendation mathematics, and format converters.

### 2. Third-Party Service Terms of Service
- **Spotify**: Spotify Web API is used solely for metadata resolution, playlist indexing, and taste analysis. VibesInDev **does not download, rip, or store audio streams from Spotify**. In accordance with the Spotify Developer Policy, this software is intended for personal, non-commercial use.
- **YouTube & SoundCloud**: Audio playback utilizes public tools (`yt-dlp` and `ffmpeg`) to decode public media streams. Accessing streams without displaying advertisements may be contrary to the YouTube Terms of Service. Server operators assume full responsibility for their server's usage patterns.

### 3. Copyright & Performance Rights
- **Personal & Private Server Use**: Playing music in a private Minecraft server among friends is generally considered private, non-commercial listening.
- **Commercial / Public Servers**: Operating a large, publicly accessible, or monetized Minecraft server that broadcasts copyrighted music publicly may require public performance licenses (e.g., ASCAP, BMI, SESAC, PRS) from relevant copyright holders.
- Neither the authors nor contributors of VibesInDev endorse, encourage, or facilitate copyright infringement. All trademarks, artist names, album art, and audio streams remain the exclusive intellectual property of their respective owners.

---

## License

This project is licensed under the [MIT License](LICENSE).
