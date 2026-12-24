package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.gui.GuiUtils.PlaybackContext;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.playback.PlaybackMessaging;
import dev.redbeastsam.vibesindev.playback.PlaybackState;
import dev.redbeastsam.vibesindev.recommendation.RankedPick;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.scheduler.BukkitRunnable;

/** The /vb home screen. Each open inventory owns its displayed playback snapshot. */
public final class MusicMenu extends BaseMenu {
  private static final int HISTORY = 1, LIKES = 2, NOW = 4, QUEUE = 6, PLAYLISTS = 7;
  private static final int PREV = 10, PLAY_PAUSE = 12, NEXT = 14, STOP = 16;
  private static final int DOWN = 19, VOLUME = 20, UP = 21, AUTOPLAY = 23, PARTY = 25;
  private static final String TITLE = ChatColor.DARK_AQUA + "" + ChatColor.BOLD + " VibesInDev";

  public MusicMenu(VibesInDevPlugin plugin) {
    super(plugin);
  }

  record Snapshot(Track track, PlaybackState state, boolean playing, boolean paused,
      UUID partyId, boolean owner, int members, Track next, int queued, Boolean autoplay,
      RankedPick pick, int volume) {}

  private static final class View {
    Snapshot shown;
    long second = -1;
  }

  public void open(Player player) {
    View view = new View();
    Inventory inv = createInventory(27, TITLE, view);
    GuiUtils.fill(inv, Material.BLACK_STAINED_GLASS_PANE);
    inv.setItem(HISTORY, GuiUtils.item(Material.BOOK, ChatColor.LIGHT_PURPLE + "History",
        ChatColor.GRAY + "Replay recent songs or queue them"));
    inv.setItem(LIKES, GuiUtils.item(Material.EMERALD, ChatColor.GREEN + "Liked Songs",
        ChatColor.GRAY + "Play or queue likes from your history"));
    inv.setItem(PLAYLISTS, GuiUtils.item(Material.BOOKSHELF, ChatColor.LIGHT_PURPLE + "Playlists",
        ChatColor.GRAY + "Browse your saved playlists"));
    update(inv, player, view);
    player.openInventory(inv);
    new BukkitRunnable() {
      @Override
      public void run() {
        if (!GuiUtils.isViewingTopInventory(player, inv)) cancel();
        else update(inv, player, view);
      }
    }.runTaskTimer(plugin, 20L, 20L);
  }

  Snapshot snapshot(Player player, PlaybackContext ctx) {
    UUID id = player.getUniqueId();
    MusicParty party = ctx.party();
    UUID partyId = party == null ? null : party.getPartyId();
    var recs = plugin.recommendations();
    Boolean autoplay = recs == null ? null : (party == null
        ? recs.isAutoplayEnabled(id) : recs.isPartyAutoplayEnabled(partyId));
    return new Snapshot(ctx.track(),
        ctx.session() == null ? PlaybackState.IDLE : ctx.session().getState(),
        ctx.playing(), ctx.paused(), partyId, party == null || party.isOwner(id),
        party == null ? 0 : party.getMemberCount(),
        party == null ? plugin.queues().peekNext(id, ctx.track(), true) : party.peekNext(),
        party == null ? plugin.queues().size(id) : party.getQueueSize(), autoplay,
        recs == null || !ctx.playing() ? null : recs.activePick(party == null ? id : partyId, ctx.track()),
        Math.round(plugin.network().getVolume(player) * 100));
  }

