package dev.redbeastsam.vibesindev.playback;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.ChatColor;
import org.bukkit.Server;
import org.bukkit.entity.Player;

/**
 * Consolidates chat, action-bar, duration/progress formatting, and party broadcast messaging for
 * playback operations.
 */
public final class PlaybackMessaging {
  private static final int DEFAULT_PROGRESS_BAR_WIDTH = 16;

  private final VibesInDevPlugin plugin;
  private final Server server;

  public PlaybackMessaging(VibesInDevPlugin plugin) {
    this(Objects.requireNonNull(plugin, "plugin"), null);
  }

  PlaybackMessaging(Server server) {
    this(null, Objects.requireNonNull(server, "server"));
  }

  private PlaybackMessaging(VibesInDevPlugin plugin, Server server) {
    this.plugin = plugin;
    this.server = server;
  }

  private Server server() {
    return plugin != null ? plugin.getServer() : server;
  }

  // ============================================================
  // FORMATTING HELPERS
  // ============================================================

  public static String formatDuration(long totalSeconds) {
    long clamped = Math.max(0L, totalSeconds);
    long hours = clamped / 3600L;
    long minutes = (clamped % 3600L) / 60L;
    long seconds = clamped % 60L;
    return hours > 0
        ? "%02d:%02d:%02d".formatted(hours, minutes, seconds)
        : "%02d:%02d".formatted(minutes, seconds);
  }

  public static String formatDurationMs(long durationMs) {
    return formatDuration(Math.max(0L, durationMs) / 1000L);
  }

  public static String formatProgressBar(long positionMs, long durationMs) {
    return formatProgressBar(positionMs, durationMs, DEFAULT_PROGRESS_BAR_WIDTH);
  }

  public static String formatProgressBar(long positionMs, long durationMs, int barWidth) {
    int width = Math.max(1, barWidth);
    long clampedPos = Math.max(0L, positionMs);
    if (durationMs > 0) {
      clampedPos = Math.min(clampedPos, durationMs);
    }

    int filled =
        (durationMs > 0)
            ? (int) Math.min(width, Math.round(((double) clampedPos / durationMs) * width))
            : 0;

    StringBuilder bar = new StringBuilder();
    bar.append(ChatColor.DARK_GRAY).append("[");
    bar.append(ChatColor.AQUA);
    for (int i = 0; i < filled; i++) {
      bar.append("█");
    }
    bar.append(ChatColor.GRAY);
    for (int i = filled; i < width; i++) {
      bar.append("░");
    }
    bar.append(ChatColor.DARK_GRAY).append("] ");
    bar.append(ChatColor.WHITE).append(formatDurationMs(clampedPos));
    bar.append(ChatColor.GRAY).append(" / ");
    bar.append(ChatColor.WHITE)
        .append(durationMs > 0 ? formatDurationMs(durationMs) : "Unknown");
    return bar.toString();
  }

  // Keep HUD text short, including long upload titles and supplementary Unicode characters.
  static String compact(String value, int limit) {
    if (value == null) return "";
    String text = ChatColor.stripColor(value).replaceAll("\\s+", " ").trim();
    if (text.codePointCount(0, text.length()) <= limit) return text;
    return text.substring(0, text.offsetByCodePoints(0, limit - 1)).stripTrailing() + "…";
  }

  public static String formatNowPlayingActionBar(Track track) {
    return formatPlaying(track, false, false);
  }

  static String formatPlaying(Track track, boolean party, boolean autoplay) {
    return formatTrack(track, party, autoplay, true);
  }

  private static String formatTrack(Track track, boolean party, boolean autoplay, boolean hud) {
    if (track == null) return "";
    String title = compact(track.title(), hud ? 48 : 160);
    String artist = compact(track.artist(), hud ? 24 : 64);
    String label = party ? (autoplay ? "Party autoplay" : "Party") : (autoplay ? "Autoplay" : "");
    return ChatColor.AQUA + "♫ " + (label.isEmpty() ? "" : label + ChatColor.GRAY + " · ")
        + ChatColor.WHITE + title
        + (artist.isEmpty() || artist.equalsIgnoreCase("Unknown")
            || title.regionMatches(true, 0, artist + " - ", 0, artist.length() + 3)
            ? "" : ChatColor.GRAY + " — " + artist);
  }

