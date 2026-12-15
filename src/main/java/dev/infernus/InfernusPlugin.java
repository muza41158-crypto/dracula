package dev.infernus;

import java.util.*;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

/**
 * INFERNUS - The Legendary Flame Sword.
 * Compiled against the plain Bukkit API (Paper / Spigot 1.21+).
 */
public final class InfernusPlugin extends JavaPlugin implements Listener {

    private static final String S = "\u00a7";
    private static final String BAR = S + "8" + S + "m                                                  ";

    // ---------------------------------------------------------------- tuning
    private static final int WINDOW_TICKS = 8 * 20;        // 8 s to press F for the next fireball
    private static final long COOLDOWN_MS = 48_000L;       // 48 s cooldown
    private static final int FIREBALLS = 3;
    private static final double FIREBALL_DAMAGE = 6.0;     // 3 hearts
    private static final float EXPLOSION_POWER = 2.5f;
    private static final boolean BLOCK_DAMAGE = true;      // fireballs destroy / burn blocks
    private static final int BURN_RADIUS = 3;
    private static final int BURN_TICKS = 60;              // 3 s
    private static final int CRIT_EVERY = 3;

    private static final Material[] TIERS = {
            Material.WOODEN_SWORD, Material.STONE_SWORD, Material.IRON_SWORD,
            Material.GOLDEN_SWORD, Material.DIAMOND_SWORD, Material.NETHERITE_SWORD };

    private static final Material[][] LEVEL_RECIPES = {
            { Material.NETHERITE_INGOT, Material.NETHER_STAR, Material.NETHERITE_INGOT,
              Material.MAGMA_BLOCK, Material.TOTEM_OF_UNDYING, Material.MAGMA_BLOCK,
              Material.NETHERITE_INGOT, Material.POTION, Material.NETHERITE_INGOT },
            { Material.NETHERITE_INGOT, Material.NETHER_STAR, Material.NETHERITE_INGOT,
              Material.BLAZE_ROD, Material.NETHERITE_UPGRADE_SMITHING_TEMPLATE, Material.BLAZE_ROD,
              Material.NETHERITE_INGOT, Material.ENCHANTED_GOLDEN_APPLE, Material.NETHERITE_INGOT },
            { Material.FIRE_CHARGE, Material.BEACON, Material.FIRE_CHARGE,
              Material.NETHERITE_INGOT, Material.RESPAWN_ANCHOR, Material.NETHERITE_INGOT,
              Material.NETHERITE_INGOT, Material.WITHER_SKELETON_SKULL, Material.NETHERITE_INGOT } };

    private static final String[] ABILITY_NAME = { "", "Eternal Flame", "Burning Strikes", "Fireball Barrage" };
    private static final String[] ABILITY_DESC = { "",
            "Permanent Fire Resistance (Passive)",
            "Every 3rd critical hit ignites the enemy (Passive)",
            "3 deadly fireballs (Shift + F, then F)" };

    // ----------------------------------------------------------------- state
    private NamespacedKey kSword, kLevelUp, kLevel, kTier;
    private Object fireResType;

    private static final class Barrage { int shots; long deadline; BukkitTask task; }

    private final Map<UUID, Barrage> barrages = new HashMap<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Map<UUID, Integer> critCounts = new HashMap<>();
    private final Set<UUID> fireballs = new HashSet<>();
    private final Set<UUID> resApplied = new HashSet<>();
    private final Map<UUID, Integer> savedLevel = new HashMap<>();
    private final Map<UUID, String> savedTier = new HashMap<>();
    private final Map<String, Object> pcache = new HashMap<>();
    private boolean guard;      // true while our own explosion runs (no entity damage)
    private boolean internal;   // true while we apply our own damage
    private boolean particleWarned;
    private int auraN;

    // ------------------------------------------------------------- lifecycle
    @Override
    public void onEnable() {
        kSword = new NamespacedKey(this, "infernus_sword");
        kLevelUp = new NamespacedKey(this, "level_up");
        kLevel = new NamespacedKey(this, "ability_level");
        kTier = new NamespacedKey(this, "sword_tier");
        try {
            fireResType = PotionEffectType.class.getField("FIRE_RESISTANCE").get(null);
        } catch (Throwable t) {
            fireResType = null;
        }
        Bukkit.getPluginManager().registerEvents(this, this);

        new BukkitRunnable() { @Override public void run() { passiveTick(); } }.runTaskTimer(this, 20L, 10L);
        new BukkitRunnable() { @Override public void run() { auraTick(); } }.runTaskTimer(this, 20L, 2L);

        for (Player p : Bukkit.getOnlinePlayers()) {
            ensureSword(p);
        }
        getLogger().info("INFERNUS awakened. The flames burn.");
    }

    @Override
    public void onDisable() {
        for (Barrage b : barrages.values()) {
            if (b.task != null) b.task.cancel();
        }
        barrages.clear();
    }

    // ----------------------------------------------------------------- utils
    private void after(long ticks, Runnable r) {
        Bukkit.getScheduler().runTaskLater(this, r, ticks);
    }

