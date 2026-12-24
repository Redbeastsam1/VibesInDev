package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.gui.GuiUtils.PlaybackContext;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.playback.PlaybackSession;
import dev.redbeastsam.vibesindev.playback.PlaybackState;
import dev.redbeastsam.vibesindev.queue.RepeatMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;

/** "Now Playing" sub-menu — opens from the main music GUI. */
public final class NowPlayingMenu extends BaseMenu {
  private static final String TITLE = ChatColor.DARK_AQUA + "Now Playing";

  public NowPlayingMenu(VibesInDevPlugin plugin) {
    super(plugin);
  }

  public void open(Player player) {
    PlaybackContext ctx = GuiUtils.resolvePlaybackContext(plugin, player);
    Inventory inv = createInventory(27, TITLE, ctx.track());
    GuiUtils.fill(inv, Material.GRAY_STAINED_GLASS_PANE);
    populate(inv, player, ctx);
    player.openInventory(inv);
  }

  private void populate(Inventory inv, Player player, PlaybackContext ctx) {
    MusicParty party = ctx.party();
    PlaybackSession session = ctx.session();
    Track track = ctx.track();

    if (track != null && session != null) {
      List<String> lore = new ArrayList<>();
      lore.add(ChatColor.GRAY + "Artist: " + ChatColor.WHITE + track.artist());
      lore.add(ChatColor.GRAY + "Duration: " + ChatColor.WHITE + track.durationText());
      lore.add(
          ChatColor.GRAY
              + "Position: "
              + ChatColor.WHITE
              + GuiUtils.formatMs(session.getPositionMs())
              + " / "
              + track.durationText());
      PlaybackState state = session.getState();
      ChatColor stateColor =
          (state == PlaybackState.PLAYING)
              ? ChatColor.GREEN
              : (state == PlaybackState.PAUSED) ? ChatColor.YELLOW : ChatColor.GRAY;
      lore.add(ChatColor.GRAY + "State: " + stateColor + state.name());
      lore.add("");
      lore.add(ChatColor.DARK_GRAY + "ID: " + track.id());
      inv.setItem(4, GuiUtils.item(Material.MUSIC_DISC_13, ChatColor.AQUA + track.title(), lore));
    } else {
      inv.setItem(
          4,
          GuiUtils.item(
              Material.BARRIER,
              ChatColor.RED + "Nothing Playing",
              ChatColor.GRAY + "No track is currently active."));
    }

    inv.setItem(
        10,
        GuiUtils.item(
            Material.ARROW, ChatColor.WHITE + "⏮ Previous", ChatColor.GRAY + "Go to the previous track"));

    if (!ctx.playing() || track == null) {
      inv.setItem(
          13,
          GuiUtils.item(
              Material.NOTE_BLOCK,
              ChatColor.GRAY + "Nothing Playing",
              ChatColor.GRAY + "No music is active."));
    } else if (ctx.paused()) {
      inv.setItem(
          13,
          GuiUtils.item(
              Material.NOTE_BLOCK,
              ChatColor.GREEN + "▶ Resume",
              ChatColor.GRAY + "Resume the current track"));
    } else {
      inv.setItem(
          13,
          GuiUtils.item(
              Material.NOTE_BLOCK,
              ChatColor.YELLOW + "⏸ Pause",
              ChatColor.GRAY + "Pause the current track"));
    }

    inv.setItem(
        16,
        GuiUtils.item(
            Material.ARROW, ChatColor.WHITE + "Next ⏭", ChatColor.GRAY + "Skip to the next track"));

    if (track != null) {
      boolean isLiked = plugin.cache().isTrackLiked(player.getUniqueId(), track.id());
      inv.setItem(
          11,
          GuiUtils.item(
              isLiked ? Material.EMERALD : Material.LIME_DYE,
              isLiked ? ChatColor.GREEN + "❤ Liked" : ChatColor.GREEN + "👍 Like Track",
              ChatColor.GRAY + "Boosts this artist and song in your",
              ChatColor.GRAY + "personal recommendation profile.",
              "",
              isLiked
                  ? ChatColor.YELLOW + "Click to unlike"
                  : ChatColor.GREEN + "Click to like"));
      boolean personalOnly = party != null && !party.isOwner(player.getUniqueId());
      inv.setItem(
          15,
          GuiUtils.item(
              Material.RED_DYE,
              ChatColor.RED + (personalOnly ? "Dislike" : "Dislike & Skip"),
              ChatColor.GRAY + "Downweights this artist and places this track",
              ChatColor.GRAY + "on a 7-day cooldown for you.",
              "",
              ChatColor.RED + (personalOnly ? "Party playback continues" : "Click to dislike and skip")));
    } else {
      inv.setItem(
          11,
          GuiUtils.item(
              Material.GRAY_DYE,
              ChatColor.DARK_GRAY + "👍 Like Track",
              ChatColor.GRAY + "No track playing."));
      inv.setItem(
          15,
          GuiUtils.item(
              Material.GRAY_DYE,
              ChatColor.DARK_GRAY + "👎 Dislike Track",
              ChatColor.GRAY + "No track playing."));
    }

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
    inv.setItem(22, GuiUtils.repeatItem(party, repeatName, repeatColor));
    inv.setItem(23, GuiUtils.shuffleItem(shuffle));

    if (plugin.recommendations() != null) {
      inv.setItem(
          24,
          GuiUtils.autoplayItem(
              plugin,
              player,
              party,
              false,
              ChatColor.GRAY + "Automatically play recommended music",
              ChatColor.GRAY + "when the queue is empty."));
    }

    inv.setItem(
        26,
        GuiUtils.item(
            Material.BARRIER, ChatColor.RED + "← Back", ChatColor.GRAY + "Return to main menu"));
  }