  private void update(Inventory inv, Player player, View view) {
    PlaybackContext ctx = GuiUtils.resolvePlaybackContext(plugin, player);
    Snapshot s = snapshot(player, ctx);
    long position = ctx.session() == null ? 0 : ctx.session().getPositionMs();
    boolean changed = !s.equals(view.shown);
    if (changed || view.second != position / 1000) {
      view.second = position / 1000;
      drawTrack(inv, s, position);
    }
    if (!changed) return;
    view.shown = s;
    inv.setItem(QUEUE, GuiUtils.item(Material.CHEST, ChatColor.GOLD + "Queue (" + s.queued() + ")",
        ChatColor.GRAY + nextLine(s), ChatColor.YELLOW + "Open queue"));
    String currentVolume = ChatColor.GRAY + "Current volume " + s.volume() + "%";
    inv.setItem(DOWN, GuiUtils.item(Material.RED_DYE, ChatColor.RED + "Volume −10%", currentVolume));
    inv.setItem(UP, GuiUtils.item(Material.LIME_DYE, ChatColor.GREEN + "Volume +10%", currentVolume));
    inv.setItem(VOLUME, GuiUtils.item(Material.COMPARATOR, ChatColor.YELLOW + "Volume " + s.volume() + "%",
        PlaybackMessaging.formatProgressBar(s.volume(), 100, 10)));
    if (s.autoplay() != null) {
      inv.setItem(AUTOPLAY, GuiUtils.item(s.autoplay() ? Material.LIME_DYE : Material.GRAY_DYE,
          ChatColor.AQUA + "Autoplay " + (s.autoplay() ? "ON" : "OFF"),
          ChatColor.GRAY + "Find music when the queue ends",
          s.owner() ? ChatColor.YELLOW + "Click to toggle" : ChatColor.GRAY + "Party owner controls this"));
    } else {
      inv.setItem(AUTOPLAY, GuiUtils.item(Material.GRAY_DYE, ChatColor.GRAY + "Autoplay unavailable"));
    }
    inv.setItem(PARTY, s.partyId() == null
        ? GuiUtils.item(Material.SKELETON_SKULL, ChatColor.GRAY + "No party",
            ChatColor.GRAY + "Start one with /vb party create")
        : GuiUtils.item(Material.PLAYER_HEAD, ChatColor.LIGHT_PURPLE + "Party (" + s.members() + ")",
            ChatColor.GRAY + (s.owner() ? "You own this party" : "Listening with the party"),
            ChatColor.YELLOW + "View members and settings"));
    if (!s.owner()) {
      for (int slot : new int[] {PREV, PLAY_PAUSE, NEXT, STOP}) {
        inv.setItem(slot, GuiUtils.item(Material.GRAY_DYE, ChatColor.GRAY + "Party owner controls playback"));
      }
      return;
    }
    inv.setItem(PREV, GuiUtils.item(Material.ARROW, ChatColor.WHITE + "Previous",
        ChatColor.GRAY + "Restarts after the first 3 seconds"));
    inv.setItem(NEXT, GuiUtils.item(Material.ARROW, ChatColor.WHITE + "Skip",
        ChatColor.GRAY + "Skip the current song"));
    inv.setItem(STOP, GuiUtils.item(Material.BARRIER, ChatColor.RED + "Stop",
        ChatColor.GRAY + "Stop playback and clear the queue"));
    if (s.state() == PlaybackState.PREPARING) {
      inv.setItem(PLAY_PAUSE, GuiUtils.item(Material.CLOCK, ChatColor.GRAY + "Loading song…"));
    } else if (s.playing()) {
      inv.setItem(PLAY_PAUSE, s.paused()
          ? GuiUtils.item(Material.LIME_DYE, ChatColor.GREEN + "Resume")
          : GuiUtils.item(Material.YELLOW_DYE, ChatColor.YELLOW + "Pause"));
    } else if (s.track() == null && s.queued() > 0) {
      inv.setItem(PLAY_PAUSE, GuiUtils.item(Material.LIME_DYE, ChatColor.GREEN + "Start queue"));
    } else {
      inv.setItem(PLAY_PAUSE, GuiUtils.item(Material.GRAY_DYE, ChatColor.GRAY
          + (s.track() == null ? "No song playing" : "Playback unavailable")));
    }
  }

  static String nextLine(Snapshot s) {
    if (s.next() != null) return "Up next · " + s.next().title();
    if (s.track() == null) return "Queue empty";
    return Boolean.TRUE.equals(s.autoplay()) ? "Up next · Autoplay" : "Playback ends after this song";
  }

  static String sourceLine(RankedPick pick) {
    return "Autoplay · " + switch (pick.source()) {
      case SPOTIFY_ARTIST_TOP -> "Artist catalog";
      case SPOTIFY_GENRE -> "Genre search";
      case YOUTUBE_RADIO -> "Song radio";
      case SERVER_COLLABORATIVE -> "Shared listening";
      case FAMILIAR -> "Familiar music";
      case SERVER_TRENDING -> "Popular on this server";
      case DISCOVERY -> "Artist discovery";
    };
  }

  private void drawTrack(Inventory inv, Snapshot s, long position) {
    Track track = s.track();
    if (track == null) {
      inv.setItem(NOW, GuiUtils.item(Material.JUKEBOX, ChatColor.AQUA + "Choose a song",
          ChatColor.GRAY + "/vb play <song or link>", ChatColor.YELLOW + "Click for playlists"));
      return;
    }
    List<String> lore = new ArrayList<>();
    lore.add(ChatColor.WHITE + track.artist());
    lore.add(ChatColor.GRAY + s.state().name() + " · " + GuiUtils.formatMs(position)
        + " / " + track.durationText());
    if (track.durationMs() > 0) {
      lore.add(PlaybackMessaging.formatProgressBar(position, track.durationMs(), 16));
    }
    if (s.pick() != null) lore.add(ChatColor.AQUA + sourceLine(s.pick()));
    lore.add(ChatColor.GRAY + nextLine(s));
    lore.add(ChatColor.YELLOW + "Click for controls · Right-click to like or unlike");
    inv.setItem(NOW, GuiUtils.item(Material.MUSIC_DISC_CAT, ChatColor.AQUA + track.title(), lore));
  }

