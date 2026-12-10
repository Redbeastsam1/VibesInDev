package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.gui.GuiUtils.PlaybackContext;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.playback.PlaybackSession;
import dev.redbeastsam.vibesindev.playback.PlaybackState;
import java.util.ArrayList;
import java.util.List;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;

/** Main /music GUI - 3-row (27-slot) chest menu. */
public final class MusicMenu extends BaseMenu {
  private static final int SLOT_PREV = 10;
  private static final int SLOT_NOW = 12;
  private static final int SLOT_PLAYPAUSE = 13;
  private static final int SLOT_QUEUE_BTN = 14;
  private static final int SLOT_NEXT = 16;
  private static final int SLOT_PLAYLISTS = 18;
  private static final int SLOT_VOL_DOWN = 19;
  private static final int SLOT_AUTOPLAY = 20;
  private static final int SLOT_VOL_DISP = 21;
  private static final int SLOT_STOP = 22;
  private static final int SLOT_NOWLINK = 23;
  private static final int SLOT_PARTY = 24;
  private static final int SLOT_VOL_UP = 25;
  private static final String TITLE = ChatColor.DARK_AQUA + "" + ChatColor.BOLD + " VibesInDev";

  public MusicMenu(VibesInDevPlugin plugin) {
    super(plugin);
  }

  public void open(Player player) {
    Inventory inv = createInventory(27, TITLE);
    populate(inv, player);
    player.openInventory(inv);
  }

