package dev.redbeastsam.vibesindev.network;


import dev.redbeastsam.vibesindev.VibesInDev;
import dev.redbeastsam.vibesindev.audio.MusicAudioPlayer;
import dev.redbeastsam.vibesindev.audio.MusicStreamBuffer;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;

@SuppressWarnings("null")
public final class MusicNetwork {
  private static final byte OP_HELLO = 1;
  private static final byte OP_HELLO_ACK = 2;
  private static final byte OP_START = 3;
  private static final byte OP_DATA = 4;
  private static final byte OP_END = 5;
  private static final byte OP_STOP = 6;
  private static final byte OP_PAUSE = 7;
  private static final byte OP_RESUME = 8;
  private static final byte OP_VOLUME = 9;
  private static final byte OP_SEEK = 10;
  private static final byte OP_SYNC = 11;
  private static final byte OP_RECONNECT_QUERY = 12;
  private static final byte OP_RECONNECT_STATUS = 13;
  private static final int PROTOCOL_VERSION = 1;
  private static final int MAX_METADATA_BYTES = 1024;
  private static final int MIN_START_PACKET_BYTES = 1 + 16 + 8 + 4 + 4 + 8 + 4 + 4;
  private static final int DATA_HEADER_BYTES = 1 + 16 + 4;
  private static final int MIN_SYNC_PACKET_BYTES = 1 + 16 + 2 + 1 + 8;
  private static final int MIN_RECONNECT_STATUS_BYTES = 1 + 1 + 8 + 8;

  private MusicNetwork() {}

  public static void register() {
    ClientPlayNetworking.registerGlobalReceiver(
        MusicPayload.TYPE, (payload, context) -> handleServerMessage(payload.data()));

    /*
     * The server can no longer send OP_STOP after the client
     * connection has been closed. Therefore disconnect handling
     * must stop local VibesInDev playback explicitly.
     *
     * This is especially important for recovery: without this
     * handler, MusicAudioPlayer sees the SoundInstance disappear
     * and assumes Minecraft temporarily interrupted the sound,
     * so it keeps rebuilding the decoder forever.
     */
    ClientPlayConnectionEvents.DISCONNECT.register(
        (handler, client) -> stopAllOnDisconnect(client, "Server connection closed."));

    // Also stop local playback when switching servers behind a proxy (play -> configuration).
    ClientConfigurationConnectionEvents.START.register(
        (handler, client) -> stopAllOnDisconnect(client, "Reconfiguring server connection."));
  }

  private static void stopAllOnDisconnect(Minecraft client, String reason) {
    VibesInDev.LOGGER.info(reason + " Stopping local music playback.");

    // Abort async decoder and wake blocked stream readers immediately before main-thread cleanup.
    MusicAudioPlayer.abortAsync();
    MusicStreamBuffer.stopCurrent();

    if (client.isSameThread()) {
      MusicAudioPlayer.stop();
    } else {
      client.execute(MusicAudioPlayer::stop);
    }
  }

  public static void sendHello() {
    byte[] packet = ByteBuffer.allocate(5).put(OP_HELLO).putInt(PROTOCOL_VERSION).array();
    ClientPlayNetworking.send(new MusicPayload(packet));
    VibesInDev.LOGGER.info("Sent Fabric client HELLO.");
  }

  private static void handleServerMessage(byte[] data) {
    if (data == null || data.length < 1) {
      return;
    }

    int opcode = data[0] & 0xFF;

    try {
      switch (opcode) {
        case OP_HELLO_ACK -> handleHelloAck(data);
        case OP_START -> handleStart(data);
        case OP_DATA -> handleData(data);
        case OP_END -> handleEnd(data);
        case OP_STOP -> handleStop(data);
        case OP_PAUSE -> handlePlaybackToggle(data, MusicAudioPlayer::pause, "PAUSE");
        case OP_RESUME -> handlePlaybackToggle(data, MusicAudioPlayer::resume, "RESUME");
        case OP_VOLUME -> handleVolume(data);
        case OP_SEEK -> handleSeek(data);
        case OP_SYNC -> handleSync(data);
        case OP_RECONNECT_STATUS -> handleReconnectStatus(data);

        default -> VibesInDev.LOGGER.info("Unknown music packet opcode: " + opcode);
      }
    } catch (Exception e) {
      VibesInDev.LOGGER.error("Failed to process music packet", e);
    }
  }

  private static void handleHelloAck(byte[] data) {
    if (data.length < 5) {
      return;
    }

    int version = ByteBuffer.wrap(data, 1, 4).getInt();
    VibesInDev.LOGGER.info("Server HELLO_ACK received. Protocol " + version);

    // Ask the server if any music is currently playing in our party
    sendReconnectQuery();
  }

