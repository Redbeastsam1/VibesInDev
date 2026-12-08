package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.ArrayList;
import java.util.List;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

public final class MusicCommand implements CommandExecutor, TabCompleter {
  private final VibesInDevPlugin plugin;
  private final AdminCommandHandler adminHandler;
  private final SpotifyCommandHandler spotifyHandler;
  private final PartyCommandHandler partyHandler;
  private final QueuePlaylistCommandHandler queuePlaylistHandler;
  private final PlaybackCommandHandler playbackHandler;

  public MusicCommand(VibesInDevPlugin plugin) {
    this.plugin = plugin;
    this.adminHandler = new AdminCommandHandler(plugin);
    this.spotifyHandler = new SpotifyCommandHandler(plugin);
    this.partyHandler = new PartyCommandHandler(plugin);
    this.playbackHandler = new PlaybackCommandHandler(plugin);
    this.queuePlaylistHandler = new QueuePlaylistCommandHandler(plugin, playbackHandler);
  }

  @Override
  public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
    if (args.length == 0) {
      if (!(sender instanceof Player player)) {
        help(sender);
        return true;
      }
      if (!player.hasPermission("vibesindev.use")) {
        return CommandUtils.deny(player);
      }
      plugin.musicMenu().open(player);
      return true;
    }

    String sub = args[0].toLowerCase();

    if (sub.equals("reload")) {
      return adminHandler.reload(sender);
    }
    if (sub.equals("rec")) {
      adminHandler.rec(sender, args);
      return true;
    }
    if (sub.equals("recstats")) {
      adminHandler.recStats(sender, args);
      return true;
    }
    if (sub.equals("autoplay")) {
      return playbackHandler.handleAutoplay(sender, args);
    }
    if (sub.equals("party") && args.length >= 3 && args[1].equalsIgnoreCase("autoplay")) {
      return partyHandler.handleAutoplay(sender, args);
    }
    if (sub.equals("like")) {
      return playbackHandler.handleLike(sender);
    }
    if (sub.equals("dislike")) {
      return playbackHandler.handleDislike(sender);
    }
    if (sub.equals("spotify")) {
      return spotifyHandler.handle(sender, args);
    }

    if (!(sender instanceof Player player)) {
      sender.sendMessage(ChatColor.RED + "Only players can use this command.");
      return true;
    }
    if (!player.hasPermission("vibesindev.use")) {
      return CommandUtils.deny(player);
    }
    if (sub.equals("party")) {
      partyHandler.handle(player, args);
      return true;
    }

    switch (sub) {
      case "play" -> playbackHandler.handlePlay(player, args);
      case "nowplaying" -> playbackHandler.handleNowPlaying(player);
      case "queue" -> queuePlaylistHandler.handleQueue(player, args);
      case "skip" -> playbackHandler.handleSkip(player);
      case "seek" -> playbackHandler.handleSeek(player, args);
      case "previous" -> playbackHandler.handlePrevious(player);
      case "shuffle" -> playbackHandler.handleShuffle(player);
      case "repeat" -> playbackHandler.handleRepeat(player, args);
      case "pause" -> playbackHandler.handlePause(player);
      case "resume" -> playbackHandler.handleResume(player);
      case "stop" -> playbackHandler.handleStop(player);
      case "volume", "vol" -> playbackHandler.handleVolume(player, args);
      case "history" -> {
        if (!CommandUtils.has(player, "vibesindev.play")
            && !CommandUtils.has(player, "vibesindev.queue")) {
          return CommandUtils.deny(player);
        }
        plugin.historyMenu().open(player);
      }
      case "playlist", "playlists" -> queuePlaylistHandler.handlePlaylist(player, args);
      case "status", "diagnostics", "metrics" -> adminHandler.statusCmd(player);
      case "why" -> playbackHandler.handleWhy(player);
      case "debug" -> adminHandler.debugCmd(player, args);
      default -> help(player);
    }