  private void populate(Inventory inv, Player player) {
    GuiUtils.fill(inv, Material.BLACK_STAINED_GLASS_PANE);

    PlaybackContext ctx = GuiUtils.resolvePlaybackContext(plugin, player);
    MusicParty party = ctx.party();
    PlaybackSession session = ctx.session();
    Track track = ctx.track();

    if (track != null) {
      List<String> lore = new ArrayList<>();
      lore.add(ChatColor.GRAY + "By: " + ChatColor.WHITE + track.artist());
      lore.add(ChatColor.GRAY + "Duration: " + ChatColor.WHITE + track.durationText());
      if (session != null) {
        lore.add(
            ChatColor.GRAY
                + "Position: "
                + ChatColor.WHITE
                + GuiUtils.formatMs(session.getPositionMs()));
      }
      lore.add("");
      PlaybackState state = session != null ? session.getState() : PlaybackState.IDLE;
      lore.add(stateColor(state) + state.name());
      if (party != null) {
        lore.add("");
        lore.add(
            ChatColor.LIGHT_PURPLE
                + "Party: "
                + ChatColor.WHITE
                + party.getMemberCount()
                + " members");
      }
      inv.setItem(
          SLOT_NOW,
          GuiUtils.item(
              Material.JUKEBOX, ChatColor.AQUA + "" + ChatColor.BOLD + track.title(), lore));
    } else {
      inv.setItem(
          SLOT_NOW,
          GuiUtils.item(
              Material.MUSIC_DISC_13,
              ChatColor.GRAY + "Nothing Playing",
              ChatColor.DARK_GRAY + "Play a song with /music play"));
    }

    inv.setItem(
        SLOT_PREV,
        GuiUtils.item(
            Material.ARROW, ChatColor.WHITE + "<< Previous", ChatColor.GRAY + "Go to the previous track"));

    if (!ctx.playing() || track == null) {
      inv.setItem(
          SLOT_PLAYPAUSE,
          GuiUtils.item(
              Material.GRAY_DYE,
              ChatColor.GRAY + "Idle",
              ChatColor.DARK_GRAY + "No music is currently active."));
    } else if (ctx.paused()) {
      inv.setItem(
          SLOT_PLAYPAUSE,
          GuiUtils.item(
              Material.LIME_DYE,
              ChatColor.GREEN + "" + ChatColor.BOLD + "Resume",
              ChatColor.GRAY + "Click to resume playback"));
    } else {
      inv.setItem(
          SLOT_PLAYPAUSE,
          GuiUtils.item(
              Material.YELLOW_DYE,
              ChatColor.YELLOW + "" + ChatColor.BOLD + "Pause",
              ChatColor.GRAY + "Click to pause playback"));
    }

    int queueSize =
        party != null ? party.getQueueSize() : plugin.queues().list(player.getUniqueId()).size();
    inv.setItem(
        SLOT_QUEUE_BTN,
        GuiUtils.item(
            Material.CHEST,
            ChatColor.GOLD + "" + ChatColor.BOLD + "Queue",
            ChatColor.GRAY + "Tracks in queue: " + ChatColor.WHITE + queueSize,
            "",
            ChatColor.YELLOW + "Click to manage queue"));

    inv.setItem(
        SLOT_NEXT,
        GuiUtils.item(
            Material.ARROW, ChatColor.WHITE + "Next >>", ChatColor.GRAY + "Skip to the next track"));

    if (plugin.recommendations() != null) {
      inv.setItem(
          SLOT_AUTOPLAY,
          GuiUtils.autoplayItem(
              plugin,
              player,
              party,
              true,
              ChatColor.GRAY + "Continuous music recommendations",
              ChatColor.GRAY + "Plays similar tracks when queue ends"));
    }

    float vol = plugin.network().getVolume(player);
    int volPct = Math.round(vol * 100.0F);
    inv.setItem(
        SLOT_VOL_DOWN,
        GuiUtils.item(
            Material.RED_DYE,
            ChatColor.RED + "Volume -",
            ChatColor.GRAY + "Current: " + ChatColor.WHITE + volPct + "%",
            ChatColor.GRAY + "Click to decrease by 10%"));
    inv.setItem(
        SLOT_VOL_DISP,
        GuiUtils.item(
            Material.COMPARATOR,
            ChatColor.YELLOW + "Volume: " + ChatColor.WHITE + volPct + "%",
            ChatColor.GRAY + buildVolumeBar(vol)));
    inv.setItem(
        SLOT_VOL_UP,
        GuiUtils.item(
            Material.LIME_DYE,
            ChatColor.GREEN + "Volume +",
            ChatColor.GRAY + "Current: " + ChatColor.WHITE + volPct + "%",
            ChatColor.GRAY + "Click to increase by 10%"));

    inv.setItem(
        SLOT_STOP,
        GuiUtils.item(
            Material.BARRIER,
            ChatColor.RED + "" + ChatColor.BOLD + "Stop",
            ChatColor.GRAY + "Stop music playback entirely"));

    inv.setItem(
        SLOT_PLAYLISTS,
        GuiUtils.item(
            Material.JUKEBOX,
            ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "Playlists",
            ChatColor.GRAY + "View and play your saved playlists",
            ChatColor.YELLOW + "Click to open playlists menu"));

    inv.setItem(
        SLOT_NOWLINK,
        GuiUtils.item(
            Material.MUSIC_DISC_CAT,
            ChatColor.AQUA + "Now Playing",
            ChatColor.GRAY + "Repeat, Shuffle & detailed view"));

    if (party != null) {
      String ownerName = Bukkit.getOfflinePlayer(party.getOwner()).getName();
      inv.setItem(
          SLOT_PARTY,
          GuiUtils.item(
              Material.PLAYER_HEAD,
              ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "Party",
              ChatColor.GRAY + "Members: " + ChatColor.WHITE + party.getMemberCount(),
              ChatColor.GRAY + "Owner: " + ChatColor.AQUA + (ownerName != null ? ownerName : "Unknown"),
              "",
              ChatColor.YELLOW + "Click to view party info"));
    } else {
      inv.setItem(
          SLOT_PARTY,
          GuiUtils.item(
              Material.SKELETON_SKULL,
              ChatColor.GRAY + "No Party",
              ChatColor.DARK_GRAY + "Use /music party create"));
    }
  }

