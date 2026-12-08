package dev.redbeastsam.vibesindev.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

class CommandUtilsTest {

  @Test
  void parseTimeAcceptsValidFormats() {
    assertEquals(90_000L, CommandUtils.parseTime("1:30"));
    assertEquals(5_000L, CommandUtils.parseTime("0:05"));
    assertEquals(0L, CommandUtils.parseTime("00:00"));
    assertEquals(3_723_000L, CommandUtils.parseTime("1:02:03"));
    assertEquals(90_000L, CommandUtils.parseTime("0:01:30"));
    assertEquals(90_000L, CommandUtils.parseTime("90s"));
    assertEquals(90_000L, CommandUtils.parseTime("90S"));
    assertEquals(90_000L, CommandUtils.parseTime("90"));
    assertEquals(0L, CommandUtils.parseTime("0"));
    assertEquals(45_000L, CommandUtils.parseTime(" 45s "));
  }

  @Test
  void parseTimeRejectsInvalidAndNegativeInputs() {
    assertEquals(-1L, CommandUtils.parseTime("1:-30"));
    assertEquals(-1L, CommandUtils.parseTime("-1:30"));
    assertEquals(-1L, CommandUtils.parseTime("-1:02:03"));
    assertEquals(-1L, CommandUtils.parseTime("1:-2:03"));
    assertEquals(-1L, CommandUtils.parseTime("1:02:-3"));
    assertEquals(-1L, CommandUtils.parseTime("-5"));
    assertEquals(-1L, CommandUtils.parseTime("-5s"));
    assertEquals(-1L, CommandUtils.parseTime("abc"));
    assertEquals(-1L, CommandUtils.parseTime("1s2s"));
    assertEquals(-1L, CommandUtils.parseTime("s"));
    assertEquals(-1L, CommandUtils.parseTime("1:30s"));
    assertEquals(-1L, CommandUtils.parseTime("1:30:"));
    assertEquals(-1L, CommandUtils.parseTime("1:2:3:4"));
    assertEquals(-1L, CommandUtils.parseTime(""));
    assertEquals(-1L, CommandUtils.parseTime("   "));
    assertEquals(-1L, CommandUtils.parseTime(null));
  }

  @Test
  void fuzzyCompleteRanksExactThenPrefixThenSubstring() {
    List<String> options = List.of("autoplay", "play", "playlist", "replay");
    assertEquals(
        List.of("play", "playlist", "replay", "autoplay"),
        CommandUtils.fuzzyComplete(options, "play"));
  }

  @Test
  void fuzzyCompleteHandlesBlankAndNullInputs() {
    List<String> options = List.of("skip", "play", "queue");
    assertEquals(List.of("play", "queue", "skip"), CommandUtils.fuzzyComplete(options, ""));
    assertEquals(List.of("play", "queue", "skip"), CommandUtils.fuzzyComplete(options, null));
    assertEquals(List.of(), CommandUtils.fuzzyComplete(null, "play"));
  }

  @Test
  void hasChecksSenderPermissionsSafely() {
    CommandSender sender = mock(CommandSender.class);
    when(sender.hasPermission("vibesindev.play")).thenReturn(true);
    when(sender.hasPermission("vibesindev.admin")).thenReturn(false);

    assertTrue(CommandUtils.has(sender, "vibesindev.play"));
    assertFalse(CommandUtils.has(sender, "vibesindev.admin"));
    assertFalse(CommandUtils.has(null, "vibesindev.play"));
    assertFalse(CommandUtils.has(sender, null));
    assertFalse(CommandUtils.has(sender, " "));
  }

  @Test
  void denySendsPermissionMessageAndReturnsTrue() {
    CommandSender sender = mock(CommandSender.class);
    assertTrue(CommandUtils.deny(sender));
    verify(sender).sendMessage(ChatColor.RED + "You do not have permission.");

    // Also verify null sender is tolerated cleanly.
    assertTrue(CommandUtils.deny(null));
  }
}
