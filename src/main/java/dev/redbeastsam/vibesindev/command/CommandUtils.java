package dev.redbeastsam.vibesindev.command;

import java.util.List;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;

final class CommandUtils {
  private CommandUtils() {}

  static boolean deny(CommandSender sender) {
    sender.sendMessage(ChatColor.RED + "You do not have permission.");
    return true;
  }

  static long parseTime(String time) {
    if (time.contains(":")) {
      String[] parts = time.split(":");
      if (parts.length == 2) {
        try {
          long m = Long.parseLong(parts[0]);
          long s = Long.parseLong(parts[1]);
          return (m * 60 + s) * 1000;
        } catch (NumberFormatException ignored) {
        }
      } else if (parts.length == 3) {
        try {
          long h = Long.parseLong(parts[0]);
          long m = Long.parseLong(parts[1]);
          long s = Long.parseLong(parts[2]);
          return (h * 3600 + m * 60 + s) * 1000;
        } catch (NumberFormatException ignored) {
        }
      }
    } else {
      try {
        long s = Long.parseLong(time.replace("s", ""));
        return s * 1000;
      } catch (NumberFormatException ignored) {
      }
    }
    return -1;
  }


  static List<String> fuzzyComplete(List<String> options, String input) {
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
