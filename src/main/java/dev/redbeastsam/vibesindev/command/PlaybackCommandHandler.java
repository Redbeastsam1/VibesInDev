package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.gui.GuiUtils;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.queue.RepeatMode;
import dev.redbeastsam.vibesindev.recommendation.RankedPick;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

final class PlaybackCommandHandler {
  private final VibesInDevPlugin plugin;

  PlaybackCommandHandler(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  boolean handleAutoplay(CommandSender sender, String[] args) {
    Player player = CommandUtils.requirePlayer(sender);
    if (player == null || !CommandUtils.requirePerm(player, "vibesindev.use")) return true;
    if (plugin.recommendations() == null) {
      player.sendMessage(ChatColor.RED + "Recommendation system is not available.");
      return true;
    }

    boolean enable;
    if (args.length >= 2) {
      if (args[1].equalsIgnoreCase("on")) {
        enable = true;
      } else if (args[1].equalsIgnoreCase("off")) {
        enable = false;
      } else {
        player.sendMessage(ChatColor.RED + "Usage: /music autoplay [on|off]");
        return true;
      }
    } else {
      enable = !plugin.recommendations().isAutoplayEnabled(player.getUniqueId());
    }

    plugin.recommendations().setAutoplay(player.getUniqueId(), enable);
    player.sendMessage(
        (enable ? ChatColor.GREEN + "✓ " : ChatColor.GRAY + "○ ")
            + ChatColor.WHITE
            + "Autoplay "
            + (enable ? ChatColor.GREEN + "enabled." : ChatColor.GRAY + "disabled."));
    return true;
  }

  private MusicParty playerParty(Player player) {
    return plugin.parties() != null ? plugin.parties().getPartyByPlayer(player.getUniqueId()) : null;
  }

  private Track resolveCurrentTrack(Player player, MusicParty party) {
    if (party != null && party.getCurrentTrack() != null) {
      return party.getCurrentTrack();
    }
    var session = plugin.playback().getSession(player.getUniqueId());
    return session != null ? session.getTrack() : null;
  }

  boolean handleLike(CommandSender sender) {
    Player player = CommandUtils.requirePlayer(sender);
    if (player == null || !CommandUtils.requirePerm(player, "vibesindev.use")) return true;
    Track track = resolveCurrentTrack(player, playerParty(player));
    if (track == null) {
      player.sendMessage(ChatColor.YELLOW + "No track is currently playing.");
      return true;
    }
    GuiUtils.toggleLike(plugin, player, track);
    return true;
  }

  boolean handleDislike(CommandSender sender) {
    Player player = CommandUtils.requirePlayer(sender);
    if (player == null || !CommandUtils.requirePerm(player, "vibesindev.use")) return true;
    MusicParty party = playerParty(player);
    Track track = resolveCurrentTrack(player, party);
    if (track == null) {
      player.sendMessage(ChatColor.YELLOW + "No track is currently playing.");
      return true;
    }
    GuiUtils.dislikeTrack(plugin, player, party, track, "Skipping party track...");
    return true;
  }

  void volume(Player player, String[] args) {
    if (args.length < 2) {
      float current = plugin.network().getVolume(player);
      player.sendMessage(
          ChatColor.GOLD
              + "[VibesInDev] "
              + ChatColor.YELLOW
              + "Current volume: "
              + ChatColor.AQUA
              + Math.round(current * 100)
              + "%"
              + ChatColor.GRAY
              + " (Use "
              + ChatColor.WHITE
              + "/music volume <0-100>"
              + ChatColor.GRAY
              + " to change)");
      return;
    }

    try {
      int percent = Integer.parseInt(args[1]);
      if (percent < 0 || percent > 100) {
        player.sendMessage(ChatColor.RED + "Volume must be between 0 and 100.");
        return;
      }
      plugin.network().setVolume(player, percent / 100.0F);
      player.sendMessage(
          ChatColor.GOLD
              + "[VibesInDev] "
              + ChatColor.GREEN
              + "Volume set to "
              + ChatColor.AQUA
              + percent
              + "%"
              + ChatColor.GRAY
              + " (saved persistently)");
    } catch (NumberFormatException e) {
      player.sendMessage(ChatColor.RED + "Invalid volume percentage: " + args[1]);
    }
  }

  void play(Player player, String[] args) {
    if (!CommandUtils.requirePerm(player, "vibesindev.play")) return;
    if (args.length < 2) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music play <song name or URL>");
      return;
    }
    plugin.playback().playInput(player, String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
  }

  void nowPlaying(Player player) {
    MusicParty party = playerParty(player);
    if (party != null) {
      Track track = party.getCurrentTrack();
      if (track == null) {
        player.sendMessage(ChatColor.YELLOW + "No party music is currently playing.");
        return;
      }
      sendNowPlaying(player, ChatColor.LIGHT_PURPLE + "♫ Party Now Playing", track);
      return;
    }

    Track track = plugin.playback().current(player);
    if (track == null) {
      player.sendMessage(ChatColor.YELLOW + "Nothing is currently playing.");
      return;
    }
    sendNowPlaying(player, ChatColor.AQUA + "♫ Now Playing", track);
  }

  private void sendNowPlaying(Player player, String header, Track track) {
    player.sendMessage(header);
    player.sendMessage(ChatColor.WHITE + track.title());
    player.sendMessage(ChatColor.GRAY + "Artist: " + ChatColor.WHITE + track.artist());
    player.sendMessage(ChatColor.GRAY + "Duration: " + ChatColor.WHITE + track.durationText());
  }

  void shuffle(Player player) {
    MusicParty party = playerParty(player);
    if (party != null) {
      if (!party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + "Only the party owner can change shuffle.");
        return;
      }
      GuiUtils.applyPartyShuffle(plugin, player, party);
      return;
    }

    boolean isShuffle = !plugin.queues().isShuffle(player.getUniqueId());
    plugin.queues().setShuffle(player.getUniqueId(), isShuffle);
    player.sendMessage(
        ChatColor.GREEN + "Queue shuffle is now " + (isShuffle ? "ON" : "OFF") + ".");
  }

