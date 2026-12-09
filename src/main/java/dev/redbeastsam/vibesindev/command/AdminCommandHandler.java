package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;


final class AdminCommandHandler {
  private final VibesInDevPlugin plugin;

  AdminCommandHandler(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  boolean reload(CommandSender sender) {
    if (!sender.hasPermission("vibesindev.admin")) {
      return CommandUtils.deny(sender);
    }
    plugin.reloadConfig();
    if (plugin.network() != null) {
      plugin.network().validateConfig();
    }
    sender.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "VibesInDev reloaded.");
    return true;
  }

  void rec(CommandSender sender, String[] args) {
    recCommand(sender, args);
  }

  void recStats(CommandSender sender, String[] args) {
    recStatsCommand(sender, args);
  }

  void statusCmd(Player player) {
    status(player);
  }

  void debugCmd(Player player, String[] args) {
    debug(player, args);
  }

  private void status(Player player) {
    if (!player.hasPermission("vibesindev.admin")) {
      CommandUtils.deny(player);
      return;
    }

    player.sendMessage(ChatColor.GOLD + "=== VibesInDev Diagnostics ===");
    player.sendMessage(
        ChatColor.YELLOW
            + "Plugin Version: "
            + ChatColor.WHITE
            + plugin.getDescription().getVersion());
    player.sendMessage(
        ChatColor.YELLOW + "Server Version: " + ChatColor.WHITE + plugin.getServer().getVersion());
    player.sendMessage(
        ChatColor.YELLOW
            + "Active External Processes: "
            + ChatColor.WHITE
            + dev.redbeastsam.vibesindev.util.ProcessRunner.getActiveProcesses().size());

    long freeMemory = Runtime.getRuntime().freeMemory() / 1024 / 1024;
    long totalMemory = Runtime.getRuntime().totalMemory() / 1024 / 1024;
    player.sendMessage(
        ChatColor.YELLOW
            + "Memory: "
            + ChatColor.WHITE
            + freeMemory
            + "MB free / "
            + totalMemory
            + "MB total");

    player.sendMessage(ChatColor.GOLD + "--- Metrics ---");
    player.sendMessage(
        ChatColor.YELLOW
            + "Tracks Requested: "
            + ChatColor.WHITE
            + plugin.metrics().getTracksRequested());
    player.sendMessage(
        ChatColor.YELLOW
            + "Tracks Played: "
            + ChatColor.WHITE
            + plugin.metrics().getTracksPlayed());
    player.sendMessage(
        ChatColor.YELLOW
            + "Tracks Completed: "
            + ChatColor.WHITE
            + plugin.metrics().getTracksCompleted());
    player.sendMessage(
        ChatColor.YELLOW
            + "Tracks Failed: "
            + ChatColor.WHITE
            + plugin.metrics().getTracksFailed());
    player.sendMessage(
        ChatColor.YELLOW + "Cache Hits: " + ChatColor.WHITE + plugin.metrics().getCacheHits());
    player.sendMessage(
        ChatColor.YELLOW + "Cache Misses: " + ChatColor.WHITE + plugin.metrics().getCacheMisses());
    player.sendMessage(
        ChatColor.YELLOW
            + "yt-dlp Failures: "
            + ChatColor.WHITE
            + plugin.metrics().getYtDlpFailures());
    player.sendMessage(
        ChatColor.YELLOW
            + "FFmpeg Failures: "
            + ChatColor.WHITE
            + plugin.metrics().getFfmpegFailures());
    player.sendMessage(
        ChatColor.YELLOW + "Disconnects: " + ChatColor.WHITE + plugin.metrics().getDisconnects());
  }

