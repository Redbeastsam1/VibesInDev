package dev.redbeastsam.vibesindev.command;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.gui.GuiUtils;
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
    Player player = CommandUtils.requirePlayer(sender);
    if (player == null || !CommandUtils.requirePerm(player, "vibesindev.use")) return true;
    if (plugin.recommendations() == null) {
      player.sendMessage(ChatColor.RED + "Recommendation system is not available.");
      return true;
    }
    MusicParty party =
        requirePartyOwner(
            player,
            "You are not in a music party.",
            "Only the party owner can control party autoplay.");
    if (party == null) return true;

    boolean enable = args[2].equalsIgnoreCase("on");
    plugin.recommendations().setPartyAutoplay(party.getPartyId(), enable);
    player.sendMessage(
        (enable ? ChatColor.GREEN + "✓ " : ChatColor.GRAY + "○ ")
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
    return true;
  }

  void handle(Player player, String[] args) {
    if (args.length < 2) {
      partyHelp(player);
      return;
    }

    switch (args[1].toLowerCase()) {
      case "create" -> partyCreate(player);
      case "invite" -> partyInvite(player, args);
      case "accept" -> partyAccept(player);
      case "leave" -> partyLeave(player);
      case "disband" -> partyDisband(player);
      case "members" -> partyMembers(player);
      case "info" -> {
        if (requireParty(player) != null) plugin.partyInfoMenu().open(player);
      }
      case "kick" -> partyKick(player, args);
      case "transfer" -> partyTransfer(player, args);
      case "play" -> partyPlay(player, args);
      case "pause" -> {
        if (CommandUtils.requirePerm(player, "vibesindev.pause")) {
          plugin.playback().partyPause(player);
        }
      }
      case "resume" -> {
        if (CommandUtils.requirePerm(player, "vibesindev.pause")) {
          plugin.playback().partyResume(player);
        }
      }
      case "skip" -> {
        if (CommandUtils.requirePerm(player, "vibesindev.skip")) {
          plugin.playback().partyNext(player);
        }
      }
      case "seek" -> partySeek(player, args);
      case "stop" -> {
        if (CommandUtils.requirePerm(player, "vibesindev.stop")) {
          plugin.playback().partyStop(player);
        }
      }
      case "queue" -> partyQueue(player);
      case "shuffle" -> partyShuffle(player);
      case "repeat" -> partyRepeat(player, args);
      default -> partyHelp(player);
    }
  }

  private MusicParty requireParty(Player player) {
    return requireParty(player, "You are not in a party.");
  }

  private MusicParty requireParty(Player player, String notInPartyMsg) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + notInPartyMsg);
    }
    return party;
  }

  private MusicParty requirePartyOwner(Player player, String notOwnerMsg) {
    return requirePartyOwner(player, "You are not in a party.", notOwnerMsg);
  }

  private MusicParty requirePartyOwner(
      Player player, String notInPartyMsg, String notOwnerMsg) {
    MusicParty party = requireParty(player, notInPartyMsg);
    if (party != null && !party.isOwner(player.getUniqueId())) {
      player.sendMessage(ChatColor.RED + notOwnerMsg);
      return null;
    }
    return party;
  }

  private Player requireOnlineTarget(Player player, String name) {
    Player target = Bukkit.getPlayerExact(name);
    if (target == null || !target.isOnline()) {
      player.sendMessage(ChatColor.RED + "That player is not online.");
      return null;
    }
    return target;
  }

  private Player requirePartyMemberTarget(Player player, MusicParty party, String name) {
    Player target = requireOnlineTarget(player, name);
    if (target == null) return null;
    if (!party.hasMember(target.getUniqueId())) {
      player.sendMessage(ChatColor.YELLOW + target.getName() + " is not in your party.");
      return null;
    }
    return target;
  }

  private void partyCreate(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.party.create")) return;
    if (plugin.parties().getPartyByPlayer(player.getUniqueId()) != null) {
      player.sendMessage(ChatColor.YELLOW + "You are already in a party.");
      return;
    }
    MusicParty party = plugin.parties().createParty(player.getUniqueId());
    player.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "Party created.");
    player.sendMessage(ChatColor.GRAY + "Party ID: " + ChatColor.AQUA + party.getPartyId());
  }

  private void partyInvite(Player player, String[] args) {
    if (!CommandUtils.requirePerm(player, "vibesindev.party.manage")) return;
    if (args.length < 3) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music party invite <player>");
      return;
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party == null) {
      if (!CommandUtils.requirePerm(player, "vibesindev.party.create")) return;
      party = plugin.parties().createParty(player.getUniqueId());
      player.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "Party created.");
    }

    if (!party.isOwner(player.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Only the party owner can invite players.");
      return;
    }

    Player target = requireOnlineTarget(player, args[2]);
    if (target == null) return;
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
    if (party == null) return;

    plugin
        .playback()
        .broadcastToParty(
            party,
            ChatColor.GREEN
                + "♫ "
                + ChatColor.AQUA
                + player.getName()
                + ChatColor.WHITE
                + " joined the party.",
            player.getUniqueId());
  }

  private void partyLeave(Player player) {
    MusicParty party = requireParty(player);
    if (party == null) return;

    List<UUID> members = List.copyOf(party.getMembers());
    if (plugin.network().isSupported(player)) {
      plugin.network().stop(player);
    }

    MusicPartyManager.PartyLeaveResult result =
        plugin.parties().leavePartyDetailed(player.getUniqueId());
    player.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "You left the music party.");
    if (result == null) return;

    Player newOwner = result.newOwner() != null ? Bukkit.getPlayer(result.newOwner()) : null;
    if (newOwner != null && newOwner.isOnline()) {
      newOwner.sendMessage(ChatColor.GREEN + "♫ You are now the party owner.");
    }
    String newOwnerName =
        result.newOwner() != null
            ? (newOwner != null ? newOwner.getName() : result.newOwner().toString())
            : null;

    for (UUID member : members) {
      if (member.equals(player.getUniqueId())) continue;
      Player target = Bukkit.getPlayer(member);
      if (target != null && target.isOnline()) {
        target.sendMessage(
            newOwnerName != null
                ? ChatColor.YELLOW
                    + "♫ "
                    + player.getName()
                    + " left. Ownership transferred to "
                    + ChatColor.AQUA
                    + newOwnerName
                    + ChatColor.YELLOW
                    + "."
                : ChatColor.GRAY + "♫ " + player.getName() + " left the party.");
      }
    }
  }

  private void partyDisband(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.party.manage")) return;
    MusicParty party = requirePartyOwner(player, "Only the party owner can disband it.");
    if (party == null) return;

    plugin.playback().partyStop(player);
    if (plugin.parties().disbandParty(player.getUniqueId())) {
      plugin
          .playback()
          .broadcastToParty(
              party, ChatColor.YELLOW + "The music party was disbanded.", player.getUniqueId());
      player.sendMessage(ChatColor.GREEN + "✓ " + ChatColor.WHITE + "Party disbanded.");
    } else {
      player.sendMessage(ChatColor.RED + "Could not disband the party.");
    }
  }

  private void partyKick(Player player, String[] args) {
    if (!CommandUtils.requirePerm(player, "vibesindev.party.kick")) return;
    if (args.length < 3) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music party kick <player>");
      return;
    }
    MusicParty party = requirePartyOwner(player, "Only the party owner can kick players.");
    if (party == null) return;
    Player target = requirePartyMemberTarget(player, party, args[2]);
    if (target == null) return;

    if (!plugin.parties().kickMember(player.getUniqueId(), target.getUniqueId())) {
      player.sendMessage(ChatColor.RED + "Could not kick that player.");
      return;
    }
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
    if (!CommandUtils.requirePerm(player, "vibesindev.party.transfer")) return;
    if (args.length < 3) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music party transfer <player>");
      return;
    }
    MusicParty party = requirePartyOwner(player, "Only the party owner can transfer ownership.");
    if (party == null) return;
    Player target = requirePartyMemberTarget(player, party, args[2]);
    if (target == null) return;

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
    MusicParty party = requireParty(player);
    if (party == null) return;

    player.sendMessage(ChatColor.LIGHT_PURPLE + "♫ Party Members");
    for (UUID member : party.getMembers()) {
      Player target = Bukkit.getPlayer(member);
      String name = target != null ? target.getName() : member.toString();
      String owner = party.isOwner(member) ? ChatColor.GOLD + " [Owner]" : "";
      player.sendMessage(ChatColor.GRAY + "• " + ChatColor.WHITE + name + owner);
    }
  }

  private void partyPlay(Player player, String[] args) {
    if (!CommandUtils.requirePerm(player, "vibesindev.play")) return;
    if (args.length < 3) {
      player.sendMessage(ChatColor.YELLOW + "Usage: /music party play <song name or URL>");
      return;
    }
    String input = String.join(" ", Arrays.copyOfRange(args, 2, args.length)).trim();
    plugin.playback().playPartyInput(player, input);
  }

  private void partyQueue(Player player) {
    MusicParty party = requireParty(player);
    if (party == null) return;
    CommandUtils.sendQueueList(
        player,
        ChatColor.LIGHT_PURPLE + "♫ Party Queue",
        party.getCurrentTrack(),
        party.getQueue(),
        "Party queue is empty.");
  }

  private void partyShuffle(Player player) {
    if (!CommandUtils.requirePerm(player, "vibesindev.party.manage")) return;
    MusicParty party = requirePartyOwner(player, "Only the party owner can change shuffle.");
    if (party == null) return;
    GuiUtils.applyPartyShuffle(plugin, player, party);
  }

  private void partyRepeat(Player player, String[] args) {
    if (!CommandUtils.requirePerm(player, "vibesindev.party.manage")) return;
    MusicParty party = requirePartyOwner(player, "Only the party owner can change repeat mode.");
    if (party == null) return;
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
    GuiUtils.applyPartyRepeat(plugin, player, party, mode);
  }

  private void partyHelp(Player player) {
    List.of(
            ChatColor.LIGHT_PURPLE + "♫ VibesInDev Party",
            ChatColor.GRAY + "/music party create",
            ChatColor.GRAY + "/music party invite <player>",
            ChatColor.GRAY + "/music party accept",
            ChatColor.GRAY + "/music party leave",
            ChatColor.GRAY + "/music party disband",
            ChatColor.GRAY + "/music party members",
            ChatColor.GRAY + "/music party info",
            ChatColor.GRAY + "/music party kick <player>",
            ChatColor.GRAY + "/music party transfer <player>",
            ChatColor.GRAY + "/music party play <song name or URL>",
            ChatColor.GRAY + "/music party pause",
            ChatColor.GRAY + "/music party resume",
            ChatColor.GRAY + "/music party skip",
            ChatColor.GRAY + "/music party stop",
            ChatColor.GRAY + "/music party queue",
            ChatColor.GRAY + "/music party shuffle",
            ChatColor.GRAY + "/music party repeat <off|one|all>")
        .forEach(player::sendMessage);
  }

  private void partySeek(Player player, String[] args) {
    if (!CommandUtils.requirePerm(player, "vibesindev.seek")) return;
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
