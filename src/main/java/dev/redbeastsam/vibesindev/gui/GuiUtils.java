package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.playback.PlaybackSession;
import dev.redbeastsam.vibesindev.playback.PlaybackState;
import dev.redbeastsam.vibesindev.queue.RepeatMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/** Shared GUI construction, formatting, and inventory-view helpers. */
public final class GuiUtils {
  private static final Material[] MUSIC_DISCS = {
    Material.MUSIC_DISC_13,
    Material.MUSIC_DISC_CAT,
    Material.MUSIC_DISC_BLOCKS,
    Material.MUSIC_DISC_CHIRP,
    Material.MUSIC_DISC_FAR,
    Material.MUSIC_DISC_MALL,
    Material.MUSIC_DISC_MELLOHI,
    Material.MUSIC_DISC_STAL,
    Material.MUSIC_DISC_STRAD,
    Material.MUSIC_DISC_WARD,
    Material.MUSIC_DISC_11,
    Material.MUSIC_DISC_WAIT,
    Material.MUSIC_DISC_OTHERSIDE,
    Material.MUSIC_DISC_5,
    Material.MUSIC_DISC_PIGSTEP,
    Material.MUSIC_DISC_RELIC
  };

  public record PlaybackContext(
      MusicParty party, PlaybackSession session, Track track, boolean playing, boolean paused) {}

  private GuiUtils() {}

