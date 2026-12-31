package evergreen.Mountables;

import evergreen.Mountables.MovementControllers.AquaticMountController;
import evergreen.Mountables.MovementControllers.LandMountController;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Input;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boss;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.HappyGhast;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Llama;
import org.bukkit.entity.Marker;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Steerable;
import org.bukkit.entity.Tameable;
import org.bukkit.entity.Vehicle;
import org.bukkit.entity.WaterMob;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

public final class EvergreenMountables extends JavaPlugin implements Listener {
    private static final Set<EntityType> NON_WATER_AQUATIC_TYPES = EnumSet.of(
            EntityType.AXOLOTL,
            EntityType.TURTLE,
            EntityType.FROG,
            EntityType.DROWNED
    );

    private static final Set<EntityType> BLOCKED_TYPES = EnumSet.of(
            EntityType.WARDEN,
            EntityType.WITHER,
            EntityType.ENDER_DRAGON,
            EntityType.ELDER_GUARDIAN,
            EntityType.ARMOR_STAND,
            EntityType.VILLAGER,
            EntityType.WANDERING_TRADER
    );

    private final Map<UUID, RideSession> rides = new HashMap<>();
    private final Map<UUID, UUID> mountToRider = new HashMap<>();
    private final Map<UUID, Boolean> originalAwareness = new HashMap<>();
    private final LandMountController landController = new LandMountController();
    private final AquaticMountController aquaticController = new AquaticMountController();
    private NamespacedKey restoreAwareKey;

    @Override
    public void onEnable() {
        this.restoreAwareKey = new NamespacedKey(this, "restore_aware");
        this.getServer().getPluginManager().registerEvents(this, this);
        this.getServer().getScheduler().runTaskTimer(this, this::tickRiding, 1L, 1L);
    }