  private static void handleStart(byte[] data) throws IOException {
    if (data.length < MIN_START_PACKET_BYTES) {
      return;
    }

    DataInputStream in = new DataInputStream(new ByteArrayInputStream(data, 1, data.length - 1));

    UUID streamId = new UUID(in.readLong(), in.readLong());

    long totalBytes = in.readLong();
    int chunkSize = in.readInt();
    int totalChunks = in.readInt();
    long durationSeconds = in.readLong();

    // Server sends title/artist as: int(length) + raw UTF-8 bytes
    String title = readUtfString(in, 4);
    String artist = (title != null) ? readUtfString(in, 0) : null;
    if (artist == null) {
      return;
    }

    VibesInDev.LOGGER.info("MUSIC START: " + title + " - " + artist + " (" + durationSeconds + "s)");
    VibesInDev.LOGGER.info("Stream size: " + totalBytes + " bytes, " + totalChunks + " chunks.");
    VibesInDev.LOGGER.info("Server chunk size: " + chunkSize);

    MusicStreamBuffer.begin(streamId, totalBytes, title, artist);
  }

  private static String readUtfString(DataInputStream in, int minRemainingAfter)
      throws IOException {
    if (in.available() < 4) {
      return null;
    }
    int len = in.readInt();
    if (len < 0 || len > MAX_METADATA_BYTES || in.available() < len + minRemainingAfter) {
      return null;
    }
    byte[] bytes = new byte[len];
    in.readFully(bytes);
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static UUID readUuid(byte[] data, int offset) {
    ByteBuffer buf = ByteBuffer.wrap(data, offset, 16);
    return new UUID(buf.getLong(), buf.getLong());
  }

  private static void triggerPlaybackIfReady(UUID streamId) {
    if (MusicStreamBuffer.hasReadyAudio(256 * 1024)) {
      UUID activeStreamId = MusicAudioPlayer.getCurrentStreamId();
      if (!MusicAudioPlayer.isPlaying() || !streamId.equals(activeStreamId)) {
        Minecraft.getInstance().execute(MusicAudioPlayer::play);
      }
    }
  }

  private static void handleData(byte[] data) {
    if (data.length <= DATA_HEADER_BYTES) {
      return;
    }

    ByteBuffer buf = ByteBuffer.wrap(data, 1, 20);
    UUID streamId = new UUID(buf.getLong(), buf.getLong());
    int sequence = buf.getInt();
    if (sequence < 0) {
      return;
    }

    int audioLength = data.length - DATA_HEADER_BYTES;
    if (audioLength <= 0
        || !MusicStreamBuffer.append(streamId, sequence, data, DATA_HEADER_BYTES, audioLength)) {
      return;
    }

    /*
     * Network callbacks must not manipulate Minecraft's
     * SoundManager directly. Schedule playback on the
     * client thread.
     */
    triggerPlaybackIfReady(streamId);
  }

  private static void handleEnd(byte[] data) {
    if (data.length < 17) {
      return;
    }

    UUID streamId = readUuid(data, 1);

    MusicStreamBuffer.end(streamId);
    triggerPlaybackIfReady(streamId);

    VibesInDev.LOGGER.info("MUSIC END packet received.");
  }

  private static void handleStop(byte[] data) {
    if (data.length < 17) {
      return;
    }

    UUID streamId = readUuid(data, 1);

    MusicStreamBuffer.StreamSession session = MusicStreamBuffer.current();
    UUID activeStreamId = MusicAudioPlayer.getCurrentStreamId();
    if ((activeStreamId != null && activeStreamId.equals(streamId))
        || (activeStreamId == null
            && (session == null || session.streamId().equals(streamId)))) {
      MusicAudioPlayer.abortAsync();
    }
    MusicStreamBuffer.stop(streamId);

    Minecraft.getInstance().execute(() -> MusicAudioPlayer.stopIfStream(streamId));

    VibesInDev.LOGGER.info("MUSIC STOP packet received.");
  }

  private static void handlePlaybackToggle(byte[] data, Runnable action, String label) {
    if (data.length < 17) {
      return;
    }

    UUID streamId = readUuid(data, 1);
    MusicStreamBuffer.StreamSession session = MusicStreamBuffer.current();
    if (session == null || !session.streamId().equals(streamId)) {
      return;
    }

    Minecraft.getInstance().execute(action);
    VibesInDev.LOGGER.info("MUSIC " + label + " packet received.");
  }

  private static void handleVolume(byte[] data) {
    if (data.length < 5) {
      return;
    }

    float rawVolume = Float.intBitsToFloat(ByteBuffer.wrap(data, 1, 4).getInt());
    if (!Float.isFinite(rawVolume)) {
      return;
    }
    float volume = Math.max(0.0F, Math.min(1.0F, rawVolume));

    Minecraft.getInstance().execute(() -> MusicAudioPlayer.setVolume(volume));

    VibesInDev.LOGGER.info("Volume changed to " + Math.round(volume * 100.0F) + "%");
  }

  private static void handleSeek(byte[] data) {
    // OP_SEEK: UUID(16) + positionMs(8)
    if (data.length < 25) {
      return;
    }

    ByteBuffer buf = ByteBuffer.wrap(data, 1, 24);
    UUID streamId = new UUID(buf.getLong(), buf.getLong());
    long positionMs = buf.getLong();

    MusicStreamBuffer.StreamSession session = MusicStreamBuffer.current();
    if (session == null || !session.streamId().equals(streamId)) {
      return;
    }

    // Seek: stop current playback and resume from the requested position
    Minecraft.getInstance().execute(() -> MusicAudioPlayer.seekTo(positionMs));

    VibesInDev.LOGGER.info("MUSIC SEEK to " + positionMs + "ms received.");
  }

  private static void handleSync(byte[] data) throws IOException {
    // OP_SYNC: opcode(1) + sessionId(16) + trackId(UTF >= 2) + state(1) + positionMs(8)
    if (data.length < MIN_SYNC_PACKET_BYTES) {
      return;
    }

    int utfLen = Short.toUnsignedInt(ByteBuffer.wrap(data, 17, 2).getShort());
    if (data.length < MIN_SYNC_PACKET_BYTES + utfLen) {
      return;
    }

    DataInputStream in = new DataInputStream(new ByteArrayInputStream(data, 1, data.length - 1));

    UUID sessionId = new UUID(in.readLong(), in.readLong());

    String trackId = in.readUTF();
    if (in.available() < 9) {
      return;
    }
    byte state = in.readByte();
    long positionMs = in.readLong();

    VibesInDev.LOGGER.info(
        "SYNC: session="
            + sessionId
            + " track="
            + trackId
            + " state="
            + state
            + " pos="
            + positionMs
            + "ms");

    if (state == 1 && positionMs >= 0) {
      MusicStreamBuffer.StreamSession session = MusicStreamBuffer.current();
      UUID activeStreamId = MusicAudioPlayer.getCurrentStreamId();
      if (session != null
          && sessionId.equals(activeStreamId)
          && session.streamId().equals(activeStreamId)
          && shouldResync(activeStreamId, positionMs)) {
        Minecraft.getInstance()
            .execute(
                () -> {
                  if (shouldResync(activeStreamId, positionMs)) {
                    VibesInDev.LOGGER.info(
                        "Resyncing playback drift: local="
                            + MusicAudioPlayer.getPositionMs()
                            + "ms, server="
                            + positionMs
                            + "ms");
                    MusicAudioPlayer.seekTo(positionMs);
                  }
                });
      }
    }
  }

  private static boolean shouldResync(UUID activeStreamId, long positionMs) {
    return activeStreamId != null
        && activeStreamId.equals(MusicAudioPlayer.getCurrentStreamId())
        && MusicAudioPlayer.isPlaying()
        && !MusicAudioPlayer.isPaused()
        && !MusicAudioPlayer.isRecovering()
        && MusicAudioPlayer.getLastBytesPerSecond() > 0
        && Math.abs(MusicAudioPlayer.getPositionMs() - positionMs) > 2000L;
  }

  /**
   * Sends OP_END to the server, signalling that local playback has finished so the server can
   * advance the queue to the next track.
   */
  public static void sendPlaybackFinished(UUID streamId) {
    if (streamId == null) {
      return;
    }

    byte[] packet =
        ByteBuffer.allocate(17)
            .put(OP_END)
            .putLong(streamId.getMostSignificantBits())
            .putLong(streamId.getLeastSignificantBits())
            .array();

    Minecraft minecraft = Minecraft.getInstance();
    if (minecraft.getConnection() != null) {
      ClientPlayNetworking.send(new MusicPayload(packet));
      VibesInDev.LOGGER.info("Sent playback-finished signal to server for stream " + streamId);
    }
  }

  /** Sends OP_RECONNECT_QUERY to the server, asking if any party music is playing. */
  public static void sendReconnectQuery() {
    Minecraft mc = Minecraft.getInstance();
    if (mc.getConnection() != null) {
      ClientPlayNetworking.send(new MusicPayload(new byte[] {OP_RECONNECT_QUERY}));
      VibesInDev.LOGGER.info("Sent party music reconnect query to server.");
    }
  }

  private static void handleReconnectStatus(byte[] data) throws IOException {
    if (data.length < MIN_RECONNECT_STATUS_BYTES) {
      return;
    }

    DataInputStream in = new DataInputStream(new ByteArrayInputStream(data, 1, data.length - 1));
    byte status = in.readByte();
    long positionMs = in.readLong();
    long durationSeconds = in.readLong();

    if (status == 1 || status == 2) {
      String title = readUtfString(in, 4);
      String artist = (title != null) ? readUtfString(in, 4) : null;
      String owner = (artist != null) ? readUtfString(in, 0) : null;
      if (owner == null) {
        return;
      }

      VibesInDev.LOGGER.info(
          "Active party music found on reconnect! Resuming: "
              + title
              + " - "
              + artist
              + " (owner: "
              + owner
              + ", duration: "
              + durationSeconds
              + "s) at "
              + positionMs
              + "ms");
    } else {
      VibesInDev.LOGGER.info("No active party music on reconnect.");
    }
  }
}
