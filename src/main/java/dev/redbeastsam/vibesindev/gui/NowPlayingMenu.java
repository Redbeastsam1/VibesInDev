package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.playback.PlaybackSession;
import dev.redbeastsam.vibesindev.playback.PlaybackState;
import dev.redbeastsam.vibesindev.queue.RepeatMode;
import java.util.ArrayList;
import java.util.List;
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
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * "Now Playing" sub-menu — opens from the main music GUI (slot 20).
 *
 * <p>Layout (3×9 chest = 27 slots):
 *
 * <p>Slot 4 — Track info (MUSIC_DISC) Slot 10 — Previous track (ARROW) Slot 13 — Play / Pause
 * (NOTE_BLOCK) Slot 16 — Next track (ARROW) Slot 22 — Repeat mode toggle (REPEATER) Slot 23 —
 * Shuffle toggle (COMPARATOR) Slot 26 — Back (BARRIER)
 */
public final class NowPlayingMenu implements Listener {
  private static final String TITLE = ChatColor.DARK_AQUA + "Now Playing";
  private final VibesInDevPlugin plugin;

  public NowPlayingMenu(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  // =========================================================
  // OPEN
  // =========================================================

  public void open(Player player) {
    Inventory inv = Bukkit.createInventory(new NowPlayingHolder(), 27, TITLE);
    fill(inv);
    populate(inv, player);
    player.openInventory(inv);
  }

  private void populate(Inventory inv, Player player) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    PlaybackSession session =
        (party != null)
            ? plugin.playback().getSession(party.getPartyId())
            : plugin.playback().getSession(player.getUniqueId());
    Track track =
        (party != null && party.getCurrentTrack() != null)
            ? party.getCurrentTrack()
            : ((session != null) ? session.getTrack() : null);

    // --- Slot 4: track info ---
    if (track != null && session != null) {
      List<String> lore = new ArrayList<>();
      lore.add(ChatColor.GRAY + "Artist: " + ChatColor.WHITE + track.artist());
      lore.add(ChatColor.GRAY + "Duration: " + ChatColor.WHITE + track.durationText());

      long posMs = session.getPositionMs();
      long posS = posMs / 1000;
      long m = posS / 60;
      long s = posS % 60;
      String posStr = String.format("%02d:%02d", m, s);
      lore.add(
          ChatColor.GRAY + "Position: " + ChatColor.WHITE + posStr + " / " + track.durationText());

      PlaybackState state = session.getState();
      ChatColor stateColor =
          (state == PlaybackState.PLAYING)
              ? ChatColor.GREEN
              : (state == PlaybackState.PAUSED) ? ChatColor.YELLOW : ChatColor.GRAY;
      lore.add(ChatColor.GRAY + "State: " + stateColor + state.name());
      lore.add("");
      lore.add(ChatColor.DARK_GRAY + "ID: " + track.id());

      inv.setItem(4, item(Material.MUSIC_DISC_13, ChatColor.AQUA + track.title(), lore));
    } else {
      inv.setItem(
          4,
          item(
              Material.BARRIER,
              ChatColor.RED + "Nothing Playing",
              List.of(ChatColor.GRAY + "No track is currently active.")));
    }

    // --- Previous (10), Play/Pause (13), Next (16) ---
    inv.setItem(
        10,
        item(
            Material.ARROW,
            ChatColor.WHITE + "⏮ Previous",
            List.of(ChatColor.GRAY + "Go to the previous track")));

    boolean playing =
        (party != null)
            ? (party.getCurrentTrack() != null)
            : (session != null
                && (session.getState() == PlaybackState.PLAYING
                    || session.getState() == PlaybackState.PAUSED
                    || session.getState() == PlaybackState.PREPARING)
                && plugin.network().isPlaying(player));
    boolean paused = (party != null) ? party.isPaused() : plugin.network().isPaused(player);

    if (!playing || track == null) {
      inv.setItem(
          13,
          item(
              Material.NOTE_BLOCK,
              ChatColor.GRAY + "Nothing Playing",
              List.of(ChatColor.GRAY + "No music is active.")));
    } else if (paused) {
      inv.setItem(
          13,
          item(
              Material.NOTE_BLOCK,
              ChatColor.GREEN + "▶ Resume",
              List.of(ChatColor.GRAY + "Resume the current track")));
    } else {
      inv.setItem(
          13,
          item(
              Material.NOTE_BLOCK,
              ChatColor.YELLOW + "⏸ Pause",
              List.of(ChatColor.GRAY + "Pause the current track")));
    }

    inv.setItem(
        16,
        item(
            Material.ARROW,
            ChatColor.WHITE + "Next ⏭",
            List.of(ChatColor.GRAY + "Skip to the next track")));

    // --- Thumbs Up (11), Thumbs Down (15) ---
    if (track != null) {
      boolean isLiked = plugin.cache().isTrackLiked(player.getUniqueId(), track.id());
      inv.setItem(
          11,
          item(
              isLiked ? Material.EMERALD : Material.LIME_DYE,
              (isLiked ? ChatColor.GREEN + "❤ Liked" : ChatColor.GREEN + "👍 Like Track"),
              List.of(
                  ChatColor.GRAY + "Boosts this artist and song in your",
                  ChatColor.GRAY + "personal recommendation profile.",
                  "",
                  isLiked
                      ? ChatColor.YELLOW + "Click to unlike"
                      : ChatColor.GREEN + "Click to like (+0.5 affinity)")));
      inv.setItem(
          15,
          item(
              Material.RED_DYE,
              ChatColor.RED + "👎 Dislike & Skip",
              List.of(
                  ChatColor.GRAY + "Downweights this artist and places this track",
                  ChatColor.GRAY + "on a 7-day cooldown. Automatically skips.",
                  "",
                  ChatColor.RED + "Click to dislike and skip")));
    } else {
      inv.setItem(
          11,
          item(
              Material.GRAY_DYE,
              ChatColor.DARK_GRAY + "👍 Like Track",
              List.of(ChatColor.GRAY + "No track playing.")));
      inv.setItem(
          15,
          item(
              Material.GRAY_DYE,
              ChatColor.DARK_GRAY + "👎 Dislike Track",
              List.of(ChatColor.GRAY + "No track playing.")));
    }

    // --- Repeat (22), Shuffle (23) ---
    String repeatName;
    boolean shuffle;
    if (party != null) {
      repeatName = party.getRepeatMode().name();
      shuffle = party.isShuffle();
    } else {
      repeatName = plugin.queues().getRepeatMode(player.getUniqueId()).name();
      shuffle = plugin.queues().isShuffle(player.getUniqueId());
    }
    ChatColor repeatColor = repeatColor(repeatName);
    inv.setItem(
        22,
        item(
            Material.REPEATER,
            repeatColor + "Repeat: " + repeatName,
            List.of(
                ChatColor.GRAY
                    + (party != null
                        ? "Click to cycle: OFF → ONE → ALL"
                        : "Click to cycle: OFF → TRACK → QUEUE"))));

    inv.setItem(
        23,
        item(
            shuffle ? Material.COMPARATOR : Material.CLOCK,
            (shuffle ? ChatColor.GREEN : ChatColor.GRAY) + "Shuffle: " + (shuffle ? "ON" : "OFF"),
            List.of(ChatColor.GRAY + "Toggle queue shuffle")));

    // --- Autoplay (24) ---
    if (plugin.recommendations() != null) {
      boolean autoplay =
          (party != null)
              ? plugin.recommendations().isPartyAutoplayEnabled(party.getPartyId())
              : plugin.recommendations().isAutoplayEnabled(player.getUniqueId());
      inv.setItem(
          24,
          item(
              autoplay ? Material.LIME_DYE : Material.GRAY_DYE,
              (autoplay ? ChatColor.GREEN : ChatColor.GRAY)
                  + (party != null ? "Party Autoplay: " : "Autoplay: ")
                  + (autoplay ? "ON" : "OFF"),
              List.of(
                  ChatColor.GRAY + "Automatically play recommended music",
                  ChatColor.GRAY + "when the queue is empty.",
                  "",
                  autoplay
                      ? ChatColor.GREEN + "Click to disable"
                      : ChatColor.YELLOW + "Click to enable")));
    }

    // --- Back (26) ---
    inv.setItem(
        26,
        item(
            Material.BARRIER,
            ChatColor.RED + "← Back",
            List.of(ChatColor.GRAY + "Return to main menu")));
  }