    @Override
    public void onDisable() {
        for (UUID playerId : List.copyOf(this.rides.keySet())) {
            this.dismountAndEndRide(playerId);
        }
        for (Map.Entry<UUID, Boolean> entry : List.copyOf(this.originalAwareness.entrySet())) {
            Entity entity = this.getServer().getEntity(entry.getKey());
            if (entity instanceof Mob mob) {
                this.restoreAwareness(mob, entry.getValue());
            }
        }
        this.rides.clear();
        this.mountToRider.clear();
        this.originalAwareness.clear();
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onRightClickMob(PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Player player = event.getPlayer();
        Entity clicked = event.getRightClicked();

        if (!this.isEligibleMountEntity(player, clicked)) {
            return;
        }
        LivingEntity mount = (LivingEntity) clicked;

        if (!player.getInventory().getItemInMainHand().isEmpty()) {
            return;
        }
        // Let vanilla handle unleashing leashed mobs and leashing with an offhand lead
        if (mount.isLeashed() || player.getInventory().getItemInOffHand().getType() == Material.LEAD) {
            return;
        }
        // Let players shift-right-click a tamed Llama to open its inventory/carpet UI
        if (clicked instanceof Llama && player.isSneaking()) {
            return;
        }
        if (!this.canRide(player, clicked)) {
            return;
        }
        if (player.getVehicle() != null) {
            return;
        }
        if (!mount.getPassengers().isEmpty()) {
            return;
        }
        if (!ClaimProtectionHook.canMount(player, clicked, event)) {
            return;
        }

        UUID playerId = player.getUniqueId();
        if (this.rides.containsKey(playerId)) {
            this.dismountAndEndRide(playerId);
        }

        UUID mountId = mount.getUniqueId();
        Boolean originalAware = null;
        if (mount instanceof Mob mob) {
            originalAware = this.originalAwareness.computeIfAbsent(mountId, ignored -> mob.isAware());
            this.markPendingRestore(mob, originalAware);
            mob.setTarget(null);
            mob.setAware(false);
        }

        if (!mount.addPassenger(player)) {
            if (mount instanceof Mob mob && originalAware != null) {
                this.originalAwareness.remove(mountId);
                this.restoreAwareness(mob, originalAware);
            }
            return;
        }

        this.rides.put(playerId, new RideSession(mountId, mount, originalAware));
        this.mountToRider.put(mountId, playerId);
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDismount(EntityDismountEvent event) {
        Entity entity = event.getEntity();
        if (!(entity instanceof Player player)) {
            return;
        }
        RideSession session = this.rides.get(player.getUniqueId());
        if (session == null) {
            return;
        }
        if (!session.mountId().equals(event.getDismounted().getUniqueId())) {
            return;
        }
        this.endRide(player.getUniqueId(), event.getDismounted());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        this.dismountAndEndRide(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        if (!this.rides.containsKey(playerId)) {
            return;
        }
        this.dismountAndEndRide(playerId);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        for (Entity entity : event.getChunk().getEntities()) {
            UUID entityId = entity.getUniqueId();
            UUID riderId = this.mountToRider.get(entityId);
            if (riderId != null) {
                this.dismountAndEndRide(riderId, entity);
            } else if (entity instanceof Mob mob) {
                Boolean original = this.originalAwareness.remove(entityId);
                if (original != null) {
                    this.restoreAwareness(mob, original);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDeath(EntityDeathEvent event) {
        LivingEntity entity = event.getEntity();
        UUID entityId = entity.getUniqueId();
        UUID riderId = this.mountToRider.get(entityId);
        if (riderId != null) {
            this.dismountAndEndRide(riderId, entity);
        } else if (entity instanceof Mob mob) {
            Boolean original = this.originalAwareness.remove(entityId);
            if (original != null) {
                this.restoreAwareness(mob, original);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        // Crash-recovery safeguard: if a server crashed mid-ride, restore original awareness on load
        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof Mob mob)) {
                continue;
            }
            if (this.mountToRider.containsKey(mob.getUniqueId())) {
                continue;
            }
            PersistentDataContainer pdc = mob.getPersistentDataContainer();
            Byte saved = pdc.get(this.restoreAwareKey, PersistentDataType.BYTE);
            if (saved != null) {
                mob.setAware(saved != 0);
                pdc.remove(this.restoreAwareKey);
            }
        }
    }

    private boolean isEligibleMountEntity(Player player, Entity clicked) {
        if (clicked == null || !clicked.isValid() || clicked.isDead()) {
            return false;
        }
        // Block non-living, display/marker/interaction, players, armor stands, NPCs, bosses, villagers
        if (clicked instanceof Player
                || clicked instanceof Display
                || clicked instanceof Interaction
                || clicked instanceof Marker
                || clicked instanceof ArmorStand
                || clicked instanceof Boss) {
            return false;
        }
        if (clicked.hasMetadata("NPC")) {
            return false;
        }
        if (BLOCKED_TYPES.contains(clicked.getType())) {
            return false;
        }
        if (!(clicked instanceof LivingEntity)) {
            return false;
        }
        // Let vanilla handle vanilla rideable mounts (taming, saddles, harnesses, etc.),
        // except Llamas (which cannot be steered in vanilla and are explicitly supported via evergreen.mobriding.llama)
        if (!(clicked instanceof Llama)
                && (clicked instanceof AbstractHorse
                || clicked instanceof Steerable
                || clicked instanceof HappyGhast
                || clicked instanceof Vehicle)) {
            return false;
        }
        // Never allow mounting another player's tamed pet
        if (clicked instanceof Tameable tameable && tameable.isTamed()) {
            UUID ownerId = tameable.getOwnerUniqueId();
            if (ownerId == null || !ownerId.equals(player.getUniqueId())) {
                return false;
            }
        }
        return true;
    }

    private void tickRiding() {
        for (UUID playerId : List.copyOf(this.rides.keySet())) {
            RideSession session = this.rides.get(playerId);
            if (session == null) {
                continue;
            }
            Player player = this.getServer().getPlayer(playerId);
            if (player == null || !player.isOnline()) {
                this.dismountAndEndRide(playerId);
                continue;
            }
            Entity vehicle = player.getVehicle();
            if (!(vehicle instanceof LivingEntity mount) || !vehicle.getUniqueId().equals(session.mountId())) {
                this.endRide(playerId, null);
                continue;
            }
            if (!mount.isValid() || mount.isDead()) {
                this.dismountAndEndRide(playerId, mount);
                continue;
            }
            Input input = player.getCurrentInput();
            if (this.shouldUseAquaticController(mount)) {
                this.aquaticController.tick(player, mount, input);
            } else {
                this.landController.tick(player, mount, input);
            }
        }
    }

    private boolean shouldUseAquaticController(LivingEntity mount) {
        if (mount instanceof WaterMob) {
            return true;
        }
        if (!NON_WATER_AQUATIC_TYPES.contains(mount.getType())) {
            return false;
        }
        return mount.isInWater() || mount.isInBubbleColumn();
    }

    private boolean canRide(Player player, Entity mount) {
        if (player.hasPermission("evergreen.mobriding.*")) {
            return true;
        }
        String mobName = mount.getType().name().toLowerCase(Locale.ROOT);
        if (player.hasPermission("evergreen.mobriding." + mobName)) {
            return true;
        }
        if (mount.getType() == EntityType.MOOSHROOM && player.hasPermission("evergreen.mobriding.mushroom_cow")) {
            return true;
        }
        if (mount.getType() == EntityType.TRADER_LLAMA && player.hasPermission("evergreen.mobriding.llama")) {
            return true;
        }
        return false;
    }

    private void dismountAndEndRide(UUID playerId) {
        this.dismountAndEndRide(playerId, null);
    }

    private void dismountAndEndRide(UUID playerId, Entity knownMount) {
        RideSession session = this.rides.get(playerId);
        Player player = this.getServer().getPlayer(playerId);
        Entity mount = knownMount != null ? knownMount : this.resolveMount(session);

        if (player != null) {
            if (session != null && player.getVehicle() != null
                    && player.getVehicle().getUniqueId().equals(session.mountId())) {
                player.leaveVehicle();
            }
            if (mount != null && mount.getPassengers().contains(player)) {
                mount.removePassenger(player);
            }
        }
        this.endRide(playerId, mount);
    }

    private void endRide(UUID playerId, Entity knownMount) {
        RideSession session = this.rides.remove(playerId);
        if (session == null) {
            return;
        }
        UUID mountId = session.mountId();
        this.mountToRider.remove(mountId, playerId);
        this.landController.clearMount(mountId);

        Boolean original = this.originalAwareness.remove(mountId);
        if (original == null) {
            original = session.originalAware();
        }
        Entity mount = knownMount != null ? knownMount : this.resolveMount(session);
        if (mount instanceof Mob mob && original != null) {
            this.restoreAwareness(mob, original);
        }
    }

    private Entity resolveMount(RideSession session) {
        if (session == null) {
            return null;
        }
        Entity live = this.getServer().getEntity(session.mountId());
        if (live != null) {
            return live;
        }
        return session.mountRef();
    }

    private void markPendingRestore(Mob mob, boolean originalAware) {
        mob.getPersistentDataContainer().set(
                this.restoreAwareKey,
                PersistentDataType.BYTE,
                (byte) (originalAware ? 1 : 0)
        );
    }

    private void restoreAwareness(Mob mob, boolean originalAware) {
        mob.setAware(originalAware);
        mob.getPersistentDataContainer().remove(this.restoreAwareKey);
    }

    private record RideSession(UUID mountId, LivingEntity mountRef, Boolean originalAware) {
    }
}
