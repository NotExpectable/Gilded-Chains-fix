package gilded;

import java.util.*;
import java.util.function.IntPredicate;
import org.bukkit.*;
import org.bukkit.block.BlockFace;
import org.bukkit.block.TileState;
import org.bukkit.entity.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.command.*;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

public final class GildedChains extends JavaPlugin {
    NamespacedKey key;
    final Map<UUID, Integer> charges = new HashMap<>();
    final Map<UUID, Long> anchorReady = new HashMap<>(), parryReady = new HashMap<>(),
            parrying = new HashMap<>(), noBurst = new HashMap<>();
    private final Set<UUID> recharging = new HashSet<>(), slamming = new HashSet<>();
    final Set<UUID> fallSafe = new HashSet<>();
    private final Map<UUID, Long> followUp = new HashMap<>();
    private final Set<Chain> live = new HashSet<>();

    @Override public void onEnable() {
        saveDefaultConfig();
        key = new NamespacedKey(this, "chains");
        if (!getConfig().getBoolean("crafted")) addRecipe();
        getServer().getPluginManager().registerEvents(new Events(this), this);
        every(t -> {
            if (t % 2 == 0)
                for (Player p : Bukkit.getOnlinePlayers())
                    if (isChains(p.getInventory().getItemInMainHand()) && p.getGameMode() != GameMode.SPECTATOR
                            && !p.isInvisible()) aura(p, t);
            return true;
        });
    }

    @Override public void onDisable() { live.forEach(Chain::remove); }

    ItemStack item() {
        ItemStack i = new ItemStack(Material.PRISMARINE_SHARD);
        i.editMeta(m -> {
            m.setDisplayName(ChatColor.GOLD + "Gilded Chains");
            m.setItemModel(new NamespacedKey("gilded", "chains"));
            m.setMaxStackSize(1);
            m.setUnbreakable(true);
            m.getPersistentDataContainer().set(key, org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
        });
        return i;
    }

    boolean isChains(ItemStack i) {
        return i != null && i.hasItemMeta() && i.getItemMeta().getPersistentDataContainer().has(key);
    }

    private void addRecipe() {
        ShapedRecipe r = new ShapedRecipe(key, item());
        r.shape(" CG", "CAC", "BC ");
        r.setIngredient('C', Material.IRON_CHAIN);
        r.setIngredient('G', Material.GOLD_BLOCK);
        r.setIngredient('A', Material.GOLDEN_APPLE);
        r.setIngredient('B', Material.BREEZE_ROD);
        Bukkit.addRecipe(r);
    }

    @Override public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (!(s instanceof Player p) || a.length != 1 || !a[0].equalsIgnoreCase("restore")) return false;
        p.getInventory().addItem(item()).values().forEach(i -> p.getWorld().dropItem(p.getLocation(), i));
        getConfig().set("crafted", true);
        saveConfig();
        Bukkit.removeRecipe(key);
        p.sendMessage("Restored. Make sure the old copy is gone.");
        return true;
    }

    // ---- helpers ----
    void every(IntPredicate step) {
        new BukkitRunnable() {
            int t;
            @Override public void run() { if (!step.test(t++)) cancel(); }
        }.runTaskTimer(this, 0, 1);
    }

    void sound(Location l, String name) {
        for (String s : getConfig().getStringList("sounds." + name)) {
            String[] p = s.split(" ");
            l.getWorld().playSound(l, p[0], Float.parseFloat(p[1]), Float.parseFloat(p[2]));
        }
    }

    private static boolean alive(Entity e) {
        return e.isValid() && !e.isDead() && (!(e instanceof Player p) || p.isOnline());
    }

    boolean dealing;

    private void hurt(LivingEntity target, Player by, double amount) {
        target.setNoDamageTicks(0);
        // starvation damage skips armor, enchantments and resistance
        dealing = true;
        try {
            target.damage(amount, DamageSource.builder(DamageType.STARVE)
                    .withCausingEntity(by).withDirectEntity(by).build());
        } finally { dealing = false; }
    }

    private Chain chain(String model, float thick) {
        Chain c = new Chain(model, thick);
        live.add(c);
        return c;
    }

