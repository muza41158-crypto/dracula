package com.infernus;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerAnimationType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.NamespacedKey;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * INFERNUS - a fire sword for Paper 26.4
 *
 * F key       -> fireball (48s cooldown), air-launch + landing blast
 * Passive 1   -> infinite Fire Resistance while held
 * Passive 2   -> every 3 critical hits, the next hit on a player ignites them for 3s
 * Fire-resistant targets still take Infernus damage (burn damage is applied manually)
 */
public final class InfernusPlugin extends JavaPlugin implements Listener, CommandExecutor {

    // ------------------------------------------------------------------ tuning
    private static final long   COOLDOWN_MS        = 48_000L;
    private static final double FIREBALL_DAMAGE    = 6.0;   // 3 hearts
    private static final double LANDING_DAMAGE     = 1.6;   // 0.8 hearts
    private static final double FIREBALL_RANGE     = 36.0;  // blocks
    private static final double STEP               = 0.7;   // blocks per sub-step
    private static final int    SUBSTEPS           = 2;     // sub-steps per tick (=1.4 b/tick)
    private static final double CARVE_RADIUS       = 1.9;   // block destruction radius along path
    private static final double IMPACT_RADIUS      = 3.2;   // crater at the end of the path
    private static final double HIT_RADIUS         = 2.2;
    private static final double START_OFFSET       = 3.0;   // fireball spawns this far in front of eyes
    private static final double KB3_HORIZONTAL     = 1.6;   // "Knockback III"
    private static final double KB3_VERTICAL       = 0.5;
    private static final double LANDING_RADIUS     = 5.0;
    private static final int    CRITS_FOR_IGNITE   = 3;
    private static final int    IGNITE_TICKS       = 60;    // 3 seconds

    private static final boolean BREAK_BLOCKS        = true;  // fireball + landing destroy blocks
    private static final boolean FIRE_TRAIL          = true;  // occasionally leaves real fire blocks
    private static final boolean RESPECT_PROTECTION  = true;  // fire a BlockBreakEvent first (WorldGuard etc.)

    // ------------------------------------------------------------------ state
    private NamespacedKey itemKey;
    private final Random rng = new Random();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Map<UUID, Long> selfShield = new HashMap<>();  // fire/blast immunity for shooter
    private final Map<UUID, Long> fallShield = new HashMap<>();  // no fall damage while landing is armed
    private final Map<UUID, Integer> critCounts = new HashMap<>();
    private final Set<UUID> charged = new HashSet<>();

    // ------------------------------------------------------------------ lifecycle
    @Override
    public void onEnable() {
        itemKey = new NamespacedKey(this, "infernus");
        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("infernus") != null) getCommand("infernus").setExecutor(this);

