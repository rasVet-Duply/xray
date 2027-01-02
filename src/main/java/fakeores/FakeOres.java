package fakeores;

import io.papermc.paper.event.packet.PlayerChunkLoadEvent;
import java.security.SecureRandom;
import java.util.*;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class FakeOres extends JavaPlugin implements Listener {
    private static final String[] ORES = {"COAL", "IRON", "COPPER", "GOLD", "REDSTONE", "LAPIS", "DIAMOND", "EMERALD"};
    private static final Set<Material> HOSTS = EnumSet.of(Material.STONE, Material.DEEPSLATE, Material.TUFF,
            Material.GRANITE, Material.DIORITE, Material.ANDESITE);
    private static final BlockFace[] FACES = {BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH,
            BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST};

    private final Map<UUID, Deque<long[]>> queue = new HashMap<>();
    private final Map<UUID, Location> last = new HashMap<>();
    private double density;
    private int radius, maxY, perTick;
    private long salt;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        density = getConfig().getDouble("density");
        radius = getConfig().getInt("reveal-radius");
        maxY = getConfig().getInt("max-y");
        perTick = getConfig().getInt("chunks-per-tick");
        salt = getConfig().getLong("salt");
        if (salt == 0) {
            salt = new SecureRandom().nextLong();
            getConfig().set("salt", salt);
            saveConfig();
        }
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, this::tick, 1, 1);
    }

    private boolean active(Player p) {
        return p.getWorld().getEnvironment() == World.Environment.NORMAL && !p.hasPermission("fakeores.bypass");
    }

    /** Same answer every time for one position, based on world seed + secret salt. */
    private long hash(World w, int x, int y, int z) {
        long h = w.getSeed() ^ salt;
        h = (h ^ x) * 0x9E3779B97F4A7C15L;
        h = (h ^ y) * 0xC2B2AE3D27D4EB4FL;
        h = (h ^ z) * 0x165667B19E3779F9L;
        return h ^ (h >>> 32);
    }

    /** Fake ore for this position, or null if it must stay real. */
    private BlockData fake(World w, int x, int y, int z) {
        if (y <= w.getMinHeight() || y > maxY) return null;
        long h = hash(w, x, y, z);
        if (((h >>> 8) & 0xFFFFF) / (double) 0x100000 >= density) return null;
        if (!w.isChunkLoaded(x >> 4, z >> 4)) return null;
        Block b = w.getBlockAt(x, y, z);
        if (!HOSTS.contains(b.getType())) return null;
        for (BlockFace f : FACES) {
            int nx = x + f.getModX(), nz = z + f.getModZ();
            if (!w.isChunkLoaded(nx >> 4, nz >> 4) || !b.getRelative(f).getType().isOccluding()) return null;
        }
        String ore = ORES[(int) (h & 7)];
        return Material.valueOf((y < 0 ? "DEEPSLATE_" : "") + ore + "_ORE").createBlockData();
    }

    private boolean near(Location eye, int x, int y, int z) {
        int dx = x - eye.getBlockX(), dy = y - eye.getBlockY(), dz = z - eye.getBlockZ();
        return dx * dx + dy * dy + dz * dz <= radius * radius;
    }

    @EventHandler
    public void onChunk(PlayerChunkLoadEvent e) {
        if (!active(e.getPlayer())) return;
        queue.computeIfAbsent(e.getPlayer().getUniqueId(), k -> new ArrayDeque<>())
                .add(new long[]{e.getChunk().getX(), e.getChunk().getZ()});
    }

    private void tick() {
        for (Player p : getServer().getOnlinePlayers()) {
            if (!active(p)) continue;
            Location eye = p.getEyeLocation().toBlockLocation();
            eye.setYaw(0);
            eye.setPitch(0);
            if (!eye.equals(last.put(p.getUniqueId(), eye))) reveal(p, eye);

            Deque<long[]> q = queue.get(p.getUniqueId());
            for (int i = 0; q != null && i < perTick && !q.isEmpty(); i++) {
                long[] c = q.poll();
                sendChunk(p, eye, (int) c[0], (int) c[1]);
            }
        }
    }

    private void sendChunk(Player p, Location eye, int cx, int cz) {
        World w = p.getWorld();
        if (!w.isChunkLoaded(cx, cz)) return;
        Map<Location, BlockData> changes = new HashMap<>();
        for (int x = cx << 4; x < (cx << 4) + 16; x++)
            for (int z = cz << 4; z < (cz << 4) + 16; z++)
                for (int y = w.getMinHeight() + 1; y <= maxY; y++) {
                    BlockData d = fake(w, x, y, z);
                    if (d != null && !near(eye, x, y, z)) changes.put(new Location(w, x, y, z), d);
                }
        if (!changes.isEmpty()) p.sendMultiBlockChange(changes);
    }

    /** Real blocks inside the radius, fakes again just outside it. */
    private void reveal(Player p, Location eye) {
        World w = p.getWorld();
        Map<Location, BlockData> changes = new HashMap<>();
        int r = radius + 2;
        for (int dx = -r; dx <= r; dx++)
            for (int dy = -r; dy <= r; dy++)
                for (int dz = -r; dz <= r; dz++) {
                    int x = eye.getBlockX() + dx, y = eye.getBlockY() + dy, z = eye.getBlockZ() + dz;
                    BlockData d = fake(w, x, y, z);
                    if (d != null) changes.put(new Location(w, x, y, z),
                            near(eye, x, y, z) ? w.getBlockData(x, y, z) : d);
                }
        if (!changes.isEmpty()) p.sendMultiBlockChange(changes);
    }

    /** Blocks next to a new hole become visible, so send the real ones. */
    private void uncover(List<Block> broken) {
        List<Block> copy = new ArrayList<>(broken);
        getServer().getScheduler().runTask(this, () -> {
            for (Block b : copy)
                for (BlockFace f : FACES) {
                    Block n = b.getRelative(f);
                    for (Player p : n.getWorld().getPlayers())
                        if (p.getLocation().distanceSquared(n.getLocation()) < 128 * 128)
                            p.sendBlockChange(n.getLocation(), n.getBlockData());
                }
        });
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) { uncover(List.of(e.getBlock())); }

    @EventHandler(ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) { uncover(e.blockList()); }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) { uncover(e.blockList()); }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        queue.remove(e.getPlayer().getUniqueId());
        last.remove(e.getPlayer().getUniqueId());
    }
}
