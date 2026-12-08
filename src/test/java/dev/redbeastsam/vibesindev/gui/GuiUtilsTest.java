package dev.redbeastsam.vibesindev.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.queue.RepeatMode;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.junit.jupiter.api.Test;

class GuiUtilsTest {

  @Test
  void discForPositionCyclesThroughMusicDiscs() {
    assertEquals(Material.MUSIC_DISC_13, GuiUtils.discForPosition(0));
    assertEquals(Material.MUSIC_DISC_CAT, GuiUtils.discForPosition(1));
    assertEquals(Material.MUSIC_DISC_WAIT, GuiUtils.discForPosition(11));
    assertEquals(Material.MUSIC_DISC_OTHERSIDE, GuiUtils.discForPosition(12));
    assertEquals(Material.MUSIC_DISC_RELIC, GuiUtils.discForPosition(15));
    assertEquals(Material.MUSIC_DISC_13, GuiUtils.discForPosition(16));
    assertEquals(Material.MUSIC_DISC_RELIC, GuiUtils.discForPosition(-1));
  }

  @Test
  void formatDurationFormatsSecondsAndHours() {
    assertEquals("0:00", GuiUtils.formatDuration(-5L));
    assertEquals("0:00", GuiUtils.formatDuration(0L));
    assertEquals("0:05", GuiUtils.formatDuration(5L));
    assertEquals("1:30", GuiUtils.formatDuration(90L));
    assertEquals("1:00:00", GuiUtils.formatDuration(3600L));
    assertEquals("1:02:03", GuiUtils.formatDuration(3723L));
  }

  @Test
  void formatMsTruncatesSubSecondsAndHandlesNegatives() {
    assertEquals("0:00", GuiUtils.formatMs(-100L));
    assertEquals("0:00", GuiUtils.formatMs(999L));
    assertEquals("0:01", GuiUtils.formatMs(1000L));
    assertEquals("2:05", GuiUtils.formatMs(125_900L));
    assertEquals("1:01:01", GuiUtils.formatMs(3_661_000L));
  }

  @Test
  void repeatColorMapsQueueAndPartyModes() {
    assertEquals(ChatColor.GRAY, GuiUtils.repeatColor(RepeatMode.OFF));
    assertEquals(ChatColor.YELLOW, GuiUtils.repeatColor(RepeatMode.TRACK));
    assertEquals(ChatColor.GREEN, GuiUtils.repeatColor(RepeatMode.QUEUE));
    assertEquals(ChatColor.GRAY, GuiUtils.repeatColor((RepeatMode) null));

    assertEquals(ChatColor.GRAY, GuiUtils.repeatColor(MusicParty.RepeatMode.OFF));
    assertEquals(ChatColor.YELLOW, GuiUtils.repeatColor(MusicParty.RepeatMode.ONE));
    assertEquals(ChatColor.GREEN, GuiUtils.repeatColor(MusicParty.RepeatMode.ALL));
    assertEquals(ChatColor.GRAY, GuiUtils.repeatColor((MusicParty.RepeatMode) null));
  }

  @Test
  void isViewingTopInventoryChecksOnlineStateAndExactTopInventory() {
    Player player = mock(Player.class);
    Inventory expectedTop = mock(Inventory.class);
    Inventory otherTop = mock(Inventory.class);
    InventoryView view = mock(InventoryView.class);

    when(player.isOnline()).thenReturn(true);
    when(player.getOpenInventory()).thenReturn(view);
    when(view.getTopInventory()).thenReturn(expectedTop);
    assertTrue(GuiUtils.isViewingTopInventory(player, expectedTop));

    when(view.getTopInventory()).thenReturn(otherTop);
    assertFalse(GuiUtils.isViewingTopInventory(player, expectedTop));

    when(player.getOpenInventory()).thenReturn(null);
    assertFalse(GuiUtils.isViewingTopInventory(player, expectedTop));

    when(player.isOnline()).thenReturn(false);
    when(player.getOpenInventory()).thenReturn(view);
    when(view.getTopInventory()).thenReturn(expectedTop);
    assertFalse(GuiUtils.isViewingTopInventory(player, expectedTop));

    assertFalse(GuiUtils.isViewingTopInventory(null, expectedTop));
    assertFalse(GuiUtils.isViewingTopInventory(player, null));
  }
}