  public static String formatNowPlayingSummary(Track track, boolean party) {
    if (track == null) return "";
    return formatTrack(track, party, false, false) + ChatColor.GRAY + " · " + track.durationText();
  }

  // ============================================================
  // ACTION BAR & PARTY BROADCASTS
  // ============================================================

  public void sendActionBarNotification(Player player, Track track) {
    if (player != null && player.isOnline() && track != null) {
      sendActionBarStatus(player, formatNowPlayingActionBar(track));
    }
  }

  public void sendActionBarStatus(Player player, String message) {
    if (player == null || !player.isOnline() || message == null) {
      return;
    }
    try {
      player
          .spigot()
          .sendMessage(ChatMessageType.ACTION_BAR, TextComponent.fromLegacy(message));
    } catch (RuntimeException | LinkageError unavailable) {
      player.sendMessage(message);
    }
  }

  private void forEachOnlineMember(MusicParty party, UUID exceptUuid, Consumer<Player> action) {
    if (party == null) {
      return;
    }
    Server srv = server();
    if (srv == null) {
      return;
    }
    for (UUID member : party.getMembers()) {
      if (member == null || member.equals(exceptUuid)) {
        continue;
      }
      Player target = srv.getPlayer(member);
      if (target != null && target.isOnline()) {
        action.accept(target);
      }
    }
  }

  private static void send(Player player, String message) {
    if (player != null) {
      player.sendMessage(message);
    }
  }

  private static void sendOnline(Player player, String message) {
    if (player != null && player.isOnline()) {
      player.sendMessage(message);
    }
  }

  /** Sends a chat message to every online member of a party. */
  public void broadcastParty(MusicParty party, String message) {
    broadcastParty(party, message, null);
  }

  /**
   * Sends a chat message to every online member of a party, optionally excluding {@code exceptUuid}.
   */
  public void broadcastParty(MusicParty party, String message, UUID exceptUuid) {
    if (message != null) {
      forEachOnlineMember(party, exceptUuid, target -> target.sendMessage(message));
    }
  }

  /** Sends an action-bar status message to every online member of a party. */
  public void broadcastPartyActionBar(MusicParty party, String message) {
    if (message != null) {
      forEachOnlineMember(party, null, target -> sendActionBarStatus(target, message));
    }
  }

  public void sendNowPlaying(Player player, Track track, boolean party, boolean autoplay) {
    if (track != null) sendActionBarStatus(player, formatPlaying(track, party, autoplay));
  }

  // ============================================================
  // PLAYBACK STATUS & FEEDBACK MESSAGES
  // ============================================================

  public void sendRateLimited(Player player) {
    send(player, ChatColor.RED + "You are making too many requests. Please slow down.");
  }

  public void sendBlankInput(Player player) {
    send(player, ChatColor.RED + "✕ " + ChatColor.WHITE + "Enter a song name or URL.");
  }

  public void sendSpotifyPermissionDenied(Player player, boolean playlist) {
    send(
        player,
        playlist
            ? ChatColor.RED + "You do not have permission to play Spotify playlists."
            : ChatColor.RED + "You do not have permission to play Spotify links.");
  }

  public void sendSearching(Player player, boolean link) {
    sendActionBarStatus(player, ChatColor.GRAY + (link ? "Opening music link…" : "Searching for music…"));
  }

  public void sendNoTracksFound(Player player, boolean party) {
    send(player, ChatColor.YELLOW + (party ? "No party tracks were found." : "No tracks were found."));
  }

  public void sendQueuedCount(Player player, int count, boolean party, String playlistName) {
    String name = compact(playlistName, 36);
    send(player, ChatColor.GREEN + "✓ " + ChatColor.WHITE
        + (name.isEmpty() ? "" : name + ChatColor.GRAY + " · ")
        + "Queued " + count + (count == 1 ? " track" : " tracks") + (party ? " for the party" : ""));
  }

  public void sendAddedToQueue(Player player, Track track, boolean party) {
    if (track != null) {
      send(player, ChatColor.GREEN + "✓ " + (party ? "Party queue" : "Queued")
          + ChatColor.GRAY + " · " + ChatColor.WHITE + compact(track.title(), 55));
    }
  }

