package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

final class QueuePlaylistCommandHandler {
  private final VibesInDevPlugin plugin;
  private final PlaybackCommandHandler playbackHandler;

  QueuePlaylistCommandHandler(VibesInDevPlugin plugin, PlaybackCommandHandler playbackHandler) {
    this.plugin = plugin;
    this.playbackHandler = playbackHandler;
  }

  void playlist(Player player, String[] args) {
    if (args.length < 2) {
      plugin.playlistsMenu().open(player);
      return;
    }

    switch (args[1].toLowerCase(Locale.ROOT)) {
      case "save" -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return;
        if (args.length < 3) {
          player.sendMessage(ChatColor.RED + "Usage: /music playlist save <name>");
          return;
        }
        String name = args[2];
        List<Track> tracks = new ArrayList<>();
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          if (party.getCurrentTrack() != null) tracks.add(party.getCurrentTrack());
          tracks.addAll(party.getQueue());
        } else {
          Track current = plugin.queues().current(player.getUniqueId());
          if (current != null) tracks.add(current);
          tracks.addAll(plugin.queues().list(player.getUniqueId()));
        }

        if (tracks.isEmpty()) {
          player.sendMessage(
              ChatColor.RED + "Your queue is empty! Play or add songs first to save a playlist.");
          return;
        }

        plugin.playlists().savePlaylist(player.getUniqueId(), name, tracks);
        player.sendMessage(
            ChatColor.GOLD
                + "[VibesInDev] "
                + ChatColor.GREEN
                + "Saved playlist '"
                + ChatColor.AQUA
                + name
                + ChatColor.GREEN
                + "' with "
                + tracks.size()
                + " songs!");
      }
      case "play", "load" -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.play")) return;
        if (args.length < 3) {
          player.sendMessage(ChatColor.RED + "Usage: /music playlist play <name>");
          return;
        }
        String name = args[2];
        var pl = plugin.playlists().getPlaylist(player.getUniqueId(), name);
        if (pl == null) {
          player.sendMessage(
              ChatColor.RED + "No playlist found named '" + name + "'. Use /music playlist list.");
          return;
        }
        plugin.playback().playCustomPlaylist(player, pl.name(), pl.tracks());
      }
      case "list" -> {
        var playlists = plugin.playlists().getPlaylists(player.getUniqueId());
        if (playlists.isEmpty()) {
          player.sendMessage(
              ChatColor.YELLOW + "You have no saved playlists! Use /music playlist save <name>.");
          return;
        }
        player.sendMessage(ChatColor.GOLD + "=== Your Playlists (" + playlists.size() + ") ===");
        for (var pl : playlists.values()) {
          player.sendMessage(
              ChatColor.YELLOW
                  + "• "
                  + ChatColor.AQUA
                  + pl.name()
                  + ChatColor.GRAY
                  + " ("
                  + pl.tracks().size()
                  + " tracks, "
                  + plugin.playlists().formatTotalDuration(pl.tracks())
                  + ")"
                  + ChatColor.DARK_GRAY
                  + " - "
                  + ChatColor.GREEN
                  + "/music playlist play "
                  + pl.name());
        }
      }
      case "delete", "remove" -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return;
        if (args.length < 3) {
          player.sendMessage(ChatColor.RED + "Usage: /music playlist delete <name>");
          return;
        }
        String name = args[2];
        boolean deleted = plugin.playlists().deletePlaylist(player.getUniqueId(), name);
        player.sendMessage(
            deleted
                ? ChatColor.GOLD + "[VibesInDev] " + ChatColor.GREEN + "Deleted playlist '" + name + "'."
                : ChatColor.RED + "No playlist found named '" + name + "'.");
      }
      default ->
          List.of(
                  ChatColor.GOLD + "=== Playlist Help ===",
                  ChatColor.YELLOW + "/music playlist" + ChatColor.GRAY + " - Open playlists GUI",
                  ChatColor.YELLOW
                      + "/music playlist save <name>"
                      + ChatColor.GRAY
                      + " - Save current songs as playlist",
                  ChatColor.YELLOW
                      + "/music playlist play <name>"
                      + ChatColor.GRAY
                      + " - Play saved playlist",
                  ChatColor.YELLOW
                      + "/music playlist list"
                      + ChatColor.GRAY
                      + " - List your playlists",
                  ChatColor.YELLOW
                      + "/music playlist delete <name>"
                      + ChatColor.GRAY
                      + " - Delete a playlist")
              .forEach(player::sendMessage);
    }
  }

  void queue(Player player, String[] args) {
    if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return;
    if (args.length > 1) {
      switch (args[1].toLowerCase()) {
        case "add" -> {
          if (args.length < 3) {
            player.sendMessage(ChatColor.YELLOW + "Usage: /music queue add <song>");
            return;
          }
          String[] playArgs = new String[args.length - 1];
          playArgs[0] = "play";
          System.arraycopy(args, 2, playArgs, 1, args.length - 2);
          playbackHandler.play(player, playArgs);
          return;
        }
        case "remove" -> {
          if (args.length < 3) {
            player.sendMessage(ChatColor.YELLOW + "Usage: /music queue remove <position>");
            return;
          }
          try {
            int index = Integer.parseInt(args[2]) - 1;
            player.sendMessage(
                plugin.queues().remove(player.getUniqueId(), index)
                    ? ChatColor.GREEN + "Removed track from queue."
                    : ChatColor.RED + "Invalid queue position.");
          } catch (NumberFormatException e) {
            player.sendMessage(ChatColor.RED + "Position must be a number.");
          }
          return;
        }
        case "move" -> {
          if (args.length < 4) {
            player.sendMessage(ChatColor.YELLOW + "Usage: /music queue move <from> <to>");
            return;
          }
          try {
            int from = Integer.parseInt(args[2]) - 1;
            int to = Integer.parseInt(args[3]) - 1;
            player.sendMessage(
                plugin.queues().move(player.getUniqueId(), from, to)
                    ? ChatColor.GREEN + "Moved track in queue."
                    : ChatColor.RED + "Invalid queue position.");
          } catch (NumberFormatException e) {
            player.sendMessage(ChatColor.RED + "Positions must be numbers.");
          }
          return;
        }
        case "clear" -> {
          plugin.queues().clearQueue(player.getUniqueId());
          player.sendMessage(ChatColor.GREEN + "Queue cleared.");
          return;
        }
        default -> {}
      }
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party != null) {
      CommandUtils.sendQueueList(
          player,
          ChatColor.LIGHT_PURPLE + "♫ Party Queue",
          party.getCurrentTrack(),
          party.getQueue(),
          "Party queue is empty.");
      return;
    }

    CommandUtils.sendQueueList(
        player,
        ChatColor.AQUA + "♫ Music Queue",
        plugin.playback().current(player),
        plugin.queues().list(player.getUniqueId()),
        "Queue is empty.");
  }
}