    private void drop(Chain c) { c.remove(); live.remove(c); }

    private static Location hand(Player p) { return p.getEyeLocation().add(0, -0.4, 0); }

    private static Location mid(Entity e) { return e.getLocation().add(0, e.getHeight() / 2, 0); }

    private boolean useCharge(Player p) {
        UUID id = p.getUniqueId();
        int max = getConfig().getInt("charges");
        int have = charges.getOrDefault(id, max);
        if (have <= 0) { p.sendActionBar(net.kyori.adventure.text.Component.text("No charges")); return false; }
        charges.put(id, have - 1);
        p.sendActionBar(net.kyori.adventure.text.Component.text("Charges: " + (have - 1)));
        if (recharging.add(id)) {
            int wait = getConfig().getInt("recharge-seconds") * 20;
            int[] timer = {0};
            every(t -> {
                if (++timer[0] >= wait) { refund(id); timer[0] = 0; }
                if (charges.getOrDefault(id, max) < max) return true;
                recharging.remove(id);
                return false;
            });
        }
        return true;
    }

    private void refund(UUID id) {
        int max = getConfig().getInt("charges");
        charges.put(id, Math.min(max, charges.getOrDefault(id, max) + 1));
    }

    private boolean ready(Map<UUID, Long> map, Player p, String name) {
        long now = System.currentTimeMillis(), until = map.getOrDefault(p.getUniqueId(), 0L);
        if (now >= until) return true;
        p.sendActionBar(net.kyori.adventure.text.Component.text(name + ": " + ((until - now) / 1000 + 1) + "s"));
        return false;
    }

    // ---- flying chain ----
    interface Hit { void on(RayTraceResult r, Chain c); }

    /** pierce: keep going through living things, hitting each once */
    private void shoot(Player p, String model, float thick, boolean pierce, Hit hit) {
        Chain c = chain(model, thick);
        Location tip = p.getEyeLocation();
        Vector dir = tip.getDirection();
        double speed = getConfig().getDouble("chain-speed"), range = getConfig().getDouble("range");
        Set<Entity> seen = new HashSet<>();
        every(t -> {
            if (!alive(p) || p.getWorld() != tip.getWorld() || t * speed >= range) { drop(c); return false; }
            RayTraceResult r = tip.getWorld().rayTrace(tip, dir, speed, FluidCollisionMode.NEVER, true,
                    0.3 * thick, e -> e != p && e instanceof LivingEntity && !(e instanceof ArmorStand)
                            && !seen.contains(e)
                            && !(e instanceof Player o && o.getGameMode() == GameMode.SPECTATOR));
            if (r == null) {
                tip.add(dir.clone().multiply(speed));
                c.draw(hand(p), tip);
                return true;
            }
            Location at = r.getHitPosition().toLocation(tip.getWorld());
            c.draw(hand(p), at);
            hit.on(r, c);
            if (pierce && r.getHitEntity() != null) { seen.add(r.getHitEntity()); return true; }
            return false;
        });
    }

    /** Adds speed toward the goal each tick and never brakes. */
    private void reel(LivingEntity who, java.util.function.Supplier<Location> goal, double stop, Chain c) {
        double accel = getConfig().getDouble("pull.acceleration"), top = getConfig().getDouble("pull.top-speed");
        every(t -> {
            Location g = goal.get();
            if (!alive(who) || g.getWorld() != who.getWorld() || t > 100) { drop(c); return false; }
            Vector to = g.toVector().subtract(mid(who).toVector());
            if (to.length() <= stop) { drop(c); return false; }
            Vector dir = to.normalize(), v = who.getVelocity();
            double along = v.dot(dir);
            if (along < top) v.add(dir.clone().multiply(Math.min(accel, top - along)));
            v.setY(v.getY() + 0.04); // offsets part of gravity
            if (who.isOnGround() && g.getY() > who.getLocation().getY() - 0.5) v.setY(Math.max(v.getY(), 0.55));
            who.setVelocity(v);
            c.draw(mid(who), g);
            int gap = Math.max(2, 7 - t / 4);
            if (t % gap == 0) who.getWorld().playSound(who.getLocation(), "block.chain.step", 0.7f,
                    Math.min(1.5f, 0.9f + t * 0.03f));
            return true;
        });
    }

