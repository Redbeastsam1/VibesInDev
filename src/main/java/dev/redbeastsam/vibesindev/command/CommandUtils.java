package dev.redbeastsam.vibesindev.command;

import java.util.List;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;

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
      if (parts.length == 2) {
        try {
          long m = Long.parseLong(parts[0]);
          long s = Long.parseLong(parts[1]);
          if (m < 0 || s < 0) {
            return -1;
          }
          return Math.multiplyExact(Math.addExact(Math.multiplyExact(m, 60L), s), 1000L);
        } catch (NumberFormatException | ArithmeticException ignored) {
        }
      } else if (parts.length == 3) {
        try {
          long h = Long.parseLong(parts[0]);
          long m = Long.parseLong(parts[1]);
          long s = Long.parseLong(parts[2]);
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
        if (s < 0) {
          return -1;
        }
        return Math.multiplyExact(s, 1000L);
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
        .filter(
            option -> {
              if (query.isBlank()) {
                return true;
              }

              return option.toLowerCase().contains(query);
            })
        .sorted(
            (a, b) -> {
              String lowerA = a.toLowerCase();

              String lowerB = b.toLowerCase();

              if (!query.isBlank()) {
                boolean exactA = lowerA.equals(query);

                boolean exactB = lowerB.equals(query);

                if (exactA != exactB) {
                  return exactA ? -1 : 1;
                }

                boolean startsA = lowerA.startsWith(query);

                boolean startsB = lowerB.startsWith(query);

                if (startsA != startsB) {
                  return startsA ? -1 : 1;
                }

                int positionA = lowerA.indexOf(query);

                int positionB = lowerB.indexOf(query);

                if (positionA != positionB) {
                  return Integer.compare(positionA, positionB);
                }
              }

              return String.CASE_INSENSITIVE_ORDER.compare(a, b);
            })
        .toList();
  }
}
