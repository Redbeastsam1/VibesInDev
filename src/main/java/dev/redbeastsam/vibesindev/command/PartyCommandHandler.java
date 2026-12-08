package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.model.Track;
import dev.redbeastsam.vibesindev.party.MusicParty;
import dev.redbeastsam.vibesindev.party.MusicPartyManager;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.hover.content.Text;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;


final class PartyCommandHandler {
  private final VibesInDevPlugin plugin;

  PartyCommandHandler(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  boolean handleAutoplay(CommandSender sender, String[] args) {
      if (!(sender instanceof Player player)) {
        sender.sendMessage(ChatColor.RED + "Only players can use this command.");
        return true;
      }
      if (!player.hasPermission("vibesindev.use")) {
        return CommandUtils.deny(player);
      }
      if (plugin.recommendations() == null) {
        player.sendMessage(ChatColor.RED + "Recommendation system is not available.");
        return true;
      }
      dev.redbeastsam.vibesindev.party.MusicParty party =
          plugin.parties().getPartyByPlayer(player.getUniqueId());
      if (party == null) {
        player.sendMessage(ChatColor.YELLOW + "You are not in a music party.");
        return true;
      }
      if (!party.isOwner(player.getUniqueId())) {
        player.sendMessage(ChatColor.RED + "Only the party owner can control party autoplay.");
        return true;
      }
      boolean enable = args[2].equalsIgnoreCase("on");
      plugin.recommendations().setPartyAutoplay(party.getPartyId(), enable);
      String msg =
          (enable ? ChatColor.GREEN + "✓ " : ChatColor.GRAY + "○ ")
              + ChatColor.WHITE
              + "Party autoplay "
              + (enable ? ChatColor.GREEN + "enabled." : ChatColor.GRAY + "disabled.");
      player.sendMessage(msg);
      // Broadcast to party members
      for (UUID memberId : party.getMembers()) {
        if (!memberId.equals(player.getUniqueId())) {
          Player member = plugin.getServer().getPlayer(memberId);
          if (member != null && member.isOnline()) {
            member.sendMessage(
                ChatColor.LIGHT_PURPLE
                    + "[Party] "
                    + ChatColor.WHITE
                    + player.getName()
                    + " "
                    + (enable ? "enabled" : "disabled")
                    + " party autoplay.");
          }
        }
      }
      return true;
  }

  void handle(Player player, String[] args) {
    partyCommand(player, args);
  }

  private void partyCommand(Player player, String[] args) {
    if (args.length < 2) {
      partyHelp(player);
      return;
    }

    String action = args[1].toLowerCase();

    switch (action) {
      case "create" -> partyCreate(player);

      case "invite" -> partyInvite(player, args);

      case "accept" -> partyAccept(player);

      case "leave" -> partyLeave(player);

      case "disband" -> partyDisband(player);

      case "members" -> partyMembers(player);

      case "info" -> partyInfo(player);

      case "kick" -> partyKick(player, args);

      case "transfer" -> partyTransfer(player, args);

      case "play" -> partyPlay(player, args);

      case "pause" -> {
        if (!CommandUtils.has(player, "vibesindev.pause")) {
          CommandUtils.deny(player);
          return;
        }
        plugin.playback().partyPause(player);
      }

      case "resume" -> {
        if (!CommandUtils.has(player, "vibesindev.pause")) {
          CommandUtils.deny(player);
          return;
        }
        plugin.playback().partyResume(player);
      }

      case "skip" -> {
        if (!CommandUtils.has(player, "vibesindev.skip")) {
          CommandUtils.deny(player);
          return;
        }
        plugin.playback().partyNext(player);
      }

      case "seek" -> partySeek(player, args);

      case "stop" -> {
        if (!CommandUtils.has(player, "vibesindev.stop")) {
          CommandUtils.deny(player);
          return;
        }
        plugin.playback().partyStop(player);
      }

      case "queue" -> partyQueue(player);

      case "shuffle" -> partyShuffle(player);

      case "repeat" -> partyRepeat(player, args);

      default -> partyHelp(player);
    }
  }

  private void partyCreate(Player player) {
    if (!player.hasPermission("vibesindev.party.create")) {
      CommandUtils.deny(player);
      return;
    }
    MusicParty existing = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (existing != null) {
      player.sendMessage(ChatColor.YELLOW + "You are already in a party.");
      return;
    }

    MusicParty party = plugin.parties().createParty(player.getUniqueId());

    player.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "Party created.");

    player.sendMessage(ChatColor.GRAY + "Party ID: " + ChatColor.AQUA + party.getPartyId());
  }

