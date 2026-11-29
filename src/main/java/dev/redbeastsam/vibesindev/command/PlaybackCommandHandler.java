package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.party.MusicPartyManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.hover.content.Text;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;


final class PlaybackCommandHandler {
  private final VibesInDevPlugin plugin;

  PlaybackCommandHandler(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  boolean handleAutoplay(CommandSender sender, String[] args) {
      if (!(sender instanceof Player player)) {
        sender.sendMessage(ChatColor.RED + "Only players can use this command.");
        return true;
      }
      if (!player.hasPermission("vibesindev.use")) {
        return CommandUtils.deny(player);
      }
      if (plugin.recommendations() == null) {
        player.sendMessage(ChatColor.RED + "Recommendation system is not available.");
        return true;
      }
      if (args.length >= 2) {
        boolean enable = args[1].equalsIgnoreCase("on");
        boolean disable = args[1].equalsIgnoreCase("off");
        if (!enable && !disable) {
          player.sendMessage(ChatColor.RED + "Usage: /music autoplay [on|off]");
          return true;
        }
        plugin.recommendations().setAutoplay(player.getUniqueId(), enable);
        player.sendMessage(
            (enable ? ChatColor.GREEN + "✓ " : ChatColor.GRAY + "○ ")
                + ChatColor.WHITE
                + "Autoplay "
                + (enable ? ChatColor.GREEN + "enabled." : ChatColor.GRAY + "disabled."));
      } else {
        // Toggle
        boolean current = plugin.recommendations().isAutoplayEnabled(player.getUniqueId());
        boolean newState = !current;
        plugin.recommendations().setAutoplay(player.getUniqueId(), newState);
        player.sendMessage(
            (newState ? ChatColor.GREEN + "✓ " : ChatColor.GRAY + "○ ")
                + ChatColor.WHITE
                + "Autoplay "
                + (newState ? ChatColor.GREEN + "enabled." : ChatColor.GRAY + "disabled."));
      }
      return true;
  }

  private Track resolveCurrentTrack(Player player, MusicParty party) {
    if (party != null && party.getCurrentTrack() != null) {
      return party.getCurrentTrack();
    }
    dev.redbeastsam.vibesindev.playback.PlaybackSession session =
        plugin.playback().getSession(player.getUniqueId());
    return (session != null) ? session.getTrack() : null;
  }

  boolean handleLike(CommandSender sender) {
      if (!(sender instanceof Player player)) {
        sender.sendMessage(ChatColor.RED + "Only players can use this command.");
        return true;
      }
      if (!player.hasPermission("vibesindev.use")) {
        return CommandUtils.deny(player);
      }
      MusicParty party =
          (plugin.parties() != null) ? plugin.parties().getPartyByPlayer(player.getUniqueId()) : null;
      Track track = resolveCurrentTrack(player, party);
      if (track == null) {
        player.sendMessage(ChatColor.YELLOW + "No track is currently playing.");
        return true;
      }
      boolean isLiked = plugin.cache().isTrackLiked(player.getUniqueId(), track.id());
      boolean newLiked = !isLiked;
      plugin.cache().recordTrackLiked(player.getUniqueId(), track.id(), newLiked);
      if (newLiked) {
        if (plugin.recommendations() != null) {
          plugin.recommendations().recordLike(player.getUniqueId(), track);
        }
        player.sendMessage(
            ChatColor.GREEN
                + "❤ Liked "
                + ChatColor.WHITE
                + track.title()
                + ChatColor.GREEN
                + " (+0.5 taste affinity)!");
      } else {
        player.sendMessage(
            ChatColor.YELLOW
                + "Unliked "
                + ChatColor.WHITE
                + track.title()
                + ChatColor.YELLOW
                + ".");
      }
      return true;
  }

  boolean handleDislike(CommandSender sender) {
      if (!(sender instanceof Player player)) {
        sender.sendMessage(ChatColor.RED + "Only players can use this command.");
        return true;
      }
      if (!player.hasPermission("vibesindev.use")) {
        return CommandUtils.deny(player);
      }
      MusicParty party =
          (plugin.parties() != null) ? plugin.parties().getPartyByPlayer(player.getUniqueId()) : null;
      Track track = resolveCurrentTrack(player, party);
      if (track == null) {
        player.sendMessage(ChatColor.YELLOW + "No track is currently playing.");
        return true;
      }
      if (plugin.recommendations() != null) {
        plugin.recommendations().recordDislike(player.getUniqueId(), track);
      }
      plugin.cache().recordTrackLiked(player.getUniqueId(), track.id(), false);
      plugin.cache().recordTrackSkipped(player.getUniqueId(), track.id());
      if (party != null) {
        if (party.isOwner(player.getUniqueId())) {
          player.sendMessage(
              ChatColor.RED
                  + "👎 Disliked "
                  + ChatColor.WHITE
                  + track.title()
                  + ChatColor.RED
                  + ". 7-day cooldown applied. Skipping party track...");
          plugin.playback().partyNext(player);
        } else {
          player.sendMessage(
              ChatColor.RED
                  + "👎 Disliked "
                  + ChatColor.WHITE
                  + track.title()
                  + ChatColor.RED
                  + ". 7-day cooldown applied for your profile.");
        }
      } else {
        player.sendMessage(
            ChatColor.RED
                + "👎 Disliked "
                + ChatColor.WHITE
                + track.title()
                + ChatColor.RED
                + ". 7-day cooldown applied. Skipping...");
        plugin.playback().next(player);
      }
      return true;
  }

  void handlePlay(Player player, String[] args) { request(player, args); }
  void handleNowPlaying(Player player) { nowPlaying(player); }
  void handleSkip(Player player) { skip(player); }
  void handleSeek(Player player, String[] args) { seek(player, args); }
  void handlePrevious(Player player) { previous(player); }
  void handleShuffle(Player player) { shuffle(player); }
  void handleRepeat(Player player, String[] args) { repeat(player, args); }
  void handlePause(Player player) { pause(player); }
  void handleResume(Player player) { resume(player); }
  void handleStop(Player player) { stop(player); }
  void handleVolume(Player player, String[] args) { volume(player, args); }
  void handleWhy(Player player) { why(player); }

  private void volume(Player player, String[] args) {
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

      float newVol = percent / 100.0F;
      plugin.network().setVolume(player, newVol);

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


  private void request(Player player, String[] args) {
    if (!player.hasPermission("vibesindev.play")) {
      CommandUtils.deny(player);
      return;
    }

    if (args.length < 2) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music play <song name or URL>");

      return;
    }

    String input = String.join(" ", Arrays.copyOfRange(args, 1, args.length));

    plugin.playback().playInput(player, input);
  }

  private void nowPlaying(Player player) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party != null) {
      Track track = party.getCurrentTrack();

      if (track == null) {
        player.sendMessage(ChatColor.YELLOW + "No party music is currently playing.");
        return;
      }

      player.sendMessage(ChatColor.LIGHT_PURPLE + "♫ Party Now Playing");

      player.sendMessage(ChatColor.WHITE + track.title());

      player.sendMessage(ChatColor.GRAY + "Artist: " + ChatColor.WHITE + track.artist());

      player.sendMessage(ChatColor.GRAY + "Duration: " + ChatColor.WHITE + track.durationText());

      return;
    }