  public static ItemStack item(Material material, String name, List<String> lore) {
    ItemStack stack = new ItemStack(material);
    ItemMeta meta = stack.getItemMeta();
    if (meta != null) {
      meta.setDisplayName(name);
      meta.setLore(lore);
      meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ENCHANTS);
      stack.setItemMeta(meta);
    }
    return stack;
  }

  public static ItemStack item(Material material, String name, String... lore) {
    List<String> loreList =
        (lore == null || lore.length == 0) ? List.of() : Arrays.asList(lore);
    return item(material, name, loreList);
  }

  public static void fill(Inventory inv, Material material) {
    if (inv == null || material == null) return;
    ItemStack filler = item(material, " ");
    for (int i = 0; i < inv.getSize(); i++) {
      inv.setItem(i, filler);
    }
  }

  public static void fillBorder(Inventory inv, Material material) {
    fillTopAndBottom(inv, material);
    if (inv == null || material == null || inv.getSize() < 18) return;
    ItemStack border = item(material, " ");
    int size = inv.getSize();
    for (int i = 9; i < size - 9; i += 9) {
      inv.setItem(i, border);
      inv.setItem(i + 8, border);
    }
  }

  public static void fillTopAndBottom(Inventory inv, Material material) {
    if (inv == null || material == null || inv.getSize() < 9) return;
    int size = inv.getSize();
    ItemStack filler = item(material, " ");
    for (int i = 0; i < 9; i++) {
      inv.setItem(i, filler);
    }
    if (size >= 18) {
      for (int i = size - 9; i < size; i++) {
        inv.setItem(i, filler);
      }
    }
  }

  public static int[] gridSlots(int startRow, int endRow) {
    int[] slots = new int[(endRow - startRow + 1) * 7];
    int idx = 0;
    for (int r = startRow; r <= endRow; r++) {
      for (int c = 1; c <= 7; c++) {
        slots[idx++] = r * 9 + c;
      }
    }
    return slots;
  }

  public static Material discForPosition(int index) {
    return MUSIC_DISCS[Math.floorMod(index, MUSIC_DISCS.length)];
  }

  public static ChatColor repeatColor(RepeatMode mode) {
    if (mode == null) return ChatColor.GRAY;
    return switch (mode) {
      case OFF -> ChatColor.GRAY;
      case TRACK -> ChatColor.YELLOW;
      case QUEUE -> ChatColor.GREEN;
    };
  }

  public static ChatColor repeatColor(MusicParty.RepeatMode mode) {
    if (mode == null) return ChatColor.GRAY;
    return switch (mode) {
      case OFF -> ChatColor.GRAY;
      case ONE -> ChatColor.YELLOW;
      case ALL -> ChatColor.GREEN;
    };
  }

  public static String formatDuration(long seconds) {
    return Track.formatDuration(seconds, false);
  }

  public static String formatMs(long ms) {
    return formatDuration(Math.max(0L, ms) / 1000L);
  }

  public static boolean isViewingTopInventory(Player player, Inventory expectedTop) {
    if (player == null || expectedTop == null || !player.isOnline()) return false;
    InventoryView view = player.getOpenInventory();
    return view != null && view.getTopInventory() == expectedTop;
  }

  public static PlaybackContext resolvePlaybackContext(VibesInDevPlugin plugin, Player player) {
    MusicParty party =
        plugin.parties() != null ? plugin.parties().getPartyByPlayer(player.getUniqueId()) : null;
    PlaybackSession session =
        (party != null)
            ? plugin.playback().getSession(party.getPartyId())
            : plugin.playback().getSession(player.getUniqueId());
    Track track =
        (party != null && party.getCurrentTrack() != null)
            ? party.getCurrentTrack()
            : (session != null ? session.getTrack() : null);
    boolean playing =
        (party != null)
            ? (party.getCurrentTrack() != null)
            : (session != null
                && (session.getState() == PlaybackState.PLAYING
                    || session.getState() == PlaybackState.PAUSED
                    || session.getState() == PlaybackState.PREPARING)
                && plugin.network().isPlaying(player));
    boolean paused = (party != null) ? party.isPaused() : plugin.network().isPaused(player);
    return new PlaybackContext(party, session, track, playing, paused);
  }

  public static ItemStack autoplayItem(
      VibesInDevPlugin plugin,
      Player player,
      MusicParty party,
      boolean bold,
      String line1,
      String line2) {
    boolean autoplay =
        (party != null)
            ? plugin.recommendations().isPartyAutoplayEnabled(party.getPartyId())
            : plugin.recommendations().isAutoplayEnabled(player.getUniqueId());
    String prefix =
        (autoplay ? ChatColor.GREEN : ChatColor.GRAY) + (bold ? "" + ChatColor.BOLD : "");
    return item(
        autoplay ? Material.LIME_DYE : Material.GRAY_DYE,
        prefix + (party != null ? "Party Autoplay: " : "Autoplay: ") + (autoplay ? "ON" : "OFF"),
        line1,
        line2,
        "",
        autoplay ? ChatColor.GREEN + "Click to disable" : ChatColor.YELLOW + "Click to enable");
  }

  public static boolean toggleAutoplay(VibesInDevPlugin plugin, Player player) {
    if (plugin.recommendations() == null) return false;
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party != null) {
      if (!CommandUtils.requirePerm(player, "vibesindev.party.manage")) return false;
      if (!party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + "Only the party owner can control party autoplay.");
        return false;
      }
      boolean enable = !plugin.recommendations().isPartyAutoplayEnabled(party.getPartyId());
      plugin.recommendations().setPartyAutoplay(party.getPartyId(), enable);
      player.sendMessage(
          (enable ? ChatColor.GREEN + "✓ " : ChatColor.GRAY + "○ ")
              + ChatColor.WHITE
              + "Party autoplay "
              + (enable ? ChatColor.GREEN + "enabled." : ChatColor.GRAY + "disabled."));
      plugin
          .playback()
          .broadcastToParty(
              party,
              ChatColor.LIGHT_PURPLE
                  + "[Party] "
                  + ChatColor.WHITE
                  + player.getName()
                  + " "
                  + (enable ? "enabled" : "disabled")
                  + " party autoplay.",
              player.getUniqueId());
    } else {
      if (!CommandUtils.requirePerm(player, "vibesindev.play")) return false;
      boolean enable = !plugin.recommendations().isAutoplayEnabled(player.getUniqueId());
      plugin.recommendations().setAutoplay(player.getUniqueId(), enable);
      player.sendMessage(
          (enable ? ChatColor.GREEN + "✓ " : ChatColor.GRAY + "○ ")
              + ChatColor.WHITE
              + "Autoplay "
              + (enable ? ChatColor.GREEN + "enabled." : ChatColor.GRAY + "disabled."));
    }
    return true;
  }

  public static ItemStack repeatItem(
      MusicParty party, String repeatName, ChatColor repeatColor) {
    return item(
        Material.REPEATER,
        repeatColor + "Repeat: " + repeatName,
        ChatColor.GRAY
            + (party != null
                ? "Click to cycle: OFF → ONE → ALL"
                : "Click to cycle: OFF → TRACK → QUEUE"));
  }

  public static ItemStack shuffleItem(boolean shuffle) {
    return item(
        shuffle ? Material.COMPARATOR : Material.CLOCK,
        (shuffle ? ChatColor.GREEN : ChatColor.GRAY) + "Shuffle: " + (shuffle ? "ON" : "OFF"),
        ChatColor.GRAY + "Toggle queue shuffle");
  }

  public static void applyPartyRepeat(
      VibesInDevPlugin plugin, Player player, MusicParty party, MusicParty.RepeatMode mode) {
    party.setRepeatMode(mode);
    String msg =
        ChatColor.LIGHT_PURPLE
            + "[Party] "
            + ChatColor.GREEN
            + player.getName()
            + " set repeat to "
            + ChatColor.WHITE
            + mode.name()
            + ChatColor.GREEN
            + ".";
    player.sendMessage(msg);
    plugin.playback().broadcastToParty(party, msg, player.getUniqueId());
  }

  public static void applyPartyShuffle(VibesInDevPlugin plugin, Player player, MusicParty party) {
    boolean enabled = !party.isShuffle();
    party.setShuffle(enabled);
    String msg =
        ChatColor.LIGHT_PURPLE
            + "[Party] "
            + ChatColor.GREEN
            + player.getName()
            + (enabled ? " enabled shuffle." : " disabled shuffle.");
    player.sendMessage(msg);
    plugin.playback().broadcastToParty(party, msg, player.getUniqueId());
  }

  public static boolean toggleRepeat(
      VibesInDevPlugin plugin, Player player, MusicParty party, boolean broadcastParty) {
    if (party != null) {
      if (!CommandUtils.requirePerm(player, "vibesindev.party.manage")) return false;
      if (!party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + "Only the party owner can change repeat mode.");
        return false;
      }
      MusicParty.RepeatMode next =
          switch (party.getRepeatMode()) {
            case OFF -> MusicParty.RepeatMode.ONE;
            case ONE -> MusicParty.RepeatMode.ALL;
            case ALL -> MusicParty.RepeatMode.OFF;
          };
      if (broadcastParty) {
        applyPartyRepeat(plugin, player, party, next);
      } else {
        party.setRepeatMode(next);
        player.sendMessage(ChatColor.GREEN + "Repeat mode: " + next.name());
      }
      return true;
    }
    if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return false;
    RepeatMode next =
        switch (plugin.queues().getRepeatMode(player.getUniqueId())) {
          case OFF -> RepeatMode.TRACK;
          case TRACK -> RepeatMode.QUEUE;
          case QUEUE -> RepeatMode.OFF;
        };
    plugin.queues().setRepeatMode(player.getUniqueId(), next);
    player.sendMessage(ChatColor.GREEN + "Repeat mode: " + next.name());
    return true;
  }

  public static boolean toggleShuffle(
      VibesInDevPlugin plugin,
      Player player,
      MusicParty party,
      boolean broadcastParty,
      String ownerDeniedMsg) {
    if (party != null) {
      if (!CommandUtils.requirePerm(player, "vibesindev.party.manage")) return false;
      if (!party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + ownerDeniedMsg);
        return false;
      }
      if (broadcastParty) {
        applyPartyShuffle(plugin, player, party);
      } else {
        boolean enabled = !party.isShuffle();
        party.setShuffle(enabled);
        player.sendMessage(ChatColor.GREEN + "Shuffle: " + (enabled ? "ON" : "OFF"));
      }
      return true;
    }
    if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return false;
    boolean enabled = !plugin.queues().isShuffle(player.getUniqueId());
    plugin.queues().setShuffle(player.getUniqueId(), enabled);
    player.sendMessage(ChatColor.GREEN + "Shuffle: " + (enabled ? "ON" : "OFF"));
    return true;
  }

  public static void toggleLike(VibesInDevPlugin plugin, Player player, Track track) {
    boolean newLiked = !plugin.cache().isTrackLiked(player.getUniqueId(), track.id());
    plugin.cache().recordTrackLiked(player.getUniqueId(), track.id(), newLiked);
    if (newLiked) {
      if (plugin.recommendations() != null) {
        plugin.recommendations().recordLike(player.getUniqueId(), track);
      }
      player.sendMessage(
          ChatColor.GREEN
              + "❤ Liked "
              + ChatColor.WHITE
              + track.title()
              + ChatColor.GREEN
              + " (+0.5 taste affinity)!");
    } else {
      player.sendMessage(
          ChatColor.YELLOW + "Unliked " + ChatColor.WHITE + track.title() + ChatColor.YELLOW + ".");
    }
  }

  public static void dislikeTrack(
      VibesInDevPlugin plugin,
      Player player,
      MusicParty party,
      Track track,
      String partySkipSuffix) {
    if (plugin.recommendations() != null) {
      plugin.recommendations().recordDislike(player.getUniqueId(), track);
    }
    plugin.cache().recordTrackLiked(player.getUniqueId(), track.id(), false);
    plugin.cache().recordTrackSkipped(player.getUniqueId(), track.id());
    if (party != null && !party.isOwner(player.getUniqueId())) {
      player.sendMessage(
          ChatColor.RED
              + "👎 Disliked "
              + ChatColor.WHITE
              + track.title()
              + ChatColor.RED
              + ". 7-day cooldown applied for your profile.");
      return;
    }
    player.sendMessage(
        ChatColor.RED
            + "👎 Disliked "
            + ChatColor.WHITE
            + track.title()
            + ChatColor.RED
            + ". 7-day cooldown applied. "
            + (party != null ? partySkipSuffix : "Skipping..."));
    if (party != null) {
      plugin.playback().partyNext(player);
    } else {
      plugin.playback().next(player);
    }
  }

  public static int populateTrackPage(
      Inventory inv,
      List<Track> tracks,
      int page,
      int pageSize,
      Map<Integer, String> slotTrackIds,
      String... extraLore) {
    slotTrackIds.clear();
    int start = page * pageSize;
    int end = Math.min(start + pageSize, tracks.size());
    for (int i = start; i < end; i++) {
      Track t = tracks.get(i);
      int slot = 9 + (i - start);
      slotTrackIds.put(slot, t.id());
      List<String> lore = new ArrayList<>();
      lore.add(ChatColor.GRAY + "Artist: " + ChatColor.WHITE + t.artist());
      lore.add(ChatColor.GRAY + "Duration: " + ChatColor.WHITE + t.durationText());
      lore.add("");
      Collections.addAll(lore, extraLore);
      inv.setItem(
          slot,
          item(
              discForPosition(i),
              ChatColor.WHITE + String.valueOf(i + 1) + ". " + t.title(),
              lore));
    }
    return end;
  }

  public static void populateNavButtons(
      Inventory inv,
      int page,
      int end,
      int totalSize,
      String prevTitle,
      String nextTitle,
      String backTitle) {
    if (page > 0) {
      inv.setItem(46, item(Material.ARROW, prevTitle, ChatColor.GRAY + "Page " + page));
    }
    if (end < totalSize) {
      inv.setItem(52, item(Material.ARROW, nextTitle, ChatColor.GRAY + "Page " + (page + 2)));
    }
    inv.setItem(53, item(Material.BARRIER, backTitle, ChatColor.GRAY + "Return to main menu"));
  }
}
