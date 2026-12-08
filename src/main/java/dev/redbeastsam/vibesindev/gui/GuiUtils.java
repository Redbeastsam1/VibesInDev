package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.queue.RepeatMode;
import java.util.Arrays;
import java.util.List;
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
    if (inv == null || material == null) {
      return;
    }
    ItemStack filler = item(material, " ", List.of());
    for (int i = 0; i < inv.getSize(); i++) {
      inv.setItem(i, filler);
    }
  }

  public static void fillBorder(Inventory inv, Material material) {
    if (inv == null || material == null) {
      return;
    }
    int size = inv.getSize();
    if (size < 9) {
      return;
    }
    ItemStack border = item(material, " ", List.of());
    for (int i = 0; i < 9; i++) {
      inv.setItem(i, border);
    }
    if (size >= 18) {
      for (int i = size - 9; i < size; i++) {
        inv.setItem(i, border);
      }
      for (int i = 9; i < size - 9; i += 9) {
        inv.setItem(i, border);
        inv.setItem(i + 8, border);
      }
    }
  }

  public static void fillTopAndBottom(Inventory inv, Material material) {
    if (inv == null || material == null) {
      return;
    }
    int size = inv.getSize();
    if (size < 9) {
      return;
    }
    ItemStack filler = item(material, " ", List.of());
    for (int i = 0; i < 9; i++) {
      inv.setItem(i, filler);
    }
    if (size >= 18) {
      for (int i = size - 9; i < size; i++) {
        inv.setItem(i, filler);
      }
    }
  }

  public static Material discForPosition(int index) {
    return MUSIC_DISCS[Math.floorMod(index, MUSIC_DISCS.length)];
  }

  public static ChatColor repeatColor(RepeatMode mode) {
    if (mode == null) {
      return ChatColor.GRAY;
    }
    return switch (mode) {
      case OFF -> ChatColor.GRAY;
      case TRACK -> ChatColor.YELLOW;
      case QUEUE -> ChatColor.GREEN;
    };
  }

  public static ChatColor repeatColor(MusicParty.RepeatMode mode) {
    if (mode == null) {
      return ChatColor.GRAY;
    }
    return switch (mode) {
      case OFF -> ChatColor.GRAY;
      case ONE -> ChatColor.YELLOW;
      case ALL -> ChatColor.GREEN;
    };
  }

  public static String formatDuration(long seconds) {
    long totalSeconds = Math.max(0L, seconds);
    long h = totalSeconds / 3600L;
    long m = (totalSeconds % 3600L) / 60L;
    long s = totalSeconds % 60L;
    return h > 0 ? String.format("%d:%02d:%02d", h, m, s) : String.format("%d:%02d", m, s);
  }

  public static String formatMs(long ms) {
    return formatDuration(Math.max(0L, ms) / 1000L);
  }

  public static boolean isViewingTopInventory(Player player, Inventory expectedTop) {
    if (player == null || expectedTop == null || !player.isOnline()) {
      return false;
    }
    InventoryView view = player.getOpenInventory();
    return view != null && view.getTopInventory() == expectedTop;
  }
}
