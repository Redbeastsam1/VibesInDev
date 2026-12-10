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

  public static String formatNowPlayingActionBar(Track track) {
    if (track == null) {
      return "";
    }
    return ChatColor.GOLD
        + "🎵 "
        + ChatColor.YELLOW
        + "Now Playing: "
        + ChatColor.WHITE
        + track.title()
        + ChatColor.GRAY
        + " • "
        + ChatColor.AQUA
        + track.artist()
        + ChatColor.DARK_GRAY
        + " ["
        + ChatColor.GRAY
        + track.durationText()
        + ChatColor.DARK_GRAY
        + "]";
  }

  public static String formatNowPlayingSummary(Track track, boolean party) {
    if (track == null) {
      return "";
    }
    return ChatColor.GREEN
        + "▶ "
        + ChatColor.WHITE
        + (party ? "Now playing: " + ChatColor.AQUA : "")
        + track.title()
        + ChatColor.GRAY
        + " — "
        + ChatColor.AQUA
        + track.artist();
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
    } catch (Throwable ignored) {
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

  public void broadcastPartyNowPlaying(MusicParty party, Track track) {
    if (track == null) {
      return;
    }
    String message = formatNowPlayingSummary(track, true);
    forEachOnlineMember(
        party,
        null,
        target -> {
          target.sendMessage(message);
          sendActionBarNotification(target, track);
        });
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

  public void sendResolving(Player player, String input, boolean party) {
    String prefix = party ? "Resolving party playlist/track " : "Resolving ";
    send(player, ChatColor.GRAY + prefix + ChatColor.AQUA + input + ChatColor.GRAY + "...");
  }

  public void sendSearching(Player player, String query) {
    send(
        player,
        ChatColor.GRAY + "Searching for " + ChatColor.AQUA + "\"" + query + "\"" + ChatColor.GRAY + "...");
  }

  public void sendFoundTrack(Player player, Track track, boolean includeActionBar) {
    if (player == null || track == null) {
      return;
    }
    player.sendMessage(
        ChatColor.GRAY
            + "Found: "
            + ChatColor.AQUA
            + track.title()
            + ChatColor.GRAY
            + " — "
            + ChatColor.AQUA
            + track.artist());
    if (includeActionBar) {
      sendActionBarNotification(player, track);
    }
  }

  public void sendNoTracksFound(Player player, boolean party) {
    send(player, ChatColor.YELLOW + (party ? "No party tracks were found." : "No tracks were found."));
  }

  public void sendQueuedCount(Player player, int count, boolean party) {
    send(
        player,
        ChatColor.GREEN
            + "✓ "
            + ChatColor.WHITE
            + "Queued "
            + ChatColor.AQUA
            + count
            + ChatColor.WHITE
            + (party ? " additional party tracks." : " additional tracks."));
  }

  public void sendAddedToQueue(Player player, Track track, boolean party) {
    if (track != null) {
      send(
          player,
          ChatColor.GREEN
              + "✓ "
              + ChatColor.WHITE
              + (party ? "Added to party queue: " : "Added to queue: ")
              + ChatColor.AQUA
              + track.title());
    }
  }

  public void sendPreparing(Player player, Track track, boolean party) {
    if (track != null) {
      sendOnline(
          player,
          ChatColor.GRAY
              + (party ? "Preparing party track " : "Preparing ")
              + ChatColor.AQUA
              + track.title()
              + ChatColor.GRAY
              + "...");
    }
  }

  public void sendNowPlaying(Player player, Track track) {
    if (track != null) {
      send(player, formatNowPlayingSummary(track, false));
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

  public void sendPlaybackStartFailed(Player player, boolean party) {
    if (party) {
      sendOnline(
          player,
          ChatColor.RED
              + "Could not start party playback. "
              + "No party members have the VibesInDev client.");
    } else {
      send(player, ChatColor.RED + "Could not start music playback.");
    }
  }

  public void sendResolveError(Player player, String message) {
    send(player, ChatColor.RED + "✕ " + ChatColor.WHITE + "Could not find/play that song: " + message);
  }

  public void sendNoNextTrack(Player player, boolean party) {
    send(player, ChatColor.YELLOW + (party ? "There is no next party track." : "There is no next track."));
  }

  public void sendNoPreviousTrack(Player player, boolean party) {
    send(
        player,
        ChatColor.YELLOW + (party ? "There is no previous party track." : "There is no previous track."));
  }

  public void sendRestarted(Player player) {
    send(player, ChatColor.YELLOW + "⏮ Restarted track from beginning.");
  }

  public void broadcastPartyRestarted(MusicParty party) {
    broadcastParty(party, ChatColor.YELLOW + "⏮ Restarted track from beginning.");
  }

  public void sendStopped(Player player, boolean party) {
    send(player, ChatColor.RED + "■ " + ChatColor.WHITE + (party ? "Party music stopped." : "Music stopped."));
  }

  public void sendPaused(Player player, Track track) {
    String title = (track != null) ? track.title() : "Music";
    sendActionBarStatus(player, ChatColor.YELLOW + "⏸ Paused: " + ChatColor.WHITE + title);
  }

  public void sendResumed(Player player, Track track) {
    String title = (track != null) ? track.title() : "Music";
    sendActionBarStatus(player, ChatColor.GREEN + "▶ Resumed: " + ChatColor.WHITE + title);
  }

  public void sendPartyPaused(Player actor, MusicParty party) {
    sendPartyPauseState(actor, party, true);
  }

  public void sendPartyResumed(Player actor, MusicParty party) {
    sendPartyPauseState(actor, party, false);
  }

  private void sendPartyPauseState(Player actor, MusicParty party, boolean paused) {
    send(
        actor,
        paused ? ChatColor.YELLOW + "Ⅱ Party music paused." : ChatColor.GREEN + "▶ Party music resumed.");
    String title =
        (party != null && party.getCurrentTrack() != null)
            ? party.getCurrentTrack().title()
            : "Party Music";
    broadcastPartyActionBar(
        party,
        (paused ? ChatColor.YELLOW + "⏸ Party Paused: " : ChatColor.GREEN + "▶ Party Resumed: ")
            + ChatColor.WHITE
            + title);
  }

  public void sendSeeked(Player player, long positionMs) {
    send(player, ChatColor.GRAY + "Seeked to " + (positionMs / 1000) + "s.");
  }

  public void broadcastPartySeeked(MusicParty party, Player actor, long positionMs) {
    if (actor == null) {
      return;
    }
    String seekMsg =
        ChatColor.LIGHT_PURPLE + "[Party] " + ChatColor.GRAY + actor.getName() + " seeked to " + (positionMs / 1000) + "s.";
    actor.sendMessage(seekMsg);
    broadcastParty(party, seekMsg, actor.getUniqueId());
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
    send(player, ChatColor.LIGHT_PURPLE + "♫ Autoplay: Finding next recommended track...");
  }

  public void broadcastPartyAutoplayFinding(MusicParty party) {
    broadcastParty(party, ChatColor.LIGHT_PURPLE + "♫ Party Autoplay: Finding next recommended track...");
  }

  public void sendAutoplayNothingNew(Player player) {
    send(player, ChatColor.LIGHT_PURPLE + "♫ Autoplay: Nothing new to play right now.");
  }

  public void broadcastPartyAutoplayNothingNew(MusicParty party) {
    broadcastParty(party, ChatColor.LIGHT_PURPLE + "♫ Party Autoplay: Nothing new to play right now.");
  }

  public void broadcastPartyAutoplayPick(MusicParty party, Track track) {
    if (track != null) {
      broadcastParty(
          party,
          ChatColor.LIGHT_PURPLE
              + "♫ Party Autoplay: "
              + ChatColor.WHITE
              + track.title()
              + ChatColor.GRAY
              + " by "
              + ChatColor.WHITE
              + track.artist()
              + ChatColor.DARK_GRAY
              + " (Recommended)");
    }
  }

  public void sendPlaylistEmpty(Player player) {
    send(player, ChatColor.RED + "Playlist is empty.");
  }

  public void sendPartyPlaylistOwnerOnly(Player player) {
    send(player, ChatColor.RED + "Only the party owner can start playlists for the party.");
  }

  public void sendPlaylistStarted(Player player, String playlistName, int trackCount) {
    send(player, formatPlaylistStarted("[VibesInDev] ", playlistName, trackCount));
  }

  public void broadcastPartyPlaylistStarted(MusicParty party, String playlistName, int trackCount) {
    broadcastParty(party, formatPlaylistStarted("[Party] ", playlistName, trackCount));
  }

  private static String formatPlaylistStarted(String prefix, String playlistName, int trackCount) {
    return ChatColor.GOLD
        + prefix
        + ChatColor.GREEN
        + "Started playlist: "
        + ChatColor.AQUA
        + playlistName
        + ChatColor.GRAY
        + " ("
        + trackCount
        + " tracks)";
  }
}
