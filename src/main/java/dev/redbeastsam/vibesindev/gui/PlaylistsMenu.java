package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.playlist.MusicPlaylistManager.CustomPlaylist;
import java.util.*;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;

public final class PlaylistsMenu extends BaseMenu {
  private static final String TITLE =
      ChatColor.DARK_PURPLE + "" + ChatColor.BOLD + "Custom Playlists";
  private static final int[] CONTENT_SLOTS = GuiUtils.gridSlots(1, 4);

  private final Map<UUID, Map<Integer, String>> slotPlaylistMap = new HashMap<>();

  public PlaylistsMenu(VibesInDevPlugin plugin) {
    super(plugin);
  }

  /** Clears cached inventory slot mappings when a player disconnects. */
  public void onPlayerQuit(UUID playerId) {
    if (playerId != null) {
      slotPlaylistMap.remove(playerId);
    }
  }

  public void open(Player player) {
    Inventory inv = createInventory(54, TITLE);
    populate(inv, player);
    player.openInventory(inv);
  }

  private void populate(Inventory inv, Player player) {
    inv.clear();
    GuiUtils.fillBorder(inv, Material.GRAY_STAINED_GLASS_PANE);

    Map<String, CustomPlaylist> userPlaylists =
        plugin.playlists().getPlaylists(player.getUniqueId());
    Map<Integer, String> slotMap = new HashMap<>();

    if (userPlaylists.isEmpty()) {
      inv.setItem(
          22,
          GuiUtils.item(
              Material.NOTE_BLOCK,
              ChatColor.YELLOW + "" + ChatColor.BOLD + "No Saved Playlists",
              ChatColor.GRAY + "You haven't saved any custom playlists yet!",
              "",
              ChatColor.WHITE + "1. Play or queue some songs",
              ChatColor.WHITE + "2. Type: " + ChatColor.YELLOW + "/music playlist save <name>",
              "",
              ChatColor.GRAY + "They will appear here as clickable music discs!"));
    } else {
      List<CustomPlaylist> sorted = new ArrayList<>(userPlaylists.values());
      sorted.sort(Comparator.comparing(CustomPlaylist::name, String.CASE_INSENSITIVE_ORDER));

      int idx = 0;
      for (CustomPlaylist pl : sorted) {
        if (idx >= CONTENT_SLOTS.length) break;
        int slot = CONTENT_SLOTS[idx];
        slotMap.put(slot, pl.name());

        List<String> lore = new ArrayList<>();
        lore.add(ChatColor.GRAY + "Tracks: " + ChatColor.WHITE + pl.tracks().size());
        lore.add(
            ChatColor.GRAY
                + "Total Time: "
                + ChatColor.WHITE
                + plugin.playlists().formatTotalDuration(pl.tracks()));
        lore.add("");
        lore.add(ChatColor.YELLOW + "Preview:");
        int previewLimit = Math.min(3, pl.tracks().size());
        for (int i = 0; i < previewLimit; i++) {
          Track t = pl.tracks().get(i);
          String title = t.title().length() > 25 ? t.title().substring(0, 22) + "..." : t.title();
          lore.add(ChatColor.DARK_GRAY + " " + (i + 1) + ". " + ChatColor.WHITE + title);
        }
        if (pl.tracks().size() > 3) {
          lore.add(ChatColor.DARK_GRAY + " ... and " + (pl.tracks().size() - 3) + " more");
        }
        lore.add("");
        lore.add(ChatColor.GREEN + "▶ Left-Click to Play");
        lore.add(ChatColor.RED + "✖ Right-Click to Delete");

        inv.setItem(
            slot,
            GuiUtils.item(
                GuiUtils.discForPosition(idx),
                ChatColor.GOLD + "" + ChatColor.BOLD + pl.name(),
                lore));
        idx++;
      }
    }

    slotPlaylistMap.put(player.getUniqueId(), slotMap);

    inv.setItem(
        48,
        GuiUtils.item(
            Material.WRITABLE_BOOK,
            ChatColor.YELLOW + "" + ChatColor.BOLD + "Save Current Queue",
            ChatColor.GRAY + "Save your active songs into a new playlist.",
            "",
            ChatColor.WHITE + "Type: " + ChatColor.YELLOW + "/music playlist save <name>"));
    inv.setItem(
        49,
        GuiUtils.item(
            Material.ARROW,
            ChatColor.RED + "◀ Back to Music Menu",
            ChatColor.GRAY + "Return to main menu"));
    inv.setItem(
        50,
        GuiUtils.item(
            Material.BOOK,
            ChatColor.AQUA + "" + ChatColor.BOLD + "Playlist Commands",
            ChatColor.WHITE + "/music playlist save <name>",
            ChatColor.WHITE + "/music playlist play <name>",
            ChatColor.WHITE + "/music playlist list",
            ChatColor.WHITE + "/music playlist delete <name>"));
  }

  @Override
  protected void handleClick(
      Player player, Inventory top, MenuHolder holder, int slot, InventoryClickEvent event) {
    if (slot == 48) {
      player.closeInventory();
      player.sendMessage(
          ChatColor.GOLD
              + "[VibesInDev] "
              + ChatColor.YELLOW
              + "To save your current songs, type: "
              + ChatColor.WHITE
              + "/music playlist save <name>");
      return;
    }

    if (slot == 49) {
      plugin.musicMenu().open(player);
      return;
    }

    Map<Integer, String> slotMap = slotPlaylistMap.get(player.getUniqueId());
    if (slotMap == null || !slotMap.containsKey(slot)) return;

    String playlistName = slotMap.get(slot);
    CustomPlaylist pl = plugin.playlists().getPlaylist(player.getUniqueId(), playlistName);
    if (pl == null) return;

    if (event.getClick() == ClickType.RIGHT || event.getClick() == ClickType.SHIFT_RIGHT) {
      if (!CommandUtils.requirePerm(player, "vibesindev.queue")) return;
      plugin.playlists().deletePlaylist(player.getUniqueId(), playlistName);
      player.sendMessage(ChatColor.RED + "Deleted playlist: " + ChatColor.GOLD + playlistName);
      refreshLater(top, player, () -> populate(top, player));
    } else {
      if (!CommandUtils.requirePerm(player, "vibesindev.play")) return;
      MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
      if (party != null && !party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + "Only the party owner can start playlists for the party.");
        return;
      }
      player.closeInventory();
      plugin.playback().playCustomPlaylist(player, pl.name(), pl.tracks());
    }
  }
}
