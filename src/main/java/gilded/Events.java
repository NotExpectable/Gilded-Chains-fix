package gilded;

import java.util.*;
import org.bukkit.*;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

final class Events implements Listener {
    private final GildedChains g;
    private final Map<UUID, Integer> dropTick = new HashMap<>();
    private final Set<UUID> owed = new HashSet<>();

    Events(GildedChains g) {
        this.g = g;
        g.getConfig().getStringList("owed").forEach(s -> owed.add(UUID.fromString(s)));
    }

    private boolean holds(Player p) { return g.isChains(p.getInventory().getItemInMainHand()); }

    @EventHandler public void use(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        if (e.getHand() != EquipmentSlot.HAND || !holds(p) || e.getAction() == Action.PHYSICAL) return;
        e.setCancelled(true);
        if (e.getAction().isRightClick()) g.golden(p);
        else if (dropTick.getOrDefault(p.getUniqueId(), -10) < Bukkit.getCurrentTick() - 2) g.anchor(p);
    }

    @EventHandler public void swap(PlayerSwapHandItemsEvent e) {
        if (!holds(e.getPlayer())) return;
        e.setCancelled(true);
        g.parry(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void hit(EntityDamageByEntityEvent e) {
        Entity source = e.getDamageSource().getCausingEntity();
        // left click on a creature casts Sky Anchor instead of punching
        if (!g.dealing && e.getDamager() instanceof Player p && holds(p)
                && e.getCause() == EntityDamageEvent.DamageCause.ENTITY_ATTACK) {
            e.setCancelled(true);
            g.anchor(p);
            return;
        }
        if (e.getEntity() instanceof Player v && source instanceof LivingEntity a && a != v
                && g.parrying.getOrDefault(v.getUniqueId(), 0L) > System.currentTimeMillis()) {
            e.setCancelled(true);
            g.parried(v, a);
            return;
        }
        // Wind Burst lockout: cancel the upward launch
        if (!g.dealing && e.getDamager() instanceof Player p
                && g.noBurst.getOrDefault(p.getUniqueId(), 0L) > System.currentTimeMillis()
                && p.getInventory().getItemInMainHand().containsEnchantment(Enchantment.WIND_BURST)) {
            Bukkit.getScheduler().runTaskLater(g, () -> p.setVelocity(p.getVelocity().setY(-0.1)), 1);
        }
    }

    @EventHandler public void fall(EntityDamageEvent e) {
        if (e.getCause() == EntityDamageEvent.DamageCause.FALL && g.fallSafe.remove(e.getEntity().getUniqueId()))
            e.setCancelled(true);
    }

    @EventHandler public void death(PlayerDeathEvent e) {
        var s = e.getDamageSource();
        if (s.getDamageType() == org.bukkit.damage.DamageType.STARVE && s.getCausingEntity() instanceof Player k)
            e.setDeathMessage(e.getEntity().getName() + " was bound by " + k.getName() + "'s Gilded Chains");
    }

    // ---- one and only ----
    @EventHandler public void prepare(PrepareItemCraftEvent e) {
        for (ItemStack i : e.getInventory().getMatrix())
            if (g.isChains(i)) e.getInventory().setResult(null);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void craft(CraftItemEvent e) {
        if (!g.isChains(e.getRecipe().getResult())) return;
        boolean plainClick = (e.getClick() == ClickType.LEFT || e.getClick() == ClickType.RIGHT)
                && e.getCursor().isEmpty();
        if (g.getConfig().getBoolean("crafted") || !plainClick) {
            e.setCancelled(true);
            e.getWhoClicked().sendMessage("Take it with a plain click and an empty cursor. Only one can exist.");
            return;
        }
        g.getConfig().set("crafted", true);
        g.saveConfig();
        Bukkit.getScheduler().runTask(g, () -> Bukkit.removeRecipe(g.key));
        if (g.getConfig().getBoolean("announce")) {
            Bukkit.broadcastMessage(ChatColor.GOLD + e.getWhoClicked().getName() + " has forged the Gilded Chains!");
            Bukkit.getOnlinePlayers().forEach(p -> g.sound(p.getLocation(), "crafted"));
        }
    }

    @EventHandler public void crafter(CrafterCraftEvent e) {
        if (g.isChains(e.getResult())) e.setCancelled(true);
    }

    // ---- indestructible ----
    @EventHandler public void drop(PlayerDropItemEvent e) {
        dropTick.put(e.getPlayer().getUniqueId(), Bukkit.getCurrentTick());
        if (g.isChains(e.getItemDrop().getItemStack())) e.getItemDrop().setThrower(e.getPlayer().getUniqueId());
    }

    @EventHandler public void spawn(ItemSpawnEvent e) {
        Item i = e.getEntity();
        if (!g.isChains(i.getItemStack())) return;
        i.setInvulnerable(true);
        i.setUnlimitedLifetime(true);
    }

    @EventHandler public void pickup(EntityPickupItemEvent e) {
        if (!g.isChains(e.getItem().getItemStack())) return;
        if (!(e.getEntity() instanceof Player p)) e.setCancelled(true);
        else e.getItem().setThrower(p.getUniqueId());
    }

    @EventHandler public void fell(EntityRemoveEvent e) {
        if (e.getCause() != EntityRemoveEvent.Cause.OUT_OF_WORLD || !(e.getEntity() instanceof Item i)
                || !g.isChains(i.getItemStack()) || i.getThrower() == null) return;
        owed.add(i.getThrower());
        save();
        Player p = Bukkit.getPlayer(i.getThrower());
        if (p != null) Bukkit.getScheduler().runTaskLater(g, () -> repay(p), 20);
    }


    @EventHandler public void join(PlayerJoinEvent e) { repay(e.getPlayer()); }

    @EventHandler public void respawn(PlayerRespawnEvent e) {
        Bukkit.getScheduler().runTaskLater(g, () -> repay(e.getPlayer()), 1);
    }

    private void repay(Player p) {
        if (p.isDead() || !owed.contains(p.getUniqueId()) || !p.getInventory().addItem(g.item()).isEmpty()) return;
        owed.remove(p.getUniqueId());
        save();
    }

    private void save() {
        g.getConfig().set("owed", owed.stream().map(UUID::toString).toList());
        g.saveConfig();
    }

    // a player falling into the void while carrying it keeps it
    @EventHandler public void voidDeath(EntityDeathEvent e) {
        if (!(e.getEntity() instanceof Player p) || p.getLocation().getY() >= p.getWorld().getMinHeight()) return;
        if (e.getDrops().removeIf(g::isChains)) { owed.add(p.getUniqueId()); save(); }
    }
}