  private void partyInvite(Player player, String[] args) {
    if (!player.hasPermission("vibesindev.party.manage")) {
      CommandUtils.deny(player);
      return;
    }
    if (args.length < 3) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music party invite <player>");
      return;
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    /*
     * Automatically create a party when the player
     * invites someone while not already in a party.
     */
    if (party == null) {
      if (!CommandUtils.has(player, "vibesindev.party.create")) {
        CommandUtils.deny(player);
        return;
      }
      party = plugin.parties().createParty(player.getUniqueId());

      player.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "Party created.");
    }

    if (!party.isOwner(player.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Only the party owner can invite players.");
      return;
    }

    Player target = Bukkit.getPlayerExact(args[2]);

    if (target == null || !target.isOnline()) {
      player.sendMessage(ChatColor.RED + "That player is not online.");
      return;
    }

    if (target.getUniqueId().equals(player.getUniqueId())) {
      player.sendMessage(ChatColor.YELLOW + "You are already in the party.");
      return;
    }

    if (plugin.parties().hasParty(target.getUniqueId())) {
      player.sendMessage(ChatColor.YELLOW + target.getName() + " is already in a party.");
      return;
    }

    if (!plugin.parties().invite(player.getUniqueId(), target.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Could not invite that player.");
      return;
    }

    player.sendMessage(
        ChatColor.GREEN
            + "✓ "
            + ChatColor.WHITE
            + "Invited "
            + ChatColor.AQUA
            + target.getName()
            + ChatColor.WHITE
            + ".");

    TextComponent invitation =
        new TextComponent(
            ChatColor.LIGHT_PURPLE
                + "♫ "
                + ChatColor.WHITE
                + player.getName()
                + ChatColor.GRAY
                + " invited you to their music party. ");

    TextComponent join =
        new TextComponent(ChatColor.AQUA + ChatColor.UNDERLINE.toString() + "CLICK TO JOIN");

    join.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/music party accept"));

    join.setHoverEvent(
        new HoverEvent(
            HoverEvent.Action.SHOW_TEXT, new Text(ChatColor.GREEN + "Click to join the party")));

    invitation.addExtra(join);

    target.spigot().sendMessage(invitation);
  }

  private void partyAccept(Player player) {
    MusicPartyManager.AcceptInvitationResult result =
        plugin.parties().acceptInvitationDetailed(player.getUniqueId());

    switch (result) {
      case NO_INVITATION -> {
        player.sendMessage(
            ChatColor.YELLOW + "You do not have a pending party invitation, or it has expired.");
        return;
      }
      case EXPIRED -> {
        player.sendMessage(ChatColor.RED + "Your party invitation has expired.");
        return;
      }
      case PARTY_DISBANDED -> {
        player.sendMessage(ChatColor.RED + "That music party no longer exists.");
        return;
      }
      case SUCCESS -> {}
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    player.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "You joined the music party.");

    if (party == null) {
      return;
    }

    for (UUID member : party.getMembers()) {
      Player target = Bukkit.getPlayer(member);
      if (target != null
          && target.isOnline()
          && !target.getUniqueId().equals(player.getUniqueId())) {
        target.sendMessage(
            ChatColor.GREEN
                + "♫ "
                + ChatColor.AQUA
                + player.getName()
                + ChatColor.WHITE
                + " joined the party.");
      }
    }
  }

  private void partyLeave(Player player) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

    List<UUID> members = List.copyOf(party.getMembers());

    if (plugin.network().isSupported(player)) {
      plugin.network().stop(player);
    }

    MusicPartyManager.PartyLeaveResult result =
        plugin.parties().leavePartyDetailed(player.getUniqueId());

    player.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "You left the music party.");

    if (result == null) {
      return;
    }

    if (result.newOwner() != null) {
      Player newOwner = Bukkit.getPlayer(result.newOwner());
      if (newOwner != null && newOwner.isOnline()) {
        newOwner.sendMessage(ChatColor.GREEN + "♫ You are now the party owner.");
      }
    }

