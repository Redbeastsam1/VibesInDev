package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

/**
 * History GUI - shows the last N songs the player has listened to. Click a track to replay it
 * immediately, or shift-click to add to queue. Persisted across server restarts via the SQLite
 * player_history table.
 *
 * <p>Layout: 6-row chest (54 slots) Rows 0-4 (slots 0-44): up to 5x9 = 45 track entries (paginated
 * in groups of 36, slots 9-44) Row 0 (slots 0-8): header/summary bar Row 5 (slots 45-53):
 * navigation + controls
 */
public final class HistoryMenu implements Listener {
  private static final int PAGE_SIZE = 36; // slots 9-44
  private static final String TITLE = ChatColor.DARK_PURPLE + "" + ChatColor.BOLD + " Play History";
  private final VibesInDevPlugin plugin;

  public HistoryMenu(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  public void open(Player player) {
    open(player, 0);
  }

  public void open(Player player, int page) {
    List<Track> history = plugin.queues().history(player.getUniqueId());

    HistoryHolder holder = new HistoryHolder(page, new HashMap<>());
    Inventory inv = Bukkit.createInventory(holder, 54, TITLE);

    GuiUtils.fillTopAndBottom(inv, Material.BLACK_STAINED_GLASS_PANE);
    populate(inv, history, page, holder.slotTrackIds());

    player.openInventory(inv);
  }

  // -----------------------------------------------------------------------
  // Populate
  // -----------------------------------------------------------------------

  private void populate(
      Inventory inv, List<Track> history, int page, Map<Integer, String> slotTrackIds) {
    // --- Header slot 4: summary ---
    List<String> summaryLore = new ArrayList<>();
    summaryLore.add(ChatColor.GRAY + "Total tracks: " + ChatColor.WHITE + history.size());
    summaryLore.add(ChatColor.GRAY + "Page: " + ChatColor.WHITE + (page + 1));
    summaryLore.add("");
    summaryLore.add(ChatColor.YELLOW + "Click a track to replay it");
    summaryLore.add(ChatColor.AQUA + "Shift-click to add to queue");
    inv.setItem(
        4,
        GuiUtils.item(
            Material.BOOK,
            ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "Play History",
            summaryLore));

    if (history.isEmpty()) {
      inv.setItem(
          22,
          GuiUtils.item(
              Material.BARRIER,
              ChatColor.GRAY + "No history yet",
              List.of(ChatColor.DARK_GRAY + "Play some songs first!")));
    }

    // --- Track slots 9-44 ---
    slotTrackIds.clear();
    int start = page * PAGE_SIZE;
    int end = Math.min(start + PAGE_SIZE, history.size());

    for (int i = start; i < end; i++) {
      Track t = history.get(i);
      int slot = 9 + (i - start);
      int pos = i + 1;
      slotTrackIds.put(slot, t.id());

      List<String> lore = new ArrayList<>();
      lore.add(ChatColor.GRAY + "Artist: " + ChatColor.WHITE + t.artist());
      lore.add(ChatColor.GRAY + "Duration: " + ChatColor.WHITE + t.durationText());
      lore.add("");
      lore.add(ChatColor.GREEN + "Click to replay");
      lore.add(ChatColor.AQUA + "Shift-click to add to queue");

      Material disc = GuiUtils.discForPosition(i);
      inv.setItem(
          slot,
          GuiUtils.item(disc, ChatColor.WHITE + String.valueOf(pos) + ". " + t.title(), lore));
    }

    // --- Bottom bar ---
    // Slot 45: clear history
    inv.setItem(
        45,
        GuiUtils.item(
            Material.LAVA_BUCKET,
            ChatColor.RED + "Clear History",
            List.of(ChatColor.GRAY + "Remove your entire play history")));

    // Slot 46: previous page
    if (page > 0) {
      inv.setItem(
          46,
          GuiUtils.item(
              Material.ARROW,
              ChatColor.YELLOW + "<< Previous Page",
              List.of(ChatColor.GRAY + "Page " + page)));
    }

    // Slot 52: next page
    if (end < history.size()) {
      inv.setItem(
          52,
          GuiUtils.item(
              Material.ARROW,
              ChatColor.YELLOW + "Next Page >>",
              List.of(ChatColor.GRAY + "Page " + (page + 2))));
    }

    // Slot 49: play all (re-queue entire history)
    inv.setItem(
        49,
        GuiUtils.item(
            Material.JUKEBOX,
            ChatColor.GREEN + "Play All",
            List.of(ChatColor.GRAY + "Add all history tracks to your queue")));

    // Slot 53: back
    inv.setItem(
        53,
        GuiUtils.item(
            Material.BARRIER,
            ChatColor.RED + "Back",
            List.of(ChatColor.GRAY + "Return to main menu")));
  }

  // -----------------------------------------------------------------------
  // Click handler
  // -----------------------------------------------------------------------

  @EventHandler
  public void onClick(InventoryClickEvent event) {
    if (!(event.getWhoClicked() instanceof Player player)) return;
    Inventory top = event.getView().getTopInventory();
    if (!(top.getHolder() instanceof HistoryHolder hh)) return;

    event.setCancelled(true);
    int slot = event.getRawSlot();
    if (slot < 0 || slot >= top.getSize()) return;

    int page = hh.page();
    List<Track> history = plugin.queues().history(player.getUniqueId());
    boolean shift = event.isShiftClick();

    // --- Track slots 9-44 ---
    if (slot >= 9 && slot <= 44) {
      String expectedTrackId = hh.slotTrackIds().get(slot);
      if (expectedTrackId == null) {
        return;
      }

      if (shift) {
        if (!CommandUtils.has(player, "vibesindev.queue")) {
          CommandUtils.deny(player);
          return;
        }
      } else if (!CommandUtils.has(player, "vibesindev.play")) {
        CommandUtils.deny(player);
        return;
      }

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
        refreshLater(top, player, page);
        return;
      }

      Track t = history.get(index);
      if (shift) {
        // Add to queue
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
        // Replay track directly (supports both URLs and cached Spotify tracks)
        player.sendMessage(ChatColor.AQUA + "Replaying: " + ChatColor.WHITE + t.title());
        if (party != null) {
          plugin.playback().playParty(player, t);
        } else {
          plugin.playback().playNow(player, t);
        }
      }
      refreshLater(top, player, page);
      return;
    }

    switch (slot) {
      case 45 -> {
        if (!CommandUtils.has(player, "vibesindev.queue")) {
          CommandUtils.deny(player);
          return;
        }
        plugin.queues().clearHistory(player.getUniqueId());
        player.sendMessage(ChatColor.RED + "Play history cleared.");
        refreshLater(top, player, 0);
      }
      case 46 -> {
        if (page > 0) reopenLater(top, player, page - 1);
      }
      case 49 -> {
        if (!CommandUtils.has(player, "vibesindev.queue")) {
          CommandUtils.deny(player);
          return;
        }
        // Queue all history tracks
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null && !party.isOwner(player.getUniqueId())) {
          player.sendMessage(ChatColor.RED + "Only the party owner can modify the party queue.");
          return;
        }
        int queued = 0;
        for (Track t : history) {
          try {
            if (party != null) {
              party.enqueue(t);
            } else {
              plugin.queues().enqueue(player.getUniqueId(), t);
            }
            queued++;
          } catch (IllegalStateException e) {
            break; // queue full
          }
        }
        player.sendMessage(
            ChatColor.GREEN
                + "Added "
                + queued
                + " tracks from history to "
                + (party != null ? "party queue." : "queue."));
        refreshLater(top, player, page);
      }
      case 52 -> {
        if ((page + 1) * PAGE_SIZE < history.size()) reopenLater(top, player, page + 1);
      }
      case 53 -> plugin.musicMenu().open(player);
      default -> {}
    }
  }

  @EventHandler
  public void onDrag(InventoryDragEvent event) {
    if (event.getView().getTopInventory().getHolder() instanceof HistoryHolder) {
      event.setCancelled(true);
    }
  }

  // -----------------------------------------------------------------------
  // Helpers
  // -----------------------------------------------------------------------

  private void refreshLater(Inventory expectedTop, Player player, int page) {
    Bukkit.getScheduler()
        .runTask(
            plugin,
            () -> {
              if (!GuiUtils.isViewingTopInventory(player, expectedTop)) return;
              open(player, page);
            });
  }

  private void reopenLater(Inventory expectedTop, Player player, int page) {
    refreshLater(expectedTop, player, page);
  }

  // -----------------------------------------------------------------------
  // Holder
  // -----------------------------------------------------------------------

  private record HistoryHolder(int page, Map<Integer, String> slotTrackIds)
      implements InventoryHolder {
    @Override
    public Inventory getInventory() {
      return null;
    }
  }
}
