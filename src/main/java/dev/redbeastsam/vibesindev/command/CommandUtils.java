package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import java.util.Comparator;
import java.util.List;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public final class CommandUtils {
  private CommandUtils() {}

  public static boolean has(CommandSender sender, String permission) {
    return sender != null
        && permission != null
        && !permission.isBlank()
        && sender.hasPermission(permission);
  }

  public static boolean deny(CommandSender sender) {
    if (sender != null) {
      sender.sendMessage(ChatColor.RED + "You do not have permission.");
    }
    return true;
  }

  public static boolean requirePerm(CommandSender sender, String permission) {
    if (has(sender, permission)) {
      return true;
    }
    deny(sender);
    return false;
  }

  public static Player requirePlayer(CommandSender sender) {
    return requirePlayer(sender, "Only players can use this command.");
  }

  public static Player requirePlayer(CommandSender sender, String nonPlayerMessage) {
    if (sender instanceof Player player) {
      return player;
    }
    if (sender != null) {
      sender.sendMessage(ChatColor.RED + nonPlayerMessage);
    }
    return null;
  }

  public static void runSync(VibesInDevPlugin plugin, CommandSender sender, Runnable task) {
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
    var scheduler = plugin.getServer().getScheduler();
    if (scheduler == null) {
      guarded.run();
      return;
    }
    scheduler.runTask(plugin, guarded);
  }

  public static void sendQueueList(
      Player player, String header, Track current, List<Track> queue, String emptyMessage) {
    player.sendMessage(header);
    if (current != null) {
      player.sendMessage(ChatColor.GREEN + "Now: " + ChatColor.WHITE + current.title());
    }
    if (queue.isEmpty()) {
      player.sendMessage(ChatColor.GRAY + emptyMessage);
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

  public static long parseTime(String time) {
    if (time == null) {
      return -1;
    }
    String trimmed = time.trim();
    if (trimmed.isEmpty()) {
      return -1;
    }

    if (trimmed.contains(":")) {
      String[] parts = trimmed.split(":", -1);
      if (parts.length == 2 || parts.length == 3) {
        try {
          long h = parts.length == 3 ? Long.parseLong(parts[0]) : 0L;
          long m = Long.parseLong(parts[parts.length - 2]);
          long s = Long.parseLong(parts[parts.length - 1]);
          if (h < 0 || m < 0 || s < 0) {
            return -1;
          }
          long totalSeconds =
              Math.addExact(Math.addExact(Math.multiplyExact(h, 3600L), Math.multiplyExact(m, 60L)), s);
          return Math.multiplyExact(totalSeconds, 1000L);
        } catch (NumberFormatException | ArithmeticException ignored) {
        }
      }
    } else {
      String numeric =
          (trimmed.endsWith("s") || trimmed.endsWith("S"))
              ? trimmed.substring(0, trimmed.length() - 1)
              : trimmed;
      try {
        long s = Long.parseLong(numeric);
        return s < 0 ? -1 : Math.multiplyExact(s, 1000L);
      } catch (NumberFormatException | ArithmeticException ignored) {
      }
    }
    return -1;
  }

  public static List<String> fuzzyComplete(List<String> options, String input) {
    if (options == null || options.isEmpty()) {
      return List.of();
    }
    String query = input == null ? "" : input.trim().toLowerCase();

    return options.stream()
        .filter(option -> query.isBlank() || option.toLowerCase().contains(query))
        .sorted(
            Comparator.comparing(
                String::toLowerCase,
                (a, b) -> {
                  if (!query.isBlank()) {
                    int cmp = Boolean.compare(b.equals(query), a.equals(query));
                    if (cmp != 0) return cmp;
                    cmp = Boolean.compare(b.startsWith(query), a.startsWith(query));
                    if (cmp != 0) return cmp;
                    cmp = Integer.compare(a.indexOf(query), b.indexOf(query));
                    if (cmp != 0) return cmp;
                  }
                  return String.CASE_INSENSITIVE_ORDER.compare(a, b);
                }))
        .toList();
  }
}