    private void goldenHit(Player p, RayTraceResult r, Chain c) {
        Location at = r.getHitPosition().toLocation(p.getWorld());
        sound(at, "hit");
        impact(p, at);
        if (r.getHitEntity() instanceof LivingEntity target) {
            hurt(target, p, getConfig().getDouble("damage.golden"));
            if (target instanceof Player) reel(target, () -> mid(p), 2, c);
            else { refund(p.getUniqueId()); drop(c); }
        } else {
            if (r.getHitBlockFace() == BlockFace.UP) armSlam(p);
            reel(p, () -> at, 1.5, c);
        }
    }

    // ---- abilities ----
    void golden(Player p) {
        if (!useCharge(p)) return;
        sound(p.getLocation(), "shot");
        shoot(p, "link", 1f, false, (r, c) -> goldenHit(p, r, c));
    }

    private void armSlam(Player p) {
        if (!slamming.add(p.getUniqueId())) return;
        double[] peak = {p.getLocation().getY()};
        Location[] last = {p.getLocation()};
        Vector[] heading = {new Vector()};
        every(t -> {
            Location l = p.getLocation();
            if (!alive(p) || l.getWorld() != last[0].getWorld() || t > 200) { slamming.remove(p.getUniqueId()); return false; }
            Vector move = l.toVector().subtract(last[0].toVector()).setY(0);
            if (move.lengthSquared() > 0.01) heading[0] = move.normalize();
            last[0] = l;
            peak[0] = Math.max(peak[0], l.getY());
            if (t < 5 || !p.isOnGround()) return true;
            slamming.remove(p.getUniqueId());
            if (p.isSneaking() && peak[0] - l.getY() >= getConfig().getDouble("slam.min-fall")) slam(p, heading[0], peak[0] - l.getY());
            return false;
        });
    }

    private void slam(Player p, Vector heading, double fall) {
        Location l = p.getLocation();
        sound(l, "slam");
        double radius = getConfig().getDouble("slam.radius");
        for (double a = 0; a < Math.PI * 2; a += Math.PI / 16)
            l.getWorld().spawnParticle(Particle.CLOUD, l, 0, Math.cos(a), 0.05, Math.sin(a), 0.35);
        dust(l, 30, radius / 2);
        star(l.clone().add(0, 0.2, 0), new Vector(1, 0, 0), new Vector(0, 0, 1), radius);
        boolean hitAny = false;
        for (LivingEntity e : l.getNearbyLivingEntities(radius)) {
            if (e == p || e instanceof ArmorStand) continue;
            if (e instanceof Player o) {
                noBurst.put(o.getUniqueId(), System.currentTimeMillis() + 20000);
                if (o.isBlocking()) o.setCooldown(Material.SHIELD, 400);
            }
            hurt(e, p, getConfig().getDouble("damage.slam"));
            hitAny = true;
        }
        if (hitAny) refund(p.getUniqueId());
        launch(p, heading, fall);
    }

    /** Farther and higher the further you fell. Standing still sends you straight up. */
    private void launch(Player p, Vector heading, double fall) {
        double up = Math.min(2.2, 1.2 + fall * 0.05);
        double distance = Math.min(getConfig().getDouble("launch.max-distance"),
                getConfig().getDouble("launch.min-distance") + (fall - 3) * 1.5);
        int air = 0;
        for (double y = 0, v = up; y >= 0 && air < 200; air++) { y += v; v = (v - 0.08) * 0.98; }
        Vector side = heading.clone().multiply(distance / air);
        int flight = air;
        fallSafe.add(p.getUniqueId());
        p.setVelocity(side.clone().setY(up));
        every(t -> {
            if (!alive(p) || t > 400 || (t > 5 && p.isOnGround())) {
                // wait a moment so the landing damage event can use the protection
                Bukkit.getScheduler().runTaskLater(this, () -> fallSafe.remove(p.getUniqueId()), 5);
                return false;
            }
            if (t > 0 && t < flight && side.lengthSquared() > 0)
                p.setVelocity(side.clone().setY(p.getVelocity().getY()));
            dust(p.getLocation(), 4, 0.2);
            return true;
        });
    }