  // =========================================================
  // CLICK HANDLER
  // =========================================================

  @EventHandler
  public void onClick(InventoryClickEvent event) {
    if (!(event.getWhoClicked() instanceof Player player)) return;

    Inventory top = event.getView().getTopInventory();
    if (!(top.getHolder() instanceof NowPlayingHolder)) return;

    event.setCancelled(true);
    if (event.getRawSlot() >= top.getSize()) return;

    int slot = event.getRawSlot();

    switch (slot) {
      case 10 -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          plugin.playback().partyPrevious(player);
        } else {
          plugin.playback().previous(player);
        }
        player.sendMessage(ChatColor.YELLOW + "⏮ Previous track.");
        refreshLater(top, player);
      }
      case 11 -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        PlaybackSession sess =
            (party != null)
                ? plugin.playback().getSession(party.getPartyId())
                : plugin.playback().getSession(player.getUniqueId());
        Track cur =
            (party != null && party.getCurrentTrack() != null)
                ? party.getCurrentTrack()
                : ((sess != null) ? sess.getTrack() : null);
        if (cur != null) {
          boolean alreadyLiked = plugin.cache().isTrackLiked(player.getUniqueId(), cur.id());
          boolean newLikedState = !alreadyLiked;
          plugin.cache().recordTrackLiked(player.getUniqueId(), cur.id(), newLikedState);
          if (plugin.recommendations() != null) {
            if (newLikedState) {
              plugin.recommendations().recordLike(player.getUniqueId(), cur);
              player.sendMessage(
                  ChatColor.GREEN
                      + "❤ Liked "
                      + ChatColor.WHITE
                      + cur.title()
                      + ChatColor.GREEN
                      + " (+0.5 taste affinity)!");
            } else {
              player.sendMessage(
                  ChatColor.YELLOW
                      + "Unliked "
                      + ChatColor.WHITE
                      + cur.title()
                      + ChatColor.YELLOW
                      + ".");
            }
          }
          refreshLater(top, player);
        } else {
          player.sendMessage(ChatColor.GRAY + "No music is playing.");
        }
      }
      case 15 -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        PlaybackSession sess =
            (party != null)
                ? plugin.playback().getSession(party.getPartyId())
                : plugin.playback().getSession(player.getUniqueId());
        Track cur =
            (party != null && party.getCurrentTrack() != null)
                ? party.getCurrentTrack()
                : ((sess != null) ? sess.getTrack() : null);
        if (cur != null) {
          if (plugin.recommendations() != null) {
            plugin.recommendations().recordDislike(player.getUniqueId(), cur);
          }
          plugin.cache().recordTrackLiked(player.getUniqueId(), cur.id(), false);
          plugin.cache().recordTrackSkipped(player.getUniqueId(), cur.id());
          player.sendMessage(
              ChatColor.RED
                  + "👎 Disliked "
                  + ChatColor.WHITE
                  + cur.title()
                  + ChatColor.RED
                  + ". 7-day cooldown applied. Skipping...");
          if (party != null) {
            plugin.playback().partyNext(player);
          } else {
            plugin.playback().next(player);
          }
          refreshLater(top, player);
        } else {
          player.sendMessage(ChatColor.GRAY + "No music is playing.");
        }
      }
      case 13 -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          if (!party.isOwner(player.getUniqueId())) {
            player.sendMessage(ChatColor.RED + "Only the party owner can control party playback.");
          } else if (party.isPaused()) {
            plugin.playback().partyResume(player);
            player.sendMessage(ChatColor.GREEN + "▶ Resumed party music.");
          } else {
            plugin.playback().partyPause(player);
            player.sendMessage(ChatColor.YELLOW + "⏸ Paused party music.");
          }
        } else {
          if (!plugin.network().isPlaying(player)) {
            player.sendMessage(ChatColor.GRAY + "No music is playing.");
          } else if (plugin.network().isPaused(player)) {
            plugin.playback().resume(player);
            player.sendMessage(ChatColor.GREEN + "▶ Resumed.");
          } else {
            plugin.playback().pause(player);
            player.sendMessage(ChatColor.YELLOW + "⏸ Paused.");
          }
        }
        refreshLater(top, player);
      }
      case 16 -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          plugin.playback().partyNext(player);
        } else {
          plugin.playback().next(player);
        }
        player.sendMessage(ChatColor.YELLOW + "⏭ Skipping to next track.");
        refreshLater(top, player);
      }
      case 22 -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          if (!party.isOwner(player.getUniqueId())) {
            player.sendMessage(ChatColor.RED + "Only the party owner can change repeat mode.");
            return;
          }
          MusicParty.RepeatMode next =
              switch (party.getRepeatMode()) {
                case OFF -> MusicParty.RepeatMode.ONE;
                case ONE -> MusicParty.RepeatMode.ALL;
                case ALL -> MusicParty.RepeatMode.OFF;
              };
          party.setRepeatMode(next);
          String repeatMsg =
              ChatColor.LIGHT_PURPLE
                  + "[Party] "
                  + ChatColor.GREEN
                  + player.getName()
                  + " set repeat to "
                  + ChatColor.WHITE
                  + next.name()
                  + ChatColor.GREEN
                  + ".";
          player.sendMessage(repeatMsg);
          plugin.playback().broadcastToParty(party, repeatMsg, player.getUniqueId());
        } else {
          // Cycle repeat: OFF → TRACK → QUEUE → OFF
          RepeatMode current = plugin.queues().getRepeatMode(player.getUniqueId());
          RepeatMode next =
              switch (current) {
                case OFF -> RepeatMode.TRACK;
                case TRACK -> RepeatMode.QUEUE;
                case QUEUE -> RepeatMode.OFF;
              };
          plugin.queues().setRepeatMode(player.getUniqueId(), next);
          player.sendMessage(ChatColor.GREEN + "Repeat mode: " + next.name());
        }
        refreshLater(top, player);
      }
      case 23 -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          if (!party.isOwner(player.getUniqueId())) {
            player.sendMessage(ChatColor.RED + "Only the party owner can change shuffle.");
            return;
          }
          boolean enabled = !party.isShuffle();
          party.setShuffle(enabled);
          String shuffleMsg =
              ChatColor.LIGHT_PURPLE
                  + "[Party] "
                  + ChatColor.GREEN
                  + player.getName()
                  + (enabled ? " enabled shuffle." : " disabled shuffle.");
          player.sendMessage(shuffleMsg);
          plugin.playback().broadcastToParty(party, shuffleMsg, player.getUniqueId());
        } else {
          boolean was = plugin.queues().isShuffle(player.getUniqueId());
          plugin.queues().setShuffle(player.getUniqueId(), !was);
          player.sendMessage(ChatColor.GREEN + "Shuffle: " + (!was ? "ON" : "OFF"));
        }
        refreshLater(top, player);
      }
      case 24 -> {
        if (plugin.recommendations() != null) {
          MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
          if (party != null) {
            if (!party.isOwner(player.getUniqueId())) {
              player.sendMessage(
                  ChatColor.RED + "Only the party owner can control party autoplay.");
              return;
            }
            boolean was = plugin.recommendations().isPartyAutoplayEnabled(party.getPartyId());
            boolean enable = !was;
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
            boolean was = plugin.recommendations().isAutoplayEnabled(player.getUniqueId());
            plugin.recommendations().setAutoplay(player.getUniqueId(), !was);
            player.sendMessage(
                (!was ? ChatColor.GREEN + "✓ " : ChatColor.GRAY + "○ ")
                    + ChatColor.WHITE
                    + "Autoplay "
                    + (!was ? ChatColor.GREEN + "enabled." : ChatColor.GRAY + "disabled."));
          }
          refreshLater(top, player);
        }
      }
      case 26 -> {
        plugin.musicMenu().open(player);
      }
      default -> {
        /* decorative */
      }
    }
  }

  @EventHandler
  public void onDrag(InventoryDragEvent event) {
    if (event.getView().getTopInventory().getHolder() instanceof NowPlayingHolder) {
      event.setCancelled(true);
    }
  }

  // =========================================================
  // HELPERS
  // =========================================================

  private void refreshLater(Inventory inv, Player player) {
    Bukkit.getScheduler()
        .runTask(
            plugin,
            () -> {
              fill(inv);
              populate(inv, player);
            });
  }

  private ChatColor repeatColor(String mode) {
    return switch (mode) {
      case "OFF" -> ChatColor.GRAY;
      case "TRACK", "ONE" -> ChatColor.YELLOW;
      case "QUEUE", "ALL" -> ChatColor.GREEN;
      default -> ChatColor.GREEN;
    };
  }

  private void fill(Inventory inv) {
    ItemStack filler = item(Material.GRAY_STAINED_GLASS_PANE, " ", List.of());
    for (int i = 0; i < inv.getSize(); i++) inv.setItem(i, filler);
  }

  private ItemStack item(Material mat, String name, List<String> lore) {
    ItemStack stack = new ItemStack(mat);
    ItemMeta meta = stack.getItemMeta();
    if (meta != null) {
      meta.setDisplayName(name);
      meta.setLore(lore);
      meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
      stack.setItemMeta(meta);
    }
    return stack;
  }

  // =========================================================
  // HOLDER
  // =========================================================

  private static final class NowPlayingHolder implements InventoryHolder {
    @Override
    public Inventory getInventory() {
      return null;
    }
  }
}
