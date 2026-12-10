package dev.redbeastsam.vibesindev.gui;

import dev.redbeastsam.vibesindev.VibesInDevPlugin;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

abstract class BaseMenu implements Listener {
  protected final VibesInDevPlugin plugin;

  protected BaseMenu(VibesInDevPlugin plugin) {
    this.plugin = plugin;
  }

  protected final Inventory createInventory(int size, String title) {
    return createInventory(size, title, null);
  }

  protected final Inventory createInventory(int size, String title, Object data) {
    MenuHolder holder = new MenuHolder(data);
    Inventory inv = Bukkit.createInventory(holder, size, title);
    holder.inventory = inv;
    return inv;
  }

  protected final void refreshLater(Inventory expectedTop, Player player, Runnable action) {
    Bukkit.getScheduler()
        .runTask(
            plugin,
            () -> {
              if (GuiUtils.isViewingTopInventory(player, expectedTop)) {
                action.run();
              }
            });
  }

  protected abstract void handleClick(
      Player player, Inventory top, MenuHolder holder, int slot, InventoryClickEvent event);

  @EventHandler
  public final void onClick(InventoryClickEvent event) {
    if (!(event.getWhoClicked() instanceof Player player)) return;
    Inventory top = event.getView().getTopInventory();
    if (!(top.getHolder() instanceof MenuHolder holder) || holder.menu() != this) return;
    event.setCancelled(true);
    int slot = event.getRawSlot();
    if (slot < 0 || slot >= top.getSize()) return;
    handleClick(player, top, holder, slot, event);
  }

  @EventHandler
  public final void onDrag(InventoryDragEvent event) {
    if (event.getView().getTopInventory().getHolder() instanceof MenuHolder holder
        && holder.menu() == this) {
      event.setCancelled(true);
    }
  }

  protected final class MenuHolder implements InventoryHolder {
    private final Object data;
    private Inventory inventory;

    private MenuHolder(Object data) {
      this.data = data;
    }

    private BaseMenu menu() {
      return BaseMenu.this;
    }

    Object data() {
      return data;
    }

    @Override
    public Inventory getInventory() {
      return inventory;
    }
  }

  record PageState(int page, Map<Integer, String> slotTrackIds) {}
}