    void anchor(Player p) {
        Long until = followUp.remove(p.getUniqueId());
        if (until != null && until > System.currentTimeMillis()) { bigAnchor(p); return; }
        if (!ready(anchorReady, p, "Sky Anchor") || !useCharge(p)) return;
        anchorReady.put(p.getUniqueId(), System.currentTimeMillis() + getConfig().getInt("cooldowns.anchor") * 1000L);
        if (p.isSneaking()) { bigAnchor(p); return; }
        sound(p.getLocation(), "shot");
        shoot(p, "link", 1f, false, (r, c) -> {
            if (r.getHitEntity() instanceof LivingEntity target) { drop(c); lift(p, target); }
            else goldenHit(p, r, c);
        });
    }

    private void bigAnchor(Player p) {
        sound(p.getLocation(), "big-shot");
        shoot(p, "link", 3f, true, (r, c) -> {
            Location at = r.getHitPosition().toLocation(p.getWorld());
            impact(p, at);
            if (r.getHitEntity() instanceof LivingEntity target) {
                sound(at, "hit");
                hurt(target, p, getConfig().getDouble("damage.big-anchor"));
            } else {
                sound(at, "anchor-stick");
                every(t -> {
                    if (t < 60 && alive(p) && p.getWorld() == at.getWorld()) { c.draw(hand(p), at); return true; }
                    drop(c);
                    return false;
                });
            }
        });
    }

