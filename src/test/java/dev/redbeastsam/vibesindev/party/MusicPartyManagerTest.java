package dev.redbeastsam.vibesindev.party;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.network.MusicNetworkManager;
import dev.redbeastsam.vibesindev.playback.MusicPlaybackManager;
import dev.redbeastsam.vibesindev.playback.PlaybackSession;
import dev.redbeastsam.vibesindev.playback.PlaybackState;
import dev.redbeastsam.vibesindev.recommendation.RecommendationManager;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Server;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class MusicPartyManagerTest {
  @Mock private VibesInDevPlugin plugin;
  @Mock private Server server;
  @Mock private BukkitScheduler scheduler;
  @Mock private FileConfiguration config;
  @Mock private MusicNetworkManager networkManager;
  @Mock private MusicPlaybackManager playbackManager;
  @Mock private RecommendationManager recommendationManager;

  private MusicPartyManager manager;

  @BeforeEach
  void setUp() {
    lenient().when(plugin.getServer()).thenReturn(server);
    lenient().when(plugin.getConfig()).thenReturn(config);
    lenient().when(plugin.getLogger()).thenReturn(Logger.getLogger("MusicPartyManagerTest"));
    lenient().when(plugin.network()).thenReturn(networkManager);
    lenient().when(plugin.playback()).thenReturn(playbackManager);
    lenient().when(plugin.recommendations()).thenReturn(recommendationManager);
    lenient().when(server.getScheduler()).thenReturn(scheduler);
    lenient().when(config.getInt("limits.max-queue-size", 100)).thenReturn(100);
    lenient().when(config.getInt("party.disconnect-grace-seconds", 180)).thenReturn(180);

    manager = new MusicPartyManager(plugin);
  }

  private Player mockPlayer(UUID id, String name, boolean online) {
    Player player = mock(Player.class);
    lenient().when(player.getUniqueId()).thenReturn(id);
    lenient().when(player.getName()).thenReturn(name);
    lenient().when(player.isOnline()).thenReturn(online);
    lenient().when(server.getPlayer(id)).thenReturn(player);
    return player;
  }

  @Test
  void ownerGraceExpiry_TransfersOwnershipAndRemovesOldOwner() {
    UUID oldOwnerId = UUID.randomUUID();
    UUID memberId = UUID.randomUUID();
    Player oldOwner = mockPlayer(oldOwnerId, "OldOwner", true);
    Player member = mockPlayer(memberId, "NewOwner", true);

    MusicParty party = manager.createParty(oldOwnerId);
    assertTrue(manager.joinParty(memberId, party.getPartyId()));

    // Old owner disconnects
    lenient().when(oldOwner.isOnline()).thenReturn(false);
    BukkitTask graceTask = mock(BukkitTask.class);
    when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), eq(3600L))).thenReturn(graceTask);

    MusicPartyManager.PartyLeaveResult quitResult = manager.handlePlayerQuit(oldOwnerId);
    assertNotNull(quitResult);
    assertTrue(quitResult.wasOwner());
    assertTrue(quitResult.gracePeriodStarted());
    assertNull(quitResult.newOwner());

    ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    verify(scheduler).runTaskLater(eq(plugin), taskCaptor.capture(), eq(3600L));
    taskCaptor.getValue().run();

    assertEquals(memberId, party.getOwner());
    assertFalse(party.isOwner(oldOwnerId));
    assertFalse(party.hasMember(oldOwnerId));
    assertFalse(party.getMembers().contains(oldOwnerId));
    assertNull(manager.getPartyByPlayer(oldOwnerId));
    assertNull(manager.getLastKnownParty(oldOwnerId));
    assertSame(party, manager.getPartyByPlayer(memberId));
    verify(member).sendMessage(contains("party owner"));
  }

  @Test
  void ownerGraceExpiry_WhenSoleMember_DisbandsAndRemovesOldOwner() {
    UUID ownerId = UUID.randomUUID();
    Player owner = mockPlayer(ownerId, "SoleOwner", true);
    MusicParty party = manager.createParty(ownerId);

    lenient().when(owner.isOnline()).thenReturn(false);
    BukkitTask graceTask = mock(BukkitTask.class);
    when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), eq(3600L))).thenReturn(graceTask);

    manager.handlePlayerQuit(ownerId);

    ArgumentCaptor<Runnable> taskCaptor = ArgumentCaptor.forClass(Runnable.class);
    verify(scheduler).runTaskLater(eq(plugin), taskCaptor.capture(), eq(3600L));
    taskCaptor.getValue().run();

    assertTrue(party.isEmpty());
    assertFalse(party.hasMember(ownerId));
    assertNull(manager.getPartyByPlayer(ownerId));
    assertNull(manager.getParty(party.getPartyId()));
    verify(playbackManager).onPartyDisband(party.getPartyId());
    verify(recommendationManager).onPartyDisband(party.getPartyId());
  }

  @Test
  void leavePartyDetailed_PrefersOnlineMemberOverOfflineMember() {
    UUID ownerId = UUID.randomUUID();
    UUID offlineMemberId = UUID.randomUUID();
    UUID onlineMemberId = UUID.randomUUID();

    mockPlayer(ownerId, "Owner", true);
    mockPlayer(offlineMemberId, "OfflineMember", false);
    mockPlayer(onlineMemberId, "OnlineMember", true);

    MusicParty party = manager.createParty(ownerId);
    assertTrue(manager.joinParty(offlineMemberId, party.getPartyId()));
    assertTrue(manager.joinParty(onlineMemberId, party.getPartyId()));

    MusicPartyManager.PartyLeaveResult result = manager.leavePartyDetailed(ownerId);
    assertNotNull(result);
    assertTrue(result.wasOwner());
    assertEquals(onlineMemberId, result.newOwner());
    assertEquals(onlineMemberId, party.getOwner());
    assertNull(manager.getPartyByPlayer(ownerId));
  }

  @Test
  void leavePartyDetailed_FallsBackToFirstMemberWhenAllRemainingOffline() {
    UUID ownerId = UUID.randomUUID();
    UUID firstOfflineId = UUID.randomUUID();
    UUID secondOfflineId = UUID.randomUUID();

    mockPlayer(ownerId, "Owner", true);
    mockPlayer(firstOfflineId, "FirstOffline", false);
    mockPlayer(secondOfflineId, "SecondOffline", false);

    MusicParty party = manager.createParty(ownerId);
    assertTrue(manager.joinParty(firstOfflineId, party.getPartyId()));
    assertTrue(manager.joinParty(secondOfflineId, party.getPartyId()));

    MusicPartyManager.PartyLeaveResult result = manager.leavePartyDetailed(ownerId);
    assertNotNull(result);
    assertEquals(firstOfflineId, result.newOwner());
    assertEquals(firstOfflineId, party.getOwner());
  }

  @Test
  void lifecycleOperations_StopAffectedPlayersActiveStreams() {
    UUID ownerId = UUID.randomUUID();
    UUID kickedId = UUID.randomUUID();
    UUID leavingId = UUID.randomUUID();
    UUID remainingId = UUID.randomUUID();

    Player owner = mockPlayer(ownerId, "Owner", true);
    Player kicked = mockPlayer(kickedId, "Kicked", true);
    Player leaving = mockPlayer(leavingId, "Leaving", true);
    Player remaining = mockPlayer(remainingId, "Remaining", true);

    MusicParty party = manager.createParty(ownerId);
    verify(networkManager, times(1)).stop(owner);

    assertTrue(manager.joinParty(kickedId, party.getPartyId()));
    verify(networkManager, times(1)).stop(kicked);

    assertTrue(manager.joinParty(leavingId, party.getPartyId()));
    verify(networkManager, times(1)).stop(leaving);

    assertTrue(manager.joinParty(remainingId, party.getPartyId()));
    verify(networkManager, times(1)).stop(remaining);

    assertTrue(manager.kickMember(ownerId, kickedId));
    verify(networkManager, times(2)).stop(kicked);

    assertNotNull(manager.leavePartyDetailed(leavingId));
    verify(networkManager, times(2)).stop(leaving);

    assertTrue(manager.disbandParty(ownerId));
    verify(networkManager, times(2)).stop(owner);
    verify(networkManager, times(2)).stop(remaining);
  }

  @Test
  void handlePlayerJoin_CancelsGraceTaskAndSchedulesNextTickSync() {
    UUID ownerId = UUID.randomUUID();
    UUID memberId = UUID.randomUUID();
    mockPlayer(ownerId, "Owner", true);
    Player member = mockPlayer(memberId, "Member", true);

    MusicParty party = manager.createParty(ownerId);
    assertTrue(manager.joinParty(memberId, party.getPartyId()));
    clearInvocations(playbackManager);

    when(member.isOnline()).thenReturn(false);
    BukkitTask memberGraceTask = mock(BukkitTask.class);
    when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), eq(3600L)))
        .thenReturn(memberGraceTask);

    manager.handlePlayerQuit(memberId);

    when(member.isOnline()).thenReturn(true);
    BukkitTask syncTask = mock(BukkitTask.class);
    when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), eq(1L))).thenReturn(syncTask);

    manager.handlePlayerJoin(memberId);

    verify(memberGraceTask).cancel();
    ArgumentCaptor<Runnable> syncCaptor = ArgumentCaptor.forClass(Runnable.class);
    verify(scheduler).runTaskLater(eq(plugin), syncCaptor.capture(), eq(1L));
    syncCaptor.getValue().run();

    verify(playbackManager).syncNewPartyMember(member, party);
  }

  @Test
  void shutdown_CancelsAllGraceTasksAndClearsMaps() {
    UUID ownerId = UUID.randomUUID();
    UUID memberId = UUID.randomUUID();
    Player owner = mockPlayer(ownerId, "Owner", true);
    Player member = mockPlayer(memberId, "Member", true);

    MusicParty party = manager.createParty(ownerId);
    assertTrue(manager.joinParty(memberId, party.getPartyId()));

    BukkitTask memberTask = mock(BukkitTask.class);
    BukkitTask ownerTask = mock(BukkitTask.class);
    when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), eq(3600L)))
        .thenReturn(memberTask, ownerTask);

    lenient().when(member.isOnline()).thenReturn(false);
    manager.handlePlayerQuit(memberId);

    lenient().when(owner.isOnline()).thenReturn(false);
    manager.handlePlayerQuit(ownerId);

    manager.shutdown();

    verify(memberTask).cancel();
    verify(ownerTask).cancel();
    assertTrue(manager.getAllParties().isEmpty());
    assertNull(manager.getPartyByPlayer(ownerId));
    assertNull(manager.getPartyByPlayer(memberId));
    assertNull(manager.getLastKnownParty(ownerId));
  }

  @Test
  void listener_OnPlayerJoinAvoidsDuplicateMessagesDuringActivePlayback() {
    UUID ownerId = UUID.randomUUID();
    UUID memberId = UUID.randomUUID();
    Player owner = mockPlayer(ownerId, "Owner", true);
    Player member = mockPlayer(memberId, "Member", true);

    MusicParty party = manager.createParty(ownerId);
    assertTrue(manager.joinParty(memberId, party.getPartyId()));
    when(plugin.parties()).thenReturn(manager);

    MusicPartyListener listener = new MusicPartyListener(plugin);

    // No active track -> listener notifies returning player and remaining owner
    listener.onPlayerJoin(new PlayerJoinEvent(member, "joined"));
    verify(member, times(1)).sendMessage(contains("Welcome back"));
    verify(owner, times(1)).sendMessage(contains("reconnected to the music party"));

    // Active track + PLAYING session -> MusicNetworkManager owns reconnect messaging
    clearInvocations(member, owner);
    Track track = new Track("id1", "Song", "Artist", 120L, "url");
    party.setCurrentTrack(track);
    PlaybackSession session = mock(PlaybackSession.class);
    when(session.getState()).thenReturn(PlaybackState.PLAYING);
    when(playbackManager.getSession(party.getPartyId())).thenReturn(session);

    listener.onPlayerJoin(new PlayerJoinEvent(member, "joined"));
    verify(member, never()).sendMessage(anyString());
    verify(owner, never()).sendMessage(anyString());
  }

  @Test
  void listener_OnPlayerQuitNotifiesRemainingMembersDuringGracePeriod() {
    UUID ownerId = UUID.randomUUID();
    UUID memberId = UUID.randomUUID();
    Player owner = mockPlayer(ownerId, "Owner", true);
    Player member = mockPlayer(memberId, "Member", true);

    MusicParty party = manager.createParty(ownerId);
    assertTrue(manager.joinParty(memberId, party.getPartyId()));
    when(plugin.parties()).thenReturn(manager);

    MusicPartyListener listener = new MusicPartyListener(plugin);
    lenient().when(owner.isOnline()).thenReturn(false);

    listener.onPlayerQuit(new PlayerQuitEvent(owner, "quit"));

    verify(member).sendMessage(contains("ownership will transfer"));
  }
}