    return true;
  }

  private void help(CommandSender sender) {
    sender.sendMessage(ChatColor.AQUA + "VibesInDev Music");

    sender.sendMessage(ChatColor.GRAY + "/music" + ChatColor.WHITE + " - Open music menu");

    sender.sendMessage(
        ChatColor.GRAY
            + "/music volume <0-100>"
            + ChatColor.WHITE
            + " - Set and save listening volume");

    sender.sendMessage(
        ChatColor.GRAY
            + "/music playlist [save|play|list|delete]"
            + ChatColor.WHITE
            + " - Manage custom playlists and open GUI");

    sender.sendMessage(ChatColor.GRAY + "/music play <song name or URL>");

    sender.sendMessage(ChatColor.GRAY + "/music nowplaying");

    sender.sendMessage(ChatColor.GRAY + "/music queue");

    sender.sendMessage(ChatColor.GRAY + "/music history");

    sender.sendMessage(ChatColor.GRAY + "/music previous");

    sender.sendMessage(ChatColor.GRAY + "/music skip");

    sender.sendMessage(ChatColor.GRAY + "/music seek <time>");

    sender.sendMessage(ChatColor.GRAY + "/music pause");

    sender.sendMessage(ChatColor.GRAY + "/music resume");

    sender.sendMessage(ChatColor.GRAY + "/music stop");

    sender.sendMessage(ChatColor.GRAY + "/music shuffle");

    sender.sendMessage(ChatColor.GRAY + "/music repeat <off|track|queue>");

    sender.sendMessage(ChatColor.GRAY + "/music autoplay [on|off]");

    sender.sendMessage(ChatColor.GRAY + "/music like");

    sender.sendMessage(ChatColor.GRAY + "/music dislike");

    sender.sendMessage(ChatColor.GRAY + "/music why");

    sender.sendMessage(
        ChatColor.GRAY + "/music party" + ChatColor.WHITE + " - Music party commands");

    sender.sendMessage(ChatColor.GRAY + "/music spotify login");
  }



  @Override
  public List<String> onTabComplete(
      CommandSender sender, Command command, String alias, String[] args) {
    
    if (args.length == 1) {
      List<String> subcommands =
          new ArrayList<>(
              List.of(
                  "play",
                  "nowplaying",
                  "queue",
                  "previous",
                  "skip",
                  "seek",
                  "pause",
                  "resume",
                  "stop",
                  "shuffle",
                  "repeat",
                  "party",
                  "autoplay",
                  "like",
                  "dislike",
                  "spotify",
                  "history",
                  "volume",
                  "playlist",
                  "why"));
      if (CommandUtils.has(sender, "vibesindev.admin")) {
        subcommands.addAll(
            List.of("reload", "status", "diagnostics", "metrics", "debug", "rec", "recstats"));
      }
      return CommandUtils.fuzzyComplete(subcommands, args[0]);
    }

    if ((args[0].equalsIgnoreCase("playlist") || args[0].equalsIgnoreCase("playlists"))
        && args.length == 2) {
      return CommandUtils.fuzzyComplete(List.of("save", "play", "load", "list", "delete"), args[1]);
    }

    if ((args[0].equalsIgnoreCase("playlist") || args[0].equalsIgnoreCase("playlists"))
        && args.length == 3) {
      if (args[1].equalsIgnoreCase("play")
          || args[1].equalsIgnoreCase("load")
          || args[1].equalsIgnoreCase("delete")) {
        if (sender instanceof Player p) {
          return CommandUtils.fuzzyComplete(plugin.playlists().getPlaylistNames(p.getUniqueId()), args[2]);
        }
      }
    }

    if ((args[0].equalsIgnoreCase("volume") || args[0].equalsIgnoreCase("vol"))
        && args.length == 2) {
      return CommandUtils.fuzzyComplete(List.of("0", "25", "50", "75", "100"), args[1]);
    }

    /*
     * /music spotify <command>
     */
    if (args[0].equalsIgnoreCase("spotify") && args.length == 2) {
      return CommandUtils.fuzzyComplete(List.of("login", "book", "code", "sync", "status", "logout"), args[1]);
    }

    if (args[0].equalsIgnoreCase("rec") && args.length == 2) {
      if (!CommandUtils.has(sender, "vibesindev.admin")) {
        return List.of();
      }
      return CommandUtils.fuzzyComplete(List.of("stats"), args[1]);
    }

    if (args[0].equalsIgnoreCase("rec") && args.length == 3 && args[1].equalsIgnoreCase("stats")) {
      if (!CommandUtils.has(sender, "vibesindev.admin")) {
        return List.of();
      }
      return CommandUtils.fuzzyComplete(List.of("1", "7", "14", "30"), args[2]);
    }

    if (args[0].equalsIgnoreCase("recstats") && args.length == 2) {
      if (!CommandUtils.has(sender, "vibesindev.admin")) {
        return List.of();
      }
      return CommandUtils.fuzzyComplete(List.of("1", "7", "14", "30"), args[1]);
    }

    /*
     * /music autoplay <on|off>
     */
    if (args[0].equalsIgnoreCase("autoplay") && args.length == 2) {
      return CommandUtils.fuzzyComplete(List.of("on", "off"), args[1]);
    }

    /*
     * /music queue <command>
     */
    if (args[0].equalsIgnoreCase("queue") && args.length == 2) {
      return CommandUtils.fuzzyComplete(List.of("add", "remove", "move", "clear"), args[1]);
    }

    /*
     * /music repeat <mode>
     */
    if (args[0].equalsIgnoreCase("repeat") && args.length == 2) {
      return CommandUtils.fuzzyComplete(List.of("off", "track", "queue"), args[1]);
    }

    /*
     * /music party <command>
     */
    if (args[0].equalsIgnoreCase("party") && args.length == 2) {
      return CommandUtils.fuzzyComplete(
          List.of(
              "create",
              "invite",
              "accept",
              "leave",
              "disband",
              "members",
              "info",
              "kick",
              "transfer",
              "play",
              "pause",
              "resume",
              "skip",
              "seek",
              "stop",
              "queue",
              "shuffle",
              "repeat",
              "autoplay"),
          args[1]);
    }

    /*
     * /music party autoplay <on|off>
     */
    if (args[0].equalsIgnoreCase("party")
        && args.length == 3
        && args[1].equalsIgnoreCase("autoplay")) {
      return CommandUtils.fuzzyComplete(List.of("on", "off"), args[2]);
    }

    /*
     * /music party invite <player>
     */
    if (args[0].equalsIgnoreCase("party")
        && args[1].equalsIgnoreCase("invite")
        && args.length == 3) {
      List<String> playerNames = new ArrayList<>();
      for (Player p : Bukkit.getOnlinePlayers()) {
        if (p != null) {
          playerNames.add(p.getName());
        }
      }
      playerNames.sort(String.CASE_INSENSITIVE_ORDER);
      return CommandUtils.fuzzyComplete(playerNames, args[2]);
    }

    /*
     * /music party kick <player>
     * /music party transfer <player>
     */
    if (args[0].equalsIgnoreCase("party")
        && args.length == 3
        && (args[1].equalsIgnoreCase("kick") || args[1].equalsIgnoreCase("transfer"))) {
      if (!(sender instanceof Player player)) {
        return List.of();
      }

      MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

      if (party == null) {
        return List.of();
      }

      String query = args[2] == null ? "" : args[2].trim().toLowerCase();

      return party.getMembers().stream()
          .filter(member -> !member.equals(party.getOwner()))
          .map(Bukkit::getPlayer)
          .filter(java.util.Objects::nonNull)
          .map(Player::getName)
          .filter(name -> query.isBlank() || name.toLowerCase().contains(query))
          .sorted(String.CASE_INSENSITIVE_ORDER)
          .toList();
    }

    /*
     * /music party repeat <mode>
     */
    if (args[0].equalsIgnoreCase("party")
        && args[1].equalsIgnoreCase("repeat")
        && args.length == 3) {
      return CommandUtils.fuzzyComplete(List.of("off", "one", "all"), args[2]);
    }

    return List.of();
  }


}