  @Override
  protected void handleClick(
      Player player, Inventory top, MenuHolder holder, int slot, InventoryClickEvent event) {
    if ((slot == 11 || slot == 15)
        && !Objects.equals(holder.data(), GuiUtils.resolvePlaybackContext(plugin, player).track())) {
      refreshLater(top, player, () -> open(player));
      return;
    }
    switch (slot) {
      case 10 -> skip(player, top, false);
      case 16 -> skip(player, top, true);
      case 11 -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.use")) return;
        Track cur = GuiUtils.resolvePlaybackContext(plugin, player).track();
        if (cur == null) {
          player.sendMessage(ChatColor.GRAY + "No music is playing.");
          return;
        }
        GuiUtils.toggleLike(plugin, player, cur);
        refresh(top, player);
      }
      case 15 -> {
        PlaybackContext ctx = GuiUtils.resolvePlaybackContext(plugin, player);
        MusicParty party = ctx.party();
        boolean partyNonOwner = party != null && !party.isOwner(player.getUniqueId());
        if (!CommandUtils.requirePerm(
            player, partyNonOwner ? "vibesindev.use" : "vibesindev.skip")) {
          return;
        }
        Track cur = ctx.track();
        if (cur == null) {
          player.sendMessage(ChatColor.GRAY + "No music is playing.");
          return;
        }
        GuiUtils.dislikeTrack(plugin, player, party, cur, "Skipping...");
        refresh(top, player);
      }
      case 13 -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.pause")) return;
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          if (!party.isOwner(player.getUniqueId())) {
            player.sendMessage(ChatColor.RED + "Only the party owner can control party playback.");
          } else if (party.isPaused()) {
            plugin.playback().partyResume(player);
          } else {
            plugin.playback().partyPause(player);
          }
        } else if (!plugin.network().isPlaying(player)) {
          player.sendMessage(ChatColor.GRAY + "No music is playing.");
        } else if (plugin.network().isPaused(player)) {
          plugin.playback().resume(player);
        } else {
          plugin.playback().pause(player);
        }
        refresh(top, player);
      }
      case 22 -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (GuiUtils.toggleRepeat(plugin, player, party, true)) refresh(top, player);
      }
      case 23 -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (GuiUtils.toggleShuffle(
            plugin, player, party, true, "Only the party owner can change shuffle.")) {
          refresh(top, player);
        }
      }
      case 24 -> {
        if (GuiUtils.toggleAutoplay(plugin, player)) refresh(top, player);
      }
      case 26 -> refreshLater(top, player, () -> plugin.musicMenu().open(player));
      default -> {}
    }
  }

  private void skip(Player player, Inventory top, boolean forward) {
    if (!CommandUtils.requirePerm(player, "vibesindev.skip")) return;
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party != null) {
      if (!party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + "Only the party owner can control party playback.");
        return;
      }
      if (forward) plugin.playback().partyNext(player);
      else plugin.playback().partyPrevious(player);
    } else {
      if (forward) plugin.playback().next(player);
      else plugin.playback().previous(player);
    }
    refresh(top, player);
  }

  private void refresh(Inventory inv, Player player) {
    refreshLater(
        inv,
        player,
        () -> {
          PlaybackContext ctx = GuiUtils.resolvePlaybackContext(plugin, player);
          if (!(inv.getHolder() instanceof MenuHolder holder)
              || !Objects.equals(holder.data(), ctx.track())) {
            open(player);
            return;
          }
          GuiUtils.fill(inv, Material.GRAY_STAINED_GLASS_PANE);
          populate(inv, player, ctx);
        });
  }
}
