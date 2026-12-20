package pl.weryfikacja;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Input;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;

public class WeryfikacjaPlugin extends JavaPlugin implements Listener {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private final Map<UUID, State> pending = new HashMap<>();

    private int reqMove, reqMouse, timeoutSeconds;
    private double minDegrees;
    private long cooldownMs;
    private boolean blockChat, blockCommands;

    private static class State {
        int move, mouse;
        boolean fwd, back, left, right;
        float lastYaw, lastPitch;
        long lastMoveAt, lastMouseAt;
        final long joinedAt = System.currentTimeMillis();

        void resetBaseline(Location l) {
            lastYaw = l.getYaw();
            lastPitch = l.getPitch();
        }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        Bukkit.getPluginManager().registerEvents(this, this);

        // odswiezanie action bara + sprawdzanie timeoutu
        Bukkit.getScheduler().runTaskTimer(this, this::tick, 10L, 10L);

        // gracze online po /reload
        for (Player p : Bukkit.getOnlinePlayers()) startVerification(p);
    }

    private void loadSettings() {
        FileConfiguration c = getConfig();
        reqMove = Math.max(1, c.getInt("required-move", 5));
        reqMouse = Math.max(1, c.getInt("required-mouse", 5));
        minDegrees = c.getDouble("min-mouse-degrees", 8.0);
        cooldownMs = c.getLong("cooldown-ms", 150);
        timeoutSeconds = c.getInt("timeout-seconds", 30);
        blockChat = c.getBoolean("block-chat", true);
        blockCommands = c.getBoolean("block-commands", true);
    }

    private Component msg(String key) {
        return LEGACY.deserialize(getConfig().getString("messages." + key, key));
    }

    private void startVerification(Player p) {
        if (p.hasPermission("weryfikacja.bypass")) return;
        State s = new State();
        s.resetBaseline(p.getLocation());
        Input in = p.getCurrentInput();
        s.fwd = in.isForward(); s.back = in.isBackward();
        s.left = in.isLeft(); s.right = in.isRight();
        pending.put(p.getUniqueId(), s);
        p.closeInventory();
    }

    private void verify(Player p) {
        State s = pending.remove(p.getUniqueId());
        if (s == null) return;
        p.sendActionBar(msg("verified-actionbar"));
        p.sendMessage(msg("verified-chat"));
    }

    private boolean isPending(Player p) {
        return pending.containsKey(p.getUniqueId());
    }

    private void tick() {
        long now = System.currentTimeMillis();
        for (UUID id : new ArrayList<>(pending.keySet())) {
            Player p = Bukkit.getPlayer(id);
            State s = pending.get(id);
            if (p == null || s == null) { pending.remove(id); continue; }

            if (timeoutSeconds > 0 && now - s.joinedAt > timeoutSeconds * 1000L) {
                pending.remove(id);
                p.kick(msg("kick"));
                continue;
            }

            String bar = getConfig().getString("messages.actionbar", "")
                    .replace("{move}", String.valueOf(s.move))
                    .replace("{req_move}", String.valueOf(reqMove))
                    .replace("{mouse}", String.valueOf(s.mouse))
                    .replace("{req_mouse}", String.valueOf(reqMouse));
            p.sendActionBar(LEGACY.deserialize(bar));
        }
    }

    // ---------- zdarzenia ----------

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        startVerification(e.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        pending.remove(e.getPlayer().getUniqueId());
    }