    Track track = plugin.playback().current(player);

    if (track == null) {
      player.sendMessage(ChatColor.YELLOW + "Nothing is currently playing.");
      return;
    }

    player.sendMessage(ChatColor.AQUA + "♫ Now Playing");

    player.sendMessage(ChatColor.WHITE + track.title());

    player.sendMessage(ChatColor.GRAY + "Artist: " + ChatColor.WHITE + track.artist());

    player.sendMessage(ChatColor.GRAY + "Duration: " + ChatColor.WHITE + track.durationText());
  }

  private void shuffle(Player player) {
    MusicParty party =
        (plugin.parties() != null) ? plugin.parties().getPartyByPlayer(player.getUniqueId()) : null;
    if (party != null) {
      if (!party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + "Only the party owner can change shuffle.");
        return;
      }
      boolean enabled = !party.isShuffle();
      party.setShuffle(enabled);
      String shuffleMsg =
          ChatColor.LIGHT_PURPLE
              + "[Party] "
              + ChatColor.GREEN
              + player.getName()
              + (enabled ? " enabled shuffle." : " disabled shuffle.");
      player.sendMessage(shuffleMsg);
      plugin.playback().broadcastToParty(party, shuffleMsg, player.getUniqueId());
      return;
    }

    boolean isShuffle = !plugin.queues().isShuffle(player.getUniqueId());
    plugin.queues().setShuffle(player.getUniqueId(), isShuffle);
    player.sendMessage(
        ChatColor.GREEN + "Queue shuffle is now " + (isShuffle ? "ON" : "OFF") + ".");
  }

  private void repeat(Player player, String[] args) {
    if (args.length < 2) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music repeat <off|track|queue>");
      return;
    }

    MusicParty party =
        (plugin.parties() != null) ? plugin.parties().getPartyByPlayer(player.getUniqueId()) : null;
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
      party.setRepeatMode(partyMode);
      String repeatMsg =
          ChatColor.LIGHT_PURPLE
              + "[Party] "
              + ChatColor.GREEN
              + player.getName()
              + " set repeat to "
              + ChatColor.WHITE
              + partyMode.name()
              + ChatColor.GREEN
              + ".";
      player.sendMessage(repeatMsg);
      plugin.playback().broadcastToParty(party, repeatMsg, player.getUniqueId());
      return;
    }

    dev.redbeastsam.vibesindev.queue.RepeatMode mode;
    switch (args[1].toLowerCase()) {
      case "off" -> mode = dev.redbeastsam.vibesindev.queue.RepeatMode.OFF;
      case "track", "one" -> mode = dev.redbeastsam.vibesindev.queue.RepeatMode.TRACK;
      case "queue", "all" -> mode = dev.redbeastsam.vibesindev.queue.RepeatMode.QUEUE;
      default -> {
        player.sendMessage(ChatColor.YELLOW + "Use off, track, or queue.");
        return;
      }
    }

    plugin.queues().setRepeatMode(player.getUniqueId(), mode);
    player.sendMessage(ChatColor.GREEN + "Repeat mode set to " + mode.name() + ".");
  }


  private void seek(Player player, String[] args) {
    if (!player.hasPermission("vibesindev.seek")) {
      CommandUtils.deny(player);
      return;
    }
    if (args.length < 2) {
      player.sendMessage(ChatColor.RED + "Usage: /music seek <time>");
      return;
    }

    long ms = CommandUtils.parseTime(args[1]);
    if (ms < 0) {
      player.sendMessage(ChatColor.RED + "Invalid time format. Use seconds or MM:SS.");
      return;
    }

    if (plugin.parties().getPartyByPlayer(player.getUniqueId()) != null) {
      plugin.playback().partySeek(player, ms);
      return;
    }

    plugin.playback().seek(player, ms);
  }


  private void skip(Player player) {
    if (!player.hasPermission("vibesindev.skip")) {
      CommandUtils.deny(player);
      return;
    }
    if (plugin.parties().getPartyByPlayer(player.getUniqueId()) != null) {
      plugin.playback().partyNext(player);

      return;
    }

    plugin.playback().next(player);
  }

  private void previous(Player player) {
    if (!player.hasPermission("vibesindev.skip")) {
      CommandUtils.deny(player);
      return;
    }
    if (plugin.parties().getPartyByPlayer(player.getUniqueId()) != null) {
      plugin.playback().partyPrevious(player);
      return;
    }

    plugin.playback().previous(player);
  }

  private void pause(Player player) {
    if (!player.hasPermission("vibesindev.pause")) {
      CommandUtils.deny(player);
      return;
    }
    if (plugin.parties().getPartyByPlayer(player.getUniqueId()) != null) {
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

  private void resume(Player player) {
    if (!player.hasPermission("vibesindev.pause")) {
      CommandUtils.deny(player);
      return;
    }
    if (plugin.parties().getPartyByPlayer(player.getUniqueId()) != null) {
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

  private void stop(Player player) {
    if (!player.hasPermission("vibesindev.stop")) {
      CommandUtils.deny(player);
      return;
    }
    if (plugin.parties().getPartyByPlayer(player.getUniqueId()) != null) {
      plugin.playback().partyStop(player);

      return;
    }

    plugin.playback().stop(player);
  }


  private void why(Player player) {
    if (!player.hasPermission("vibesindev.use")) {
      CommandUtils.deny(player);
      return;
    }
    if (plugin.recommendations() == null) {
      player.sendMessage(ChatColor.RED + "Recommendation engine is not available.");
      return;
    }

    UUID targetUuid = player.getUniqueId();
    MusicParty party =
        (plugin.parties() != null) ? plugin.parties().getPartyByPlayer(player.getUniqueId()) : null;
    if (party != null && party.getMemberCount() > 1) {
      targetUuid = party.getPartyId();
    }

    dev.redbeastsam.vibesindev.recommendation.RankedPick pick =
        plugin.recommendations().getLastAutoplayPick(targetUuid);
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
            + String.format(java.util.Locale.ROOT, "%.3f", pick.score()));
    if (pick.reason() != null && !pick.reason().isBlank()) {
      player.sendMessage(ChatColor.GRAY + "Reason: " + ChatColor.GOLD + pick.reason());
    }
  }


}
