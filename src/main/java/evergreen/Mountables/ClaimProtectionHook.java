package evergreen.Mountables;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;
import java.util.function.Supplier;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.plugin.Plugin;

/**
 * Soft reflection hooks for GriefPrevention and WorldGuard so players cannot
 * mount or steal mobs from untrusted claims or protected regions.
 */
final class ClaimProtectionHook {
    private ClaimProtectionHook() {
    }

    static boolean canMount(Player player, Entity mount, Event triggeringEvent) {
        if (!checkGriefPrevention(player, mount.getLocation(), triggeringEvent)) {
            return false;
        }
        return checkWorldGuard(player, mount.getLocation());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean checkGriefPrevention(Player player, Location location, Event triggeringEvent) {
        Plugin gpPlugin = Bukkit.getPluginManager().getPlugin("GriefPrevention");
        if (gpPlugin == null || !gpPlugin.isEnabled()) {
            return true;
        }
        try {
            Class<?> gpClass = gpPlugin.getClass();
            Field instanceField = gpClass.getField("instance");
            Object gpInstance = instanceField.get(null);
            if (gpInstance == null) {
                gpInstance = gpPlugin;
            }
            Field dataStoreField = gpClass.getField("dataStore");
            Object dataStore = dataStoreField.get(gpInstance);
            if (dataStore == null) {
                return true;
            }

            // Respect admin /ignoreclaims toggle
            try {
                Method getPlayerData = dataStore.getClass().getMethod("getPlayerData", UUID.class);
                Object playerData = getPlayerData.invoke(dataStore, player.getUniqueId());
                if (playerData != null) {
                    Field ignoreClaimsField = playerData.getClass().getField("ignoreClaims");
                    if (ignoreClaimsField.getBoolean(playerData)) {
                        return true;
                    }
                }
            } catch (ReflectiveOperationException ignored) {
            }

            Class<?> claimClass = Class.forName("me.ryanhamshire.GriefPrevention.Claim");
            Method getClaimAt = dataStore.getClass().getMethod("getClaimAt", Location.class, boolean.class, claimClass);
            Object claim = getClaimAt.invoke(dataStore, location, false, null);
            if (claim == null) {
                return true;
            }

            // Prefer modern Claim.checkPermission(Player, ClaimPermission.Inventory, Event)
            try {
                Class<? extends Enum> permClass = (Class<? extends Enum>) Class.forName("me.ryanhamshire.GriefPrevention.ClaimPermission");
                Object inventoryPerm = Enum.valueOf(permClass, "Inventory");
                Method checkPerm = claimClass.getMethod("checkPermission", Player.class, permClass, Event.class);
                Object denial = checkPerm.invoke(claim, player, inventoryPerm, triggeringEvent);
                if (denial instanceof Supplier<?> supplier) {
                    return supplier.get() == null;
                }
                return denial == null;
            } catch (NoSuchMethodException | ClassNotFoundException fallback) {
                Method allowContainers = claimClass.getMethod("allowContainers", Player.class);
                Object denial = allowContainers.invoke(claim, player);
                return denial == null;
            }
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean checkWorldGuard(Player player, Location location) {
        Plugin wgPlugin = Bukkit.getPluginManager().getPlugin("WorldGuard");
        if (wgPlugin == null || !wgPlugin.isEnabled()) {
            return true;
        }
        try {
            Class<?> wgClass = Class.forName("com.sk89q.worldguard.WorldGuard");
            Object wgInstance = wgClass.getMethod("getInstance").invoke(null);
            Object platform = wgInstance.getClass().getMethod("getPlatform").invoke(wgInstance);

            Class<?> wgBukkitPluginClass = Class.forName("com.sk89q.worldguard.bukkit.WorldGuardPlugin");
            Object wgBukkitPlugin = wgBukkitPluginClass.getMethod("inst").invoke(null);
            Object localPlayer = wgBukkitPluginClass.getMethod("wrapPlayer", Player.class).invoke(wgBukkitPlugin, player);

            Class<?> bukkitAdapterClass = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter");
            Object adaptedWorld = bukkitAdapterClass.getMethod("adapt", World.class).invoke(null, location.getWorld());
            Object adaptedLoc = bukkitAdapterClass.getMethod("adapt", Location.class).invoke(null, location);

            Class<?> localPlayerClass = Class.forName("com.sk89q.worldguard.LocalPlayer");
            Class<?> weWorldClass = Class.forName("com.sk89q.worldedit.world.World");
            Object sessionManager = platform.getClass().getMethod("getSessionManager").invoke(platform);
            boolean hasBypass = (Boolean) sessionManager.getClass()
                    .getMethod("hasBypass", localPlayerClass, weWorldClass)
                    .invoke(sessionManager, localPlayer, adaptedWorld);
            if (hasBypass) {
                return true;
            }

            Object regionContainer = platform.getClass().getMethod("getRegionContainer").invoke(platform);
            Object query = regionContainer.getClass().getMethod("createQuery").invoke(regionContainer);

            Class<?> flagsClass = Class.forName("com.sk89q.worldguard.protection.flags.Flags");
            Class<?> stateFlagClass = Class.forName("com.sk89q.worldguard.protection.flags.StateFlag");
            Class<?> stateEnumClass = Class.forName("com.sk89q.worldguard.protection.flags.StateFlag$State");
            Object denyState = Enum.valueOf(stateEnumClass.asSubclass(Enum.class), "DENY");
            Object rideFlag = flagsClass.getField("RIDE").get(null);
            Object interactFlag = flagsClass.getField("INTERACT").get(null);

            Class<?> weLocClass = Class.forName("com.sk89q.worldedit.util.Location");
            Class<?> regionAssociableClass = Class.forName("com.sk89q.worldguard.protection.association.RegionAssociable");
            Class<?> stateFlagArrayClass = Array.newInstance(stateFlagClass, 0).getClass();
            Method queryState = query.getClass().getMethod("queryState", weLocClass, regionAssociableClass, stateFlagArrayClass);
            Method testBuild = query.getClass().getMethod("testBuild", weLocClass, regionAssociableClass, stateFlagArrayClass);

            // Block if either RIDE or INTERACT is explicitly set to DENY
            Object rideArr = Array.newInstance(stateFlagClass, 1);
            Array.set(rideArr, 0, rideFlag);
            if (denyState.equals(queryState.invoke(query, adaptedLoc, localPlayer, rideArr))) {
                return false;
            }

            Object interactArr = Array.newInstance(stateFlagClass, 1);
            Array.set(interactArr, 0, interactFlag);
            if (denyState.equals(queryState.invoke(query, adaptedLoc, localPlayer, interactArr))) {
                return false;
            }

            // Use testBuild so unset flags outside WorldGuard regions (wilderness / GP claims) are allowed,
            // while protected WorldGuard regions (e.g. Spawn) remain blocked unless RIDE or INTERACT is ALLOW.
            Object bothArr = Array.newInstance(stateFlagClass, 2);
            Array.set(bothArr, 0, rideFlag);
            Array.set(bothArr, 1, interactFlag);
            return Boolean.TRUE.equals(testBuild.invoke(query, adaptedLoc, localPlayer, bothArr));
        } catch (Throwable ignored) {
            return true;
        }
    }
}
