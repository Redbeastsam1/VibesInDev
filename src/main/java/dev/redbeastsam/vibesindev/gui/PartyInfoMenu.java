package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import dev.redbeastsam.vibesindev.command.CommandUtils;
import dev.redbeastsam.vibesindev.party.MusicParty;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;

public final class PartyInfoMenu extends BaseMenu {
  private static final String INFO_TITLE = ChatColor.DARK_PURPLE + "Music Party";
  private static final String CONFIRM_TITLE = ChatColor.DARK_RED + "Manage Party Member";
  private static final int[] MEMBER_SLOTS = GuiUtils.gridSlots(2, 4);

  public PartyInfoMenu(VibesInDevPlugin plugin) {
    super(plugin);
  }

  public void open(Player player) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party == null) {
      player.sendMessage(ChatColor.YELLOW + "You are not in a party.");
      return;
    }

    Inventory inventory = createInventory(54, INFO_TITLE);
    GuiUtils.fill(inventory, Material.GRAY_STAINED_GLASS_PANE);

    inventory.setItem(
        4,
        GuiUtils.item(
            Material.NOTE_BLOCK,
            ChatColor.LIGHT_PURPLE + "Party Information",
            ChatColor.GRAY + "Owner: " + ChatColor.WHITE + playerName(party.getOwner()),
            ChatColor.GRAY + "Members: " + ChatColor.WHITE + party.getMemberCount(),
            ChatColor.GRAY + "Queue: " + ChatColor.WHITE + party.getQueueSize(),
            ChatColor.GRAY + "Shuffle: " + ChatColor.WHITE + (party.isShuffle() ? "On" : "Off"),
            ChatColor.GRAY + "Repeat: " + ChatColor.WHITE + party.getRepeatMode().name()));

    List<UUID> members = party.getMembers();
    for (int i = 0; i < members.size() && i < MEMBER_SLOTS.length; i++) {
      UUID member = members.get(i);
      boolean owner = party.isOwner(member);
      Player online = Bukkit.getPlayer(member);
      List<String> lore = new ArrayList<>();
      lore.add(owner ? ChatColor.GOLD + "Party Owner" : ChatColor.GRAY + "Party Member");
      lore.add(online != null && online.isOnline() ? ChatColor.GREEN + "Online" : ChatColor.RED + "Offline");
      if (party.isOwner(player.getUniqueId()) && !owner) {
        lore.add("");
        lore.add(ChatColor.YELLOW + "Click to manage");
      }
      inventory.setItem(
          MEMBER_SLOTS[i], playerHead(member, ChatColor.WHITE + playerName(member), lore));
    }

    inventory.setItem(
        49, GuiUtils.item(Material.BARRIER, ChatColor.RED + "Close", ChatColor.GRAY + "Close this menu"));
    player.openInventory(inventory);
  }

  private void openConfirmation(Player player, UUID target) {
    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party == null
        || !party.isOwner(player.getUniqueId())
        || !party.hasMember(target)
        || party.isOwner(target)) {
      player.sendMessage(ChatColor.RED + "You cannot manage that player.");
      return;
    }

    Inventory inventory = createInventory(27, CONFIRM_TITLE, target);
    GuiUtils.fill(inventory, Material.GRAY_STAINED_GLASS_PANE);

    inventory.setItem(
        11,
        GuiUtils.item(
            Material.RED_WOOL,
            ChatColor.RED + "Kick Player",
            ChatColor.GRAY + "Remove " + ChatColor.WHITE + playerName(target),
            ChatColor.GRAY + "from the music party."));
    inventory.setItem(
        13,
        playerHead(
            target,
            ChatColor.WHITE + playerName(target),
            List.of(ChatColor.GRAY + "Selected party member")));
    inventory.setItem(
        15,
        GuiUtils.item(
            Material.GOLD_BLOCK,
            ChatColor.GOLD + "Transfer Ownership",
            ChatColor.GRAY + "Make " + ChatColor.WHITE + playerName(target),
            ChatColor.GRAY + "the new party owner."));
    inventory.setItem(
        22,
        GuiUtils.item(Material.ARROW, ChatColor.YELLOW + "Back", ChatColor.GRAY + "Return to party info"));
    player.openInventory(inventory);
  }

  @Override
  protected void handleClick(
      Player player, Inventory top, MenuHolder holder, int slot, InventoryClickEvent event) {
    if (holder.data() instanceof UUID target) {
      handleConfirmClick(player, target, slot);
    } else {
      handleInfoClick(player, slot);
    }
  }

  private void handleInfoClick(Player player, int slot) {
    if (slot == 49) {
      player.closeInventory();
      return;
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party == null || !party.isOwner(player.getUniqueId())) return;

    for (int i = 0; i < MEMBER_SLOTS.length; i++) {
      if (MEMBER_SLOTS[i] != slot || i >= party.getMembers().size()) continue;
      UUID target = party.getMembers().get(i);
      if (!party.isOwner(target)) {
        if (!CommandUtils.has(player, "vibesindev.party.manage")
            && !CommandUtils.has(player, "vibesindev.party.kick")
            && !CommandUtils.has(player, "vibesindev.party.transfer")) {
          CommandUtils.deny(player);
          return;
        }
        openConfirmation(player, target);
      }
      return;
    }
  }

  private void handleConfirmClick(Player player, UUID target, int slot) {
    if (slot == 22) {
      open(player);
      return;
    }

    MusicParty party = plugin.parties().getPartyByPlayer(player.getUniqueId());
    if (party == null
        || !party.isOwner(player.getUniqueId())
        || !party.hasMember(target)
        || party.isOwner(target)) {
      player.closeInventory();
      player.sendMessage(ChatColor.RED + "That party member is no longer available.");
      return;
    }

    if (slot == 11) {
      if (!CommandUtils.requirePerm(player, "vibesindev.party.kick")) return;
      Player targetPlayer = Bukkit.getPlayer(target);
      if (!plugin.parties().kickMember(player.getUniqueId(), target)) {
        player.sendMessage(ChatColor.RED + "Could not kick that player.");
        return;
      }
      if (targetPlayer != null
          && targetPlayer.isOnline()
          && plugin.network().isSupported(targetPlayer)) {
        plugin.network().stop(targetPlayer);
      }
      plugin
          .playback()
          .broadcastToParty(
              party,
              ChatColor.YELLOW
                  + player.getName()
                  + " removed "
                  + ChatColor.AQUA
                  + playerName(target)
                  + ChatColor.YELLOW
                  + " from the party.",
              null);
      if (targetPlayer != null && targetPlayer.isOnline()) {
        targetPlayer.sendMessage(ChatColor.RED + "You were removed from the music party.");
      }
      player.closeInventory();
      return;
    }

    if (slot == 15) {
      if (!CommandUtils.requirePerm(player, "vibesindev.party.transfer")) return;
      if (!plugin.parties().transferOwnership(player.getUniqueId(), target)) {
        player.sendMessage(ChatColor.RED + "Could not transfer party ownership.");
        return;
      }
      plugin
          .playback()
          .broadcastToParty(
              party, ChatColor.GREEN + playerName(target) + " is now the party owner.", target);
      Player targetPlayer = Bukkit.getPlayer(target);
      if (targetPlayer != null && targetPlayer.isOnline()) {
        targetPlayer.sendMessage(ChatColor.GREEN + "You are now the party owner.");
      }
      player.closeInventory();
    }
  }

  private String playerName(UUID uuid) {
    Player player = Bukkit.getPlayer(uuid);
    return player != null ? player.getName() : uuid.toString();
  }

  private ItemStack playerHead(UUID uuid, String name, List<String> lore) {
    ItemStack stack = new ItemStack(Material.PLAYER_HEAD);
    SkullMeta meta = (SkullMeta) stack.getItemMeta();
    if (meta != null) {
      Player player = Bukkit.getPlayer(uuid);
      if (player != null) meta.setOwningPlayer(player);
      meta.setDisplayName(name);
      meta.setLore(lore);
      stack.setItemMeta(meta);
    }
    return stack;
  }
}
