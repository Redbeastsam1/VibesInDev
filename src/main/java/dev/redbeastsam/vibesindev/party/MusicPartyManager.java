package dev.redbeastsam.vibesindev.party;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.playback.PlaybackSession;
import dev.redbeastsam.vibesindev.playback.PlaybackState;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.ChatColor;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;

public final class MusicPartyManager {
  private final VibesInDevPlugin plugin;
  private final Object stateLock = new Object();
  private final Map<UUID, BukkitTask> ownerGraceTasks = new ConcurrentHashMap<>();
  private final Map<UUID, BukkitTask> memberGraceTasks = new ConcurrentHashMap<>();
  private final Map<UUID, UUID> lastKnownParties = new ConcurrentHashMap<>();

  public UUID getLastKnownParty(UUID player) {
    return (player != null) ? lastKnownParties.get(player) : null;
  }

  public void setPlayerParty(UUID player, MusicParty party) {
    if (player == null || party == null) {
      return;
    }
    synchronized (stateLock) {
      if (parties.containsKey(party.getPartyId())) {
        party.addMember(player);
        playerParties.put(player, party);
      }
    }
  }

  /*
   * partyId -> party
   */
  private final Map<UUID, MusicParty> parties = new ConcurrentHashMap<>();

  /*
   * player UUID -> party
   *
   * This makes finding a player's party O(1).
   */
  private final Map<UUID, MusicParty> playerParties = new ConcurrentHashMap<>();

  /*
   * player UUID -> party IDs they have been invited to
   */
  private static final long INVITE_TIMEOUT_MILLIS = 60_000L;
  private final Map<UUID, PartyInvitation> invitations = new ConcurrentHashMap<>();

  private record PartyInvitation(UUID partyId, long expiresAt) {}

  private record LeaveOutcome(PartyLeaveResult result, UUID disbandedPartyId) {}

  public record PartyLeaveResult(
      MusicParty party, UUID player, boolean wasOwner, UUID newOwner, boolean gracePeriodStarted) {}

