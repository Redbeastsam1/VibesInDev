package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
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
      if (!CommandUtils.requirePerm(player, "vibesindev.use")) return true;
      plugin.musicMenu().open(player);
      return true;
    }

    String sub = args[0].toLowerCase(Locale.ROOT);
    switch (sub) {
      case "reload" -> {
        return adminHandler.reload(sender);
      }
      case "rec" -> {
        adminHandler.rec(sender, args);
        return true;
      }
      case "recstats" -> {
        adminHandler.recStats(sender, args);
        return true;
      }
      case "autoplay" -> {
        return playbackHandler.handleAutoplay(sender, args);
      }
      case "like" -> {
        return playbackHandler.handleLike(sender);
      }
      case "dislike" -> {
        return playbackHandler.handleDislike(sender);
      }
      case "spotify" -> {
        return spotifyHandler.handle(sender, args);
      }
      default -> {}
    }
    if (sub.equals("party") && args.length >= 3 && args[1].equalsIgnoreCase("autoplay")) {
      return partyHandler.handleAutoplay(sender, args);
    }

    Player player = CommandUtils.requirePlayer(sender);
    if (player == null || !CommandUtils.requirePerm(player, "vibesindev.use")) {
      return true;
    }

    switch (sub) {
      case "party" -> partyHandler.handle(player, args);
      case "play" -> playbackHandler.play(player, args);
      case "nowplaying" -> playbackHandler.nowPlaying(player);
      case "queue" -> queuePlaylistHandler.queue(player, args);
      case "skip" -> playbackHandler.skip(player);
      case "seek" -> playbackHandler.seek(player, args);
      case "previous" -> playbackHandler.previous(player);
      case "shuffle" -> playbackHandler.shuffle(player);
      case "repeat" -> playbackHandler.repeat(player, args);
      case "pause" -> playbackHandler.pause(player);
      case "resume" -> playbackHandler.resume(player);
      case "stop" -> playbackHandler.stop(player);
      case "volume", "vol" -> playbackHandler.volume(player, args);
      case "history" -> {
        if (!CommandUtils.has(player, "vibesindev.play")
            && !CommandUtils.has(player, "vibesindev.queue")) {
          return CommandUtils.deny(player);
        }
        plugin.historyMenu().open(player);
      }
      case "playlist", "playlists" -> queuePlaylistHandler.playlist(player, args);
      case "status", "diagnostics", "metrics" -> adminHandler.status(player);
      case "why" -> playbackHandler.why(player);
      case "debug" -> adminHandler.debug(player, args);
      default -> help(player);
    }
    return true;
  }

  private void help(CommandSender sender) {
    List.of(
            ChatColor.AQUA + "VibesInDev Music",
            ChatColor.GRAY + "/music" + ChatColor.WHITE + " - Open music menu",
            ChatColor.GRAY
                + "/music volume <0-100>"
                + ChatColor.WHITE
                + " - Set and save listening volume",
            ChatColor.GRAY
                + "/music playlist [save|play|list|delete]"
                + ChatColor.WHITE
                + " - Manage custom playlists and open GUI",
            ChatColor.GRAY + "/music play <song name or URL>",
            ChatColor.GRAY + "/music nowplaying",
            ChatColor.GRAY + "/music queue",
            ChatColor.GRAY + "/music history",
            ChatColor.GRAY + "/music previous",
            ChatColor.GRAY + "/music skip",
            ChatColor.GRAY + "/music seek <time>",
            ChatColor.GRAY + "/music pause",
            ChatColor.GRAY + "/music resume",
            ChatColor.GRAY + "/music stop",
            ChatColor.GRAY + "/music shuffle",
            ChatColor.GRAY + "/music repeat <off|track|queue>",
            ChatColor.GRAY + "/music autoplay [on|off]",
            ChatColor.GRAY + "/music like",
            ChatColor.GRAY + "/music dislike",
            ChatColor.GRAY + "/music why",
            ChatColor.GRAY + "/music party" + ChatColor.WHITE + " - Music party commands",
            ChatColor.GRAY + "/music spotify login")
        .forEach(sender::sendMessage);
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

    String sub = args[0].toLowerCase(Locale.ROOT);
    if (args.length == 2) {
      return switch (sub) {
        case "playlist", "playlists" ->
            CommandUtils.fuzzyComplete(
                List.of("save", "play", "load", "list", "delete"), args[1]);
        case "volume", "vol" ->
            CommandUtils.fuzzyComplete(List.of("0", "25", "50", "75", "100"), args[1]);
        case "spotify" ->
            CommandUtils.fuzzyComplete(
                List.of("login", "book", "code", "sync", "status", "logout"), args[1]);
        case "rec" ->
            CommandUtils.has(sender, "vibesindev.admin")
                ? CommandUtils.fuzzyComplete(List.of("stats", "train"), args[1])
                : List.of();
        case "recstats" ->
            CommandUtils.has(sender, "vibesindev.admin")
                ? CommandUtils.fuzzyComplete(List.of("1", "7", "14", "30"), args[1])
                : List.of();
        case "autoplay" -> CommandUtils.fuzzyComplete(List.of("on", "off"), args[1]);
        case "queue" -> CommandUtils.fuzzyComplete(List.of("add", "remove", "move", "clear"), args[1]);
        case "repeat" -> CommandUtils.fuzzyComplete(List.of("off", "track", "queue"), args[1]);
        case "party" ->
            CommandUtils.fuzzyComplete(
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
        default -> List.of();
      };
    }

    if (args.length == 3) {
      String arg1 = args[1].toLowerCase(Locale.ROOT);
      return switch (sub) {
        case "playlist", "playlists" ->
            (sender instanceof Player p
                    && (arg1.equals("play") || arg1.equals("load") || arg1.equals("delete")))
                ? CommandUtils.fuzzyComplete(
                    plugin.playlists().getPlaylistNames(p.getUniqueId()), args[2])
                : List.of();
        case "rec" ->
            (arg1.equals("stats") && CommandUtils.has(sender, "vibesindev.admin"))
                ? CommandUtils.fuzzyComplete(List.of("1", "7", "14", "30"), args[2])
                : List.of();
        case "party" ->
            switch (arg1) {
              case "autoplay" -> CommandUtils.fuzzyComplete(List.of("on", "off"), args[2]);
              case "repeat" -> CommandUtils.fuzzyComplete(List.of("off", "one", "all"), args[2]);
              case "invite" ->
                  CommandUtils.fuzzyComplete(
                      Bukkit.getOnlinePlayers().stream()
                          .filter(Objects::nonNull)
                          .map(Player::getName)
                          .toList(),
                      args[2]);
              case "kick", "transfer" -> {
                if (!(sender instanceof Player player)) yield List.of();
                MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
                if (party == null) yield List.of();
                yield CommandUtils.fuzzyComplete(
                    party.getMembers().stream()
                        .filter(m -> !m.equals(party.getOwner()))
                        .map(Bukkit::getPlayer)
                        .filter(Objects::nonNull)
                        .map(Player::getName)
                        .toList(),
                    args[2]);
              }
              default -> List.of();
            };
        default -> List.of();
      };
    }

    return List.of();
  }
}
