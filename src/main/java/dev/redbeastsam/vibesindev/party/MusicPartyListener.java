package dev.redbeastsam.vibesindev.party;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.playback.PlaybackSession;
import dev.redbeastsam.vibesindev.playback.PlaybackState;
import java.util.UUID;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/** Handles party membership changes caused by a player connecting or disconnecting. */
public final class MusicPartyListener implements Listener {
  private final VibesInDevPlugin plugin;

  public MusicPartyListener(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  @EventHandler
  public void onPlayerJoin(PlayerJoinEvent event) {
    Player player = event.getPlayer();
    UUID playerId = player.getUniqueId();

    plugin.parties().handlePlayerJoin(playerId);

    MusicParty party = plugin.parties().getPartyByPlayer(playerId);
    if (party == null) {
      return;
    }

    // Active playback reconnect messages are sent by MusicNetworkManager after client handshake;
    // notify here only when there is no active playback session so players do not get duplicates.
    boolean hasActivePlayback = false;
    if (party.getCurrentTrack() != null && plugin.playback() != null) {
      PlaybackSession session = plugin.playback().getSession(party.getPartyId());
      hasActivePlayback =
          session != null
              && (session.getState() == PlaybackState.PLAYING
                  || session.getState() == PlaybackState.PAUSED);
    }

    if (!hasActivePlayback) {
      player.sendMessage(ChatColor.GREEN + "♫ Welcome back to the music party.");
      notifyRemaining(
          party,
          playerId,
          ChatColor.YELLOW + player.getName() + " reconnected to the music party.");
    }
  }

  @EventHandler
  public void onPlayerQuit(PlayerQuitEvent event) {
    Player quittingPlayer = event.getPlayer();
    UUID playerId = quittingPlayer.getUniqueId();

    MusicPartyManager.PartyLeaveResult result = plugin.parties().handlePlayerQuit(playerId);

    if (result == null || result.party() == null) {
      return;
    }

    MusicParty party = result.party();

    if (result.gracePeriodStarted()) {
      String notice =
          result.wasOwner()
              ? (ChatColor.YELLOW
                  + quittingPlayer.getName()
                  + " disconnected. Party ownership will transfer if they do not return soon.")
              : (ChatColor.YELLOW
                  + quittingPlayer.getName()
                  + " disconnected. Keeping their party spot for a few minutes.");
      notifyRemaining(party, result.player(), notice);
    } else {
      notifyRemaining(
          party, null, ChatColor.GRAY + quittingPlayer.getName() + " left the music party.");
    }
  }

  private void notifyRemaining(MusicParty party, UUID excluded, String message) {
    if (plugin.getServer() == null) {
      return;
    }
    for (UUID member : party.getMembers()) {
      if (excluded != null && excluded.equals(member)) {
        continue;
      }

      Player player = plugin.getServer().getPlayer(member);
      if (player != null && player.isOnline()) {
        player.sendMessage(message);
      }
    }
  }
}