  public MusicPartyManager(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  // ============================================================
  // CREATE
  // ============================================================

  public MusicParty createParty(UUID owner) {
    if (owner == null) {
      throw new IllegalArgumentException("Owner cannot be null");
    }

    LeaveOutcome leaveOutcome;
    MusicParty party;
    synchronized (stateLock) {
      /*
       * A player can only belong to one party.
       */
      leaveOutcome = leavePartyDetailedLocked(owner);

      int maxQueueSize =
          (plugin.getConfig() != null)
              ? plugin.getConfig().getInt("limits.max-queue-size", 100)
              : 100;
      party = new MusicParty(owner, maxQueueSize);

      parties.put(party.getPartyId(), party);
      playerParties.put(owner, party);
      lastKnownParties.remove(owner);
    }

    if (leaveOutcome != null && leaveOutcome.disbandedPartyId() != null) {
      notifyDisband(leaveOutcome.disbandedPartyId());
    }
    stopPlayerStream(owner);

    return party;
  }

  // ============================================================
  // GET PARTY
  // ============================================================

  public MusicParty getPartyByPlayer(UUID player) {
    if (player == null) {
      return null;
    }

    return playerParties.get(player);
  }

  public MusicParty getParty(UUID partyId) {
    if (partyId == null) {
      return null;
    }

    return parties.get(partyId);
  }

  public java.util.Collection<MusicParty> getAllParties() {
    return java.util.Collections.unmodifiableCollection(parties.values());
  }

  public boolean hasParty(UUID player) {
    return player != null && playerParties.containsKey(player);
  }

  // ============================================================
  // JOIN
  // ============================================================

  public boolean joinParty(UUID player, UUID partyId) {
    if (player == null || partyId == null) {
      return false;
    }

    MusicParty party;
    LeaveOutcome leaveOutcome = null;
    synchronized (stateLock) {
      party = parties.get(partyId);
      if (party == null) {
        return false;
      }

      /*
       * Remove the player from their existing party.
       */
      MusicParty existing = playerParties.get(player);
      if (existing != null) {
        if (existing == party) {
          return true;
        }
        leaveOutcome = leavePartyDetailedLocked(player);
      }

      /*
       * Remove the invitation once it is used.
       */
      invitations.remove(player);
      lastKnownParties.remove(player);
      cancelTask(memberGraceTasks.remove(player));

      party.addMember(player);
      playerParties.put(player, party);
    }

    if (leaveOutcome != null && leaveOutcome.disbandedPartyId() != null) {
      notifyDisband(leaveOutcome.disbandedPartyId());
    }
    stopPlayerStream(player);
    syncOnlineMember(player, party);

    return true;
  }

  // ============================================================
  // INVITE
  // ============================================================

  public boolean invite(UUID owner, UUID player) {
    if (owner == null || player == null) {
      return false;
    }

    synchronized (stateLock) {
      MusicParty party = playerParties.get(owner);

      if (party == null || !party.isOwner(owner) || party.hasMember(player)) {
        return false;
      }

      invitations.put(
          player,
          new PartyInvitation(
              party.getPartyId(), System.currentTimeMillis() + INVITE_TIMEOUT_MILLIS));

      return true;
    }
  }

  // ============================================================
  // ACCEPT INVITATION
  // ============================================================

  public enum AcceptInvitationResult {
    SUCCESS,
    NO_INVITATION,
    EXPIRED,
    PARTY_DISBANDED
  }

  public boolean acceptInvitation(UUID player) {
    return acceptInvitationDetailed(player) == AcceptInvitationResult.SUCCESS;
  }

  public AcceptInvitationResult acceptInvitationDetailed(UUID player) {
    if (player == null) {
      return AcceptInvitationResult.NO_INVITATION;
    }

    UUID targetPartyId;
    synchronized (stateLock) {
      PartyInvitation invitation = invitations.remove(player);

      if (invitation == null) {
        return AcceptInvitationResult.NO_INVITATION;
      }

      if (invitation.expiresAt() < System.currentTimeMillis()) {
        return AcceptInvitationResult.EXPIRED;
      }

      targetPartyId = invitation.partyId();
      if (parties.get(targetPartyId) == null) {
        return AcceptInvitationResult.PARTY_DISBANDED;
      }
    }

    return joinParty(player, targetPartyId)
        ? AcceptInvitationResult.SUCCESS
        : AcceptInvitationResult.PARTY_DISBANDED;
  }

  // ============================================================
  // CHECK INVITATION
  // ============================================================

  public MusicParty getInvitedParty(UUID player) {
    if (player == null) {
      return null;
    }

    synchronized (stateLock) {
      PartyInvitation invitation = invitations.get(player);

      if (invitation == null) {
        return null;
      }

      if (invitation.expiresAt() < System.currentTimeMillis()) {
        invitations.remove(player, invitation);
        return null;
      }

      return parties.get(invitation.partyId());
    }
  }

  // ============================================================
  // LEAVE
  // ============================================================

  public MusicParty leaveParty(UUID player) {
    PartyLeaveResult result = leavePartyDetailed(player);
    return result == null ? null : result.party();
  }

  public PartyLeaveResult leavePartyDetailed(UUID player) {
    if (player == null) {
      return null;
    }

    LeaveOutcome outcome;
    synchronized (stateLock) {
      outcome = leavePartyDetailedLocked(player);
    }

    if (outcome == null) {
      return null;
    }

    stopPlayerStream(player);
    if (outcome.disbandedPartyId() != null) {
      notifyDisband(outcome.disbandedPartyId());
    }

    return outcome.result();
  }

  private LeaveOutcome leavePartyDetailedLocked(UUID player) {
    MusicParty party = playerParties.remove(player);
    if (party == null) {
      return null;
    }

    boolean wasOwner = party.isOwner(player);

    if (wasOwner) {
      cancelTask(ownerGraceTasks.remove(party.getPartyId()));
    }
    cancelTask(memberGraceTasks.remove(player));

    party.removeMember(player);
    lastKnownParties.remove(player);

    UUID newOwner = null;

    if (wasOwner && !party.isEmpty()) {
      newOwner = selectNextOwnerLocked(party);
      party.setOwner(newOwner);
    }

    UUID disbandedPartyId = null;
    if (party.isEmpty()) {
      disbandedPartyId = party.getPartyId();
      cleanupDisbandedPartyLocked(party);
    }

    return new LeaveOutcome(
        new PartyLeaveResult(party, player, wasOwner, newOwner, false), disbandedPartyId);
  }

  // ============================================================
  // DISBAND
  // ============================================================

  public boolean disbandParty(UUID player) {
    if (player == null) {
      return false;
    }

    UUID partyId;
    List<UUID> membersToStop;
    synchronized (stateLock) {
      MusicParty party = playerParties.get(player);

      if (party == null || !party.isOwner(player)) {
        return false;
      }

      partyId = party.getPartyId();
      membersToStop = party.getMembers();
      cleanupDisbandedPartyLocked(party);
    }

    for (UUID member : membersToStop) {
      stopPlayerStream(member);
    }
    notifyDisband(partyId);

    return true;
  }

  private void cleanupDisbandedPartyLocked(MusicParty party) {
    UUID partyId = party.getPartyId();
    cancelTask(ownerGraceTasks.remove(partyId));

    parties.remove(partyId);

    for (UUID member : party.getMembers()) {
      playerParties.remove(member, party);
      cancelTask(memberGraceTasks.remove(member));
    }

    lastKnownParties.entrySet().removeIf(entry -> partyId.equals(entry.getValue()));

    party.clearQueue();
    party.clearHistory();
    party.clearCurrentTrack();
    party.setPaused(false);
    party.setAutoPaused(false);
  }

  // ============================================================
  // PARTY MANAGEMENT
  // ============================================================

  /** Removes a member from a party. Only the current owner can kick another member. */
  public boolean kickMember(UUID owner, UUID player) {
    if (owner == null || player == null || owner.equals(player)) {
      return false;
    }

    UUID disbandedPartyId = null;
    synchronized (stateLock) {
      MusicParty party = playerParties.get(owner);

      if (party == null || !party.isOwner(owner) || !party.hasMember(player)) {
        return false;
      }

      if (!party.removeMember(player)) {
        return false;
      }

      playerParties.remove(player, party);
      invitations.remove(player);
      lastKnownParties.remove(player);
      cancelTask(memberGraceTasks.remove(player));

      if (party.isEmpty()) {
        disbandedPartyId = party.getPartyId();
        cleanupDisbandedPartyLocked(party);
      }
    }

    stopPlayerStream(player);
    if (disbandedPartyId != null) {
      notifyDisband(disbandedPartyId);
    }

    return true;
  }

  /** Transfers ownership to another existing party member. */
  public boolean transferOwnership(UUID owner, UUID newOwner) {
    if (owner == null || newOwner == null || owner.equals(newOwner)) {
      return false;
    }

    synchronized (stateLock) {
      MusicParty party = playerParties.get(owner);

      if (party == null || !party.isOwner(owner) || !party.hasMember(newOwner)) {
        return false;
      }

      cancelTask(ownerGraceTasks.remove(party.getPartyId()));
      party.setOwner(newOwner);

      return true;
    }
  }

  /** Returns the owner of the player's current party. */
  public UUID getOwner(UUID player) {
    MusicParty party = getPartyByPlayer(player);

    return party == null ? null : party.getOwner();
  }

  // ============================================================
  // PARTY MEMBERS
  // ============================================================

  public List<UUID> getMembers(UUID player) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null) {
      return List.of();
    }