    for (UUID member : members) {
      if (member.equals(player.getUniqueId())) {
        continue;
      }

      Player target = Bukkit.getPlayer(member);
      if (target != null && target.isOnline()) {
        if (result.newOwner() != null) {
          Player newOwner = Bukkit.getPlayer(result.newOwner());

          String newOwnerName =
              newOwner != null ? newOwner.getName() : result.newOwner().toString();

          target.sendMessage(
              ChatColor.YELLOW
                  + "♫ "
                  + player.getName()
                  + " left. Ownership transferred to "
                  + ChatColor.AQUA
                  + newOwnerName
                  + ChatColor.YELLOW
                  + ".");
        } else {
          target.sendMessage(ChatColor.GRAY + "♫ " + player.getName() + " left the party.");
        }
      }
    }
  }

  private void partyDisband(Player player) {
    if (!player.hasPermission("vibesindev.party.manage")) {
      CommandUtils.deny(player);
      return;
    }
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

    if (!party.isOwner(player.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Only the party owner can disband it.");
      return;
    }

    plugin.playback().partyStop(player);

    List<UUID> members = party.getMembers();

    if (plugin.parties().disbandParty(player.getUniqueId())) {
      for (UUID member : members) {
        Player target = Bukkit.getPlayer(member);

        if (target != null
            && target.isOnline()
            && !target.getUniqueId().equals(player.getUniqueId())) {
          target.sendMessage(ChatColor.YELLOW + "The music party was disbanded.");
        }
      }

      player.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "Party disbanded.");
    } else {
      player.sendMessage(ChatColor.RED + "Could not disband the party.");
    }
  }

  private void partyInfo(Player player) {
    if (plugin.parties().getPartyByPlayer(player.getUniqueId()) == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

    plugin.partyInfoMenu().open(player);
  }

  private void partyKick(Player player, String[] args) {
    if (!player.hasPermission("vibesindev.party.kick")) {
      CommandUtils.deny(player);
      return;
    }
    if (args.length < 3) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music party kick <player>");
      return;
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

    if (!party.isOwner(player.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Only the party owner can kick players.");
      return;
    }

    Player target = Bukkit.getPlayerExact(args[2]);

    if (target == null || !target.isOnline()) {
      player.sendMessage(ChatColor.RED + "That player is not online.");
      return;
    }

    if (!party.hasMember(target.getUniqueId())) {
      player.sendMessage(ChatColor.YELLOW + target.getName() + " is not in your party.");
      return;
    }

    if (!plugin.parties().kickMember(player.getUniqueId(), target.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Could not kick that player.");
      return;
    }

    /*
     * Stop their client-side party audio immediately.
     */
    if (plugin.network().isSupported(target)) {
      plugin.network().stop(target);
    }

    player.sendMessage(
        ChatColor.GREEN
            + "✓ "
            + ChatColor.WHITE
            + "Kicked "
            + ChatColor.AQUA
            + target.getName()
            + ChatColor.WHITE
            + ".");

    target.sendMessage(ChatColor.RED + "You were removed from the music party.");
  }

  private void partyTransfer(Player player, String[] args) {
    if (!player.hasPermission("vibesindev.party.transfer")) {
      CommandUtils.deny(player);
      return;
    }
    if (args.length < 3) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music party transfer <player>");
      return;
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

    if (!party.isOwner(player.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Only the party owner can transfer ownership.");
      return;
    }

    Player target = Bukkit.getPlayerExact(args[2]);

    if (target == null || !target.isOnline()) {
      player.sendMessage(ChatColor.RED + "That player is not online.");
      return;
    }

    if (!party.hasMember(target.getUniqueId())) {
      player.sendMessage(ChatColor.YELLOW + target.getName() + " is not in your party.");
      return;
    }

    if (!plugin.parties().transferOwnership(player.getUniqueId(), target.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Could not transfer party ownership.");
      return;
    }

    player.sendMessage(
        ChatColor.GREEN
            + "✓ "
            + ChatColor.WHITE
            + "Party ownership transferred to "
            + ChatColor.AQUA
            + target.getName()
            + ChatColor.WHITE
            + ".");

    target.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "You are now the party owner.");
  }

  private void partyMembers(Player player) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

    player.sendMessage(ChatColor.LIGHT_PURPLE + "♫ Party Members");

    for (UUID member : party.getMembers()) {
      Player target = Bukkit.getPlayer(member);

      String name = target != null ? target.getName() : member.toString();

      String owner = party.isOwner(member) ? ChatColor.GOLD + " [Owner]" : "";

      player.sendMessage(ChatColor.GRAY + "• " + ChatColor.WHITE + name + owner);
    }
  }

  private void partyPlay(Player player, String[] args) {
    if (!CommandUtils.has(player, "vibesindev.play")) {
      CommandUtils.deny(player);
      return;
    }
    if (args.length < 3) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music party play <song name or URL>");
      return;
    }

    String input = String.join(" ", Arrays.copyOfRange(args, 2, args.length)).trim();

    plugin.playback().playPartyInput(player, input);
  }

  private void partyQueue(Player player) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

    player.sendMessage(ChatColor.LIGHT_PURPLE + "♫ Party Queue");

    Track current = party.getCurrentTrack();

    if (current != null) {
      player.sendMessage(ChatColor.GREEN + "Now: " + ChatColor.WHITE + current.title());
    }

    List<Track> queue = party.getQueue();

    if (queue.isEmpty()) {
      player.sendMessage(ChatColor.GRAY + "Party queue is empty.");
      return;
    }

    for (int i = 0; i < queue.size(); i++) {
      Track track = queue.get(i);

      player.sendMessage(
          ChatColor.GRAY
              + String.valueOf(i + 1)
              + ". "
              + ChatColor.WHITE
              + track.title()
              + ChatColor.DARK_GRAY
              + " — "
              + ChatColor.GRAY
              + track.artist());
    }
  }

  private void partyShuffle(Player player) {
    if (!player.hasPermission("vibesindev.party.manage")) {
      CommandUtils.deny(player);
      return;
    }
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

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
  }

  private void partyRepeat(Player player, String[] args) {
    if (!player.hasPermission("vibesindev.party.manage")) {
      CommandUtils.deny(player);
      return;
    }
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());

    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

    if (!party.isOwner(player.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Only the party owner can change repeat mode.");
      return;
    }

    if (args.length < 3) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music party repeat <off|one|all>");
      return;
    }

    MusicParty.RepeatMode mode;

    switch (args[2].toLowerCase()) {
      case "off" -> mode = MusicParty.RepeatMode.OFF;

      case "one" -> mode = MusicParty.RepeatMode.ONE;

      case "all" -> mode = MusicParty.RepeatMode.ALL;

      default -> {
        player.sendMessage(ChatColor.YELLOW + "Use off, one, or all.");
        return;
      }
    }

    party.setRepeatMode(mode);

    String repeatMsg =
        ChatColor.LIGHT_PURPLE
            + "[Party] "
            + ChatColor.GREEN
            + player.getName()
            + " set repeat to "
            + ChatColor.WHITE
            + mode.name()
            + ChatColor.GREEN
            + ".";
    player.sendMessage(repeatMsg);
    plugin.playback().broadcastToParty(party, repeatMsg, player.getUniqueId());
  }

  private void partyHelp(Player player) {
    player.sendMessage(ChatColor.LIGHT_PURPLE + "♫ VibesInDev Party");

    player.sendMessage(ChatColor.GRAY + "/music party create");

    player.sendMessage(ChatColor.GRAY + "/music party invite <player>");

    player.sendMessage(ChatColor.GRAY + "/music party accept");

    player.sendMessage(ChatColor.GRAY + "/music party leave");

    player.sendMessage(ChatColor.GRAY + "/music party disband");

    player.sendMessage(ChatColor.GRAY + "/music party members");

    player.sendMessage(ChatColor.GRAY + "/music party info");

    player.sendMessage(ChatColor.GRAY + "/music party kick <player>");

    player.sendMessage(ChatColor.GRAY + "/music party transfer <player>");

    player.sendMessage(ChatColor.GRAY + "/music party play <song name or URL>");

    player.sendMessage(ChatColor.GRAY + "/music party pause");

    player.sendMessage(ChatColor.GRAY + "/music party resume");

    player.sendMessage(ChatColor.GRAY + "/music party skip");

    player.sendMessage(ChatColor.GRAY + "/music party stop");

    player.sendMessage(ChatColor.GRAY + "/music party queue");

    player.sendMessage(ChatColor.GRAY + "/music party shuffle");

    player.sendMessage(ChatColor.GRAY + "/music party repeat <off|one|all>");
  }


  private void partySeek(Player player, String[] args) {
    if (!CommandUtils.has(player, "vibesindev.seek")) {
      CommandUtils.deny(player);
      return;
    }
    if (args.length < 3) {
      player.sendMessage(ChatColor.RED + "Usage: /music party seek <time>");
      return;
    }

    long ms = CommandUtils.parseTime(args[2]);
    if (ms < 0) {
      player.sendMessage(ChatColor.RED + "Invalid time format. Use seconds or MM:SS.");
      return;
    }

    plugin.playback().partySeek(player, ms);
  }


}