  @Override
  protected void handleClick(
      Player player, Inventory top, MenuHolder holder, int slot, InventoryClickEvent event) {
    if (!event.isLeftClick() && !event.isRightClick()) return;
    if (!CommandUtils.requirePerm(player, "vibesindev.use")) return;
    View view = (View) holder.data();
    Snapshot shown = view.shown;
    PlaybackContext ctx = GuiUtils.resolvePlaybackContext(plugin, player);
    MusicParty party = ctx.party();
    if (slot == PREV || slot == NEXT || slot == PLAY_PAUSE || slot == STOP || slot == AUTOPLAY) {
      if (!shown.owner() || (party != null && !party.isOwner(player.getUniqueId()))) return;
      if (!Objects.equals(shown.partyId(), party == null ? null : party.getPartyId())
          || !Objects.equals(shown.track(), ctx.track())) {
        update(top, player, view);
        return;
      }
    }
    switch (slot) {
      case HISTORY, LIKES -> {
        if (!CommandUtils.has(player, "vibesindev.play") && !CommandUtils.has(player, "vibesindev.queue")) {
          CommandUtils.deny(player);
          return;
        }
        refreshLater(top, player, () -> {
          if (slot == HISTORY) plugin.historyMenu().open(player);
          else plugin.historyMenu().openLikes(player);
        });
      }
      case PLAYLISTS -> refreshLater(top, player, () -> plugin.playlistsMenu().open(player));
      case QUEUE -> refreshLater(top, player, () -> plugin.queueMenu().open(player));
      case NOW -> {
        if (shown.track() == null) {
          refreshLater(top, player, () -> plugin.playlistsMenu().open(player));
        } else if (event.isRightClick()) {
          if (shown.track().equals(ctx.track())) GuiUtils.toggleLike(plugin, player, ctx.track());
          else update(top, player, view);
        } else {
          refreshLater(top, player, () -> plugin.nowPlayingMenu().open(player));
        }
      }
      case PARTY -> {
        if (party != null) refreshLater(top, player, () -> plugin.partyInfoMenu().open(player));
      }
      case DOWN, UP -> {
        plugin.network().changeVolume(player, slot == DOWN ? -0.1F : 0.1F);
        update(top, player, view);
      }
      case AUTOPLAY -> {
        if (GuiUtils.toggleAutoplay(plugin, player)) update(top, player, view);
      }
      case PREV, NEXT, PLAY_PAUSE, STOP -> {
        control(player, slot, shown, ctx);
        refreshLater(top, player, () -> update(top, player, view));
      }
      default -> {}
    }
  }

  private void control(Player player, int slot, Snapshot shown, PlaybackContext ctx) {
    boolean party = ctx.party() != null;
    if (slot == PLAY_PAUSE && !shown.playing()) {
      if (shown.track() != null || shown.queued() == 0 || ctx.playing()) return;
      slot = NEXT;
    }
    switch (slot) {
      case PREV, NEXT -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.skip")) return;
        if (slot == NEXT && ctx.track() == null && !CommandUtils.requirePerm(player, "vibesindev.play")) return;
        if (party) {
          if (slot == NEXT) plugin.playback().partyNext(player);
          else plugin.playback().partyPrevious(player);
        } else {
          if (slot == NEXT) plugin.playback().next(player);
          else plugin.playback().previous(player);
        }
      }
      case PLAY_PAUSE -> {
        if (!ctx.playing() || shown.paused() != ctx.paused()
            || !CommandUtils.requirePerm(player, "vibesindev.pause")) return;
        if (party) {
          if (ctx.paused()) plugin.playback().partyResume(player);
          else plugin.playback().partyPause(player);
        } else if (ctx.paused()) plugin.playback().resume(player);
        else plugin.playback().pause(player);
      }
      case STOP -> {
        if (!CommandUtils.requirePerm(player, "vibesindev.stop")) return;
        if (party) plugin.playback().partyStop(player);
        else if (ctx.track() != null) plugin.playback().stop(player);
      }
      default -> {}
    }
  }
}
