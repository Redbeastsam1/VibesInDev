# Network layer

VibesInDev sends audio through the existing Minecraft server/client connection.
No additional HTTP/TCP/UDP audio server or public domain is required.

## Protocol

Channel:

```text
vibesindev:music
```

Messages:

1. `HELLO` (`1`, Client → Server) — Fabric client announces protocol version (`int` = `1`).
2. `HELLO_ACK` (`2`, Server → Client) — server confirms the protocol version (`int` = `1`).
3. `START` (`3`, Server → Client) — stream metadata (`UUID streamId`, `long totalBytes`, `int chunkSize`, `int totalChunks`, `long durationSeconds`, length-prefixed UTF-8 `title` and `artist`).
4. `DATA` (`4`, Server → Client) — one bounded OGG byte chunk (`UUID streamId`, `int sequence`, raw audio bytes).
5. `END` (`5`, Bidirectional) — Server → Client marks stream transfer finished (`UUID streamId`); Client → Server signals local playback finished (`UUID streamId`) so the server can advance the queue.
6. `STOP` (`6`, Server → Client) — cancels/stops the active stream (`UUID streamId`).
7. `PAUSE` (`7`, Server → Client) — pauses playback for the active stream (`UUID streamId`).
8. `RESUME` (`8`, Server → Client) — resumes playback for the active stream (`UUID streamId`).
9. `VOLUME` (`9`, Server → Client) — updates client playback gain (`float` bit-packed as `int`, using a quadratic perceptual curve `volume^2` clamped to `[0.0, 1.0]`).
10. `SEEK` (`10`, Server → Client) — seeks active stream playback to a target timestamp (`UUID streamId`, `long positionMs`).
11. `SYNC` (`11`, Server → Client) — synchronizes the active stream (`UUID streamId`, UTF `trackId`, `byte state`, `long positionMs`). Playing uses wire value `1`. Clients ignore sync packets for a different stream.
12. `RECONNECT_QUERY` (`12`, Client → Server) — sent after `HELLO_ACK` to ask whether an active party playback session should be resumed.
13. `RECONNECT_STATUS` (`13`, Server → Client) — responds with reconnect state (`byte status`: `0` = none, `1` = playing, `2` = paused; `long positionMs`, `long durationSeconds`, and length-prefixed UTF-8 `title`, `artist`, `ownerName`).

`config.yml` configures `network.chunk-size-bytes` to `32768` (32 KiB) by default (with `network.chunks-per-tick: 1`). In `MusicNetworkManager`, values are validated to `[4096..262144]` bytes and fall back to a `4096`-byte (4 KiB) code default when unconfigured or out of range. The Spigot 26.3 API allows plugin messages up to 1 MiB, and the client `MusicPayload.CODEC` accepts payloads up to 2 MiB (`2 * 1024 * 1024` bytes).

The client is expected to keep only a bounded audio buffer in memory and must not save the received OGG to disk.

No resource pack, datapack, custom jukebox registry, or music discs are used.
