package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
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
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

/**
 * Main /music GUI - 3-row (27-slot) chest menu.
 *
 * <p>Layout (slot indices): [0-8] Row 1: border [9-17] Row 2: Prev | border | NowPlaying |
 * Play/Pause | Queue | border | Next [18-26] Row 3: Vol- | border | VolDisplay | Stop |
 * NowPlayingLink | Party | Vol+
 */
public final class MusicMenu implements Listener {
  private static final int SLOT_PREV = 10;
  private static final int SLOT_NOW = 12;
  private static final int SLOT_PLAYPAUSE = 13;
  private static final int SLOT_QUEUE_BTN = 14;
  private static final int SLOT_NEXT = 16;
  private static final int SLOT_VOL_DOWN = 19;
  private static final int SLOT_VOL_DISP = 21;
  private static final int SLOT_STOP = 22;
  private static final int SLOT_NOWLINK = 23;
  private static final int SLOT_PARTY = 24;
  private static final int SLOT_VOL_UP = 25;
  private static final int SLOT_PLAYLISTS = 18;
  private static final int SLOT_AUTOPLAY = 20;
  private static final String TITLE = ChatColor.DARK_AQUA + "" + ChatColor.BOLD + " VibesInDev";
  private final VibesInDevPlugin plugin;

  public MusicMenu(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  public void open(Player player) {
    MusicMenuHolder holder = new MusicMenuHolder();
    Inventory inv = Bukkit.createInventory(holder, 27, TITLE);
    holder.inventory = inv;
    populate(inv, player);
    player.openInventory(inv);
  }

  private void populate(Inventory inv, Player player) {
    GuiUtils.fill(inv, Material.BLACK_STAINED_GLASS_PANE);

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    PlaybackSession session =
        (party != null)
            ? plugin.playback().getSession(party.getPartyId())
            : plugin.playback().getSession(player.getUniqueId());
    Track track = resolveCurrentTrack(session, party);
    boolean playing =
        (party != null)
            ? (party.getCurrentTrack() != null)
            : (session != null
                && (session.getState() == PlaybackState.PLAYING
                    || session.getState() == PlaybackState.PAUSED
                    || session.getState() == PlaybackState.PREPARING)
                && plugin.network().isPlaying(player));
    boolean paused = (party != null) ? party.isPaused() : plugin.network().isPaused(player);

    // Now Playing info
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
              List.of(ChatColor.DARK_GRAY + "Play a song with /music play")));
    }

    // Previous
    inv.setItem(
        SLOT_PREV,
        GuiUtils.item(
            Material.ARROW,
            ChatColor.WHITE + "<< Previous",
            List.of(ChatColor.GRAY + "Go to the previous track")));

    // Play/Pause
    if (!playing || track == null) {
      inv.setItem(
          SLOT_PLAYPAUSE,
          GuiUtils.item(
              Material.GRAY_DYE,
              ChatColor.GRAY + "Idle",
              List.of(ChatColor.DARK_GRAY + "No music is currently active.")));
    } else if (paused) {
      inv.setItem(
          SLOT_PLAYPAUSE,
          GuiUtils.item(
              Material.LIME_DYE,
              ChatColor.GREEN + "" + ChatColor.BOLD + "Resume",
              List.of(ChatColor.GRAY + "Click to resume playback")));
    } else {
      inv.setItem(
          SLOT_PLAYPAUSE,
          GuiUtils.item(
              Material.YELLOW_DYE,
              ChatColor.YELLOW + "" + ChatColor.BOLD + "Pause",
              List.of(ChatColor.GRAY + "Click to pause playback")));
    }

    // Queue
    int queueSize =
        party != null ? party.getQueueSize() : plugin.queues().list(player.getUniqueId()).size();
    List<String> queueLore = new ArrayList<>();
    queueLore.add(ChatColor.GRAY + "Tracks in queue: " + ChatColor.WHITE + queueSize);
    queueLore.add("");
    queueLore.add(ChatColor.YELLOW + "Click to manage queue");
    inv.setItem(
        SLOT_QUEUE_BTN,
        GuiUtils.item(Material.CHEST, ChatColor.GOLD + "" + ChatColor.BOLD + "Queue", queueLore));

    // Next
    inv.setItem(
        SLOT_NEXT,
        GuiUtils.item(
            Material.ARROW,
            ChatColor.WHITE + "Next >>",
            List.of(ChatColor.GRAY + "Skip to the next track")));

    // Autoplay indicator/toggle (Slot 20)
    if (plugin.recommendations() != null) {
      boolean autoplay =
          (party != null)
              ? plugin.recommendations().isPartyAutoplayEnabled(party.getPartyId())
              : plugin.recommendations().isAutoplayEnabled(player.getUniqueId());
      inv.setItem(
          SLOT_AUTOPLAY,
          GuiUtils.item(
              autoplay ? Material.LIME_DYE : Material.GRAY_DYE,
              (autoplay ? ChatColor.GREEN : ChatColor.GRAY)
                  + ""
                  + ChatColor.BOLD
                  + (party != null ? "Party Autoplay: " : "Autoplay: ")
                  + (autoplay ? "ON" : "OFF"),
              List.of(
                  ChatColor.GRAY + "Continuous music recommendations",
                  ChatColor.GRAY + "Plays similar tracks when queue ends",
                  "",
                  autoplay
                      ? ChatColor.GREEN + "Click to disable"
                      : ChatColor.YELLOW + "Click to enable")));
    }

    // Volume
    float vol = plugin.network().getVolume(player);
    int volPct = Math.round(vol * 100.0F);
    inv.setItem(
        SLOT_VOL_DOWN,
        GuiUtils.item(
            Material.RED_DYE,
            ChatColor.RED + "Volume -",
            List.of(
                ChatColor.GRAY + "Current: " + ChatColor.WHITE + volPct + "%",
                ChatColor.GRAY + "Click to decrease by 10%")));
    inv.setItem(
        SLOT_VOL_DISP,
        GuiUtils.item(
            Material.COMPARATOR,
            ChatColor.YELLOW + "Volume: " + ChatColor.WHITE + volPct + "%",
            List.of(ChatColor.GRAY + buildVolumeBar(vol))));
    inv.setItem(
        SLOT_VOL_UP,
        GuiUtils.item(
            Material.LIME_DYE,
            ChatColor.GREEN + "Volume +",
            List.of(
                ChatColor.GRAY + "Current: " + ChatColor.WHITE + volPct + "%",
                ChatColor.GRAY + "Click to increase by 10%")));

    // Stop
    inv.setItem(
        SLOT_STOP,
        GuiUtils.item(
            Material.BARRIER,
            ChatColor.RED + "" + ChatColor.BOLD + "Stop",
            List.of(ChatColor.GRAY + "Stop music playback entirely")));

    // Playlists
    inv.setItem(
        SLOT_PLAYLISTS,
        GuiUtils.item(
            Material.JUKEBOX,
            ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "Playlists",
            List.of(
                ChatColor.GRAY + "View and play your saved playlists",
                ChatColor.YELLOW + "Click to open playlists menu")));

    // Now Playing (detailed - links to NowPlayingMenu)
    inv.setItem(
        SLOT_NOWLINK,
        GuiUtils.item(
            Material.MUSIC_DISC_CAT,
            ChatColor.AQUA + "Now Playing",
            List.of(ChatColor.GRAY + "Repeat, Shuffle & detailed view")));

    // Party
    if (party != null) {
      List<String> partyLore = new ArrayList<>();
      partyLore.add(ChatColor.GRAY + "Members: " + ChatColor.WHITE + party.getMemberCount());
      String ownerName = Bukkit.getOfflinePlayer(party.getOwner()).getName();
      partyLore.add(
          ChatColor.GRAY
              + "Owner: "
              + ChatColor.AQUA
              + (ownerName != null ? ownerName : "Unknown"));
      partyLore.add("");
      partyLore.add(ChatColor.YELLOW + "Click to view party info");
      inv.setItem(
          SLOT_PARTY,
          GuiUtils.item(
              Material.PLAYER_HEAD,
              ChatColor.LIGHT_PURPLE + "" + ChatColor.BOLD + "Party",
              partyLore));
    } else {
      inv.setItem(
          SLOT_PARTY,
          GuiUtils.item(
              Material.SKELETON_SKULL,
              ChatColor.GRAY + "No Party",
              List.of(ChatColor.DARK_GRAY + "Use /music party create")));
    }
  }

  @EventHandler
  public void onClick(InventoryClickEvent event) {
    if (!(event.getWhoClicked() instanceof Player player)) return;
    Inventory top = event.getView().getTopInventory();
    if (!(top.getHolder() instanceof MusicMenuHolder)) return;
    event.setCancelled(true);
    int slot = event.getRawSlot();
    if (slot < 0 || slot >= top.getSize()) return;

    switch (slot) {
      case SLOT_PLAYLISTS -> plugin.playlistsMenu().open(player);
      case SLOT_AUTOPLAY -> {
        if (plugin.recommendations() != null) {
          MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
          if (party != null) {
            if (!CommandUtils.has(player, "vibesindev.party.manage")) {
              CommandUtils.deny(player);
              return;
            }
            if (!party.isOwner(player.getUniqueId())) {
              player.sendMessage(
                  ChatColor.RED + "Only the party owner can control party autoplay.");
              return;
            }
            boolean was = plugin.recommendations().isPartyAutoplayEnabled(party.getPartyId());
            boolean enable = !was;
            plugin.recommendations().setPartyAutoplay(party.getPartyId(), enable);
            player.sendMessage(
                (enable ? ChatColor.GREEN + "\u2713 " : ChatColor.GRAY + "\u25cb ")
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
            if (!CommandUtils.has(player, "vibesindev.play")) {
              CommandUtils.deny(player);
              return;
            }
            boolean was = plugin.recommendations().isAutoplayEnabled(player.getUniqueId());
            plugin.recommendations().setAutoplay(player.getUniqueId(), !was);
            player.sendMessage(
                (!was ? ChatColor.GREEN + "\u2713 " : ChatColor.GRAY + "\u25cb ")
                    + ChatColor.WHITE
                    + "Autoplay "
                    + (!was ? ChatColor.GREEN + "enabled." : ChatColor.GRAY + "disabled."));
          }
          refreshLater(top, player);
        }
      }
      case SLOT_PREV -> {
        if (!CommandUtils.has(player, "vibesindev.skip")) {
          CommandUtils.deny(player);
          return;
        }
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          plugin.playback().partyPrevious(player);
        } else {
          plugin.playback().previous(player);
        }
        refreshLater(top, player);
      }
      case SLOT_PLAYPAUSE -> {
        if (!CommandUtils.has(player, "vibesindev.pause")) {
          CommandUtils.deny(player);
          return;
        }
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          if (!party.isOwner(player.getUniqueId())) {
            player.sendMessage(ChatColor.RED + "Only the party owner can control party playback.");
          } else if (party.isPaused()) {
            plugin.playback().partyResume(player);
          } else {
            plugin.playback().partyPause(player);
          }
        } else {
          if (!plugin.network().isPlaying(player)) {
            player.sendMessage(ChatColor.YELLOW + "No music is currently playing.");
          } else if (plugin.network().isPaused(player)) {
            plugin.playback().resume(player);
            player.sendMessage(ChatColor.GREEN + "Music resumed.");
          } else {
            plugin.playback().pause(player);
            player.sendMessage(ChatColor.YELLOW + "Music paused.");
          }
        }
        refreshLater(top, player);
      }
      case SLOT_QUEUE_BTN -> plugin.queueMenu().open(player);
      case SLOT_NEXT -> {
        if (!CommandUtils.has(player, "vibesindev.skip")) {
          CommandUtils.deny(player);
          return;
        }
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          plugin.playback().partyNext(player);
        } else {
          plugin.playback().next(player);
        }
        refreshLater(top, player);
      }
      case SLOT_VOL_DOWN -> {
        if (!CommandUtils.has(player, "vibesindev.use")) {
          CommandUtils.deny(player);
          return;
        }
        float v = plugin.network().changeVolume(player, -0.10F);
        player.sendMessage(
            ChatColor.YELLOW + "Volume: " + ChatColor.WHITE + Math.round(v * 100) + "%");
        refreshLater(top, player);
      }
      case SLOT_VOL_DISP -> {
        player.sendMessage(
            ChatColor.YELLOW
                + "Volume: "
                + ChatColor.WHITE
                + Math.round(plugin.network().getVolume(player) * 100)
                + "%");
      }
      case SLOT_STOP -> {
        if (!CommandUtils.has(player, "vibesindev.stop")) {
          CommandUtils.deny(player);
          return;
        }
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
        refreshLater(top, player);
      }
      case SLOT_NOWLINK -> plugin.nowPlayingMenu().open(player);
      case SLOT_PARTY -> {
        MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
        if (party != null) {
          plugin.partyInfoMenu().open(player);
        } else {
          player.sendMessage(ChatColor.GRAY + "You are not in a party. Use /music party create.");
        }
      }
      case SLOT_VOL_UP -> {
        if (!CommandUtils.has(player, "vibesindev.use")) {
          CommandUtils.deny(player);
          return;
        }
        float v = plugin.network().changeVolume(player, 0.10F);
        player.sendMessage(
            ChatColor.YELLOW + "Volume: " + ChatColor.WHITE + Math.round(v * 100) + "%");
        refreshLater(top, player);
      }
      default -> {}
    }
  }

  @EventHandler
  public void onDrag(InventoryDragEvent event) {
    if (event.getView().getTopInventory().getHolder() instanceof MusicMenuHolder) {
      event.setCancelled(true);
    }
  }

  private void refreshLater(Inventory inv, Player player) {
    Bukkit.getScheduler()
        .runTask(
            plugin,
            () -> {
              if (!GuiUtils.isViewingTopInventory(player, inv)) return;
              inv.clear();
              populate(inv, player);
            });
  }

  private Track resolveCurrentTrack(PlaybackSession session, MusicParty party) {
    if (party != null && party.getCurrentTrack() != null) return party.getCurrentTrack();
    return session != null ? session.getTrack() : null;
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

  private static final class MusicMenuHolder implements InventoryHolder {
    private Inventory inventory;

    @Override
    public Inventory getInventory() {
      return inventory;
    }
  }
}
