package dev.redbeastsam.vibesindev.playback;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.UUID;
import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.BaseComponent;
import org.bukkit.ChatColor;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PlaybackMessagingTest {
  @Mock private Server server;

  private PlaybackMessaging messaging;

  @BeforeEach
  void setUp() {
    messaging = new PlaybackMessaging(server);
  }

  @Test
  void formatDuration_handlesZeroNegativeMinutesAndHours() {
    assertEquals("00:00", PlaybackMessaging.formatDuration(0));
    assertEquals("00:00", PlaybackMessaging.formatDuration(-15));
    assertEquals("00:09", PlaybackMessaging.formatDuration(9));
    assertEquals("02:05", PlaybackMessaging.formatDuration(125));
    assertEquals("59:59", PlaybackMessaging.formatDuration(3599));
    assertEquals("01:00:00", PlaybackMessaging.formatDuration(3600));
    assertEquals("01:01:01", PlaybackMessaging.formatDuration(3661));

    assertEquals("00:00", PlaybackMessaging.formatDurationMs(-500));
    assertEquals("02:05", PlaybackMessaging.formatDurationMs(125_500));
  }

  @Test
  void formatProgressBar_formatsZeroHalfFullClampedAndUnknownDuration() {
    String zero = ChatColor.stripColor(PlaybackMessaging.formatProgressBar(0L, 120_000L, 10));
    assertEquals("[░░░░░░░░░░] 00:00 / 02:00", zero);

    String half = ChatColor.stripColor(PlaybackMessaging.formatProgressBar(60_000L, 120_000L, 10));
    assertEquals("[█████░░░░░] 01:00 / 02:00", half);

    String clamped =
        ChatColor.stripColor(PlaybackMessaging.formatProgressBar(200_000L, 120_000L, 10));
    assertEquals("[██████████] 02:00 / 02:00", clamped);

    String unknown = ChatColor.stripColor(PlaybackMessaging.formatProgressBar(15_000L, 0L, 8));
    assertEquals("[░░░░░░░░] 00:15 / Unknown", unknown);
  }

  @Test
  void formatNowPlaying_formatsTrackAndHandlesNull() {
    assertEquals("", PlaybackMessaging.formatNowPlayingActionBar(null));
    assertEquals("", PlaybackMessaging.formatNowPlayingSummary(null, false));

    Track track = new Track("t1", "Never Gonna Give You Up", "Rick Astley", 213L, "");
    String actionBar = ChatColor.stripColor(PlaybackMessaging.formatNowPlayingActionBar(track));
    assertTrue(actionBar.contains("Now Playing: Never Gonna Give You Up"));
    assertTrue(actionBar.contains("Rick Astley"));
    assertTrue(actionBar.contains("[03:33]"));

    String soloSummary =
        ChatColor.stripColor(PlaybackMessaging.formatNowPlayingSummary(track, false));
    assertFalse(soloSummary.contains("Now playing:"));
    assertTrue(soloSummary.contains("Never Gonna Give You Up — Rick Astley"));

    String partySummary =
        ChatColor.stripColor(PlaybackMessaging.formatNowPlayingSummary(track, true));
    assertTrue(partySummary.contains("Now playing: Never Gonna Give You Up — Rick Astley"));
  }

  @Test
  void broadcastParty_filtersToOnlineMembersAndRespectsExclusion() {
    UUID ownerId = UUID.randomUUID();
    UUID onlineMemberId = UUID.randomUUID();
    UUID offlineMemberId = UUID.randomUUID();
    UUID missingMemberId = UUID.randomUUID();

    MusicParty party = new MusicParty(ownerId, 50);
    party.addMember(onlineMemberId);
    party.addMember(offlineMemberId);
    party.addMember(missingMemberId);

    Player owner = mock(Player.class);
    Player onlineMember = mock(Player.class);
    Player offlineMember = mock(Player.class);

    lenient().when(onlineMember.isOnline()).thenReturn(true);
    lenient().when(offlineMember.isOnline()).thenReturn(false);

    when(server.getPlayer(onlineMemberId)).thenReturn(onlineMember);
    when(server.getPlayer(offlineMemberId)).thenReturn(offlineMember);
    when(server.getPlayer(missingMemberId)).thenReturn(null);

    messaging.broadcastParty(party, "Skipped!", ownerId);

    verify(server, never()).getPlayer(ownerId);
    verify(owner, never()).sendMessage(anyString());
    verify(onlineMember).sendMessage("Skipped!");
    verify(offlineMember, never()).sendMessage(anyString());
  }

  @Test
  void broadcastParty_sendsToAllOnlineMembersWhenNoExclusion() {
    UUID ownerId = UUID.randomUUID();
    UUID memberId = UUID.randomUUID();

    MusicParty party = new MusicParty(ownerId, 50);
    party.addMember(memberId);

    Player owner = mock(Player.class);
    Player member = mock(Player.class);
    when(owner.isOnline()).thenReturn(true);
    when(member.isOnline()).thenReturn(true);
    when(server.getPlayer(ownerId)).thenReturn(owner);
    when(server.getPlayer(memberId)).thenReturn(member);

    messaging.broadcastParty(party, "Hello party");

    verify(owner).sendMessage("Hello party");
    verify(member).sendMessage("Hello party");
  }

  @Test
  void broadcastPartyActionBar_filtersOnlineMembers() {
    UUID ownerId = UUID.randomUUID();
    UUID offlineId = UUID.randomUUID();

    MusicParty party = new MusicParty(ownerId, 50);
    party.addMember(offlineId);

    Player owner = mock(Player.class);
    Player.Spigot ownerSpigot = mock(Player.Spigot.class);
    when(owner.isOnline()).thenReturn(true);
    when(owner.spigot()).thenReturn(ownerSpigot);

    Player offline = mock(Player.class);
    when(offline.isOnline()).thenReturn(false);

    when(server.getPlayer(ownerId)).thenReturn(owner);
    when(server.getPlayer(offlineId)).thenReturn(offline);

    messaging.broadcastPartyActionBar(party, "Paused");

    verify(ownerSpigot).sendMessage(eq(ChatMessageType.ACTION_BAR), any(BaseComponent.class));
    verify(offline, never()).spigot();
  }

  @Test
  void broadcastParty_ignoresNullPartyOrMessage() {
    UUID ownerId = UUID.randomUUID();
    MusicParty party = new MusicParty(ownerId, 50);

    assertDoesNotThrow(() -> messaging.broadcastParty(null, "msg"));
    assertDoesNotThrow(() -> messaging.broadcastParty(party, null));
    verifyNoInteractions(server);
  }
}
