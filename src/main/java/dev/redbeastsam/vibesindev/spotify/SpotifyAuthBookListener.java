package dev.redbeastsam.vibesindev.spotify;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * Handles zero-port-forwarding Spotify authentication using a Book & Quill.
 *
 * <p>Standard Minecraft chat has a 256-character limit, but Spotify authorization URLs and codes
 * are often 280-350+ characters long. A Book & Quill page supports up to 1024 characters, allowing
 * players to paste the full URL without truncation.
 */
@SuppressWarnings("deprecation")
public final class SpotifyAuthBookListener implements Listener {
  public static final String BOOK_TITLE =
      ChatColor.GREEN + "" + ChatColor.BOLD + "Spotify Auth Book";

  private final VibesInDevPlugin plugin;

  public SpotifyAuthBookListener(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  /** Creates a pre-labeled writable book for pasting Spotify authorization URLs. */
  public static ItemStack createAuthBook() {
    ItemStack book = new ItemStack(Material.WRITABLE_BOOK);
    if (book.getItemMeta() instanceof BookMeta meta) {
      meta.setDisplayName(BOOK_TITLE);
      meta.setLore(
          List.of(
              ChatColor.YELLOW + "Paste your Spotify browser URL here!",
              ChatColor.GRAY + "1. Press Ctrl+V to paste the URL/code.",
              ChatColor.GRAY + "2. Click 'Done' to connect your account."));
      book.setItemMeta(meta);
    }
    return book;
  }

  /** Gives an auth book to the player and displays instructions. */
  public static void giveAuthBook(Player player) {
    ItemStack book = createAuthBook();
    PlayerInventory inv = player.getInventory();
    if (inv.getItemInMainHand().getType() == Material.AIR) {
      inv.setItemInMainHand(book);
    } else {
      inv.addItem(book);
    }

    player.sendMessage("");
    player.sendMessage(ChatColor.GREEN + "=== Spotify Auth Book ===");
    player.sendMessage(
        ChatColor.WHITE + "A " + BOOK_TITLE + ChatColor.WHITE + " has been placed in your inventory!");
    player.sendMessage(ChatColor.GRAY + "1. Hold the book and right-click to open it.");
    player.sendMessage(
        ChatColor.GRAY
            + "2. Press "
            + ChatColor.YELLOW
            + "Ctrl + V"
            + ChatColor.GRAY
            + " to paste your full Spotify URL or code.");
    player.sendMessage(
        ChatColor.GRAY
            + "3. Click "
            + ChatColor.AQUA
            + "'Done'"
            + ChatColor.GRAY
            + " (supports up to 1024 characters!).");
    player.sendMessage("");
  }

  @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
  public void onBookEdit(PlayerEditBookEvent event) {
    Player player = event.getPlayer();
    PlayerInventory inv = player.getInventory();
    int slot = event.getSlot();

    // Check if the item is our Spotify Auth Book (slot == -1 indicates off-hand edit in Bukkit)
    ItemStack found = slot < 0 ? inv.getItemInOffHand() : inv.getItem(slot);
    if (found == null || found.getType() != Material.WRITABLE_BOOK) {
      if (inv.getItemInMainHand().getType() == Material.WRITABLE_BOOK) {
        found = inv.getItemInMainHand();
      } else if (inv.getItemInOffHand().getType() == Material.WRITABLE_BOOK) {
        found = inv.getItemInOffHand();
      } else {
        return;
      }
    }

    ItemMeta currentMeta = found.getItemMeta();
    if (currentMeta == null
        || !currentMeta.hasDisplayName()
        || !BOOK_TITLE.equals(currentMeta.getDisplayName())) {
      return;
    }

    BookMeta newMeta = event.getNewBookMeta();
    List<String> pages = newMeta != null ? newMeta.getPages() : null;
    if (pages == null || pages.isEmpty()) {
      return;
    }

    StringBuilder sb = new StringBuilder();
    for (String page : pages) {
      if (page != null) {
        sb.append(page.trim());
      }
    }
    String content = sb.toString().trim();
    if (content.isBlank()) {
      player.sendMessage(
          ChatColor.YELLOW
              + "Auth book was empty. Paste your Spotify redirect URL into the book and click"
              + " Done.");
      return;
    }

    // Cancel the book edit and remove the book from the player's inventory
    final ItemStack bookItem = found;
    event.setCancelled(true);
    plugin
        .getServer()
        .getScheduler()
        .runTask(
            plugin,
            () -> {
              if (!player.isOnline()) return;
              if (slot >= 0 && inv.getItemInMainHand().isSimilar(bookItem)) {
                inv.setItemInMainHand(null);
              } else if (inv.getItemInOffHand().isSimilar(bookItem)) {
                inv.setItemInOffHand(null);
              } else if (slot >= 0) {
                ItemStack slotItem = inv.getItem(slot);
                if (slotItem != null && slotItem.isSimilar(bookItem)) {
                  inv.setItem(slot, null);
                }
              }
              player.updateInventory();
            });

    player.sendMessage(
        ChatColor.GRAY + "Exchanging authorization code from Auth Book with Spotify...");
    if (plugin.spotify() == null) {
      return;
    }

    plugin
        .spotify()
        .exchangeCodeForPlayer(player, content)
        .whenComplete(
            (msg, err) -> {
              Runnable deliver =
                  () -> {
                    if (!player.isOnline()) return;
                    if (err != null) {
                      Throwable cause =
                          err instanceof CompletionException && err.getCause() != null
                              ? err.getCause()
                              : err;
                      player.sendMessage(
                          ChatColor.RED + "✖ Spotify authentication failed: " + cause.getMessage());
                      player.sendMessage(
                          ChatColor.YELLOW
                              + "💡 Make sure you copied the complete URL from your browser"
                              + " address bar.");
                    } else {
                      player.sendMessage(ChatColor.GREEN + "✔ " + ChatColor.WHITE + msg);
                    }
                  };
              if (plugin.getServer().isPrimaryThread()) {
                deliver.run();
              } else {
                plugin.getServer().getScheduler().runTask(plugin, deliver);
              }
            });
  }
}
