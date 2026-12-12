package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.cache.TrackCache.TelemetryStats;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.playback.PlaybackSession;
import dev.redbeastsam.vibesindev.util.ProcessRunner;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    if (!CommandUtils.requirePerm(sender, "vibesindev.admin")) {
      return true;
    }
    plugin.reloadConfig();
    if (plugin.network() != null) {
      plugin.network().validateConfig();
    }
    sender.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "VibesInDev reloaded.");
    return true;
  }

  void status(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.admin")) return;

    long freeMemory = Runtime.getRuntime().freeMemory() / 1024 / 1024;
    long totalMemory = Runtime.getRuntime().totalMemory() / 1024 / 1024;
    var metrics = plugin.metrics();

    List.of(
            ChatColor.GOLD + "=== VibesInDev Diagnostics ===",
            ChatColor.YELLOW + "Plugin Version: " + ChatColor.WHITE + plugin.getDescription().getVersion(),
            ChatColor.YELLOW + "Server Version: " + ChatColor.WHITE + plugin.getServer().getVersion(),
            ChatColor.YELLOW
                + "Active External Processes: "
                + ChatColor.WHITE
                + ProcessRunner.getActiveProcesses().size(),
            ChatColor.YELLOW + "Memory: " + ChatColor.WHITE + freeMemory + "MB free / " + totalMemory + "MB total",
            ChatColor.GOLD + "--- Metrics ---",
            ChatColor.YELLOW + "Tracks Requested: " + ChatColor.WHITE + metrics.getTracksRequested(),
            ChatColor.YELLOW + "Tracks Played: " + ChatColor.WHITE + metrics.getTracksPlayed(),
            ChatColor.YELLOW + "Tracks Completed: " + ChatColor.WHITE + metrics.getTracksCompleted(),
            ChatColor.YELLOW + "Tracks Failed: " + ChatColor.WHITE + metrics.getTracksFailed(),
            ChatColor.YELLOW + "Cache Hits: " + ChatColor.WHITE + metrics.getCacheHits(),
            ChatColor.YELLOW + "Cache Misses: " + ChatColor.WHITE + metrics.getCacheMisses(),
            ChatColor.YELLOW + "yt-dlp Failures: " + ChatColor.WHITE + metrics.getYtDlpFailures(),
            ChatColor.YELLOW + "FFmpeg Failures: " + ChatColor.WHITE + metrics.getFfmpegFailures(),
            ChatColor.YELLOW + "Disconnects: " + ChatColor.WHITE + metrics.getDisconnects())
        .forEach(player::sendMessage);
  }

  void debug(Player player, String[] args) {
    if (!CommandUtils.requirePerm(player, "vibesindev.admin")) return;

    Player target = args.length > 1 ? Bukkit.getPlayer(args[1]) : player;
    if (target == null) {
      player.sendMessage(ChatColor.RED + "Player not found.");
      return;
    }

    player.sendMessage(ChatColor.GOLD + "=== Debug: " + target.getName() + " ===");
    player.sendMessage(ChatColor.YELLOW + "[Playback]");
    PlaybackSession session = plugin.playback().getSession(target.getUniqueId());
    if (session != null) {
      player.sendMessage("player=" + target.getName());
      player.sendMessage("track=" + (session.getTrack() != null ? session.getTrack().id() : "null"));
      if (session.getTrack() != null) {
        String posStr = Track.formatDuration(session.getPositionMs() / 1000L);
        player.sendMessage("position=" + posStr + " / " + session.getTrack().durationText());
      }
      player.sendMessage("session=" + session.getSessionId());
      player.sendMessage("state=" + session.getState().name());
    } else {
      player.sendMessage("No active playback session.");
    }

    player.sendMessage(ChatColor.YELLOW + "\n[Queue]");
    Track current = plugin.queues().current(target.getUniqueId());
    List<Track> q = plugin.queues().list(target.getUniqueId());
    player.sendMessage("current=" + (current != null ? current.id() : "null"));
    player.sendMessage("next=" + (!q.isEmpty() ? q.get(0).id() : "null"));
    player.sendMessage("size=" + q.size());
    player.sendMessage("repeat=" + plugin.queues().getRepeatMode(target.getUniqueId()).name());
    player.sendMessage("shuffle=" + plugin.queues().isShuffle(target.getUniqueId()));

    player.sendMessage(ChatColor.YELLOW + "\n[Party]");
    MusicParty party = plugin.parties().getPartyByPlayer(target.getUniqueId());
    if (party != null) {
      player.sendMessage("party=" + party.getPartyId());
      player.sendMessage("members=" + party.getMembers().size());
      player.sendMessage(
          "position=" + (party.getCurrentTrack() != null ? party.getCurrentTrack().id() : "null"));
    } else {
      player.sendMessage("No active party.");
    }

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

  void rec(CommandSender sender, String[] args) {
    if (!CommandUtils.requirePerm(sender, "vibesindev.admin")) return;
    if (args.length >= 2) {
      if (args[1].equalsIgnoreCase("stats")) {
        recStats(sender, Arrays.copyOfRange(args, 1, args.length));
        return;
      }
      if (args[1].equalsIgnoreCase("train")) {
        recTrain(sender);
        return;
      }
    }
    sender.sendMessage(ChatColor.RED + "Usage: /music rec <stats [days]|train>");
  }

  private void recTrain(CommandSender sender) {
    if (plugin.recommendations() == null) {
      sender.sendMessage(ChatColor.RED + "Recommendation system is not available.");
      return;
    }
    sender.sendMessage(ChatColor.GRAY + "Training learned ranker from recommendation telemetry...");
    plugin
        .recommendations()
        .trainRankerAsync(true)
        .thenAccept(
            result ->
                CommandUtils.runSync(
                    plugin,
                    sender,
                    () -> {
                      if (result.trained()) {
                        sender.sendMessage(
                            ChatColor.GREEN
                                + "✓ LearnedRanker trained on "
                                + result.sampleCount()
                                + " samples (avg log-loss: "
                                + String.format(Locale.ROOT, "%.4f", result.avgLogLoss())
                                + ").");
                      } else {
                        sender.sendMessage(ChatColor.YELLOW + result.message());
                      }
                    }));
  }

  void recStats(CommandSender sender, String[] args) {
    if (!CommandUtils.requirePerm(sender, "vibesindev.admin")) return;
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
            TelemetryStats stats = plugin.cache().getRecommendationStats(queryDays);
            CommandUtils.runSync(
                plugin,
                sender,
                () -> sendTelemetryStats(sender, queryDays, stats));
          } catch (Exception e) {
            CommandUtils.runSync(
                plugin,
                sender,
                () ->
                    sender.sendMessage(
                        ChatColor.RED + "Failed to retrieve telemetry stats: " + e.getMessage()));
          }
        });
  }

  private void sendTelemetryStats(CommandSender sender, int queryDays, TelemetryStats stats) {
    if (stats == null || stats.totalImpressions() == 0) {
      sender.sendMessage(
          ChatColor.YELLOW
              + "No recommendation impressions recorded in the last "
              + queryDays
              + " days.");
      return;
    }

    sender.sendMessage(
        ChatColor.GOLD + "=== Recommendation Engine Telemetry (Last " + queryDays + "d) ===");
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
            + String.format(Locale.ROOT, "%.1f%%", stats.completionRate() * 100)
            + ChatColor.GRAY
            + " ["
            + stats.completedCount()
            + "], Early Skip: "
            + ChatColor.RED
            + String.format(Locale.ROOT, "%.1f%%", stats.earlySkipRate() * 100)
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

    sendCountsIfPresent(sender, "Modes: ", stats.modeCounts());
    sendCountsIfPresent(sender, "Selected Sources: ", stats.sourceCounts());
    sendCountsIfPresent(sender, "Relaxation: ", stats.relaxationLevels());
    if (plugin.recommendations() != null && plugin.recommendations().engine() != null) {
      var ranker = plugin.recommendations().engine().learnedRanker();
      if (ranker != null) {
        String state =
            ranker.isLoaded()
                ? (ranker.isShadowMode() ? "Loaded (Shadow)" : "Active (" + ranker.getVersion() + ")")
                : "Not loaded (Heuristic baseline)";
        sender.sendMessage(ChatColor.GRAY + "Learned Ranker: " + ChatColor.WHITE + state);
      }
    }
  }

  private void sendCountsIfPresent(
      CommandSender sender, String label, Map<String, ?> counts) {
    if (counts.isEmpty()) return;
    StringBuilder sb = new StringBuilder();
    counts.forEach((k, v) -> sb.append(k).append(": ").append(v).append("  "));
    sender.sendMessage(ChatColor.GRAY + label + ChatColor.WHITE + sb.toString().trim());
  }
}