  @Override
  protected void handleClick(
      Player player, Inventory top, MenuHolder holder, int slot, InventoryClickEvent event) {
    switch (slot) {
      case SLOT_PLAYLISTS -> plugin.playlistsMenu().open(player);
      case SLOT_AUTOPLAY -> {
        if (GuiUtils.toggleAutoplay(plugin, player)) refresh(top, player);
      }
      case SLOT_PREV -> skip(player, top, false);
      case SLOT_NEXT -> skip(player, top, true);
      case SLOT_PLAYPAUSE -> {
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
          player.sendMessage(ChatColor.YELLOW + "No music is currently playing.");
        } else if (plugin.network().isPaused(player)) {
          plugin.playback().resume(player);
          player.sendMessage(ChatColor.GREEN + "Music resumed.");
        } else {
          plugin.playback().pause(player);
          player.sendMessage(ChatColor.YELLOW + "Music paused.");
        }
        refresh(top, player);
      }
      case SLOT_QUEUE_BTN -> plugin.queueMenu().open(player);
      case SLOT_VOL_DOWN -> adjustVolume(player, top, -0.10F);
      case SLOT_VOL_UP -> adjustVolume(player, top, 0.10F);
      case SLOT_VOL_DISP ->
          player.sendMessage(
              ChatColor.YELLOW
                  + "Volume: "
                  + ChatColor.WHITE
                  + Math.round(plugin.network().getVolume(player) * 100)
                  + "%");
      case SLOT_STOP -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.stop")) return;
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          plugin.playback().partyStop(player);
        } else {
          if (!plugin.network().isPlaying(player)) {
            player.sendMessage(ChatColor.YELLOW + "No music is currently playing.");
            return;
          }
          plugin.playback().stop(player);
          player.sendMessage(ChatColor.RED + "Music stopped.");
        }
        refresh(top, player);
      }
      case SLOT_NOWLINK -> plugin.nowPlayingMenu().open(player);
      case SLOT_PARTY -> {
        if (plugin.parties().getPartyByPlayer(player.getUniqueId()) != null) {
          plugin.partyInfoMenu().open(player);
        } else {
          player.sendMessage(ChatColor.GRAY + "You are not in a party. Use /music party create.");
        }
      }
      default -> {}
    }
  }

  private void skip(Player player, Inventory top, boolean forward) {
    if (!CommandUtils.requirePerm(player, "vibesindev.skip")) return;
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party != null) {
      if (forward) plugin.playback().partyNext(player);
      else plugin.playback().partyPrevious(player);
    } else {
      if (forward) plugin.playback().next(player);
      else plugin.playback().previous(player);
    }
    refresh(top, player);
  }

  private void adjustVolume(Player player, Inventory top, float delta) {
    if (!CommandUtils.requirePerm(player, "vibesindev.use")) return;
    float v = plugin.network().changeVolume(player, delta);
    player.sendMessage(
        ChatColor.YELLOW + "Volume: " + ChatColor.WHITE + Math.round(v * 100) + "%");
    refresh(top, player);
  }

  private void refresh(Inventory inv, Player player) {
    refreshLater(
        inv,
        player,
        () -> {
          inv.clear();
          populate(inv, player);
        });
  }

  private ChatColor stateColor(PlaybackState state) {
    return switch (state) {
      case PLAYING -> ChatColor.GREEN;
      case PAUSED -> ChatColor.YELLOW;
      case PREPARING -> ChatColor.AQUA;
      case STOPPING, FAILED -> ChatColor.RED;
      default -> ChatColor.GRAY;
    };
  }

  private String buildVolumeBar(float volume) {
    int filled = Math.round(volume * 10);
    StringBuilder bar = new StringBuilder("[");
    for (int i = 0; i < 10; i++) bar.append(i < filled ? "|" : ".");
    return bar + "]";
  }
}