        // Passive 1: infinite fire resistance while holding the sword
        new BukkitRunnable() {
            @Override public void run() {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (holds(p)) {
                        PotionEffect cur = p.getPotionEffect(PotionEffectType.FIRE_RESISTANCE);
                        if (cur == null || cur.getDuration() < 60) {
                            p.addPotionEffect(new PotionEffect(PotionEffectType.FIRE_RESISTANCE, 60, 0, true, false, false));
                        }
                        if (p.getFireTicks() > 0) p.setFireTicks(0);
                    }
                }
            }
        }.runTaskTimer(this, 0L, 10L);
    }

    // ------------------------------------------------------------------ item
    public ItemStack createSword() {
        ItemStack item = new ItemStack(Material.NETHERITE_SWORD);
        ItemMeta meta = item.getItemMeta();

        String name = "INFERNUS";
        Component title = Component.empty();
        for (int i = 0; i < name.length(); i++) {
            float t = i / (float) (name.length() - 1);
            TextColor c = TextColor.lerp(t, TextColor.color(0xFF1100), TextColor.color(0xFF9900));
            title = title.append(Component.text(String.valueOf(name.charAt(i)), c, TextDecoration.BOLD));
        }
        meta.displayName(title.decoration(TextDecoration.ITALIC, false));

        meta.lore(List.of(
                Component.text("Forged in the heart of a dying volcano.", NamedTextColor.DARK_RED).decoration(TextDecoration.ITALIC, true),
                Component.empty(),
                Component.text("\uD83D\uDD25 Press F: Inferno Fireball", NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false),
                Component.text("   Cooldown: 48s", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("\uD83D\uDD25 Passive: Infinite Fire Resistance", NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false),
                Component.text("\uD83D\uDD25 Passive: Every 3 crits, the next hit ignites", NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false)
        ));
        meta.setUnbreakable(true);
        meta.addItemFlags(ItemFlag.HIDE_UNBREAKABLE);
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(itemKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isInfernus(ItemStack item) {
        return item != null && item.getType() != Material.AIR && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(itemKey, PersistentDataType.BYTE);
    }

    private boolean holds(Player p) {
        return isInfernus(p.getInventory().getItemInMainHand());
    }

    // ------------------------------------------------------------------ command
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length >= 1 && args[0].equalsIgnoreCase("give")) {
            if (!sender.hasPermission("infernus.give")) {
                sender.sendMessage(Component.text("You don't have permission.", NamedTextColor.RED));
                return true;
            }
            Player target = null;
            if (args.length >= 2) target = Bukkit.getPlayer(args[1]);
            else if (sender instanceof Player pl) target = pl;
            if (target == null) {
                sender.sendMessage(Component.text("Specify an online player: /infernus give <player>", NamedTextColor.RED));
                return true;
            }
            final Player receiver = target;
            Map<Integer, ItemStack> left = receiver.getInventory().addItem(createSword());
            left.values().forEach(i -> receiver.getWorld().dropItemNaturally(receiver.getLocation(), i));
            receiver.playSound(receiver.getLocation(), Sound.ITEM_FIRECHARGE_USE, 1f, 0.6f);
            sender.sendMessage(Component.text("Gave INFERNUS to " + receiver.getName(), NamedTextColor.GOLD));
            return true;
        }
        sender.sendMessage(Component.text("Usage: /infernus give [player]", NamedTextColor.RED));
        return true;
    }

    // ================================================================== ACTIVE ABILITY (F key)
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent e) {
        if (isInfernus(e.getOffHandItem()) || isInfernus(e.getMainHandItem())) {
            e.setCancelled(true);
            useAbility(e.getPlayer());
        }
    }

    private void useAbility(Player p) {
        long now = System.currentTimeMillis();
        Long ready = cooldowns.get(p.getUniqueId());
        if (ready != null && ready > now) {
            long secs = (ready - now + 999) / 1000;
            p.sendActionBar(Component.text("INFERNUS is recharging: " + secs + "s", NamedTextColor.RED));
            p.playSound(p.getLocation(), Sound.BLOCK_FIRE_EXTINGUISH, 0.6f, 1.2f);
            return;
        }
        long readyAt = now + COOLDOWN_MS;
        cooldowns.put(p.getUniqueId(), readyAt);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            Long cur = cooldowns.get(p.getUniqueId());
            if (p.isOnline() && cur != null && cur == readyAt) {
                p.sendActionBar(Component.text("INFERNUS is ready", NamedTextColor.GOLD));
                p.playSound(p.getLocation(), Sound.BLOCK_LAVA_POP, 1f, 1.4f);
            }
        }, COOLDOWN_MS / 50L);

        boolean airborne = isAirborne(p);
        shootFireball(p);
        if (airborne) launchAndArmLanding(p);
    }

    private boolean isAirborne(Player p) {
        if (!p.isOnGround() || p.getFallDistance() > 0.5f) return true;
        // standing on an edge / over a gap: nothing solid under the feet
        Block below = p.getLocation().subtract(0, 0.3, 0).getBlock();
        return below.isPassable();
    }

    // ------------------------------------------------------------------ fireball
    private void shootFireball(Player p) {
        World w = p.getWorld();
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection().normalize();
        Location start = eye.clone().add(dir.clone().multiply(START_OFFSET));
        selfShield.put(p.getUniqueId(), System.currentTimeMillis() + 8000L);

        w.playSound(eye, Sound.ENTITY_GHAST_SHOOT, 1.6f, 0.55f);
        w.playSound(eye, Sound.ENTITY_BLAZE_SHOOT, 1.4f, 0.5f);
        w.playSound(eye, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, 0.7f, 1.6f);
        w.playSound(eye, Sound.ITEM_FIRECHARGE_USE, 1.2f, 0.4f);

        // muzzle flash (kept away from the shooter's face)
        fx(start, Particle.FLAME, 80, 0.4, 0.4, 0.4, 0.25, p, 3.2);
        fx(start, Particle.LARGE_SMOKE, 20, 0.4, 0.4, 0.4, 0.1, p, 3.2);

        Set<UUID> hit = new HashSet<>();
        new BukkitRunnable() {
            final Location pos = start.clone();
            double travelled = 0;
            int tick = 0;

            @Override public void run() {
                tick++;
                if (!p.isOnline()) { cancel(); return; }
                if (p.getFireTicks() > 0) p.setFireTicks(0);   // shooter never burns

                for (int s = 0; s < SUBSTEPS; s++) {
                    pos.add(dir.clone().multiply(STEP));
                    travelled += STEP;

                    if (pos.getY() < w.getMinHeight() || pos.getY() > w.getMaxHeight()) { impact(p, pos); cancel(); return; }
                    Block b = pos.getBlock();
                    if (!b.getType().isAir() && b.getType().getHardness() < 0f) { impact(p, pos); cancel(); return; }

                    if (BREAK_BLOCKS) carve(p, pos, CARVE_RADIUS);
                    hitEntities(p, pos, dir, hit);

                    if (travelled >= FIREBALL_RANGE) { impact(p, pos); cancel(); return; }
                }
                headFx(p, pos, dir, tick);
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    private void headFx(Player shooter, Location h, Vector dir, int tick) {
        World w = h.getWorld();
        // hot core + embers
        fx(h, Particle.FLAME, 26, 0.45, 0.45, 0.45, 0.03, shooter, 3.0);
        fx(h, Particle.LAVA, 4, 0.5, 0.5, 0.5, 0, shooter, 3.0);
        fx(h, Particle.LARGE_SMOKE, 5, 0.5, 0.5, 0.5, 0.02, shooter, 3.0);
        fx(h, Particle.SOUL_FIRE_FLAME, 4, 0.3, 0.3, 0.3, 0.02, shooter, 3.0);
        fx(h, Particle.DUST_COLOR_TRANSITION, 14, 0.55, 0.55, 0.55, 0,
                new Particle.DustTransition(Color.fromRGB(255, 120, 0), Color.fromRGB(60, 0, 0), 2.6f), shooter, 3.0);

        // rotating spherical shell
        int pts = 16;
        for (int i = 0; i < pts; i++) {
            double y = 1 - 2 * (i + 0.5) / pts;
            double rr = Math.sqrt(1 - y * y);
            double phi = i * 2.399963 + tick * 0.35;
            Vector o = new Vector(Math.cos(phi) * rr, y, Math.sin(phi) * rr).multiply(0.95);
            fx(h.clone().add(o), Particle.FLAME, 1, 0, 0, 0, 0.01, shooter, 3.0);
        }

        // double helix tail
        Vector ref = Math.abs(dir.getY()) > 0.98 ? new Vector(1, 0, 0) : new Vector(0, 1, 0);
        Vector right = dir.clone().crossProduct(ref).normalize();
        Vector up = right.clone().crossProduct(dir).normalize();
        for (int k = 0; k < 7; k++) {
            Location back = h.clone().subtract(dir.clone().multiply(k * 0.55));
            double ang = tick * 0.6 + k * 0.9;
            double rad = 0.9 + k * 0.05;
            Vector o1 = right.clone().multiply(Math.cos(ang) * rad).add(up.clone().multiply(Math.sin(ang) * rad));
            Vector o2 = o1.clone().multiply(-1);
            fx(back.clone().add(o1), Particle.FLAME, 2, 0.04, 0.04, 0.04, 0.01, shooter, 3.0);
            fx(back.clone().add(o2), Particle.LAVA, 1, 0, 0, 0, 0, shooter, 3.0);
        }
        // sparks falling out of the trail
        fx(h.clone().subtract(dir.clone().multiply(1.5)), Particle.DRIPPING_LAVA, 3, 0.6, 0.6, 0.6, 0, shooter, 3.0);

        if (tick % 3 == 0) w.playSound(h, Sound.BLOCK_FIRE_AMBIENT, 1.6f, 0.6f);
        if (tick % 6 == 0) w.playSound(h, Sound.ENTITY_BLAZE_BURN, 1.0f, 0.5f);
    }

    private void hitEntities(Player shooter, Location pos, Vector dir, Set<UUID> hit) {
        World w = pos.getWorld();
        for (Entity e : w.getNearbyEntities(pos, HIT_RADIUS, HIT_RADIUS, HIT_RADIUS)) {
            if (!(e instanceof LivingEntity le) || e instanceof ArmorStand) continue;
            if (e.equals(shooter) || hit.contains(e.getUniqueId())) continue;       // shooter is immune
            if (le instanceof Player pl && pl.getGameMode() == GameMode.SPECTATOR) continue;
            if (le.getLocation().add(0, le.getHeight() / 2, 0).distanceSquared(pos) > HIT_RADIUS * HIT_RADIUS) continue;
            hit.add(e.getUniqueId());

            Vector flat = dir.clone().setY(0);
            trueDamage(le, FIREBALL_DAMAGE, shooter);           // 3 hearts, ignores fire resistance & armor
            knockback(le, flat, KB3_HORIZONTAL, KB3_VERTICAL);  // Knockback III
            le.setFireTicks(100);                               // burns everything it touches

            Location c = le.getLocation().add(0, le.getHeight() / 2, 0);
            fx(c, Particle.EXPLOSION, 2, 0.3, 0.3, 0.3, 0, null, 0);
            fx(c, Particle.FLAME, 70, 0.5, 0.7, 0.5, 0.15, null, 0);
            fx(c, Particle.LAVA, 20, 0.5, 0.7, 0.5, 0, null, 0);
            w.playSound(c, Sound.ENTITY_GENERIC_EXPLODE, 1.0f, 1.3f);
            w.playSound(c, Sound.ENTITY_PLAYER_HURT_ON_FIRE, 1.0f, 0.8f);
        }
    }

    private void impact(Player shooter, Location pos) {
        World w = pos.getWorld();
        if (BREAK_BLOCKS) carve(shooter, pos, IMPACT_RADIUS);
        fx(pos, Particle.EXPLOSION_EMITTER, 1, 0, 0, 0, 0, shooter, 3.5);
        fx(pos, Particle.FLAME, 160, 0.5, 0.5, 0.5, 0.35, shooter, 3.5);
        fx(pos, Particle.LAVA, 40, 1.2, 1.2, 1.2, 0, shooter, 3.5);
        fx(pos, Particle.LARGE_SMOKE, 40, 1.0, 1.0, 1.0, 0.15, shooter, 3.5);
        fx(pos, Particle.SOUL_FIRE_FLAME, 30, 0.8, 0.8, 0.8, 0.2, shooter, 3.5);
        w.playSound(pos, Sound.ENTITY_GENERIC_EXPLODE, 2.0f, 0.7f);
        w.playSound(pos, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, 1.5f, 0.8f);
    }

    // ------------------------------------------------------------------ launch + landing
    private void launchAndArmLanding(Player p) {
        Vector look = p.getEyeLocation().getDirection();
        p.setVelocity(new Vector(-look.getX() * 0.35, 1.15, -look.getZ() * 0.35));
        p.setFallDistance(0f);
        fallShield.put(p.getUniqueId(), Long.MAX_VALUE);

        UUID id = p.getUniqueId();
        new BukkitRunnable() {
            int age = 0;
            @Override public void run() {
                age++;
                if (!p.isOnline() || p.isDead() || age > 400 || p.isInWater() || p.isGliding()) {
                    fallShield.remove(id);
                    cancel();
                    return;
                }
                // little flame trail while flying
                fx(p.getLocation().add(0, 0.1, 0), Particle.FLAME, 6, 0.25, 0.1, 0.25, 0.02, p, 2.0);
                fx(p.getLocation().add(0, 0.1, 0), Particle.LAVA, 1, 0.2, 0.1, 0.2, 0, p, 2.0);
                if (age >= 6 && p.isOnGround()) {
                    fallShield.put(id, System.currentTimeMillis() + 1000L);
                    landingBlast(p);
                    cancel();
                }
            }
        }.runTaskTimer(this, 2L, 1L);
    }

    private void landingBlast(Player p) {
        World w = p.getWorld();
        Location loc = p.getLocation();
        selfShield.put(p.getUniqueId(), System.currentTimeMillis() + 5000L);

        w.playSound(loc, Sound.ENTITY_GENERIC_EXPLODE, 2.0f, 0.6f);
        w.playSound(loc, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, 1.6f, 0.7f);
        w.playSound(loc, Sound.BLOCK_LAVA_POP, 1.5f, 0.6f);

        // damage + knockback for everyone nearby EXCEPT the shooter
        for (Entity e : w.getNearbyEntities(loc, LANDING_RADIUS, 3, LANDING_RADIUS)) {
            if (!(e instanceof LivingEntity le) || e instanceof ArmorStand || e.equals(p)) continue;
            if (le.getLocation().distanceSquared(loc) > LANDING_RADIUS * LANDING_RADIUS) continue;
            if (le instanceof Player pl && pl.getGameMode() == GameMode.SPECTATOR) continue;
            trueDamage(le, LANDING_DAMAGE, p);
            Vector away = le.getLocation().toVector().subtract(loc.toVector()).setY(0);
            if (away.lengthSquared() < 1e-4) away = new Vector(rng.nextDouble() - 0.5, 0, rng.nextDouble() - 0.5);
            knockback(le, away, KB3_HORIZONTAL, KB3_VERTICAL);
        }

        // core burst
        Location c = loc.clone().add(0, 0.3, 0);
        fx(c, Particle.EXPLOSION_EMITTER, 1, 0, 0, 0, 0, p, 3.0);
        fx(c, Particle.FLAME, 140, 1.2, 0.3, 1.2, 0.25, p, 3.0);
        fx(c, Particle.LAVA, 50, 2.0, 0.2, 2.0, 0, p, 3.0);
        fx(c, Particle.LARGE_SMOKE, 40, 1.8, 0.4, 1.8, 0.08, p, 3.0);

        // expanding ring of fire + ground cracks
        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                t++;
                double r = t * 0.75;
                int pts = (int) (r * 10) + 14;
                for (int i = 0; i < pts; i++) {
                    double a = 2 * Math.PI * i / pts;
                    Location pl = loc.clone().add(Math.cos(a) * r, 0.15, Math.sin(a) * r);
                    fx(pl, Particle.FLAME, 2, 0.05, 0.15, 0.05, 0.05, p, 2.5);
                    if (i % 3 == 0) fx(pl, Particle.LARGE_SMOKE, 1, 0.1, 0.1, 0.1, 0.02, p, 2.5);
                    if (i % 4 == 0) fx(pl.clone().add(0, 0.4, 0), Particle.LAVA, 1, 0, 0, 0, 0, p, 2.5);
                    if (i % 5 == 0) fx(pl, Particle.SOUL_FIRE_FLAME, 1, 0.05, 0.3, 0.05, 0.03, p, 2.5);
                }
                if (t >= 7) cancel();
            }
        }.runTaskTimer(this, 1L, 1L);

        crackGround(p, loc);
    }

    private void crackGround(Player p, Location loc) {
        World w = loc.getWorld();
        int bx = loc.getBlockX(), by = loc.getBlockY() - 1, bz = loc.getBlockZ();
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                double dist = Math.sqrt(dx * dx + dz * dz);
                if (dist > 3.3) continue;
                Block g = w.getBlockAt(bx + dx, by, bz + dz);
                if (!g.getType().isSolid() || !g.getRelative(0, 1, 0).isPassable()) continue;

                // crack particles using the ground's own texture
                fx(g.getLocation().add(0.5, 1.05, 0.5), Particle.BLOCK, 12, 0.35, 0.05, 0.35, 0.1, g.getBlockData(), null, 0);

                if (!BREAK_BLOCKS || dist < 1.6) continue;   // keep the shooter's footing intact
                double roll = rng.nextDouble();
                if (roll < 0.30) {
                    tryReplace(p, g, Material.AIR);                         // small crater pits
                } else if (roll < 0.65) {
                    tryReplace(p, g, rng.nextBoolean() ? Material.BLACKSTONE : Material.NETHERRACK); // scorched ground
                }
            }
        }
    }

    // ------------------------------------------------------------------ block helpers
    private void carve(Player p, Location center, double radius) {
        World w = center.getWorld();
        int r = (int) Math.ceil(radius);
        double r2 = radius * radius;
        int cx = center.getBlockX(), cy = center.getBlockY(), cz = center.getBlockZ();
        Location safe = p.getLocation().add(0, 0.9, 0);
        for (int dx = -r; dx <= r; dx++)
            for (int dy = -r; dy <= r; dy++)
                for (int dz = -r; dz <= r; dz++) {
                    if (dx * dx + dy * dy + dz * dz > r2) continue;
                    Block b = w.getBlockAt(cx + dx, cy + dy, cz + dz);
                    if (b.getType().isAir()) continue;
                    // never dig out the shooter's own footing
                    if (b.getLocation().add(0.5, 0.5, 0.5).distanceSquared(safe) < 4.84) continue;
                    if (tryReplace(p, b, Material.AIR) && FIRE_TRAIL && rng.nextDouble() < 0.04
                            && b.getRelative(0, -1, 0).getType().isSolid()) {
                        b.setType(Material.FIRE);
                    }
                }
    }

    private boolean tryReplace(Player p, Block b, Material to) {
        Material m = b.getType();
        if (m.isAir() || b.isLiquid() || m.getHardness() < 0f) return false;   // bedrock, barrier, portals...
        if (b.getState() instanceof TileState) return false;                  // chests, spawners, signs...
        if (RESPECT_PROTECTION) {
            BlockBreakEvent ev = new BlockBreakEvent(b, p);
            ev.setDropItems(false);
            ev.setExpToDrop(0);
            Bukkit.getPluginManager().callEvent(ev);
            if (ev.isCancelled()) return false;
        }
        b.setType(to, true);
        return true;
    }

    // ================================================================== PASSIVES
    // Passive 1 - no fire damage while holding (also covers the shooter's temporary shield)
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        DamageCause c = e.getCause();
        long now = System.currentTimeMillis();

        if (c == DamageCause.FALL) {
            Long until = fallShield.get(p.getUniqueId());
            if (until != null && until > now) e.setCancelled(true);
            return;
        }
        if (c == DamageCause.FIRE || c == DamageCause.FIRE_TICK || c == DamageCause.LAVA || c == DamageCause.HOT_FLOOR) {
            Long until = selfShield.get(p.getUniqueId());
            if (holds(p) || (until != null && until > now)) {
                e.setCancelled(true);
                p.setFireTicks(0);
            }
        }
    }

    // Passive 2 + hit effects
    @EventHandler(ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p)) return;
        if (e.getCause() != DamageCause.ENTITY_ATTACK) return;
        if (!holds(p)) return;
        if (!(e.getEntity() instanceof LivingEntity target) || target instanceof ArmorStand) return;

        // hit sound + flame burst
        Location c = target.getLocation().add(0, target.getHeight() / 2, 0);
        fx(c, Particle.FLAME, 30, 0.35, 0.4, 0.35, 0.08, null, 0);
        fx(c, Particle.LAVA, 4, 0.3, 0.3, 0.3, 0, null, 0);
        target.getWorld().playSound(c, Sound.ITEM_FIRECHARGE_USE, 0.9f, 0.5f);
        target.getWorld().playSound(c, Sound.ENTITY_BLAZE_SHOOT, 0.5f, 1.6f);
        target.getWorld().playSound(c, Sound.BLOCK_LAVA_POP, 0.8f, 1.2f);

        if (!(target instanceof Player victim)) return;
        UUID id = p.getUniqueId();

        // charged by 3 crits -> this hit ignites
        if (charged.remove(id)) {
            ignite(p, victim, IGNITE_TICKS);
            p.sendActionBar(Component.text("INFERNUS ignited " + victim.getName(), NamedTextColor.GOLD));
        }

        if (isCritical(p)) {
            int n = critCounts.merge(id, 1, Integer::sum);
            if (n >= CRITS_FOR_IGNITE) {
                critCounts.put(id, 0);
                charged.add(id);
                p.sendActionBar(Component.text("INFERNUS charged - next hit ignites!", NamedTextColor.RED));
                p.playSound(p.getLocation(), Sound.ENTITY_BLAZE_SHOOT, 1f, 0.7f);
            } else {
                p.sendActionBar(Component.text("Critical hits: " + n + "/" + CRITS_FOR_IGNITE, NamedTextColor.GOLD));
            }
        }
    }

    private boolean isCritical(Player p) {
        return p.getFallDistance() > 0f && !p.isOnGround() && !p.isClimbing() && !p.isInWater()
                && !p.isInsideVehicle() && !p.isSprinting() && !p.isGliding()
                && !p.hasPotionEffect(PotionEffectType.BLINDNESS)
                && p.getAttackCooldown() > 0.9f;
    }

    private boolean fireProof(LivingEntity le) {
        return le.hasPotionEffect(PotionEffectType.FIRE_RESISTANCE) || (le instanceof Player pl && holds(pl));
    }

    private void ignite(Player attacker, LivingEntity victim, int ticks) {
        victim.setFireTicks(Math.max(victim.getFireTicks(), ticks));
        World w = victim.getWorld();
        w.playSound(victim.getLocation(), Sound.ITEM_FLINTANDSTEEL_USE, 1f, 0.6f);
        w.playSound(victim.getLocation(), Sound.ENTITY_BLAZE_SHOOT, 0.8f, 0.8f);

        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                t += 2;
                if (!victim.isValid() || victim.isDead() || t > ticks) { cancel(); return; }
                Location c = victim.getLocation().add(0, victim.getHeight() / 2, 0);
                fx(c, Particle.FLAME, 8, 0.3, 0.6, 0.3, 0.02, null, 0);
                fx(c, Particle.LAVA, 1, 0.3, 0.5, 0.3, 0, null, 0);
                // Fire Resistance would negate vanilla burning, so deliver the burn damage ourselves.
                if (t % 20 == 0 && fireProof(victim)) trueDamage(victim, 1.0, attacker);
            }
        }.runTaskTimer(this, 2L, 2L);
    }

    // Kill animation
    @EventHandler(ignoreCancelled = true)
    public void onKill(EntityDeathEvent e) {
        LivingEntity dead = e.getEntity();
        if (dead instanceof ArmorStand) return;
        Player killer = dead.getKiller();
        if (killer == null || !holds(killer)) return;
        killAnimation(dead.getLocation().add(0, dead.getHeight() / 2, 0), killer);
    }

    private void killAnimation(Location center, Player killer) {
        World w = center.getWorld();
        w.playSound(center, Sound.ENTITY_BLAZE_DEATH, 1.2f, 0.6f);
        w.playSound(center, Sound.ENTITY_GENERIC_BURN, 1.0f, 0.7f);
        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                t++;
                double h = -0.9 + t * 0.12;
                double rad = Math.max(0.2, 1.2 - t * 0.03);
                for (int s = 0; s < 3; s++) {
                    double a = t * 0.65 + s * (2 * Math.PI / 3);
                    Location pt = center.clone().add(Math.cos(a) * rad, h, Math.sin(a) * rad);
                    fx(pt, Particle.FLAME, 3, 0.03, 0.03, 0.03, 0.01, killer, 2.5);
                    fx(pt.clone().add(0, 0.3, 0), Particle.SOUL_FIRE_FLAME, 1, 0, 0, 0, 0.01, killer, 2.5);
                }
                fx(center.clone().add(0, h, 0), Particle.LARGE_SMOKE, 2, 0.3, 0.2, 0.3, 0.02, killer, 2.5);
                if (t % 4 == 0) w.playSound(center, Sound.BLOCK_FIRE_AMBIENT, 1.0f, 0.6f + t * 0.03f);

                if (t >= 28) {   // final eruption
                    fx(center, Particle.EXPLOSION, 3, 0.4, 0.4, 0.4, 0, killer, 2.5);
                    fx(center, Particle.FLAME, 140, 0.3, 0.3, 0.3, 0.3, killer, 2.5);
                    fx(center, Particle.LAVA, 35, 0.6, 0.6, 0.6, 0, killer, 2.5);
                    fx(center, Particle.LARGE_SMOKE, 25, 0.5, 0.5, 0.5, 0.12, killer, 2.5);
                    for (int i = 0; i < 40; i++) {
                        double a = 2 * Math.PI * i / 40;
                        fx(center.clone().add(Math.cos(a) * 1.4, -0.7, Math.sin(a) * 1.4), Particle.FLAME, 2, 0.05, 0.1, 0.05, 0.06, killer, 2.5);
                    }
                    w.playSound(center, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, 1.4f, 1.0f);
                    w.playSound(center, Sound.ENTITY_FIREWORK_ROCKET_LARGE_BLAST, 1.2f, 0.6f);
                    cancel();
                }
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    // Swing sound
    @EventHandler
    public void onSwing(PlayerAnimationEvent e) {
        if (e.getAnimationType() != PlayerAnimationType.ARM_SWING) return;
        Player p = e.getPlayer();
        if (!holds(p)) return;
        p.getWorld().playSound(p.getLocation(), Sound.ITEM_FIRECHARGE_USE, 0.6f, 1.5f);
        Location eye = p.getEyeLocation();
        Vector d = eye.getDirection();
        fx(eye.clone().add(d.multiply(2.4)).add(0, -0.3, 0), Particle.FLAME, 6, 0.3, 0.2, 0.3, 0.02, p, 2.0);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        charged.remove(id);
        critCounts.remove(id);
        fallShield.remove(id);
        selfShield.remove(id);
    }

    // ================================================================== UTILITIES
    /** Exact damage that ignores armor and Fire Resistance; lethal hits go through damage() for kill credit/totems. */
    private void trueDamage(LivingEntity target, double amount, Player source) {
        if (target instanceof Player pl && (pl.getGameMode() == GameMode.CREATIVE || pl.getGameMode() == GameMode.SPECTATOR)) return;
        if (target.isInvulnerable() || target.isDead()) return;
        double hp = target.getHealth();
        if (hp - amount <= 0.0) {
            target.damage(10_000.0, source);
            return;
        }
        target.setHealth(hp - amount);
        target.playHurtAnimation(0f);
        target.getWorld().playSound(target.getLocation(), Sound.ENTITY_PLAYER_HURT_ON_FIRE, 1f, 1f);
    }

    private void knockback(LivingEntity le, Vector horizontalDir, double strength, double vertical) {
        Vector v = horizontalDir.clone().setY(0);
        if (v.lengthSquared() < 1e-4) v = new Vector(0, 0, 0); else v.normalize();
        le.setVelocity(v.multiply(strength).setY(vertical));
    }

    /** Spawns particles for nearby players; the shooter doesn't see particles closer than minDist to their eyes. */
    private void fx(Location l, Particle particle, int count, double ox, double oy, double oz, double speed,
                    Player self, double minDist) {
        fx(l, particle, count, ox, oy, oz, speed, null, self, minDist);
    }

    private <T> void fx(Location l, Particle particle, int count, double ox, double oy, double oz, double speed,
                        T data, Player self, double minDist) {
        World w = l.getWorld();
        double min2 = minDist * minDist;
        for (Player v : w.getPlayers()) {
            if (v.getLocation().distanceSquared(l) > 4096) continue;
            if (self != null && v.equals(self) && v.getEyeLocation().distanceSquared(l) < min2) continue;
            v.spawnParticle(particle, l, count, ox, oy, oz, speed, data);
        }
    }
}
