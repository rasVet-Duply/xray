package movecheck;

import java.time.Duration;
import java.util.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Shulker;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

public final class MoveCheck extends JavaPlugin implements Listener {
    private static final double MAX_SPEED = 10.0;   // blocks per second without bonuses
    private static final int MAX_AIR_MOVES = 20;    // moves in air without falling
    private static final long FREEZE_MS = 60_000;

    private static final class Data {
        Location safe, start;
        double distance;
        int air, badWindows;
        long exemptUntil, iceUntil;
    }

    private final Map<UUID, Data> data = new HashMap<>();
    private final Map<UUID, Long> frozen = new HashMap<>(); // kept after relog
    

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::everySecond, 20, 20);
    }

    private Data get(Player p) {
        return data.computeIfAbsent(p.getUniqueId(), k -> new Data());
    }

    private void exempt(Player p, long ms) {
        Data d = get(p);
        d.exemptUntil = Math.max(d.exemptUntil, System.currentTimeMillis() + ms);
        d.distance = 0;
        d.air = 0;
        d.badWindows = 0;
        d.start = null;
    }

    private boolean isFrozen(Player p) {
        return frozen.getOrDefault(p.getUniqueId(), 0L) > System.currentTimeMillis();
    }

    private boolean allowed(Player p) {
        GameMode m = p.getGameMode();
        return p.hasPermission("anticheat.bypass") || m == GameMode.CREATIVE || m == GameMode.SPECTATOR
                || p.getAllowFlight()          // /fly for donators
                || p.isGliding() || p.isRiptiding() || p.isInsideVehicle()
                || p.hasPotionEffect(PotionEffectType.LEVITATION)
                || p.hasPotionEffect(PotionEffectType.DOLPHINS_GRACE);
    }

    private double speedLimit(Player p, Data d) {
        // The attribute already includes speed potions, items and soul speed
        double attr = p.getAttribute(Attribute.MOVEMENT_SPEED).getValue();
        double limit = MAX_SPEED * Math.max(1, attr / 0.13);
        limit *= Math.max(1, p.getWalkSpeed() / 0.2); // /speed command
        if (d.iceUntil > System.currentTimeMillis()) limit *= 2.5;
        return limit;
    }

    private boolean supported(Player p, Location at) {
        if (p.isClimbing()) return true;
        World w = at.getWorld();
        for (double x = -0.6; x <= 0.6; x += 0.6)
            for (double z = -0.6; z <= 0.6; z += 0.6)
                for (double y = -1.6; y <= 0.2; y += 0.6)
                    if (!w.getBlockAt(at.clone().add(x, y, z)).getType().isAir()) return true;
        for (Entity e : p.getNearbyEntities(1, 2, 1))
            if (e instanceof Boat || e instanceof Shulker) return true;
        return false;
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        Location from = e.getFrom(), to = e.getTo();
        if (isFrozen(p)) {
            if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
                Location stay = from.clone();
                stay.setYaw(to.getYaw());
                stay.setPitch(to.getPitch());
                e.setTo(stay);
            }
            return;
        }
        Data d = get(p);
        if (allowed(p)) {
            exempt(p, 3000);
            return;
        }
        if (Tag.ICE.isTagged(from.clone().subtract(0, 1, 0).getBlock().getType()))
            d.iceUntil = System.currentTimeMillis() + 3000;
        if (d.exemptUntil > System.currentTimeMillis()) return;

        if (d.start == null) d.start = from.clone();
        d.distance += Math.hypot(to.getX() - from.getX(), to.getZ() - from.getZ());

        if (supported(p, to)) {
            d.air = 0;
            if (d.badWindows == 0) d.safe = to.clone();
        } else if (to.getY() - from.getY() > -0.05) {
            PotionEffect jump = p.getPotionEffect(PotionEffectType.JUMP_BOOST);
            int extra = jump == null ? 0 : (jump.getAmplifier() + 1) * 6;
            if (++d.air > MAX_AIR_MOVES + extra) punish(p, d, "fly");
        }
    }

    private void everySecond() {
        long now = System.currentTimeMillis();
        for (Player p : Bukkit.getOnlinePlayers()) {
            long left = frozen.getOrDefault(p.getUniqueId(), 0L) - now;
            if (left > 0) {
                showTitle(p, (left + 999) / 1000);
                continue;
            }
            Data d = get(p);
            if (d.exemptUntil <= now && d.distance > speedLimit(p, d)) {
                // two bad seconds in a row, so one lag spike is not enough
                if (++d.badWindows >= 2) punish(p, d, "speed");
            } else {
                d.badWindows = 0;
                d.start = null;
            }
            d.distance = 0;
        }
    }

    private void punish(Player p, Data d, String check) {
        Location back = d.safe != null && d.safe.getWorld() == p.getWorld() ? d.safe
                : d.start != null ? d.start : p.getLocation();
        exempt(p, FREEZE_MS + 3000);
        frozen.put(p.getUniqueId(), System.currentTimeMillis() + FREEZE_MS);
        // next tick: teleporting inside a move event is unreliable
        Bukkit.getScheduler().runTask(this, () -> p.teleport(back));
        showTitle(p, FREEZE_MS / 1000);
        String msg = "[AntiCheat] " + p.getName() + " failed " + check;
        getLogger().warning(msg);
        Bukkit.getOnlinePlayers().stream().filter(Player::isOp)
                .forEach(op -> op.sendMessage(Component.text(msg, NamedTextColor.RED)));
    }

    private void showTitle(Player p, long seconds) {
        p.showTitle(Title.title(
                Component.text("ВЫ ИСПОЛЬЗОВАЛИ ЧИТЫ!", NamedTextColor.RED),
                Component.text("Заморозка: " + seconds + " сек.", NamedTextColor.YELLOW),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(1500), Duration.ZERO)));
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent e) {
        PlayerTeleportEvent.TeleportCause c = e.getCause();
        if (isFrozen(e.getPlayer())) {
            if (c == PlayerTeleportEvent.TeleportCause.COMMAND
                    || c == PlayerTeleportEvent.TeleportCause.ENDER_PEARL) e.setCancelled(true);
            return;
        }
        exempt(e.getPlayer(), 3000);
        get(e.getPlayer()).safe = null;
    }

    @EventHandler
    public void onVelocity(PlayerVelocityEvent e) { exempt(e.getPlayer(), 3000); }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) { exempt(e.getPlayer(), 3000); }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        exempt(e.getPlayer(), 3000);
        get(e.getPlayer()).safe = null;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) { data.remove(e.getPlayer().getUniqueId()); }

    // Frozen players can't be hurt and can't hit others
    @EventHandler(ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && isFrozen(p)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p && isFrozen(p)) e.setCancelled(true);
    }
}
