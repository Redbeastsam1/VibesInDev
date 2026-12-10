package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.queue.RepeatMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;

/** Queue browser sub-menu — opens from the main music GUI. */
public final class QueueMenu extends BaseMenu {
  private static final String TITLE = ChatColor.GOLD + "Music Queue";
  private static final int PAGE_SIZE = 36; // slots 9-44

  public QueueMenu(VibesInDevPlugin plugin) {
    super(plugin);
  }

  public void open(Player player) {
    open(player, 0);
  }

  private void open(Player player, int page) {
    PageState state = new PageState(page, new HashMap<>());
    Inventory inv =
        createInventory(54, TITLE + (page > 0 ? " (" + (page + 1) + ")" : ""), state);
    GuiUtils.fill(inv, Material.GRAY_STAINED_GLASS_PANE);
    populate(inv, player, page, state.slotTrackIds());
    player.openInventory(inv);
  }

  private void populate(
      Inventory inv, Player player, int page, Map<Integer, String> slotTrackIds) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    List<Track> queue = resolveQueue(player, party);
    Track current =
        party != null ? party.getCurrentTrack() : plugin.queues().current(player.getUniqueId());

    String repeatName;
    ChatColor repeatColor;
    boolean shuffle;
    if (party != null) {
      MusicParty.RepeatMode repeatMode = party.getRepeatMode();
      repeatName = repeatMode.name();
      repeatColor = GuiUtils.repeatColor(repeatMode);
      shuffle = party.isShuffle();
    } else {
      RepeatMode repeatMode = plugin.queues().getRepeatMode(player.getUniqueId());
      repeatName = repeatMode.name();
      repeatColor = GuiUtils.repeatColor(repeatMode);
      shuffle = plugin.queues().isShuffle(player.getUniqueId());
    }

    List<String> summaryLore = new ArrayList<>();
    if (party != null) summaryLore.add(ChatColor.LIGHT_PURPLE + " Party Queue Active");
    summaryLore.add(
        ChatColor.GRAY + "Current: " + ChatColor.WHITE + (current != null ? current.title() : "None"));
    summaryLore.add(ChatColor.GRAY + "Queued: " + ChatColor.WHITE + queue.size() + " tracks");
    summaryLore.add(ChatColor.GRAY + "Repeat: " + repeatColor + repeatName);
    summaryLore.add(
        ChatColor.GRAY + "Shuffle: " + (shuffle ? ChatColor.GREEN + "ON" : ChatColor.GRAY + "OFF"));
    inv.setItem(4, GuiUtils.item(Material.CHEST, ChatColor.GOLD + "Queue Info", summaryLore));

    int end =
        GuiUtils.populateTrackPage(
            inv,
            queue,
            page,
            PAGE_SIZE,
            slotTrackIds,
            ChatColor.RED + "Click to remove from queue");

    inv.setItem(
        45,
        GuiUtils.item(
            Material.LAVA_BUCKET,
            ChatColor.RED + "✖ Clear Queue",
            ChatColor.GRAY + "Remove all tracks from the queue"));
    inv.setItem(
        47,
        GuiUtils.item(
            Material.BOOK,
            ChatColor.LIGHT_PURPLE + "History",
            ChatColor.GRAY + "View your previously played tracks"));
    inv.setItem(48, GuiUtils.shuffleItem(shuffle));
    inv.setItem(49, GuiUtils.repeatItem(party, repeatName, repeatColor));

    GuiUtils.populateNavButtons(
        inv,
        page,
        end,
        queue.size(),
        ChatColor.YELLOW + "◀ Previous Page",
        ChatColor.YELLOW + "Next Page ▶",
        ChatColor.RED + "← Back");
  }

  @Override
  protected void handleClick(
      Player player, Inventory top, MenuHolder holder, int slot, InventoryClickEvent event) {
    PageState state = (PageState) holder.data();
    int page = state.page();
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (slot >= 9 && slot <= 44) {
      String expectedTrackId = state.slotTrackIds().get(slot);
      if (expectedTrackId == null) return;
      if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return;
      if (party != null && !party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + "Only the party owner can modify the queue.");
        return;
      }

      int index = page * PAGE_SIZE + (slot - 9);
      List<Track> queue = resolveQueue(player, party);
      if (index < 0 || index >= queue.size() || !expectedTrackId.equals(queue.get(index).id())) {
        player.sendMessage(ChatColor.YELLOW + "Queue updated; refreshing view.");
        refreshLater(top, player, () -> open(player, page));
        return;
      }
      boolean removed =
          party != null
              ? party.removeFromQueue(index)
              : plugin.queues().remove(player.getUniqueId(), index);
      if (removed) {
        player.sendMessage(ChatColor.GREEN + "Removed track from queue.");
      }
      refreshLater(top, player, () -> open(player, page));
      return;
    }

    switch (slot) {
      case 45 -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return;
        if (party != null && !party.isOwner(player.getUniqueId())) {
          player.sendMessage(ChatColor.RED + "Only the party owner can clear the queue.");
          return;
        }
        if (party != null) party.clearQueue();
        else plugin.queues().clearQueue(player.getUniqueId());
        player.sendMessage(ChatColor.RED + "Queue cleared.");
        refreshLater(top, player, () -> open(player, 0));
      }
      case 46 -> {
        if (page > 0) refreshLater(top, player, () -> open(player, page - 1));
      }
      case 47 -> plugin.historyMenu().open(player);
      case 48 -> {
        if (GuiUtils.toggleShuffle(
            plugin, player, party, false, "Only the party owner can shuffle.")) {
          refreshLater(top, player, () -> open(player, page));
        }
      }
      case 49 -> {
        if (GuiUtils.toggleRepeat(plugin, player, party, false)) {
          refreshLater(top, player, () -> open(player, page));
        }
      }
      case 52 -> {
        if ((page + 1) * PAGE_SIZE < resolveQueue(player, party).size()) {
          refreshLater(top, player, () -> open(player, page + 1));
        }
      }
      case 53 -> plugin.musicMenu().open(player);
      default -> {}
    }
  }

  private List<Track> resolveQueue(Player player, MusicParty party) {
    return party != null
        ? new ArrayList<>(party.getQueue())
        : plugin.queues().list(player.getUniqueId());
  }
}