  void repeat(Player player, String[] args) {
    if (args.length < 2) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music repeat <off|track|queue>");
      return;
    }

    MusicParty party = playerParty(player);
    if (party != null) {
      if (!party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + "Only the party owner can change repeat mode.");
        return;
      }
      MusicParty.RepeatMode partyMode;
      switch (args[1].toLowerCase()) {
        case "off" -> partyMode = MusicParty.RepeatMode.OFF;
        case "track", "one" -> partyMode = MusicParty.RepeatMode.ONE;
        case "queue", "all" -> partyMode = MusicParty.RepeatMode.ALL;
        default -> {
          player.sendMessage(ChatColor.YELLOW + "Use off, track, or queue.");
          return;
        }
      }
      GuiUtils.applyPartyRepeat(plugin, player, party, partyMode);
      return;
    }

    RepeatMode mode;
    switch (args[1].toLowerCase()) {
      case "off" -> mode = RepeatMode.OFF;
      case "track", "one" -> mode = RepeatMode.TRACK;
      case "queue", "all" -> mode = RepeatMode.QUEUE;
      default -> {
        player.sendMessage(ChatColor.YELLOW + "Use off, track, or queue.");
        return;
      }
    }
    plugin.queues().setRepeatMode(player.getUniqueId(), mode);
    player.sendMessage(ChatColor.GREEN + "Repeat mode set to " + mode.name() + ".");
  }

  void seek(Player player, String[] args) {
    if (!CommandUtils.requirePerm(player, "vibesindev.seek")) return;
    if (args.length < 2) {
      player.sendMessage(ChatColor.RED + "Usage: /music seek <time>");
      return;
    }
    long ms = CommandUtils.parseTime(args[1]);
    if (ms < 0) {
      player.sendMessage(ChatColor.RED + "Invalid time format. Use seconds or MM:SS.");
      return;
    }
    if (playerParty(player) != null) plugin.playback().partySeek(player, ms);
    else plugin.playback().seek(player, ms);
  }

  void skip(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.skip")) return;
    if (playerParty(player) != null) plugin.playback().partyNext(player);
    else plugin.playback().next(player);
  }

  void previous(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.skip")) return;
    if (playerParty(player) != null) plugin.playback().partyPrevious(player);
    else plugin.playback().previous(player);
  }

  void pause(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.pause")) return;
    if (playerParty(player) != null) {
      plugin.playback().partyPause(player);
      return;
    }
    if (!plugin.network().isPlaying(player)) {
      player.sendMessage(ChatColor.YELLOW + "No music is currently playing.");
      return;
    }
    if (plugin.network().isPaused(player)) {
      player.sendMessage(ChatColor.YELLOW + "Music is already paused.");
      return;
    }
    plugin.playback().pause(player);
    player.sendMessage(ChatColor.YELLOW + ". Music paused.");
  }

  void resume(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.pause")) return;
    if (playerParty(player) != null) {
      plugin.playback().partyResume(player);
      return;
    }
    if (!plugin.network().isPlaying(player)) {
      player.sendMessage(ChatColor.YELLOW + "No music is currently playing.");
      return;
    }
    if (!plugin.network().isPaused(player)) {
      player.sendMessage(ChatColor.YELLOW + "Music is already playing.");
      return;
    }
    plugin.playback().resume(player);
    player.sendMessage(ChatColor.GREEN + "▶ Music resumed.");
  }

  void stop(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.stop")) return;
    if (playerParty(player) != null) plugin.playback().partyStop(player);
    else plugin.playback().stop(player);
  }

  void why(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.use")) return;
    if (plugin.recommendations() == null) {
      player.sendMessage(ChatColor.RED + "Recommendation engine is not available.");
      return;
    }

    UUID targetUuid = player.getUniqueId();
    MusicParty party = playerParty(player);
    if (party != null && party.getMemberCount() > 1) {
      targetUuid = party.getPartyId();
    }

    RankedPick pick = plugin.recommendations().getLastAutoplayPick(targetUuid);
    if (pick == null) {
      pick = plugin.recommendations().getLastAutoplayPick(player.getUniqueId());
    }
    if (pick == null) {
      player.sendMessage(
          ChatColor.YELLOW + "No recent autoplay recommendation found for this session.");
      return;
    }

    player.sendMessage(ChatColor.LIGHT_PURPLE + "✦ Autoplay Recommendation Explanation ✦");
    player.sendMessage(
        ChatColor.GRAY
            + "Track: "
            + ChatColor.WHITE
            + pick.track().title()
            + ChatColor.GRAY
            + " by "
            + ChatColor.WHITE
            + pick.track().artist());
    player.sendMessage(
        ChatColor.GRAY
            + "Mode: "
            + ChatColor.AQUA
            + pick.mode().name()
            + ChatColor.GRAY
            + " | Source: "
            + ChatColor.GREEN
            + pick.source().name());
    player.sendMessage(
        ChatColor.GRAY
            + "Final Score: "
            + ChatColor.YELLOW
            + String.format(Locale.ROOT, "%.3f", pick.score()));
    if (pick.reason() != null && !pick.reason().isBlank()) {
      player.sendMessage(ChatColor.GRAY + "Reason: " + ChatColor.GOLD + pick.reason());
    }
  }
}
