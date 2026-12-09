package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.hover.content.Text;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;


final class SpotifyCommandHandler {
  private final VibesInDevPlugin plugin;

  SpotifyCommandHandler(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  boolean handle(CommandSender sender, String[] args) {
      if (plugin.spotify() == null) {
        sender.sendMessage(ChatColor.RED + "Spotify support is disabled.");
        return true;
      }

      if (!(sender instanceof Player player)) {
        sender.sendMessage(
            ChatColor.RED + "Only players can manage personal Spotify authentication.");
        return true;
      }

      if (!player.hasPermission("vibesindev.use")) {
        return CommandUtils.deny(player);
      }

      String action = args.length >= 2 ? args[1].toLowerCase() : "status";

      switch (action) {
        case "login" -> {
          try {
            String url = plugin.spotify().beginLogin(player);

            player.sendMessage("");
            player.sendMessage(ChatColor.GREEN + "=== Spotify Authentication ===");

            TextComponent link =
                new TextComponent(
                    ChatColor.GREEN + "" + ChatColor.BOLD + " [CLICK HERE TO LOG IN] ");
            link.setClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url));
            link.setHoverEvent(
                new HoverEvent(
                    HoverEvent.Action.SHOW_TEXT,
                    new Text(
                        ChatColor.AQUA + "Click to open Spotify authorization in your browser")));

            player.spigot().sendMessage(new TextComponent(ChatColor.WHITE + "1. "), link);
            player.sendMessage(ChatColor.GRAY + "2. Click 'Agree' on Spotify's official website.");
            player.sendMessage(
                ChatColor.DARK_AQUA
                    + "   ⚡ If playing locally, authentication completes automatically!");
            player.sendMessage("");
            player.sendMessage(ChatColor.GRAY + "If on a remote server (zero-port-forwarding):");

            TextComponent bookLink =
                new TextComponent(ChatColor.GOLD + "" + ChatColor.BOLD + " [CLICK FOR AUTH BOOK] ");
            bookLink.setClickEvent(
                new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/music spotify book"));
            bookLink.setHoverEvent(
                new HoverEvent(
                    HoverEvent.Action.SHOW_TEXT,
                    new Text(
                        ChatColor.YELLOW
                            + "Get a Book & Quill to paste your URL without character limits!")));

            player
                .spigot()
                .sendMessage(
                    new TextComponent(ChatColor.GRAY + "3. "),
                    bookLink,
                    new TextComponent(ChatColor.GRAY + "(paste up to 1024 chars)"));
            player.sendMessage(
                ChatColor.GRAY
                    + "4. Or run: "
                    + ChatColor.AQUA
                    + "/music spotify code <paste_url_or_code>");
            player.sendMessage("");
          } catch (Exception e) {
            player.sendMessage(ChatColor.RED + "Could not start Spotify login: " + e.getMessage());
          }
          return true;
        }
        case "book" -> {
          dev.redbeastsam.vibesindev.spotify.SpotifyAuthBookListener.giveAuthBook(player);
          return true;
        }
        case "code" -> {
          if (args.length < 3) {
            player.sendMessage(ChatColor.RED + "Usage: /music spotify code <paste_url_or_code>");
            player.sendMessage(
                ChatColor.YELLOW + "💡 Minecraft chat limits messages to 256 characters!");
            player.sendMessage(
                ChatColor.AQUA
                    + "👉 Run /music spotify book to paste with a Book & Quill (supports 1024"
                    + " chars)!");
            return true;
          }
          String rawInput = args[2];
          if (args.length > 3) {
            StringBuilder sb = new StringBuilder();
            for (int i = 2; i < args.length; i++) {
              if (i > 2) sb.append(" ");
              sb.append(args[i]);
            }
            rawInput = sb.toString();
          }
          player.sendMessage(ChatColor.GRAY + "Exchanging authorization code with Spotify...");
          plugin
              .spotify()
              .exchangeCodeForPlayer(player, rawInput)
              .thenAccept(
                  msg ->
                      runSync(
                          player,
                          () ->
                              player.sendMessage(
                                  ChatColor.GREEN + "✔ " + ChatColor.WHITE + msg)))
              .exceptionally(
                  err -> {
                    runSync(
                        player,
                        () -> {
                          player.sendMessage(
                              ChatColor.RED
                                  + "✖ Spotify authentication failed: "
                                  + err.getMessage());
                          player.sendMessage(
                              ChatColor.YELLOW
                                  + "💡 Hint: Minecraft chat truncates messages at 256"
                                  + " characters!");
                          player.sendMessage(
                              ChatColor.AQUA
                                  + "👉 Run "
                                  + ChatColor.WHITE
                                  + "/music spotify book"
                                  + ChatColor.AQUA
                                  + " to paste with a Book & Quill (no character limit)!");
                          player.sendMessage(
                              ChatColor.AQUA
                                  + "👉 Or run "
                                  + ChatColor.WHITE
                                  + "/music spotify code append <second_half>"
                                  + ChatColor.AQUA
                                  + " to append the rest!");
                        });
                    return null;
                  });
          return true;
        }
        case "sync" -> {
          if (!plugin.spotify().hasUserAuthorization(player.getUniqueId())) {
            player.sendMessage(
                ChatColor.YELLOW
                    + "You are not logged into Spotify. Run /music spotify login first.");
            return true;
          }
          player.sendMessage(ChatColor.GRAY + "Syncing taste profile with your Spotify account...");
          plugin.spotify().syncTasteProfile(player);
          return true;
        }
        case "logout" -> {
          boolean loggedOut = plugin.spotify().logoutPlayer(player.getUniqueId());
          if (loggedOut) {
            player.sendMessage(
                ChatColor.GREEN
                    + "✓ "
                    + ChatColor.WHITE
                    + "Spotify account unlinked successfully.");
          } else {
            player.sendMessage(ChatColor.GRAY + "You were not logged into Spotify.");
          }
          return true;
        }
        case "status" -> {
          boolean auth = plugin.spotify().hasUserAuthorization(player.getUniqueId());
          player.sendMessage(ChatColor.GREEN + "=== Spotify Status ===");
          player.sendMessage(
              ChatColor.GRAY
                  + "Account Linked: "
                  + (auth ? ChatColor.GREEN + "YES" : ChatColor.RED + "NO"));
          if (auth && plugin.recommendations() != null) {
            dev.redbeastsam.vibesindev.recommendation.PlayerTasteProfile profile =
                plugin.recommendations().getOrCreateProfile(player.getUniqueId());
            long lastSync = profile.getLastSyncTimestamp();
            String syncText =
                lastSync > 0 ? (System.currentTimeMillis() - lastSync) / 60000 + "m ago" : "Never";
            player.sendMessage(ChatColor.GRAY + "Last Profile Sync: " + ChatColor.WHITE + syncText);
          }
          if (!auth) {
            player.sendMessage(
                ChatColor.YELLOW + "Type /music spotify login to connect your account.");
          }
          return true;
        }
        default -> {
          player.sendMessage(
              ChatColor.RED + "Usage: /music spotify <login|code|sync|status|logout>");
          return true;
        }
      }
  }

  private void runSync(Player player, Runnable task) {
    if (plugin.getServer() == null || plugin.getServer().isPrimaryThread()) {
      if (player.isOnline()) {
        task.run();
      }
      return;
    }
    org.bukkit.scheduler.BukkitScheduler scheduler = plugin.getServer().getScheduler();
    if (scheduler == null) {
      if (player.isOnline()) {
        task.run();
      }
      return;
    }
    scheduler.runTask(
        plugin,
        () -> {
          if (player.isOnline()) {
            task.run();
          }
        });
  }
}