    private void cmd(String c) {
        try { Bukkit.dispatchCommand(Bukkit.getConsoleSender(), c); } catch (Throwable ignored) { }
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private void actionBar(Player p, String text) {
        cmd("title " + p.getName() + " actionbar {\"text\":\"" + esc(text) + "\"}");
    }

    private void title(Player p, String title, String sub, int in, int stay, int out) {
        String n = p.getName();
        cmd("title " + n + " times " + in + " " + stay + " " + out);
        cmd("title " + n + " subtitle {\"text\":\"" + esc(sub) + "\"}");
        cmd("title " + n + " title {\"text\":\"" + esc(title) + "\"}");
    }

    private void snd(Location l, String key, float vol, float pitch) {
        if (l == null || l.getWorld() == null) return;
        try {
            l.getWorld().playSound(l, key, vol, pitch);
        } catch (Throwable t) {
            cmd("playsound minecraft:" + key + " master @a " + l.getX() + " " + l.getY() + " " + l.getZ() + " " + vol + " " + pitch);
        }
    }

    private void sndTo(Player p, String key, float vol, float pitch) {
        try {
            p.playSound(p.getLocation(), key, vol, pitch);
        } catch (Throwable t) {
            snd(p.getLocation(), key, vol, pitch);
        }
    }

    private Object pcl(String n) {
        if (pcache.containsKey(n)) return pcache.get(n);
        Object o = null;
        try { o = Class.forName("org.bukkit.Particle").getField(n).get(null); } catch (Throwable ignored) { }
        pcache.put(n, o);
        return o;
    }

    private Object pclAny(String... names) {
        for (String n : names) {
            Object o = pcl(n);
            if (o != null) return o;
        }
        return null;
    }

    private void warnParticle(Throwable t) {
        if (!particleWarned) {
            particleWarned = true;
            getLogger().warning("Particle API problem (effects may be missing): " + t);
        }
    }

    private void spawn(World w, Location l, int n, double dx, double dy, double dz, double sp, String... names) {
        Object o = pclAny(names);
        if (o == null || w == null) return;
        try { w.spawnParticle((Particle) o, l, n, dx, dy, dz, sp); } catch (Throwable t) { warnParticle(t); }
    }

    private void spawnTo(Player v, Location l, int n, double dx, double dy, double dz, double sp, String... names) {
        Object o = pclAny(names);
        if (o == null) return;
        try { v.spawnParticle((Particle) o, l, n, dx, dy, dz, sp); } catch (Throwable t) { warnParticle(t); }
    }

    private static String fire(String s) {
        String[] cols = { S + "c", S + "6", S + "e", S + "6" };
        StringBuilder b = new StringBuilder();
        int i = 0;
        for (char c : s.toCharArray()) {
            if (c == ' ') { b.append(c); continue; }
            b.append(cols[i++ % 4]).append(S).append('l').append(c);
        }
        return b.toString();
    }

    private Enchantment ench(String... keys) {
        for (String k : keys) {
            Object key = NamespacedKey.minecraft(k);
            try {
                Object reg = Class.forName("org.bukkit.Registry").getField("ENCHANTMENT").get(null);
                Object o = Class.forName("org.bukkit.Registry").getMethod("get", NamespacedKey.class).invoke(reg, key);
                if (o != null) return (Enchantment) o;
            } catch (Throwable ignored) { }
            try {
                Object o = Class.forName("org.bukkit.enchantments.Enchantment")
                        .getMethod("getByKey", NamespacedKey.class).invoke(null, key);
                if (o != null) return (Enchantment) o;
            } catch (Throwable ignored) { }
        }
        getLogger().warning("Enchantment not found: " + keys[0]);
        return null;
    }

    private void addEnch(ItemMeta m, int lvl, String... keys) {
        Enchantment e = ench(keys);
        if (e != null) m.addEnchant(e, lvl, true);
    }

    private void hideFlags(ItemMeta m, String... flags) {
        for (String f : flags) {
            try { m.addItemFlags(ItemFlag.valueOf(f)); } catch (Throwable ignored) { }
        }
    }

    // -------------------------------------------------------------- item data
    private boolean isInfernus(ItemStack s) {
        if (s == null || s.getType() == Material.AIR || !s.hasItemMeta()) return false;
        ItemMeta m = s.getItemMeta();
        return m != null && m.getPersistentDataContainer().has(kSword, PersistentDataType.BYTE);
    }

    private int levelUpOf(ItemStack s) {
        if (s == null || s.getType() == Material.AIR || !s.hasItemMeta()) return 0;
        ItemMeta m = s.getItemMeta();
        if (m == null) return 0;
        Integer v = m.getPersistentDataContainer().get(kLevelUp, PersistentDataType.INTEGER);
        return v == null ? 0 : v;
    }

    private int getLevel(Player p) {
        Integer v = p.getPersistentDataContainer().get(kLevel, PersistentDataType.INTEGER);
        return v == null ? 0 : v;
    }

    private void setLevel(Player p, int l) {
        p.getPersistentDataContainer().set(kLevel, PersistentDataType.INTEGER, l);
    }

    private int tierIndex(Material m) {
        for (int i = 0; i < TIERS.length; i++) if (TIERS[i] == m) return i;
        return -1;
    }

    private ItemStack buildSword(Material type, int level) {
        ItemStack it = new ItemStack(type, 1);
        ItemMeta m = it.getItemMeta();
        applySwordMeta(m, level);
        it.setItemMeta(m);
        return it;
    }

    private String abilityLine(int lvl, int have) {
        if (have >= lvl) {
            return S + "a\u2714 " + S + "6Level " + lvl + " " + S + "8- " + S + "c" + S + "l" + ABILITY_NAME[lvl]
                    + " " + S + "7" + ABILITY_DESC[lvl];
        }
        return S + "8\u2718 Level " + lvl + " - " + ABILITY_NAME[lvl] + " " + S + "4(LOCKED)";
    }

    private void applySwordMeta(ItemMeta m, int level) {
        m.setDisplayName(S + "r" + fire("INFERNUS") + S + "8 - " + fire("THE LEGENDARY FLAME SWORD"));
        m.setUnbreakable(true);
        addEnch(m, 6, "sharpness");
        addEnch(m, 3, "unbreaking");
        addEnch(m, 3, "sweeping_edge", "sweeping");
        addEnch(m, 3, "fire_aspect");
        hideFlags(m, "HIDE_ENCHANTS", "HIDE_UNBREAKABLE");

        List<String> lore = new ArrayList<>();
        lore.add(BAR);
        lore.add(S + "6\u2668 " + S + "e" + S + "lLEGENDARY FLAME SWORD " + S + "6\u2668");
        lore.add(" ");
        lore.add(S + "c" + S + "lFLAME ENCHANTMENTS");
        lore.add(S + "c  \u00bb Sharpness VI");
        lore.add(S + "6  \u00bb Sweeping Edge III");
        lore.add(S + "e  \u00bb Fire Aspect III");
        lore.add(S + "c  \u00bb Unbreaking III " + S + "8(Unbreakable)");
        lore.add(" ");
        lore.add(S + "6" + S + "lABILITIES");
        lore.add(abilityLine(1, level));
        lore.add(abilityLine(2, level));
        lore.add(abilityLine(3, level));
        lore.add(" ");
        lore.add(S + "7Soulbound: " + S + "cnever lost on death" + S + "7.");
        lore.add(BAR);
        m.setLore(lore);
        m.getPersistentDataContainer().set(kSword, PersistentDataType.BYTE, (byte) 1);
    }

    private ItemStack levelUpItem(int n) {
        Material mat = n == 1 ? Material.BLAZE_POWDER : n == 2 ? Material.MAGMA_CREAM : Material.NETHER_STAR;
        ItemStack it = new ItemStack(mat, 1);
        ItemMeta m = it.getItemMeta();
        m.setDisplayName(S + "r" + fire("LEVEL UP " + n));
        List<String> lore = new ArrayList<>();
        lore.add(S + "6" + ABILITY_NAME[n]);
        lore.add(S + "7" + ABILITY_DESC[n]);
        lore.add(" ");
        lore.add(S + "e\u00bb Right-click to unlock this ability");
        m.setLore(lore);
        addEnch(m, 1, "unbreaking");
        hideFlags(m, "HIDE_ENCHANTS");
        m.getPersistentDataContainer().set(kLevelUp, PersistentDataType.INTEGER, n);
        it.setItemMeta(m);
        return it;
    }

    private ItemStack lockedItem(int n, Player p) {
        ItemStack it = new ItemStack(Material.BARRIER, 1);
        ItemMeta m = it.getItemMeta();
        m.setDisplayName(S + "c" + S + "lLOCKED");
        List<String> lore = new ArrayList<>();
        int have = p == null ? 0 : getLevel(p);
        if (have >= n) lore.add(S + "7You already unlocked Level " + n + ".");
        else lore.add(S + "7Unlock Level " + (n - 1) + " first.");
        m.setLore(lore);
        it.setItemMeta(m);
        return it;
    }

    // ----------------------------------------------------- sword management
    private void giveItem(Player p, ItemStack it) {
        for (ItemStack left : p.getInventory().addItem(it).values()) {
            p.getWorld().dropItemNaturally(p.getLocation(), left);
        }
    }

    private void placeSword(Player p, ItemStack sword) {
        PlayerInventory inv = p.getInventory();
        for (int i = 0; i < 9; i++) {
            ItemStack s = inv.getItem(i);
            if (s == null || s.getType() == Material.AIR) { inv.setItem(i, sword); return; }
        }
        if (inv.addItem(sword).isEmpty()) return;
        ItemStack old = inv.getItem(0);
        inv.setItem(0, sword);
        if (old != null) p.getWorld().dropItemNaturally(p.getLocation(), old);
    }

    private void ensureSword(Player p) {
        if (!p.isOnline() || p.isDead()) return;
        for (ItemStack s : p.getInventory().getContents()) {
            if (isInfernus(s)) { refreshSword(p); return; }
        }
        Material type = Material.WOODEN_SWORD;
        String t = p.getPersistentDataContainer().get(kTier, PersistentDataType.STRING);
        if (t != null) {
            try { type = Material.valueOf(t); } catch (Exception ignored) { }
        }
        placeSword(p, buildSword(type, getLevel(p)));
        p.getPersistentDataContainer().set(kTier, PersistentDataType.STRING, type.name());
    }

    private void refreshSword(Player p) {
        PlayerInventory inv = p.getInventory();
        ItemStack[] c = inv.getContents();
        int lvl = getLevel(p);
        for (int i = 0; i < c.length; i++) {
            ItemStack s = c[i];
            if (isInfernus(s)) {
                ItemMeta m = s.getItemMeta();
                applySwordMeta(m, lvl);
                s.setItemMeta(m);
                inv.setItem(i, s);
            }
        }
    }

    // ------------------------------------------------------ crafting helpers
    private static String nameOf(Object o) {
        String n = o instanceof Enum<?> ? ((Enum<?>) o).name() : String.valueOf(o);
        return n.toLowerCase(Locale.ROOT);
    }

    /** Potion of Fire Resistance (8:00) = LONG_FIRE_RESISTANCE. */
    private boolean isLongFireRes(ItemStack s) {
        try {
            ItemMeta m = s.getItemMeta();
            if (!(m instanceof PotionMeta)) return false;
            try {
                Object t = PotionMeta.class.getMethod("getBasePotionType").invoke(m);
                if (t != null) return nameOf(t).contains("long_fire_resistance");
            } catch (NoSuchMethodException ignored) { }
            Object d = PotionMeta.class.getMethod("getBasePotionData").invoke(m);
            Object type = d.getClass().getMethod("getType").invoke(d);
            boolean ext = (Boolean) d.getClass().getMethod("isExtended").invoke(d);
            return nameOf(type).equals("fire_resistance") && ext;
        } catch (Throwable t) {
            return false;
        }
    }

    private int matchLevelUp(ItemStack[] mx) {
        if (mx == null || mx.length != 9) return 0;
        outer:
        for (int r = 0; r < 3; r++) {
            for (int i = 0; i < 9; i++) {
                ItemStack s = mx[i];
                if (s == null || s.getType() != LEVEL_RECIPES[r][i]) continue outer;
                if (r == 0 && i == 7 && !isLongFireRes(s)) continue outer;
                if (r == 2 && i == 7 && s.getAmount() < 3) continue outer;
            }
            return r + 1;
        }
        return 0;
    }

    private boolean canCraft(Player p, int n) {
        return getLevel(p) == n - 1;
    }

    private boolean isUpgradeMat(int tier, Material m) {
        switch (tier) {
            case 1: return m == Material.COBBLESTONE || m == Material.COBBLED_DEEPSLATE || m == Material.BLACKSTONE;
            case 2: return m == Material.IRON_INGOT;
            case 3: return m == Material.GOLD_INGOT;
            case 4: return m == Material.DIAMOND;
            case 5: return m == Material.NETHERITE_INGOT;
            default: return false;
        }
    }

    /** INFERNUS + 2 ingredients of the next tier (any slots) = next tier sword. */
    private ItemStack tryUpgrade(Player p, ItemStack[] mx) {
        ItemStack sword = null;
        List<Material> mats = new ArrayList<>();
        for (ItemStack s : mx) {
            if (s == null || s.getType() == Material.AIR) continue;
            if (isInfernus(s)) {
                if (sword != null) return null;
                sword = s;
            } else {
                mats.add(s.getType());
            }
        }
        if (sword == null || mats.size() != 2) return null;
        int idx = tierIndex(sword.getType());
        if (idx < 0 || idx >= TIERS.length - 1) return null;
        for (Material m : mats) if (!isUpgradeMat(idx + 1, m)) return null;
        return buildSword(TIERS[idx + 1], p == null ? 0 : getLevel(p));
    }

    // ------------------------------------------------------------ join/death
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        after(5L, () -> ensureSword(p));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        cancelBarrage(id, false);
        resApplied.remove(id);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDeath(PlayerDeathEvent e) {
        Player v = e.getEntity();
        UUID id = v.getUniqueId();
        savedLevel.put(id, getLevel(v));
        String tr = v.getPersistentDataContainer().get(kTier, PersistentDataType.STRING);
        if (tr != null) savedTier.put(id, tr);
        e.getDrops().removeIf(this::isInfernus);   // soulbound: never dropped
        cancelBarrage(id, false);
        Player k = v.getKiller();
        if (k != null && !k.getUniqueId().equals(id) && isInfernus(k.getInventory().getItemInMainHand())) {
            killEffects(v, k);
        }
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        after(2L, () -> {
            UUID id = p.getUniqueId();
            Integer sl = savedLevel.get(id);
            if (sl != null && getLevel(p) < sl) setLevel(p, sl);
            String st = savedTier.get(id);
            if (st != null && p.getPersistentDataContainer().get(kTier, PersistentDataType.STRING) == null) {
                p.getPersistentDataContainer().set(kTier, PersistentDataType.STRING, st);
            }
            ensureSword(p);
        });
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDrop(PlayerDropItemEvent e) {
        if (isInfernus(e.getItemDrop().getItemStack())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onItemSpawn(ItemSpawnEvent e) {
        if (isInfernus(e.getEntity().getItemStack())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteractEntity(PlayerInteractEntityEvent e) {
        if (!isInfernus(e.getPlayer().getInventory().getItemInMainHand())) return;
        String t = String.valueOf(e.getRightClicked().getType());
        if (t.contains("ITEM_FRAME") || t.contains("ARMOR_STAND")) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onClick(InventoryClickEvent e) {
        String click = String.valueOf(e.getClick());
        ItemStack cur = e.getCurrentItem();
        ItemStack cursor = e.getCursor();
        boolean curInf = isInfernus(cur);
        boolean cursorInf = isInfernus(cursor);
        HumanEntity he = e.getWhoClicked();

        if (curInf && (click.equals("DROP") || click.equals("CONTROL_DROP") || click.equals("SWAP_OFFHAND"))) {
            e.setCancelled(true);
            return;
        }
        boolean hotInf = false;
        if (click.equals("NUMBER_KEY")) {
            int b = e.getHotbarButton();
            if (b >= 0) hotInf = isInfernus(he.getInventory().getItem(b));
        }
        String topType = String.valueOf(e.getInventory().getType());
        if (topType.equals("CRAFTING") || topType.equals("WORKBENCH")) return;   // upgrade table is allowed

        Inventory clicked = e.getClickedInventory();
        String clickedType = clicked == null ? "" : String.valueOf(clicked.getType());
        boolean inTop = !clickedType.isEmpty() && !clickedType.equals("PLAYER");

        if (curInf && click.startsWith("SHIFT")) { e.setCancelled(true); return; }
        if (inTop && (cursorInf || hotInf)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDrag(InventoryDragEvent e) {
        if (!isInfernus(e.getOldCursor())) return;
        String topType = String.valueOf(e.getInventory().getType());
        if (topType.equals("CRAFTING") || topType.equals("WORKBENCH")) return;
        int top = e.getInventory().getSize();
        for (int slot : e.getRawSlots()) {
            if (slot < top) { e.setCancelled(true); return; }
        }
    }

    // --------------------------------------------------------------- crafting
    @EventHandler(priority = EventPriority.HIGH)
    public void onPrepare(PrepareItemCraftEvent e) {
        CraftingInventory inv = e.getInventory();
        ItemStack[] mx = inv.getMatrix();
        Player p = null;
        for (HumanEntity h : e.getViewers()) {
            if (h instanceof Player) { p = (Player) h; break; }
        }
        boolean hasInf = false;
        for (ItemStack s : mx) {
            if (isInfernus(s)) { hasInf = true; break; }
        }
        if (hasInf) {
            inv.setResult(tryUpgrade(p, mx));      // null = no result (no dupes / no vanilla recipes)
            return;
        }
        int n = matchLevelUp(mx);
        if (n > 0) {
            if (p != null && canCraft(p, n)) inv.setResult(levelUpItem(n));
            else inv.setResult(lockedItem(n, p));
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onCraft(CraftItemEvent e) {
        if (!(e.getWhoClicked() instanceof Player)) return;
        Player p = (Player) e.getWhoClicked();
        CraftingInventory inv = e.getInventory();
        ItemStack[] mx = inv.getMatrix();

        int n = matchLevelUp(mx);
        if (n > 0) {
            e.setCancelled(true);
            if (!canCraft(p, n)) {
                p.sendMessage(S + "c\u2718 " + S + "7You cannot craft this yet. " + (getLevel(p) >= n
                        ? S + "7(Already unlocked)" : S + "7Unlock Level " + (n - 1) + " first."));
                sndTo(p, "block.anvil.land", 0.6f, 0.6f);
                return;
            }
            ItemStack[] out = new ItemStack[mx.length];
            for (int i = 0; i < mx.length; i++) {
                ItemStack s = mx[i];
                if (s == null) continue;
                int take = (n == 3 && i == 7) ? 3 : 1;     // 3x Wither Skeleton Skull in the bottom-middle slot
                int left = s.getAmount() - take;
                if (left > 0) { ItemStack c = s.clone(); c.setAmount(left); out[i] = c; }
            }
            inv.setMatrix(out);
            giveItem(p, levelUpItem(n));
            p.sendMessage(S + "6\u2668 " + S + "eYou forged " + fire("LEVEL UP " + n) + S + "e! " + S + "7Right-click it to unlock the ability.");
            sndTo(p, "block.anvil.use", 0.8f, 1.4f);
            sndTo(p, "item.firecharge.use", 1f, 1f);
            after(1L, p::updateInventory);
            return;
        }

        boolean hasInf = false;
        for (ItemStack s : mx) if (isInfernus(s)) { hasInf = true; break; }
        if (hasInf) {
            ItemStack up = tryUpgrade(p, mx);
            if (up == null) { e.setCancelled(true); return; }
            p.getPersistentDataContainer().set(kTier, PersistentDataType.STRING, up.getType().name());
            p.sendMessage(S + "6\u2668 " + S + "eINFERNUS evolved into a " + S + "c" + S + "l"
                    + up.getType().name().replace('_', ' ') + S + "e!");
            sndTo(p, "block.anvil.use", 0.8f, 1.6f);
        }
    }

    // --------------------------------------------------------- level unlocks
    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        if (!String.valueOf(e.getAction()).startsWith("RIGHT_CLICK")) return;
        if (!"HAND".equals(String.valueOf(e.getHand()))) return;
        int n = levelUpOf(e.getItem());
        if (n <= 0) return;
        e.setCancelled(true);
        claimLevel(e.getPlayer(), n);
    }

    private void claimLevel(Player p, int n) {
        int have = getLevel(p);
        PlayerInventory inv = p.getInventory();
        if (have >= n) {
            p.sendMessage(S + "c\u2718 " + S + "7You already unlocked " + S + "6" + ABILITY_NAME[n] + S + "7.");
            consumeOne(inv);
            return;
        }
        if (n > have + 1) {
            p.sendMessage(S + "c\u2718 " + S + "7Unlock Level " + (have + 1) + " first.");
            return;
        }
        consumeOne(inv);
        setLevel(p, n);
        refreshSword(p);
        unlockAnimation(p, n);
    }

    private void consumeOne(PlayerInventory inv) {
        ItemStack h = inv.getItemInMainHand();
        if (h.getAmount() <= 1) inv.setItemInMainHand(new ItemStack(Material.AIR));
        else h.setAmount(h.getAmount() - 1);
    }

    private void say(Player p, long delay, String msg) {
        after(delay, () -> { if (p.isOnline()) p.sendMessage(msg); });
    }

    private void spiral(Player p, int ticks, double radius, double rise) {
        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                if (!p.isOnline() || t >= ticks) { cancel(); return; }
                Location l = p.getLocation();
                for (int k = 0; k < 3; k++) {
                    double a = t * 0.45 + k * 2.094;
                    Location pt = l.clone().add(Math.cos(a) * radius, 0.1 + (t * rise) % 2.2, Math.sin(a) * radius);
                    spawn(l.getWorld(), pt, 2, 0.02, 0.02, 0.02, 0.01, "FLAME");
                    if (t % 3 == 0) spawn(l.getWorld(), pt, 1, 0, 0, 0, 0, "LAVA");
                }
                t++;
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    private void unlockAnimation(Player p, int n) {
        Location l = p.getLocation();
        if (n == 1 || n == 2) {
            String word = n == 1 ? "first" : "second";
            snd(l, "item.firecharge.use", 1.2f, 0.7f);
            snd(l, "entity.blaze.shoot", 1f, 0.8f);
            title(p, S + "6" + S + "lLEVEL " + n + " UNLOCKED", S + "c" + ABILITY_NAME[n], 5, 40, 15);
            spiral(p, 50, 1.1, 0.05);
            p.sendMessage(BAR);
            say(p, 4, S + "6" + S + "l      \u2668 " + S + "c" + S + "lLEVEL " + n + " UNLOCKED " + S + "6" + S + "l\u2668");
            say(p, 12, S + "e  \u00bb " + S + "6The " + word + " ability has been unlocked!");
            say(p, 20, S + "c  \u00bb " + fire(ABILITY_NAME[n].toUpperCase(Locale.ROOT)) + " " + S + "7(Passive)");
            say(p, 28, S + "7    " + (n == 1
                    ? "Hold INFERNUS to gain permanent Fire Resistance."
                    : "Every 3rd critical hit sets your enemy ablaze."));
            say(p, 36, BAR);
            after(12L, () -> sndTo(p, "block.fire.ambient", 1f, 1f));
            after(24L, () -> sndTo(p, "entity.player.levelup", 1f, 0.6f));
            return;
        }
        // ---- Level 3: the big one
        snd(l, "entity.wither.spawn", 0.6f, 1.6f);
        title(p, S + "4" + S + "lTHE FLAMES AWAKEN", S + "c...", 5, 30, 5);
        spiral(p, 110, 1.4, 0.06);
        p.sendMessage(BAR);
        say(p, 2, S + "8\u00ab" + S + "4" + S + "l\u2581\u2582\u2583\u2584\u2585\u2586\u2587\u2588 " + S + "c" + S + "lSOMETHING ANCIENT STIRS " + S + "4" + S + "l\u2588\u2587\u2586\u2585\u2584\u2583\u2582\u2581" + S + "8\u00bb");
        String word = "FIREBALL BARRAGE";
        int steps = 0;
        for (int i = 2; i <= word.length(); i += 2) {
            final int k = i;
            long d = 24 + 4L * (steps++);
            after(d, () -> {
                if (!p.isOnline()) return;
                p.sendMessage(S + "6" + S + "l  \u00bb " + fire(word.substring(0, k)) + (k < word.length() ? S + "4" + S + "l_" : ""));
                sndTo(p, "block.note_block.bass", 1f, 0.5f + k * 0.08f);
            });
        }
        after(60, () -> {
            if (!p.isOnline()) return;
            title(p, S + "6" + S + "lLEVEL 3 UNLOCKED", S + "c" + S + "lFIREBALL BARRAGE", 5, 60, 20);
            snd(p.getLocation(), "entity.ender_dragon.growl", 0.8f, 0.9f);
        });
        say(p, 62, S + "e" + S + "l  \u2605 " + S + "6" + S + "lLEVEL 3 UNLOCKED " + S + "e" + S + "l\u2605");
        say(p, 70, S + "e  \u00bb " + S + "6The final and strongest ability has been unlocked!");
        say(p, 78, S + "c  \u00bb " + fire("FIREBALL BARRAGE") + " " + S + "7(Active)");
        say(p, 86, S + "7    Hold " + S + "eSHIFT" + S + "7 + press " + S + "eF" + S + "7, then press " + S + "eF" + S + "7 again for each fireball.");
        say(p, 94, S + "4" + S + "l\u2588\u2587\u2586\u2585\u2584\u2583\u2582\u2581 " + S + "c" + S + "lBURN THEM ALL " + S + "4" + S + "l\u2581\u2582\u2583\u2584\u2585\u2586\u2587\u2588");
        say(p, 100, BAR);
        after(62L, () -> sndTo(p, "ui.toast.challenge_complete", 1f, 1f));
        after(70L, () -> snd(p.getLocation(), "entity.lightning_bolt.thunder", 0.7f, 1.2f));
        after(70L, () -> snd(p.getLocation(), "block.beacon.activate", 1f, 0.8f));
    }

    // ----------------------------------------------------------- passives
    private void passiveTick() {
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) passiveOne(p, now);
    }

    @EventHandler
    public void onHeld(PlayerItemHeldEvent e) {
        Player p = e.getPlayer();
        after(1L, () -> passiveOne(p, System.currentTimeMillis()));
    }

    private void passiveOne(Player p, long now) {
        UUID id = p.getUniqueId();
        boolean hold = isInfernus(p.getInventory().getItemInMainHand());
        int lvl = getLevel(p);
        if (hold && lvl >= 1) {
            grantFireRes(p);
        } else if (resApplied.remove(id)) {
            cmd("effect clear " + p.getName() + " minecraft:fire_resistance");
        }
        if (hold && lvl >= 3) statusBar(p, now);
    }

    private void grantFireRes(Player p) {
        if (fireResType == null) return;
        UUID id = p.getUniqueId();
        PotionEffectType t = (PotionEffectType) fireResType;
        PotionEffect cur = p.getPotionEffect(t);
        if (cur != null && !resApplied.contains(id) && (cur.getDuration() > 60 || cur.getDuration() < 0)) return; // own potion
        p.addPotionEffect(new PotionEffect(t, 40, 0, false, false, true));
        resApplied.add(id);
        if (p.getFireTicks() > 0) p.setFireTicks(0);
    }

    private void statusBar(Player p, long now) {
        UUID id = p.getUniqueId();
        Barrage b = barrages.get(id);
        if (b != null) {
            double left = Math.max(0, (b.deadline - now) / 1000.0);
            actionBar(p, S + "6" + S + "lFIREBALL BARRAGE " + S + "e" + b.shots + "/" + FIREBALLS + " fired "
                    + S + "7- press " + S + "eF" + S + "7 within " + S + "c" + String.format(Locale.ROOT, "%.1f", left) + "s");
            return;
        }
        Long cd = cooldowns.get(id);
        if (cd != null) {
            if (now >= cd) {
                cooldowns.remove(id);
                actionBar(p, S + "a" + S + "lFIREBALL BARRAGE READY " + S + "7(Shift + F)");
                sndTo(p, "block.fire.ambient", 0.6f, 1.4f);
            } else {
                actionBar(p, S + "cFireball Barrage recharging: " + S + "e" + (int) Math.ceil((cd - now) / 1000.0) + "s");
            }
        }
    }

    private void auraTick() {
        auraN++;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!isInfernus(p.getInventory().getItemInMainHand())) continue;
            Location l = p.getLocation();
            World w = l.getWorld();
            if (w == null) continue;
            double yaw = Math.toRadians(l.getYaw());
            double fx = -Math.sin(yaw), fz = Math.cos(yaw), rx = -Math.cos(yaw), rz = -Math.sin(yaw);
            double h = p.isSneaking() ? 0.95 : 1.15;
            Location hand = l.clone().add(rx * 0.45 + fx * 0.45, h, rz * 0.45 + fz * 0.45);
            for (Player o : Bukkit.getOnlinePlayers()) {
                if (o.getUniqueId().equals(p.getUniqueId()) || !o.getWorld().equals(w)) continue;
                if (o.getLocation().distanceSquared(l) > 2500) continue;
                for (int i = 0; i < 4; i++) {
                    Location pt = hand.clone().add(fx * 0.22 * i, 0.18 * i, fz * 0.22 * i);
                    spawnTo(o, pt, 2, 0.06, 0.06, 0.06, 0.005, "FLAME");
                }
                if (auraN % 3 == 0) {
                    spawnTo(o, hand, 1, 0.3, 0.4, 0.3, 0.01, "LAVA");
                    spawnTo(o, l.clone().add(0, 1.0, 0), 3, 0.4, 0.6, 0.4, 0.01, "SMALL_FLAME", "FLAME");
                }
            }
            // the holder only gets a light effect low and to the side, so the view stays clear
            if (auraN % 2 == 0) {
                Location low = l.clone().add(rx * 0.6 + fx * 0.15, 0.75, rz * 0.6 + fz * 0.15);
                spawnTo(p, low, 1, 0.05, 0.05, 0.05, 0.003, "FLAME");
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamage(EntityDamageEvent e) {
        if (guard) { e.setCancelled(true); return; }
        if (!(e.getEntity() instanceof Player)) return;
        Player p = (Player) e.getEntity();
        String c = String.valueOf(e.getCause());
        if (c.equals("FIRE") || c.equals("FIRE_TICK") || c.equals("LAVA") || c.equals("HOT_FLOOR")) {
            if (getLevel(p) >= 1 && isInfernus(p.getInventory().getItemInMainHand())) {
                e.setCancelled(true);
                p.setFireTicks(0);
            }
        }
    }

    private boolean isCrit(Player p) {
        return p.getFallDistance() > 0.0F && !p.isOnGround() && !p.isSprinting() && !p.isInWater() && p.getVehicle() == null;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onHitByEntity(EntityDamageByEntityEvent e) {
        Entity d = e.getDamager();
        if (fireballs.contains(d.getUniqueId())) {   // vanilla fireball damage is replaced by ours
            e.setCancelled(true);
            return;
        }
        if (internal || e.isCancelled()) return;
        if (!(d instanceof Player)) return;
        Player p = (Player) d;
        if (!String.valueOf(e.getCause()).equals("ENTITY_ATTACK")) return;
        if (!isInfernus(p.getInventory().getItemInMainHand())) return;
        if (getLevel(p) < 2) return;
        if (!(e.getEntity() instanceof LivingEntity)) return;
        LivingEntity t = (LivingEntity) e.getEntity();
        if (!isCrit(p)) return;
        int c = critCounts.merge(p.getUniqueId(), 1, Integer::sum);
        if (c % CRIT_EVERY == 0) {
            t.setFireTicks(Math.max(t.getFireTicks(), BURN_TICKS));
            Location at = t.getLocation().clone().add(0, 1, 0);
            spawn(at.getWorld(), at, 40, 0.4, 0.6, 0.4, 0.05, "FLAME");
            spawn(at.getWorld(), at, 8, 0.3, 0.5, 0.3, 0.02, "LAVA");
            snd(at, "item.firecharge.use", 1f, 1.2f);
            actionBar(p, S + "6" + S + "lBURNING STRIKE! " + S + "c\u2668");
        }
    }

    // ------------------------------------------------------ Fireball Barrage
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSwap(PlayerSwapHandItemsEvent e) {
        Player p = e.getPlayer();
        boolean main = isInfernus(p.getInventory().getItemInMainHand());
        boolean off = isInfernus(p.getInventory().getItemInOffHand());
        if (!main && !off) return;
        e.setCancelled(true);
        if (main) onF(p);
    }

    private void onF(Player p) {
        UUID id = p.getUniqueId();
        Barrage b = barrages.get(id);
        if (b != null) { shoot(p, b); return; }
        if (!p.isSneaking()) return;
        if (getLevel(p) < 3) {
            p.sendMessage(S + "c\u2718 " + S + "7Fireball Barrage is " + S + "c" + S + "lLOCKED" + S + "7. Craft " + S + "6Level Up 3" + S + "7 first.");
            sndTo(p, "block.anvil.land", 0.5f, 0.6f);
            return;
        }
        long now = System.currentTimeMillis();
        Long cd = cooldowns.get(id);
        if (cd != null && now < cd) {
            p.sendMessage(S + "c\u2718 " + S + "7Fireball Barrage recharging: " + S + "e" + (int) Math.ceil((cd - now) / 1000.0) + "s");
            sndTo(p, "block.fire.extinguish", 0.6f, 1f);
            return;
        }
        cooldowns.remove(id);
        Barrage nb = new Barrage();
        barrages.put(id, nb);
        armTimer(p, nb);
        p.sendMessage(S + "6\u2668 " + fire("FIREBALL BARRAGE") + S + "e armed! " + S + "7Press " + S + "eF" + S + "7 to launch fireball 1/" + FIREBALLS
                + " (" + (WINDOW_TICKS / 20) + "s).");
        snd(p.getLocation(), "entity.blaze.ambient", 1f, 0.6f);
        snd(p.getLocation(), "item.firecharge.use", 1f, 0.8f);
        Location l = p.getLocation().clone().add(0, 1, 0);
        spawn(l.getWorld(), l, 60, 0.7, 0.8, 0.7, 0.05, "FLAME");
    }

    private void armTimer(Player p, final Barrage b) {
        if (b.task != null) b.task.cancel();
        b.deadline = System.currentTimeMillis() + WINDOW_TICKS * 50L;
        final UUID id = p.getUniqueId();
        b.task = Bukkit.getScheduler().runTaskLater(this, () -> {
            if (barrages.get(id) == b) {
                barrages.remove(id);
                startCooldown(id);
                Player q = Bukkit.getPlayer(id);
                if (q != null) {
                    q.sendMessage(S + "c\u2718 " + S + "7The barrage fizzled out. Cooldown: " + S + "e" + (COOLDOWN_MS / 1000) + "s");
                    sndTo(q, "block.fire.extinguish", 1f, 0.8f);
                }
            }
        }, WINDOW_TICKS);
    }

    private void startCooldown(UUID id) {
        cooldowns.put(id, System.currentTimeMillis() + COOLDOWN_MS);
    }

    private void cancelBarrage(UUID id, boolean cooldown) {
        Barrage b = barrages.remove(id);
        if (b != null && b.task != null) b.task.cancel();
        if (cooldown) startCooldown(id);
    }

    private void shoot(Player p, Barrage b) {
        UUID id = p.getUniqueId();
        if (b.task != null) b.task.cancel();
        launchFireball(p);
        b.shots++;
        if (b.shots >= FIREBALLS) {
            barrages.remove(id);
            startCooldown(id);
            p.sendMessage(S + "6\u2668 " + S + "c" + S + "lBARRAGE COMPLETE! " + S + "7Cooldown: " + S + "e" + (COOLDOWN_MS / 1000) + "s");
        } else {
            armTimer(p, b);
            p.sendMessage(S + "6\u2668 " + S + "eFireball " + b.shots + "/" + FIREBALLS + " launched! " + S + "7Press " + S + "eF" + S + "7 for the next (" + (WINDOW_TICKS / 20) + "s).");
        }
    }

    private void launchFireball(Player p) {
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection().normalize();
        LargeFireball fb = p.launchProjectile(LargeFireball.class, dir.clone().multiply(1.5));
        fb.setYield(0f);
        fb.setIsIncendiary(false);
        fireballs.add(fb.getUniqueId());
        snd(eye, "entity.blaze.shoot", 1.5f, 0.7f);
        snd(eye, "entity.ghast.shoot", 1f, 0.8f);

        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                if (!fb.isValid() || t++ > 200) {
                    if (fb.isValid()) { fb.remove(); }
                    after(3L, () -> fireballs.remove(fb.getUniqueId()));
                    cancel();
                    return;
                }
                Location l = fb.getLocation();
                World w = l.getWorld();
                spawn(w, l, 14, 0.35, 0.35, 0.35, 0.03, "FLAME");
                spawn(w, l, 3, 0.3, 0.3, 0.3, 0.01, "LAVA");
                spawn(w, l, 4, 0.4, 0.4, 0.4, 0.02, "LARGE_SMOKE", "SMOKE_LARGE");
                if (t % 2 == 0) spawn(w, l, 6, 0.25, 0.25, 0.25, 0.02, "SOUL_FIRE_FLAME", "FLAME");
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPrime(ExplosionPrimeEvent e) {
        if (fireballs.contains(e.getEntity().getUniqueId())) e.setCancelled(true);   // we make our own explosion
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onProjectileHit(ProjectileHitEvent e) {
        Projectile pr = e.getEntity();
        UUID id = pr.getUniqueId();
        if (!fireballs.contains(id)) return;
        Player shooter = null;
        ProjectileSource src = pr.getShooter();
        if (src instanceof Player) shooter = (Player) src;
        impact(pr.getLocation(), shooter, e.getHitEntity());
        after(3L, () -> fireballs.remove(id));
    }

    private void impact(Location at, Player shooter, Entity hit) {
        World w = at.getWorld();
        if (w == null) return;
        spawn(w, at, 160, 1.1, 1.1, 1.1, 0.12, "FLAME");
        spawn(w, at, 50, 1.0, 1.0, 1.0, 0.05, "LAVA");
        spawn(w, at, 30, 1.0, 1.0, 1.0, 0.06, "LARGE_SMOKE", "SMOKE_LARGE");
        spawn(w, at, 40, 0.9, 0.9, 0.9, 0.1, "SOUL_FIRE_FLAME", "FLAME");
        spawn(w, at, 1, 0, 0, 0, 0, "EXPLOSION_EMITTER", "EXPLOSION_HUGE");
        snd(at, "entity.generic.explode", 1.6f, 0.7f);
        snd(at, "item.firecharge.use", 1.5f, 0.6f);

        guard = true;                                   // block/fire explosion only, entity damage is ours
        try {
            w.createExplosion(at, EXPLOSION_POWER, true, BLOCK_DAMAGE);
        } catch (Throwable t) {
            warnParticle(t);
        } finally {
            guard = false;
        }
        if (BLOCK_DAMAGE) burnArea(at);

        if (hit instanceof LivingEntity && (shooter == null || !hit.getUniqueId().equals(shooter.getUniqueId()))) {
            hitEntity((LivingEntity) hit, shooter);
        }
    }

    private void burnArea(Location at) {
        World w = at.getWorld();
        int cx = at.getBlockX(), cy = at.getBlockY(), cz = at.getBlockZ();
        Random r = new Random();
        for (int x = -BURN_RADIUS; x <= BURN_RADIUS; x++) {
            for (int y = -BURN_RADIUS; y <= BURN_RADIUS; y++) {
                for (int z = -BURN_RADIUS; z <= BURN_RADIUS; z++) {
                    if (x * x + y * y + z * z > BURN_RADIUS * BURN_RADIUS + 1) continue;
                    Block b = w.getBlockAt(cx + x, cy + y, cz + z);
                    if (b.getType() == Material.AIR && b.getRelative(0, -1, 0).getType().isSolid() && r.nextInt(100) < 40) {
                        b.setType(Material.FIRE);
                    }
                }
            }
        }
    }

    private void dmg(LivingEntity t, Player sh, double amount) {
        internal = true;
        try {
            if (sh != null) t.damage(amount, sh);
            else t.damage(amount);
        } finally {
            internal = false;
        }
    }

    private void hitEntity(final LivingEntity t, final Player sh) {
        dmg(t, sh, FIREBALL_DAMAGE);            // 3 hearts, not reduced by Fire Resistance
        t.setFireTicks(BURN_TICKS);             // 3 s
        boolean resistant = fireResType != null && t.hasPotionEffect((PotionEffectType) fireResType);
        if (resistant) {
            // Fire Resistance cancels normal burning damage, so the fireball burns them manually
            new BukkitRunnable() {
                int n = 0;
                @Override public void run() {
                    if (!t.isValid() || t.isDead() || ++n > 3) { cancel(); return; }
                    dmg(t, sh, 1.0);
                    t.setFireTicks(Math.max(t.getFireTicks(), 20));
                }
            }.runTaskTimer(this, 20L, 20L);
        }
        if (sh != null) sndTo(sh, "entity.arrow.hit_player", 1f, 0.7f);
    }

    // ---------------------------------------------------------- kill effects
    private void killEffects(Player victim, Player killer) {
        final Location at = victim.getLocation().clone();
        String msg = S + "4" + S + "l\u2620 " + S + "6" + victim.getName() + S + "c was reduced to ashes by "
                + S + "6" + killer.getName() + S + "c's " + fire("INFERNUS") + S + "c!";
        for (Player o : Bukkit.getOnlinePlayers()) o.sendMessage(msg);
        title(killer, S + "4" + S + "lINCINERATED", S + "6" + victim.getName() + S + "c burned to ashes", 3, 30, 10);
        snd(at, "entity.blaze.death", 2f, 0.6f);
        snd(at, "entity.generic.explode", 1.5f, 0.8f);
        snd(at, "item.firecharge.use", 2f, 0.5f);
        sndTo(killer, "entity.ender_dragon.growl", 0.6f, 1.4f);
        World w = at.getWorld();
        spawn(w, at.clone().add(0, 1, 0), 200, 0.6, 1.0, 0.6, 0.15, "FLAME");
        spawn(w, at.clone().add(0, 1, 0), 60, 0.6, 1.0, 0.6, 0.05, "LAVA");
        spawn(w, at.clone().add(0, 1, 0), 40, 0.5, 1.0, 0.5, 0.05, "LARGE_SMOKE", "SMOKE_LARGE");
        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                if (t >= 40) { cancel(); return; }
                for (int k = 0; k < 4; k++) {
                    double a = t * 0.5 + k * 1.571;
                    double r = 1.4 - t * 0.02;
                    Location pt = at.clone().add(Math.cos(a) * r, t * 0.07, Math.sin(a) * r);
                    spawn(w, pt, 3, 0.03, 0.03, 0.03, 0.01, "FLAME");
                    if (t % 4 == 0) spawn(w, pt, 1, 0, 0, 0, 0, "SOUL_FIRE_FLAME", "FLAME");
                }
                if (t % 10 == 0) snd(at, "block.fire.ambient", 1.2f, 0.7f);
                t++;
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    // -------------------------------------------------------------- commands
    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (!c.getName().equalsIgnoreCase("infernus")) return false;
        if (!s.hasPermission("infernus.admin")) {
            s.sendMessage(S + "cYou don't have permission.");
            return true;
        }
        if (a.length == 0) {
            s.sendMessage(S + "6/infernus give [player]  " + S + "7- give back the sword");
            s.sendMessage(S + "6/infernus level <0-3> [player]  " + S + "7- set unlocked ability level");
            s.sendMessage(S + "6/infernus reset [player]  " + S + "7- reset the fireball cooldown");
            return true;
        }
        String sub = a[0].toLowerCase(Locale.ROOT);
        int ti = sub.equals("level") ? 2 : 1;
        Player t = null;
        if (a.length > ti) t = Bukkit.getPlayerExact(a[ti]);
        else if (s instanceof Player) t = (Player) s;
        if (t == null) { s.sendMessage(S + "cPlayer not found."); return true; }

        if (sub.equals("give")) {
            ensureSword(t);
            s.sendMessage(S + "6INFERNUS ensured for " + t.getName() + ".");
        } else if (sub.equals("level")) {
            int n;
            try { n = Integer.parseInt(a.length > 1 ? a[1] : "x"); } catch (NumberFormatException ex) { s.sendMessage(S + "cUse a number 0-3."); return true; }
            n = Math.max(0, Math.min(3, n));
            setLevel(t, n);
            refreshSword(t);
            s.sendMessage(S + "6" + t.getName() + " is now ability level " + n + ".");
        } else if (sub.equals("reset")) {
            cooldowns.remove(t.getUniqueId());
            cancelBarrage(t.getUniqueId(), false);
            s.sendMessage(S + "6Cooldown reset for " + t.getName() + ".");
        } else {
            s.sendMessage(S + "cUnknown subcommand.");
        }
        return true;
    }
}
