package dev.redbeastsam.vibesindev.gui;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.playback.PlaybackSession;
import dev.redbeastsam.vibesindev.playback.PlaybackState;
import dev.redbeastsam.vibesindev.recommendation.RankedPick;
import dev.redbeastsam.vibesindev.recommendation.RecommendationCandidate;
import dev.redbeastsam.vibesindev.recommendation.RecommendationMode;
import java.util.List;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MusicMenuTest {
  private final UUID id = UUID.randomUUID();
  private final Track song = new Track("now", "Current", "A", 150, "url");
  private final Track other = new Track("next", "Other", "B", 200, "url2");
  private final Player player = mock(Player.class);
  private final VibesInDevPlugin plugin = mock(VibesInDevPlugin.class, RETURNS_DEEP_STUBS);
  private final MusicMenu menu = new MusicMenu(plugin);
  private final PlaybackSession session = new PlaybackSession(id, song, 1);

  @BeforeEach
  void setup() {
    when(player.getUniqueId()).thenReturn(id);
    when(player.hasPermission(anyString())).thenReturn(true);
    when(plugin.parties().getPartyByPlayer(id)).thenReturn(null);
    when(plugin.playback().getSession(id)).thenReturn(session);
    when(plugin.network().isPlaying(player)).thenReturn(true);
    when(plugin.queues().peekNext(id, song, true)).thenReturn(null);
    when(plugin.recommendations().activePick(id, song)).thenReturn(null);
    session.setState(PlaybackState.PLAYING);
  }

  private MusicMenu.Snapshot current() {
    return menu.snapshot(player, GuiUtils.resolvePlaybackContext(plugin, player));
  }

  @Test
  void queuePreviewUsesPlaybackOrderIncludingRepeatBeforeAutoplay() {
    when(plugin.recommendations().isAutoplayEnabled(id)).thenReturn(true);
    assertEquals("Up next · Autoplay", MusicMenu.nextLine(current()));
    when(plugin.queues().peekNext(id, song, true)).thenReturn(song, other);
    assertEquals("Up next · Current", MusicMenu.nextLine(current()));
    assertEquals("Up next · Other", MusicMenu.nextLine(current()));
    verify(plugin.queues(), never()).advance(any(), any(), anyBoolean());
    verify(plugin.queues(), never()).list(any());
  }

  @Test
  void missingEngineAndStoppedSessionDoNotPromisePlayback() {
    when(plugin.recommendations()).thenReturn(null);
    assertEquals("Playback ends after this song", MusicMenu.nextLine(current()));
    for (PlaybackState state : List.of(PlaybackState.FAILED, PlaybackState.STOPPING, PlaybackState.COMPLETED)) {
      session.setState(state);
      when(plugin.queues().peekNext(id, null, true)).thenReturn(null);
      var snapshot = current();
      assertNull(snapshot.track());
      assertFalse(snapshot.playing());
      assertEquals("Queue empty", MusicMenu.nextLine(snapshot));
    }
  }

  @Test
  void partyUsesOwnQueueAndPickEvenForGuests() {
    var party = new MusicParty(UUID.randomUUID(), 5);
    party.setCurrentTrack(song);
    party.enqueue(other);
    when(plugin.parties().getPartyByPlayer(id)).thenReturn(party);
    when(plugin.playback().getSession(party.getPartyId())).thenReturn(session);
    var pick = new RankedPick(song, RecommendationMode.SIMILAR,
        RecommendationCandidate.Source.YOUTUBE_RADIO, "test", 0.5);
    when(plugin.recommendations().activePick(party.getPartyId(), song)).thenReturn(pick);
    var snapshot = current();
    assertFalse(snapshot.owner());
    assertEquals(other, snapshot.next());
    assertEquals(1, snapshot.queued());
    assertEquals("Autoplay · Song radio", MusicMenu.sourceLine(snapshot.pick()));
    party.setRepeatMode(MusicParty.RepeatMode.ONE);
    assertEquals(song, current().next());
    assertEquals(1, party.getQueueSize());
  }

  @Test
  void preparingIsVisibleButCannotBePausedOrDisplayAnOldPick() {
    session.setState(PlaybackState.PREPARING);
    var snapshot = current();
    assertEquals(song, snapshot.track());
    assertFalse(snapshot.playing());
    assertNull(snapshot.pick());
  }

  @Test
  void feedbackIsIgnoredWhenTheSongChangesBeforeClicking() {
    var inv = mock(Inventory.class);
    var scheduler = mock(BukkitScheduler.class);
    var right = mock(InventoryClickEvent.class);
    when(right.isRightClick()).thenReturn(true);
    try (var bukkit = mockStatic(Bukkit.class); var gui = mockStatic(GuiUtils.class)) {
      bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
      bukkit.when(() -> Bukkit.createInventory(any(InventoryHolder.class), eq(27), anyString()))
          .thenAnswer(call -> {
            InventoryHolder holder = call.getArgument(0);
            when(inv.getHolder()).thenReturn(holder);
            return inv;
          });
      gui.when(() -> GuiUtils.resolvePlaybackContext(plugin, player)).thenCallRealMethod();
      menu.open(player);
      var home = (BaseMenu.MenuHolder) inv.getHolder();
      menu.handleClick(player, inv, home, 4, right);
      gui.verify(() -> GuiUtils.toggleLike(plugin, player, song));
      var details = new NowPlayingMenu(plugin);
      details.open(player);
      var next = new PlaybackSession(id, other, 2);
      next.setState(PlaybackState.PLAYING);
      when(plugin.playback().getSession(id)).thenReturn(next);
      when(plugin.recommendations().activePick(id, other)).thenReturn(null);
      menu.handleClick(player, inv, home, 4, right);
      var detailHolder = (BaseMenu.MenuHolder) inv.getHolder();
      details.handleClick(player, inv, detailHolder, 11, right);
      details.handleClick(player, inv, detailHolder, 15, right);
      gui.verify(() -> GuiUtils.toggleLike(plugin, player, other), never());
      gui.verify(() -> GuiUtils.dislikeTrack(eq(plugin), eq(player), any(), any(), anyString()), never());
    }
  }

  @Test
  void likedLibraryDoesNotClearHistoryAndOnlyQueuesTheSelectedSong() {
    var library = new HistoryMenu(plugin);
    var loading = mock(Inventory.class);
    var page = mock(Inventory.class);
    var scheduler = mock(BukkitScheduler.class);
    var event = mock(InventoryClickEvent.class);
    when(event.isLeftClick()).thenReturn(true);
    when(event.isShiftClick()).thenReturn(true);
    when(plugin.cache().getLikedTracksForPlayer(id, 100)).thenReturn(List.of(song, other));
    try (var bukkit = mockStatic(Bukkit.class); var gui = mockStatic(GuiUtils.class)) {
      bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
      bukkit.when(() -> Bukkit.createInventory(any(InventoryHolder.class), anyInt(), anyString()))
          .thenAnswer(call -> {
            Inventory inv = (int) call.getArgument(1) == 9 ? loading : page;
            InventoryHolder holder = call.getArgument(0);
            when(inv.getHolder()).thenReturn(holder);
            return inv;
          });
      gui.when(() -> GuiUtils.isViewingTopInventory(player, loading)).thenReturn(true);
      gui.when(() -> GuiUtils.populateTrackPage(eq(page), anyList(), eq(0), eq(36),
          anyMap(), any(String[].class))).thenCallRealMethod();
      doAnswer(call -> {
        call.getArgument(1, Runnable.class).run();
        return null;
      }).when(scheduler).runTaskAsynchronously(eq(plugin), any(Runnable.class));
      doAnswer(call -> {
        call.getArgument(1, Runnable.class).run();
        return null;
      }).when(scheduler).runTask(eq(plugin), any(Runnable.class));

      library.openLikes(player);
      verify(player).openInventory(page);
      var holder = (BaseMenu.MenuHolder) page.getHolder();
      library.handleClick(player, page, holder, 45, event);
      verify(plugin.queues(), never()).clearHistory(id);
      library.handleClick(player, page, holder, 10, event);
      verify(plugin.queues()).enqueue(id, other);
      verify(plugin.queues(), never()).enqueue(id, song);
      verify(plugin.queues(), never()).history(id);
      when(player.hasPermission("vibesindev.queue")).thenReturn(false);
      library.handleClick(player, page, holder, 9, event);
      verify(plugin.queues(), never()).enqueue(id, song);
    }
  }
}