    // po teleporcie (np. na spawn lobby) resetujemy punkt odniesienia,
    // zeby teleport nie zaliczyl ruchu/myszy
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        State s = pending.get(e.getPlayer().getUniqueId());
        if (s != null) s.resetBaseline(e.getTo());
    }

    // KLAWIATURA: liczymy tylko nacisniecia W/A/S/D (nie spadanie, popchniecia, teleporty)
    @EventHandler(priority = EventPriority.MONITOR)
    public void onInput(PlayerInputEvent e) {
        Player p = e.getPlayer();
        State s = pending.get(p.getUniqueId());
        if (s == null) return;

        Input in = e.getInput();
        long now = System.currentTimeMillis();

        boolean pressed = (in.isForward() && !s.fwd)
                || (in.isBackward() && !s.back)
                || (in.isLeft() && !s.left)
                || (in.isRight() && !s.right);

        s.fwd = in.isForward(); s.back = in.isBackward();
        s.left = in.isLeft(); s.right = in.isRight();

        if (pressed && s.move < reqMove && now - s.lastMoveAt >= cooldownMs) {
            s.move++;
            s.lastMoveAt = now;
            checkDone(p, s);
        }
    }

    // MYSZ: liczymy obrot kamery
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        State s = pending.get(p.getUniqueId());
        if (s == null) return;

        Location to = e.getTo();
        long now = System.currentTimeMillis();

        float dYaw = Math.abs(((to.getYaw() - s.lastYaw + 540f) % 360f) - 180f);
        float dPitch = Math.abs(to.getPitch() - s.lastPitch);
        if (s.mouse < reqMouse
                && Math.max(dYaw, dPitch) >= minDegrees
                && now - s.lastMouseAt >= cooldownMs) {
            s.mouse++;
            s.lastMouseAt = now;
            s.lastYaw = to.getYaw();
            s.lastPitch = to.getPitch();
            checkDone(p, s);
        }
    }

    private void checkDone(Player p, State s) {
        if (s.move >= reqMove && s.mouse >= reqMouse) verify(p);
    }

    // ---------- blokady dla niezweryfikowanych ----------

    private void deny(Player p) {
        p.sendMessage(msg("blocked"));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onChat(io.papermc.paper.event.player.AsyncChatEvent e) {
        if (blockChat && isPending(e.getPlayer())) {
            e.setCancelled(true);
            deny(e.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        if (blockCommands && isPending(e.getPlayer())) {
            e.setCancelled(true);
            deny(e.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent e) {
        if (isPending(e.getPlayer())) {
            e.setUseInteractedBlock(Event.Result.DENY);
            e.setUseItemInHand(Event.Result.DENY);
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteractEntity(PlayerInteractEntityEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBreak(BlockBreakEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlace(BlockPlaceEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrop(PlayerDropItemEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInvClick(InventoryClickEvent e) {
        if (e.getWhoClicked() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamaged(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamageOthers(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPickup(EntityPickupItemEvent e) {
        if (e.getEntity() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onHunger(FoodLevelChangeEvent e) {
        if (e.getEntity() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInvOpen(InventoryOpenEvent e) {
        if (e.getPlayer() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onHeld(PlayerItemHeldEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSwap(PlayerSwapHandItemsEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onConsume(PlayerItemConsumeEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBucketFill(PlayerBucketFillEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onFish(PlayerFishEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onArmorStand(PlayerArmorStandManipulateEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBed(PlayerBedEnterEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInvDrag(InventoryDragEvent e) {
        if (e.getWhoClicked() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onHangingBreak(HangingBreakByEntityEvent e) {
        if (e.getRemover() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onVehicle(VehicleEnterEvent e) {
        if (e.getEntered() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onProjectile(ProjectileLaunchEvent e) {
        if (e.getEntity().getShooter() instanceof Player p && isPending(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEditBook(PlayerEditBookEvent e) {
        if (isPending(e.getPlayer())) e.setCancelled(true);
    }

    // ukryj liste komend (tab-complete) przed weryfikacja
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCommandSend(PlayerCommandSendEvent e) {
        if (isPending(e.getPlayer())) e.getCommands().clear();
    }

    // ---------- komenda ----------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!sender.hasPermission("weryfikacja.admin")) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            loadSettings();
            sender.sendMessage(msg("reloaded"));
            return true;
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("verify")) {
            Player t = Bukkit.getPlayerExact(args[1]);
            if (t == null) {
                sender.sendMessage(msg("player-not-found"));
                return true;
            }
            verify(t);
            sender.sendMessage(LEGACY.deserialize(
                    getConfig().getString("messages.verified-by-admin", "")
                            .replace("{player}", t.getName())));
            return true;
        }
        sender.sendMessage(Component.text("/weryfikacja <reload|verify <gracz>>"));
        return true;
    }
}
