package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;

/** Personal history and liked songs share the same playback and queue actions. */
public final class HistoryMenu extends BaseMenu {
  private static final int PAGE_SIZE = 36; // slots 9-44
  private static final String TITLE = ChatColor.DARK_PURPLE + "" + ChatColor.BOLD + " Play History";

  private static final int LIKE_LIMIT = 100;
  private static final String LIKES_TITLE = ChatColor.DARK_GREEN + "Liked Songs";

  private record LibraryPage(PageState page, List<Track> likes) {
    boolean liked() {
      return likes != null;
    }
  }

  public HistoryMenu(VibesInDevPlugin plugin) {
    super(plugin);
  }

  public void open(Player player) {
    open(player, 0);
  }

  public void open(Player player, int page) {
    openPage(player, page, null);
  }

  public void openLikes(Player player) {
    Inventory loading = createInventory(9, LIKES_TITLE);
    loading.setItem(4, GuiUtils.item(Material.CLOCK, ChatColor.GRAY + "Loading liked songs…"));
    player.openInventory(loading);
    var id = player.getUniqueId();
    var cache = plugin.cache();
    Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
      List<Track> likes = List.copyOf(cache.getLikedTracksForPlayer(id, LIKE_LIMIT));
      refreshLater(loading, player, () -> openPage(player, 0, likes));
    });
  }

  private List<Track> tracks(Player player, List<Track> likes) {
    return likes != null ? likes : plugin.queues().history(player.getUniqueId()).reversed();
  }

  private void openPage(Player player, int page, List<Track> likes) {
    List<Track> history = tracks(player, likes);
    PageState state = new PageState(page, new HashMap<>());
    Inventory inv = createInventory(54, likes == null ? TITLE : LIKES_TITLE, new LibraryPage(state, likes));
    GuiUtils.fillTopAndBottom(inv, Material.BLACK_STAINED_GLASS_PANE);
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    populate(inv, history, page, state.slotTrackIds(), likes != null, party);
    player.openInventory(inv);
  }

  private void populate(Inventory inv, List<Track> history, int page,
      Map<Integer, String> slotTrackIds, boolean liked, MusicParty party) {
    String play = party == null ? "Click to play now" : "Click to play or join the party queue";
    inv.setItem(
        4,
        GuiUtils.item(
            Material.BOOK,
            liked ? ChatColor.GREEN + "Liked Songs" : ChatColor.LIGHT_PURPLE + "Play History",
            ChatColor.GRAY + "Total tracks: " + ChatColor.WHITE + history.size(),
            ChatColor.GRAY + "Page: " + ChatColor.WHITE + (page + 1),
            "",
            ChatColor.YELLOW + play,
            ChatColor.AQUA + "Shift-click to add to queue"));

    if (history.isEmpty()) {
      inv.setItem(
          22,
          GuiUtils.item(
              Material.BARRIER,
              ChatColor.GRAY + (liked ? "No likes yet" : "No history yet"),
              ChatColor.GRAY + (liked ? "Right-click the playing disc in /vb" : "Play some songs first")));
    }

    int end =
        GuiUtils.populateTrackPage(
            inv,
            history,
            page,
            PAGE_SIZE,
            slotTrackIds,
            ChatColor.GREEN + play,
            ChatColor.AQUA + "Shift-click to add to queue");

    if (!liked) {
      inv.setItem(45, GuiUtils.item(Material.LAVA_BUCKET, ChatColor.RED + "Clear History",
          ChatColor.GRAY + "Also removes saved likes",
          ChatColor.RED + "Shift-click to clear both"));
    }
    if (!history.isEmpty()) {
      inv.setItem(49, GuiUtils.item(Material.JUKEBOX, ChatColor.GREEN + "Queue All",
          ChatColor.GRAY + "Add up to " + history.size() + " songs to "
              + (party == null ? "your queue" : "the party queue")));
    }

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
    if (!(holder.data() instanceof LibraryPage library)) return; // Loading likes.
    if (!event.isLeftClick() && !event.isRightClick()) return;
    PageState state = library.page();
    int page = state.page();
    List<Track> history = tracks(player, library.likes());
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
        refreshLater(top, player, () -> openPage(player, page, library.likes()));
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
        if (party != null) plugin.playback().playParty(player, t);
        else plugin.playback().playNow(player, t);
      }
      refreshLater(top, player, () -> openPage(player, page, library.likes()));
      return;
    }

    switch (slot) {
      case 45 -> {
        if (library.liked() || !shift) return;
        if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return;
        plugin.queues().clearHistory(player.getUniqueId());
        player.sendMessage(ChatColor.RED + "Play history cleared.");
        refreshLater(top, player, () -> open(player, 0));
      }
      case 46 -> {
        if (page > 0) refreshLater(top, player, () -> openPage(player, page - 1, library.likes()));
      }
      case 49 -> {
        if (history.isEmpty()) return;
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
                + (library.liked() ? " liked tracks to " : " tracks from history to ")
                + (party != null ? "party queue." : "queue."));
        refreshLater(top, player, () -> openPage(player, page, library.likes()));
      }
      case 52 -> {
        if ((page + 1) * PAGE_SIZE < history.size()) {
          refreshLater(top, player, () -> openPage(player, page + 1, library.likes()));
        }
      }
      case 53 -> refreshLater(top, player, () -> plugin.musicMenu().open(player));
      default -> {}
    }
  }
}