    return party.getMembers();
  }

  // ============================================================
  // PARTY QUEUE
  // ============================================================

  public boolean enqueue(UUID player, Track track) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null || track == null) {
      return false;
    }

    party.enqueue(track);

    return true;
  }

  public Track dequeue(UUID player) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null) {
      return null;
    }

    return party.dequeue();
  }

  public List<Track> getQueue(UUID player) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null) {
      return List.of();
    }

    return party.getQueue();
  }

  // ============================================================
  // CURRENT TRACK
  // ============================================================

  public Track getCurrentTrack(UUID player) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null) {
      return null;
    }

    return party.getCurrentTrack();
  }

  public void setCurrentTrack(UUID player, Track track) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null) {
      return;
    }

    party.setCurrentTrack(track);
  }

  // ============================================================
  // PARTY STATE
  // ============================================================

  public void setPaused(UUID player, boolean paused) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null) {
      return;
    }

    party.setPaused(paused);
  }

  public boolean isPaused(UUID player) {
    MusicParty party = getPartyByPlayer(player);

    return party != null && party.isPaused();
  }

  // ============================================================
  // SHUFFLE
  // ============================================================

  public void setShuffle(UUID player, boolean shuffle) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null) {
      return;
    }

    party.setShuffle(shuffle);
  }

  public boolean isShuffle(UUID player) {
    MusicParty party = getPartyByPlayer(player);

    return party != null && party.isShuffle();
  }

  // ============================================================
  // REPEAT
  // ============================================================

  public void setRepeatMode(UUID player, MusicParty.RepeatMode mode) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null) {
      return;
    }

    party.setRepeatMode(mode);
  }

  public MusicParty.RepeatMode getRepeatMode(UUID player) {
    MusicParty party = getPartyByPlayer(player);

    if (party == null) {
      return MusicParty.RepeatMode.OFF;
    }

    return party.getRepeatMode();
  }

  // ============================================================
  // REMOVE PLAYER
  // ============================================================

  public void handlePlayerJoin(UUID player) {
    if (player == null) {
      return;
    }

    MusicParty joinedParty = null;
    synchronized (stateLock) {
      MusicParty party = playerParties.get(player);
      if (party != null) {
        if (party.isOwner(player)) {
          cancelTask(ownerGraceTasks.remove(party.getPartyId()));
        }
        cancelTask(memberGraceTasks.remove(player));
        joinedParty = party;
      } else {
        // Reconnecting player: check if their previous party still exists
        UUID lastPartyId = lastKnownParties.get(player);
        if (lastPartyId != null) {
          MusicParty lastParty = parties.get(lastPartyId);
          if (lastParty != null && !lastParty.isEmpty()) {
            lastParty.addMember(player);
            playerParties.put(player, lastParty);
            cancelTask(memberGraceTasks.remove(player));
            joinedParty = lastParty;
          }
        }
      }
    }

    if (joinedParty != null && plugin.playback() != null) {
      final MusicParty targetParty = joinedParty;
      scheduleTaskLater(
          () -> {
            Player onlinePlayer =
                (plugin.getServer() != null) ? plugin.getServer().getPlayer(player) : null;
            if (onlinePlayer == null || !onlinePlayer.isOnline() || plugin.playback() == null) {
              return;
            }
            boolean stillMember;
            synchronized (stateLock) {
              stillMember =
                  parties.get(targetParty.getPartyId()) == targetParty
                      && targetParty.hasMember(player)
                      && playerParties.get(player) == targetParty;
            }
            if (stillMember) {
              plugin.playback().syncNewPartyMember(onlinePlayer, targetParty);
            }
          },
          1L);
    }
  }

  public PartyLeaveResult handlePlayerQuit(UUID player) {
    if (player == null) {
      return null;
    }

    synchronized (stateLock) {
      invitations.remove(player);

      MusicParty party = playerParties.get(player);
      if (party == null) {
        return null;
      }

      UUID partyId = party.getPartyId();
      lastKnownParties.put(player, partyId);

      boolean hasAnyOnline = false;
      for (UUID member : party.getMembers()) {
        if (!member.equals(player) && isPlayerOnline(member)) {
          hasAnyOnline = true;
          break;
        }
      }

      if (!hasAnyOnline && party.getCurrentTrack() != null && !party.isPaused()) {
        // All members of the party are offline! Auto-pause party playback
        party.setAutoPaused(true);
        party.setPaused(true);
        if (plugin.playback() != null) {
          PlaybackSession session = plugin.playback().getSession(partyId);
          if (session != null && session.getState() == PlaybackState.PLAYING) {
            session.setState(PlaybackState.PAUSED);
          }
        }
        if (plugin.getLogger() != null) {
          plugin
              .getLogger()
              .info(
                  "[VibesInDev] Auto-paused party "
                      + partyId
                      + " because all members are offline.");
        }
      }

      int graceSeconds =
          (plugin.getConfig() != null)
              ? plugin.getConfig().getInt("party.disconnect-grace-seconds", 180)
              : 180;
      long ticks = Math.max(0L, graceSeconds * 20L);

      if (party.isOwner(player)) {
        cancelTask(ownerGraceTasks.remove(partyId));

        final BukkitTask[] scheduledTask = new BukkitTask[1];
        BukkitTask task =
            scheduleTaskLater(
                () -> handleOwnerGraceExpiry(player, party, scheduledTask[0]), ticks);
        if (task != null) {
          scheduledTask[0] = task;
          ownerGraceTasks.put(partyId, task);
        }
        return new PartyLeaveResult(party, player, true, null, true);
      } else {
        // Disconnect grace period for members: keep member in party so they can rejoin smoothly
        cancelTask(memberGraceTasks.remove(player));

        final BukkitTask[] scheduledTask = new BukkitTask[1];
        BukkitTask task =
            scheduleTaskLater(
                () -> handleMemberGraceExpiry(player, party, scheduledTask[0]), ticks);
        if (task != null) {
          scheduledTask[0] = task;
          memberGraceTasks.put(player, task);
        }
        return new PartyLeaveResult(party, player, false, null, true);
      }
    }
  }

  private void handleOwnerGraceExpiry(UUID oldOwner, MusicParty party, BukkitTask expectedTask) {
    UUID partyId = party.getPartyId();
    UUID newOwner = null;
    List<UUID> remainingMembers = List.of();
    boolean disbanded = false;

    synchronized (stateLock) {
      BukkitTask currentTask = ownerGraceTasks.get(partyId);
      if (expectedTask != null && currentTask != expectedTask) {
        return;
      }
      ownerGraceTasks.remove(partyId);

      if (parties.get(partyId) != party || !party.isOwner(oldOwner)) {
        return;
      }

      party.removeMember(oldOwner);
      playerParties.remove(oldOwner, party);
      lastKnownParties.remove(oldOwner, partyId);
      cancelTask(memberGraceTasks.remove(oldOwner));

      newOwner = selectNextOwnerLocked(party);
      if (newOwner != null) {
        party.setOwner(newOwner);
        remainingMembers = party.getMembers();
      } else {
        cleanupDisbandedPartyLocked(party);
        disbanded = true;
      }
    }

    if (disbanded) {
      notifyDisband(partyId);
    } else if (newOwner != null) {
      notifyOwnershipTransferred(newOwner, remainingMembers);
    }
  }

  private void handleMemberGraceExpiry(UUID member, MusicParty party, BukkitTask expectedTask) {
    UUID disbandedPartyId = null;
    boolean left = false;

    synchronized (stateLock) {
      BukkitTask currentTask = memberGraceTasks.get(member);
      if (expectedTask != null && currentTask != expectedTask) {
        return;
      }
      memberGraceTasks.remove(member);

      if (!isPlayerOnline(member) && playerParties.get(member) == party) {
        LeaveOutcome outcome = leavePartyDetailedLocked(member);
        if (outcome != null) {
          left = true;
          disbandedPartyId = outcome.disbandedPartyId();
        }
      }
    }

    if (left) {
      stopPlayerStream(member);
      if (disbandedPartyId != null) {
        notifyDisband(disbandedPartyId);
      }
    }
  }

  // ============================================================
  // SHUTDOWN
  // ============================================================

  public void shutdown() {
    synchronized (stateLock) {
      for (BukkitTask task : ownerGraceTasks.values()) {
        cancelTask(task);
      }
      ownerGraceTasks.clear();

      for (BukkitTask task : memberGraceTasks.values()) {
        cancelTask(task);
      }
      memberGraceTasks.clear();

      lastKnownParties.clear();
      parties.clear();
      playerParties.clear();
      invitations.clear();
    }
  }

  // ============================================================
  // HELPERS
  // ============================================================

  private UUID selectNextOwnerLocked(MusicParty party) {
    List<UUID> members = party.getMembers();
    if (members.isEmpty()) {
      return null;
    }
    return members.stream()
        .filter(this::isPlayerOnline)
        .findFirst()
        .orElseGet(() -> members.get(0));
  }

  private boolean isPlayerOnline(UUID playerUuid) {
    if (playerUuid == null || plugin.getServer() == null) {
      return false;
    }
    Player player = plugin.getServer().getPlayer(playerUuid);
    return player != null && player.isOnline();
  }

  private void stopPlayerStream(UUID playerUuid) {
    if (playerUuid == null || plugin.getServer() == null || plugin.network() == null) {
      return;
    }
    Player player = plugin.getServer().getPlayer(playerUuid);
    if (player != null && player.isOnline()) {
      plugin.network().stop(player);
    }
  }

  private void syncOnlineMember(UUID playerUuid, MusicParty party) {
    if (playerUuid == null || party == null || plugin.getServer() == null || plugin.playback() == null) {
      return;
    }
    Player onlinePlayer = plugin.getServer().getPlayer(playerUuid);
    if (onlinePlayer != null && onlinePlayer.isOnline()) {
      plugin.playback().syncNewPartyMember(onlinePlayer, party);
    }
  }

  private void notifyDisband(UUID partyId) {
    if (plugin.playback() != null) {
      plugin.playback().onPartyDisband(partyId);
    }
    if (plugin.recommendations() != null) {
      plugin.recommendations().onPartyDisband(partyId);
    }
  }

  private void notifyOwnershipTransferred(UUID newOwner, List<UUID> remainingMembers) {
    if (plugin.getServer() == null) {
      return;
    }
    Player pNew = plugin.getServer().getPlayer(newOwner);
    if (pNew != null && pNew.isOnline()) {
      pNew.sendMessage(
          ChatColor.GREEN
              + "You are now the party owner because the previous owner's grace period expired.");
    }

    String newOwnerName = resolvePlayerName(newOwner);
    for (UUID member : remainingMembers) {
      if (member.equals(newOwner)) {
        continue;
      }
      Player p = plugin.getServer().getPlayer(member);
      if (p != null && p.isOnline()) {
        p.sendMessage(
            ChatColor.YELLOW
                + "Party ownership transferred to "
                + ChatColor.AQUA
                + newOwnerName
                + ChatColor.YELLOW
                + ".");
      }
    }
  }

  private String resolvePlayerName(UUID playerUuid) {
    if (plugin.getServer() == null) {
      return playerUuid.toString();
    }
    Player online = plugin.getServer().getPlayer(playerUuid);
    if (online != null && online.getName() != null) {
      return online.getName();
    }
    OfflinePlayer offline = plugin.getServer().getOfflinePlayer(playerUuid);
    if (offline != null && offline.getName() != null) {
      return offline.getName();
    }
    return playerUuid.toString();
  }

  private BukkitTask scheduleTaskLater(Runnable task, long delayTicks) {
    if (plugin.getServer() == null) {
      return null;
    }
    BukkitScheduler scheduler = plugin.getServer().getScheduler();
    if (scheduler == null) {
      return null;
    }
    return scheduler.runTaskLater(plugin, task, delayTicks);
  }

  private void cancelTask(BukkitTask task) {
    if (task != null) {
      task.cancel();
    }
  }
}
