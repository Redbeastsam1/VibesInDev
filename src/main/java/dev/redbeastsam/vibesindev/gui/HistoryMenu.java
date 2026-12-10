package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;

/** History GUI - shows the last N songs the player has listened to. */
public final class HistoryMenu extends BaseMenu {
  private static final int PAGE_SIZE = 36; // slots 9-44
  private static final String TITLE = ChatColor.DARK_PURPLE + "" + ChatColor.BOLD + " Play History";

  public HistoryMenu(VibesInDevPlugin plugin) {
    super(plugin);
  }

  public void open(Player player) {
    open(player, 0);
  }

  public void open(Player player, int page) {
    List<Track> history = plugin.queues().history(player.getUniqueId());
    PageState state = new PageState(page, new HashMap<>());
    Inventory inv = createInventory(54, TITLE, state);
    GuiUtils.fillTopAndBottom(inv, Material.BLACK_STAINED_GLASS_PANE);
    populate(inv, history, page, state.slotTrackIds());
    player.openInventory(inv);
  }

  private void populate(
      Inventory inv, List<Track> history, int page, Map<Integer, String> slotTrackIds) {
    inv.setItem(
        4,
        GuiUtils.item(
            Material.BOOK,
            ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "Play History",
            ChatColor.GRAY + "Total tracks: " + ChatColor.WHITE + history.size(),
            ChatColor.GRAY + "Page: " + ChatColor.WHITE + (page + 1),
            "",
            ChatColor.YELLOW + "Click a track to replay it",
            ChatColor.AQUA + "Shift-click to add to queue"));

    if (history.isEmpty()) {
      inv.setItem(
          22,
          GuiUtils.item(
              Material.BARRIER,
              ChatColor.GRAY + "No history yet",
              ChatColor.DARK_GRAY + "Play some songs first!"));
    }

    int end =
        GuiUtils.populateTrackPage(
            inv,
            history,
            page,
            PAGE_SIZE,
            slotTrackIds,
            ChatColor.GREEN + "Click to replay",
            ChatColor.AQUA + "Shift-click to add to queue");

    inv.setItem(
        45,
        GuiUtils.item(
            Material.LAVA_BUCKET,
            ChatColor.RED + "Clear History",
            ChatColor.GRAY + "Remove your entire play history"));
    inv.setItem(
        49,
        GuiUtils.item(
            Material.JUKEBOX,
            ChatColor.GREEN + "Play All",
            ChatColor.GRAY + "Add all history tracks to your queue"));

    GuiUtils.populateNavButtons(
        inv,
        page,
        end,
        history.size(),
        ChatColor.YELLOW + "<< Previous Page",
        ChatColor.YELLOW + "Next Page >>",
        ChatColor.RED + "Back");
  }

  @Override
  protected void handleClick(
      Player player, Inventory top, MenuHolder holder, int slot, InventoryClickEvent event) {
    PageState state = (PageState) holder.data();
    int page = state.page();
    List<Track> history = plugin.queues().history(player.getUniqueId());
    boolean shift = event.isShiftClick();

    if (slot >= 9 && slot <= 44) {
      String expectedTrackId = state.slotTrackIds().get(slot);
      if (expectedTrackId == null) return;
      if (!CommandUtils.requirePerm(player, shift ? "vibesindev.queue" : "vibesindev.play")) return;

      MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
      if (party != null && !party.isOwner(player.getUniqueId())) {
        player.sendMessage(
            ChatColor.RED
                + (shift
                    ? "Only the party owner can modify the party queue."
                    : "Only the party owner can control party playback."));
        return;
      }

      int index = page * PAGE_SIZE + (slot - 9);
      if (index < 0
          || index >= history.size()
          || !expectedTrackId.equals(history.get(index).id())) {
        player.sendMessage(ChatColor.YELLOW + "History updated; refreshing view.");
        refreshLater(top, player, () -> open(player, page));
        return;
      }

      Track t = history.get(index);
      if (shift) {
        try {
          if (party != null) {
            party.enqueue(t);
            player.sendMessage(
                ChatColor.GREEN + "Added to party queue: " + ChatColor.WHITE + t.title());
          } else {
            plugin.queues().enqueue(player.getUniqueId(), t);
            player.sendMessage(
                ChatColor.GREEN + "Added to queue: " + ChatColor.WHITE + t.title());
          }
        } catch (IllegalStateException e) {
          player.sendMessage(ChatColor.RED + "Queue is full.");
        }
      } else {
        player.sendMessage(ChatColor.AQUA + "Replaying: " + ChatColor.WHITE + t.title());
        if (party != null) plugin.playback().playParty(player, t);
        else plugin.playback().playNow(player, t);
      }
      refreshLater(top, player, () -> open(player, page));
      return;
    }

    switch (slot) {
      case 45 -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return;
        plugin.queues().clearHistory(player.getUniqueId());
        player.sendMessage(ChatColor.RED + "Play history cleared.");
        refreshLater(top, player, () -> open(player, 0));
      }
      case 46 -> {
        if (page > 0) refreshLater(top, player, () -> open(player, page - 1));
      }
      case 49 -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return;
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null && !party.isOwner(player.getUniqueId())) {
          player.sendMessage(ChatColor.RED + "Only the party owner can modify the party queue.");
          return;
        }
        int queued = 0;
        for (Track t : history) {
          try {
            if (party != null) party.enqueue(t);
            else plugin.queues().enqueue(player.getUniqueId(), t);
            queued++;
          } catch (IllegalStateException e) {
            break;
          }
        }
        player.sendMessage(
            ChatColor.GREEN
                + "Added "
                + queued
                + " tracks from history to "
                + (party != null ? "party queue." : "queue."));
        refreshLater(top, player, () -> open(player, page));
      }
      case 52 -> {
        if ((page + 1) * PAGE_SIZE < history.size()) {
          refreshLater(top, player, () -> open(player, page + 1));
        }
      }
      case 53 -> plugin.musicMenu().open(player);
      default -> {}
    }
  }
}