    private void lift(Player p, LivingEntity target) {
        hurt(target, p, getConfig().getDouble("damage.anchor"));
        sound(target.getLocation(), "anchor");
        Location at = mid(target);
        at.getWorld().spawnParticle(Particle.EXPLOSION, at, 3, 0.5, 0.5, 0.5, 0); // looks only
        at.getWorld().spawnParticle(Particle.END_ROD, at, 60, 0.1, 0.1, 0.1, 0.35);
        at.getWorld().playSound(at, "entity.generic.explode", 0.6f, 1.4f);
        impact(p, at);
        followUp.put(p.getUniqueId(), System.currentTimeMillis() + 6500);
        p.sendActionBar(net.kyori.adventure.text.Component.text("Left click again: great anchor"));
        target.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 130, 4));
        target.addPotionEffect(new PotionEffect(PotionEffectType.WEAKNESS, 130, 1));
        Location base = target.getLocation();
        Chain c = chain("link", 0.7f);
        every(t -> {
            if (!alive(target) || target.getWorld() != base.getWorld() || t >= 130) { drop(c); return false; }
            Location hang = base.clone().add(0, 5 * Math.min(1, t / 90.0), 0);
            Location sigil = hang.clone().add(0, 5, 0);
            Vector pull = hang.toVector().subtract(target.getLocation().toVector()).multiply(0.08);
            target.setVelocity(target.getVelocity().multiply(0.8).add(pull).add(new Vector(0, 0.07, 0)));
            target.setFallDistance(0);
            Location top = target.getLocation().add(0, target.getHeight(), 0);
            c.draw(sigil, top);
            double a = t * 0.3;
            for (double side : new double[] {0, Math.PI}) {
                hang.getWorld().spawnParticle(Particle.END_ROD,
                        target.getLocation().add(Math.cos(a + side), 1, Math.sin(a + side)), 1, 0, 0, 0, 0);
                white(sigil.clone().add(Math.cos(a * 0.5 + side) * 1.4, 0, Math.sin(a * 0.5 + side) * 1.4));
            }
            if (t % 4 == 0) {
                dust(sigil, 14, 0.9);
                hang.getWorld().spawnParticle(Particle.END_ROD, base, 2, 0.6, 0.1, 0.6, 0.06);
            }
            if (t % 30 == 0) star(sigil, new Vector(1, 0, 0), new Vector(0, 0, 1), 1.4);
            if (t % 20 == 10) sound(target.getLocation(), "hang");
            if (t > 0 && t % 40 == 0) hurt(target, p, getConfig().getDouble("damage.anchor-tick"));
            return true;
        });
    }

    void parry(Player p) {
        if (!ready(parryReady, p, "Gilded Parry")) return;
        long now = System.currentTimeMillis();
        parryReady.put(p.getUniqueId(), now + getConfig().getInt("cooldowns.parry") * 1000L);
        parrying.put(p.getUniqueId(), now + 3000);
        sound(p.getLocation(), "parry-start");
        Location start = p.getEyeLocation().add(0, -0.3, 0);
        Vector dir = start.getDirection();
        Chain c = chain("link_pale", 1f);
        double speed = 1.295 * 0.8 / 20; // 20% slower than crouch walking
        every(t -> {
            if (!alive(p) || p.getWorld() != start.getWorld() || t >= 60) { drop(c); return false; }
            Location tip = start.clone().add(dir.clone().multiply(0.8 + speed * t));
            c.draw(hand(p), tip);
            halo(start.clone().add(dir.clone().multiply(0.8 + speed * 0.7 * t)), dir);
            for (LivingEntity e : tip.getNearbyLivingEntities(0.6)) {
                if (e == p || e instanceof ArmorStand) continue;
                sound(tip, "hit");
                debuff(e);
                double stop = Math.max(1.5, e.getLocation().distance(p.getLocation()) - 5);
                reel(e, () -> mid(p), stop, c);
                return false;
            }
            if (!tip.getBlock().isPassable()) { drop(c); return false; }
            return true;
        });
    }

    private void debuff(LivingEntity e) {
        e.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 300, 4));
        Map<Attribute, Double> mods = Map.of(Attribute.GRAVITY, 0.04,
                Attribute.FALL_DAMAGE_MULTIPLIER, 0.5, Attribute.KNOCKBACK_RESISTANCE, 0.4);
        mods.forEach((attr, amount) -> {
            AttributeInstance in = e.getAttribute(attr);
            if (in == null) return;
            NamespacedKey k = new NamespacedKey(this, "parry_" + attr.getKey().getKey());
            in.removeModifier(k);
            AttributeModifier m = new AttributeModifier(k, amount, AttributeModifier.Operation.ADD_NUMBER,
                    EquipmentSlotGroup.ANY);
            in.addTransientModifier(m);
            Bukkit.getScheduler().runTaskLater(this, () -> in.removeModifier(k), 300);
        });
    }

    /** Called when a hit is blocked during the window. */
    void parried(Player p, LivingEntity attacker) {
        parrying.remove(p.getUniqueId());
        sound(p.getLocation(), "parry");
        impact(p, mid(attacker));
        p.getWorld().spawnParticle(Particle.END_ROD, mid(p), 30, 0.2, 0.2, 0.2, 0.2);
        p.setHealth(Math.min(p.getAttribute(Attribute.MAX_HEALTH).getValue(), p.getHealth() + 2));
        EntityEquipment eq = p.getEquipment();
        for (EquipmentSlot s : new EquipmentSlot[] {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS,
                EquipmentSlot.FEET, EquipmentSlot.HAND, EquipmentSlot.OFF_HAND})
            wear(eq, s, -0.05);
        if (attacker.getEquipment() != null) wear(attacker.getEquipment(), EquipmentSlot.HAND, 0.07);
        uncover(p);
        uncover(attacker);
    }

    private void wear(EntityEquipment eq, EquipmentSlot slot, double fraction) {
        ItemStack i = eq.getItem(slot);
        if (i.isEmpty() || !(i.getItemMeta() instanceof Damageable m)) return;
        int max = m.hasMaxDamage() ? m.getMaxDamage() : i.getType().getMaxDurability();
        if (max <= 0 || m.isUnbreakable()) return;
        int change = (int) Math.ceil(max * Math.abs(fraction)) * (fraction < 0 ? -1 : 1);
        m.setDamage(Math.max(0, Math.min(max - 1, m.getDamage() + change)));
        i.setItemMeta(m);
        eq.setItem(slot, i);
    }

    private void uncover(LivingEntity e) {
        for (int x = -1; x <= 1; x++)
            for (int y = 0; y <= 2; y++)
                for (int z = -1; z <= 1; z++) {
                    var b = e.getLocation().getBlock().getRelative(x, y, z);
                    if (!b.isEmpty() && !b.isLiquid() && b.getType().getHardness() >= 0
                            && !(b.getState() instanceof TileState)) b.breakNaturally();
                }
    }

    private void dust(Location l, int count, double spread) {
        l.getWorld().spawnParticle(Particle.DUST, l, count, spread, 0.1, spread,
                new Particle.DustOptions(Color.fromRGB(255, 208, 70), 1.2f));
    }

    /** A star facing the player. */
    private void impact(Player viewer, Location at) {
        Vector look = viewer.getEyeLocation().getDirection();
        Vector a = look.clone().crossProduct(new Vector(0, 1, 0));
        if (a.lengthSquared() < 0.01) a = new Vector(1, 0, 0);
        a.normalize();
        star(at, a, a.clone().crossProduct(look).normalize(), 1.3);
    }

    private void star(Location c, Vector a, Vector b, double radius) {
        Location[] tips = new Location[5];
        for (int i = 0; i < 5; i++) {
            double ang = Math.PI / 2 + i * Math.PI * 2 / 5;
            tips[i] = c.clone().add(a.clone().multiply(Math.cos(ang) * radius))
                    .add(b.clone().multiply(Math.sin(ang) * radius));
        }
        for (int i = 0; i < 5; i++) {
            Vector line = tips[(i + 2) % 5].toVector().subtract(tips[i].toVector());
            for (double s = 0; s < 1; s += 0.08) dust(tips[i].clone().add(line.clone().multiply(s)), 1, 0);
        }
    }

    private void white(Location l) {
        l.getWorld().spawnParticle(Particle.DUST, l, 1, 0, 0, 0,
                new Particle.DustOptions(Color.WHITE, 0.8f));
    }

    /** White twin-strand halo overhead and a golden swirl behind the holder. */
    private void aura(Player p, int t) {
        Location head = p.getLocation().add(0, p.getHeight() + 0.45, 0);
        double wave = Math.sin(t * 0.08) * 0.18;
        for (int k = 0; k < 4; k++) {
            double a = t * 0.15 + k * 0.12;
            white(head.clone().add(Math.cos(a) * 0.45, wave, Math.sin(a) * 0.45));
            white(head.clone().add(-Math.cos(a) * 0.45, -wave, -Math.sin(a) * 0.45));
        }
        double yaw = Math.toRadians(p.getLocation().getYaw());
        Vector forward = new Vector(-Math.sin(yaw), 0, Math.cos(yaw));
        Vector right = new Vector(Math.cos(yaw), 0, Math.sin(yaw));
        Location back = p.getLocation().add(0, p.getHeight() * 0.65, 0).subtract(forward.multiply(0.55));
        for (int arm = 0; arm < 4; arm++)
            for (double r = 0.2; r <= 1.15; r += 0.14) {
                double a = t * 0.12 + arm * Math.PI / 2 + r * 2.5;
                Location at = back.clone().add(right.clone().multiply(Math.cos(a) * r)).add(0, Math.sin(a) * r, 0);
                p.getWorld().spawnParticle(Particle.DUST, at, 1, 0, 0, 0,
                        new Particle.DustOptions(Color.fromRGB(255, 196, 40), 0.6f));
            }
    }

    private void halo(Location c, Vector dir) {
        Vector a = dir.clone().crossProduct(new Vector(0, 1, 0));
        if (a.lengthSquared() < 0.01) a = new Vector(1, 0, 0);
        a.normalize();
        Vector b = dir.clone().crossProduct(a).normalize();
        for (double r = 0; r < Math.PI * 2; r += Math.PI / 8)
            dust(c.clone().add(a.clone().multiply(Math.cos(r) * 0.5)).add(b.clone().multiply(Math.sin(r) * 0.5)), 1, 0);
    }
}