  private void debug(Player player, String[] args) {
    if (!player.hasPermission("vibesindev.admin")) {
      CommandUtils.deny(player);
      return;
    }

    Player target = args.length > 1 ? Bukkit.getPlayer(args[1]) : player;
    if (target == null) {
      player.sendMessage(ChatColor.RED + "Player not found.");
      return;
    }

    player.sendMessage(ChatColor.GOLD + "=== Debug: " + target.getName() + " ===");

    // [Playback]
    player.sendMessage(ChatColor.YELLOW + "[Playback]");
    dev.redbeastsam.vibesindev.playback.PlaybackSession session =
        plugin.playback().getSession(target.getUniqueId());

    if (session != null) {
      player.sendMessage("player=" + target.getName());
      player.sendMessage(
          "track=" + (session.getTrack() != null ? session.getTrack().id() : "null"));

      if (session.getTrack() != null) {
        long posS = session.getPositionMs() / 1000;
        long h = posS / 3600;
        long m = (posS % 3600) / 60;
        long s = posS % 60;
        String posStr =
            h > 0 ? String.format("%02d:%02d:%02d", h, m, s) : String.format("%02d:%02d", m, s);
        player.sendMessage("position=" + posStr + " / " + session.getTrack().durationText());
      }

      player.sendMessage("session=" + session.getSessionId());
      player.sendMessage("state=" + session.getState().name());
    } else {
      player.sendMessage("No active playback session.");
    }

    // [Queue]
    player.sendMessage(ChatColor.YELLOW + "\n[Queue]");
    dev.redbeastsam.vibesindev.model.Track current = plugin.queues().current(target.getUniqueId());
    java.util.List<dev.redbeastsam.vibesindev.model.Track> q =
        plugin.queues().list(target.getUniqueId());
    player.sendMessage("current=" + (current != null ? current.id() : "null"));
    player.sendMessage("next=" + (!q.isEmpty() ? q.get(0).id() : "null"));
    player.sendMessage("size=" + q.size());
    player.sendMessage("repeat=" + plugin.queues().getRepeatMode(target.getUniqueId()).name());
    player.sendMessage("shuffle=" + plugin.queues().isShuffle(target.getUniqueId()));

    // [Party]
    player.sendMessage(ChatColor.YELLOW + "\n[Party]");
    dev.redbeastsam.vibesindev.party.MusicParty party =
        plugin.parties().getPartyByPlayer(target.getUniqueId());
    if (party != null) {
      player.sendMessage("party=" + party.getPartyId());
      player.sendMessage("members=" + party.getMembers().size());
      player.sendMessage(
          "position=" + (party.getCurrentTrack() != null ? party.getCurrentTrack().id() : "null"));
    } else {
      player.sendMessage("No active party.");
    }

    // [Stream]
    player.sendMessage(ChatColor.YELLOW + "\n[Stream]");
    player.sendMessage(
        "Connection: " + (plugin.network().isSupported(target) ? "CONNECTED" : "DISCONNECTED"));
    if (session != null && session.getStreamId() != null) {
      player.sendMessage("session=" + session.getSessionId());
      player.sendMessage("stream=" + session.getStreamId());
      player.sendMessage("state=" + (plugin.network().isPlaying(target) ? "ACTIVE" : "INACTIVE"));
    } else {
      player.sendMessage("No active stream.");
    }
  }

  // ============================================================
  // PARTY COMMANDS
  // ============================================================


  private void recCommand(CommandSender sender, String[] args) {
    if (!sender.hasPermission("vibesindev.admin")) {
      CommandUtils.deny(sender);
      return;
    }
    if (args.length >= 2 && args[1].equalsIgnoreCase("stats")) {
      String[] statsArgs = Arrays.copyOfRange(args, 1, args.length);
      recStatsCommand(sender, statsArgs);
      return;
    }
    sender.sendMessage(ChatColor.RED + "Usage: /music rec stats [days]");
  }

