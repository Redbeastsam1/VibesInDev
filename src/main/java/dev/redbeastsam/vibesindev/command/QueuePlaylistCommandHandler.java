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


final class QueuePlaylistCommandHandler {
  private final VibesInDevPlugin plugin;
  private final PlaybackCommandHandler playbackHandler;

  QueuePlaylistCommandHandler(VibesInDevPlugin plugin, PlaybackCommandHandler playbackHandler) {
    this.plugin = plugin;
    this.playbackHandler = playbackHandler;
  }

  void handleQueue(Player player, String[] args) {
    queue(player, args);
  }

  void handlePlaylist(Player player, String[] args) {
    playlistCommand(player, args);
  }

  private void playlistCommand(Player player, String[] args) {
    if (args.length < 2) {
      plugin.playlistsMenu().open(player);
      return;
    }

    String sub = args[1].toLowerCase(java.util.Locale.ROOT);
    switch (sub) {
      case "save" -> {
        if (args.length < 3) {
          player.sendMessage(ChatColor.RED + "Usage: /music playlist save <name>");
          return;
        }
        String name = args[2];
        java.util.List<Track> tracks = new java.util.ArrayList<>();
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          if (party.getCurrentTrack() != null) {
            tracks.add(party.getCurrentTrack());
          }
          tracks.addAll(party.getQueue());
        } else {
          Track current = plugin.queues().current(player.getUniqueId());
          if (current != null) {
            tracks.add(current);
          }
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
        if (args.length < 3) {
          player.sendMessage(ChatColor.RED + "Usage: /music playlist delete <name>");
          return;
        }
        String name = args[2];
        boolean deleted = plugin.playlists().deletePlaylist(player.getUniqueId(), name);
        if (deleted) {
          player.sendMessage(
              ChatColor.GOLD
                  + "[VibesInDev] "
                  + ChatColor.GREEN
                  + "Deleted playlist '"
                  + name
                  + "'.");
        } else {
          player.sendMessage(ChatColor.RED + "No playlist found named '" + name + "'.");
        }
      }
      default -> {
        player.sendMessage(ChatColor.GOLD + "=== Playlist Help ===");
        player.sendMessage(
            ChatColor.YELLOW + "/music playlist" + ChatColor.GRAY + " - Open playlists GUI");
        player.sendMessage(
            ChatColor.YELLOW
                + "/music playlist save <name>"
                + ChatColor.GRAY
                + " - Save current songs as playlist");
        player.sendMessage(
            ChatColor.YELLOW
                + "/music playlist play <name>"
                + ChatColor.GRAY
                + " - Play saved playlist");
        player.sendMessage(
            ChatColor.YELLOW + "/music playlist list" + ChatColor.GRAY + " - List your playlists");
        player.sendMessage(
            ChatColor.YELLOW
                + "/music playlist delete <name>"
                + ChatColor.GRAY
                + " - Delete a playlist");
      }
    }
  }


  private void queue(Player player, String[] args) {
    if (!player.hasPermission("vibesindev.queue")) {
      CommandUtils.deny(player);
      return;
    }
    if (args.length > 1) {
      String action = args[1].toLowerCase();
      switch (action) {
        case "add":
          // /music queue add <url/search>
          if (args.length < 3) {
            player.sendMessage(ChatColor.YELLOW + "Usage: /music queue add <song>");
            return;
          }
          String[] playArgs = new String[args.length - 1];
          playArgs[0] = "play";
          System.arraycopy(args, 2, playArgs, 1, args.length - 2);
          playbackHandler.handlePlay(player, playArgs);
          return;
        case "remove":
          // /music queue remove <position>
          if (args.length < 3) {
            player.sendMessage(ChatColor.YELLOW + "Usage: /music queue remove <position>");
            return;
          }
          try {
            int index = Integer.parseInt(args[2]) - 1;
            if (plugin.queues().remove(player.getUniqueId(), index)) {
              player.sendMessage(ChatColor.GREEN + "Removed track from queue.");
            } else {
              player.sendMessage(ChatColor.RED + "Invalid queue position.");
            }
          } catch (NumberFormatException e) {
            player.sendMessage(ChatColor.RED + "Position must be a number.");
          }
          return;
        case "move":
          if (args.length < 4) {
            player.sendMessage(ChatColor.YELLOW + "Usage: /music queue move <from> <to>");
            return;
          }
          try {
            int from = Integer.parseInt(args[2]) - 1;
            int to = Integer.parseInt(args[3]) - 1;
            if (plugin.queues().move(player.getUniqueId(), from, to)) {
              player.sendMessage(ChatColor.GREEN + "Moved track in queue.");
            } else {
              player.sendMessage(ChatColor.RED + "Invalid queue position.");
            }
          } catch (NumberFormatException e) {
            player.sendMessage(ChatColor.RED + "Positions must be numbers.");
          }
          return;
        case "clear":
          plugin.queues().clearQueue(player.getUniqueId());
          player.sendMessage(ChatColor.GREEN + "Queue cleared.");
          return;
      }
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party != null) {
      player.sendMessage(ChatColor.LIGHT_PURPLE + "♫ Party Queue");

      Track current = party.getCurrentTrack();

      if (current != null) {
        player.sendMessage(ChatColor.GREEN + "Now: " + ChatColor.WHITE + current.title());
      }

      List<Track> queue = party.getQueue();

      if (queue.isEmpty()) {
        player.sendMessage(ChatColor.GRAY + "Party queue is empty.");
        return;
      }

      for (int i = 0; i < queue.size(); i++) {
        Track track = queue.get(i);

        player.sendMessage(
            ChatColor.GRAY
                + String.valueOf(i + 1)
                + ". "
                + ChatColor.WHITE
                + track.title()
                + ChatColor.DARK_GRAY
                + " — "
                + ChatColor.GRAY
                + track.artist());
      }

      return;
    }

    List<Track> queue = plugin.queues().list(player.getUniqueId());

    Track current = plugin.playback().current(player);

    player.sendMessage(ChatColor.AQUA + "♫ Music Queue");

    if (current != null) {
      player.sendMessage(ChatColor.GREEN + "Now: " + ChatColor.WHITE + current.title());
    }

    if (queue.isEmpty()) {
      player.sendMessage(ChatColor.GRAY + "Queue is empty.");
      return;
    }

    for (int i = 0; i < queue.size(); i++) {
      Track track = queue.get(i);

      player.sendMessage(
          ChatColor.GRAY
              + String.valueOf(i + 1)
              + ". "
              + ChatColor.WHITE
              + track.title()
              + ChatColor.DARK_GRAY
              + " — "
              + ChatColor.GRAY
              + track.artist());
    }
  }


}