  public void sendPrepareFailed(Player player, Track track, boolean party) {
    if (track == null) {
      return;
    }
    String msg =
        ChatColor.RED + (party ? "Could not prepare party track " : "Could not prepare ") + track.title() + ".";
    if (party) {
      sendOnline(player, msg);
    } else {
      send(player, msg);
    }
  }

  public void sendPartyStartFailed(Player player) {
    sendOnline(player, ChatColor.RED + "No party members could start playback. Check the Fabric client.");
  }

  public void sendResolveError(Player player, String message) {
    send(player, ChatColor.RED + "Couldn’t play that song. " + ChatColor.WHITE + compact(message, 120));
  }

  public void sendNoNextTrack(Player player, boolean party) {
    send(player, ChatColor.YELLOW + (party ? "There is no next party track." : "There is no next track."));
  }

  public void sendNoPreviousTrack(Player player, boolean party) {
    send(
        player,
        ChatColor.YELLOW + (party ? "There is no previous party track." : "There is no previous track."));
  }

  public void sendStopped(Player player, boolean party) {
    sendActionBarStatus(player, ChatColor.GRAY + (party ? "Party music stopped" : "Music stopped"));
  }

  public void sendPaused(Player player, Track track) {
    sendActionBarStatus(player, pauseStatus(track, false, true));
  }

  public void sendResumed(Player player, Track track) {
    sendActionBarStatus(player, pauseStatus(track, false, false));
  }

  private static String pauseStatus(Track track, boolean party, boolean paused) {
    return (paused ? ChatColor.YELLOW + "Ⅱ " : ChatColor.GREEN + "▶ ")
        + (party ? "Party " : "") + (paused ? "Paused" : "Resumed")
        + (track == null ? "" : ChatColor.GRAY + " · " + ChatColor.WHITE + compact(track.title(), 48));
  }

  public void sendPartyPauseState(MusicParty party, boolean paused) {
    broadcastPartyActionBar(party, pauseStatus(party.getCurrentTrack(), true, paused));
  }

  public void sendSeeked(Player player, long positionMs) {
    sendActionBarStatus(player, ChatColor.AQUA + (positionMs == 0 ? "Restarted" : "▶ " + formatDurationMs(positionMs)));
  }

  public void broadcastPartySeeked(MusicParty party, Player actor, long positionMs) {
    if (actor == null) return;
    broadcastPartyActionBar(party, ChatColor.AQUA + actor.getName() + ChatColor.GRAY
        + (positionMs == 0 ? " restarted the song" : " skipped to " + formatDurationMs(positionMs)));
  }

  public void sendPartyNotInParty(Player player) {
    send(player, ChatColor.YELLOW + "You are not in a music party.");
  }

  public void sendPartyOwnerOnly(Player player) {
    send(player, ChatColor.RED + "Only the party owner can control party playback.");
  }

  public void sendPartyNothingPlaying(Player player) {
    send(player, ChatColor.YELLOW + "No party music is currently playing.");
  }

  public void sendPartyAlreadyPaused(Player player) {
    send(player, ChatColor.YELLOW + "Party music is already paused.");
  }

  public void sendPartyAlreadyPlaying(Player player) {
    send(player, ChatColor.YELLOW + "Party music is already playing.");
  }

  public void sendAutoplayFinding(Player player) {
    sendActionBarStatus(player, ChatColor.GRAY + "Finding the next song…");
  }

  public void broadcastPartyAutoplayFinding(MusicParty party) {
    broadcastPartyActionBar(party, ChatColor.GRAY + "Finding the next song…");
  }

  public void sendAutoplayNothingNew(Player player) {
    send(player, ChatColor.LIGHT_PURPLE + "♫ Autoplay: Nothing new to play right now.");
  }

  public void broadcastPartyAutoplayNothingNew(MusicParty party) {
    broadcastParty(party, ChatColor.LIGHT_PURPLE + "♫ Party Autoplay: Nothing new to play right now.");
  }

  public void sendPlaylistEmpty(Player player) {
    send(player, ChatColor.RED + "Playlist is empty.");
  }

  public void sendPartyPlaylistOwnerOnly(Player player) {
    send(player, ChatColor.RED + "Only the party owner can start playlists for the party.");
  }
}