  private void recStatsCommand(CommandSender sender, String[] args) {
    if (!sender.hasPermission("vibesindev.admin")) {
      CommandUtils.deny(sender);
      return;
    }
    if (plugin.cache() == null) {
      sender.sendMessage(ChatColor.RED + "Database cache is not available.");
      return;
    }

    int days = 7;
    if (args.length >= 2) {
      try {
        days = Math.max(1, Integer.parseInt(args[1]));
      } catch (NumberFormatException e) {
        sender.sendMessage(ChatColor.RED + "Invalid number of days: " + args[1]);
        return;
      }
    }

    int queryDays = days;
    sender.sendMessage(
        ChatColor.GRAY
            + "Querying recommendation telemetry for the last "
            + queryDays
            + " days...");
    CompletableFuture.runAsync(
        () -> {
          try {
            dev.redbeastsam.vibesindev.cache.TrackCache.TelemetryStats stats =
                plugin.cache().getRecommendationStats(queryDays);
            runSync(
                sender,
                () -> {
                  if (stats == null || stats.totalImpressions() == 0) {
                    sender.sendMessage(
                        ChatColor.YELLOW
                            + "No recommendation impressions recorded in the last "
                            + queryDays
                            + " days.");
                    return;
                  }

                  sender.sendMessage(
                      ChatColor.GOLD
                          + "=== Recommendation Engine Telemetry (Last "
                          + queryDays
                          + "d) ===");
                  sender.sendMessage(
                      ChatColor.GRAY
                          + "Total Impressions: "
                          + ChatColor.WHITE
                          + stats.totalImpressions()
                          + ChatColor.GRAY
                          + " (v2: "
                          + ChatColor.GREEN
                          + stats.v2Count()
                          + ChatColor.GRAY
                          + ", v1: "
                          + ChatColor.YELLOW
                          + stats.v1Count()
                          + ChatColor.GRAY
                          + ")"
                          + ChatColor.GRAY
                          + " | Solo: "
                          + ChatColor.WHITE
                          + stats.soloCount()
                          + ChatColor.GRAY
                          + ", Party: "
                          + ChatColor.WHITE
                          + stats.partyCount());

                  sender.sendMessage(
                      ChatColor.GRAY
                          + "Listening Outcomes: "
                          + ChatColor.WHITE
                          + stats.totalOutcomes()
                          + ChatColor.GRAY
                          + " (Completed: "
                          + ChatColor.GREEN
                          + String.format(
                              java.util.Locale.ROOT, "%.1f%%", stats.completionRate() * 100)
                          + ChatColor.GRAY
                          + " ["
                          + stats.completedCount()
                          + "], Early Skip: "
                          + ChatColor.RED
                          + String.format(
                              java.util.Locale.ROOT, "%.1f%%", stats.earlySkipRate() * 100)
                          + ChatColor.GRAY
                          + " ["
                          + stats.earlySkipCount()
                          + "], Late Skip: "
                          + ChatColor.YELLOW
                          + stats.lateSkipCount()
                          + ")");

                  sender.sendMessage(
                      ChatColor.GRAY
                          + "Latency (ms): "
                          + ChatColor.AQUA
                          + "p50="
                          + stats.p50LatencyMs()
                          + "ms"
                          + ChatColor.GRAY
                          + ", "
                          + ChatColor.AQUA
                          + "p95="
                          + stats.p95LatencyMs()
                          + "ms");

                  if (!stats.modeCounts().isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    stats
                        .modeCounts()
                        .forEach((k, v) -> sb.append(k).append(": ").append(v).append("  "));
                    sender.sendMessage(
                        ChatColor.GRAY + "Modes: " + ChatColor.WHITE + sb.toString().trim());
                  }

                  if (!stats.sourceCounts().isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    stats
                        .sourceCounts()
                        .forEach((k, v) -> sb.append(k).append(": ").append(v).append("  "));
                    sender.sendMessage(
                        ChatColor.GRAY
                            + "Selected Sources: "
                            + ChatColor.WHITE
                            + sb.toString().trim());
                  }

                  if (!stats.relaxationLevels().isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    stats
                        .relaxationLevels()
                        .forEach((k, v) -> sb.append(k).append(": ").append(v).append("  "));
                    sender.sendMessage(
                        ChatColor.GRAY + "Relaxation: " + ChatColor.WHITE + sb.toString().trim());
                  }
                });
          } catch (Exception e) {
            runSync(
                sender,
                () ->
                    sender.sendMessage(
                        ChatColor.RED + "Failed to retrieve telemetry stats: " + e.getMessage()));
          }
        });
  }

  private void runSync(CommandSender sender, Runnable task) {
    Runnable guarded =
        () -> {
          if (!(sender instanceof Player p) || p.isOnline()) {
            task.run();
          }
        };
    if (plugin.getServer() == null || plugin.getServer().isPrimaryThread()) {
      guarded.run();
      return;
    }
    org.bukkit.scheduler.BukkitScheduler scheduler = plugin.getServer().getScheduler();
    if (scheduler == null) {
      guarded.run();
      return;
    }
    scheduler.runTask(plugin, guarded);
  }

}
