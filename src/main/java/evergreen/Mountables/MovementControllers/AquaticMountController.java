package evergreen.Mountables.MovementControllers;

import org.bukkit.Input;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.entity.Dolphin;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

public final class AquaticMountController {
    private static final double DOLPHIN_WATER_CORRECTION = 0.35;
    private static final double MAX_EFFECTIVE_SPEED_ATTR = 0.8;
    private static final double MAX_DOLPHIN_HORIZONTAL_SPEED = 0.55;
    private static final double MAX_AQUATIC_HORIZONTAL_SPEED = 0.35;
    private static final double MAX_WATER_VERTICAL_SPEED = 0.35;
    private static final double MAX_BREACH_UPWARD_SPEED = 0.32;
    private static final double MAX_BREACH_HORIZONTAL_SPEED = 0.45;
    private static final int DOLPHIN_LOW_AIR_THRESHOLD = 150;

    public void tick(Player rider, LivingEntity mount, Input input) {
        boolean inWater = mount.isInWater() || mount.isInBubbleColumn();

        if (!inWater) {
            this.handleOutOfWater(rider, mount);
            return;
        }

        double forward = LandMountController.axis(input.isForward(), input.isBackward());
        double strafe = LandMountController.axis(input.isLeft(), input.isRight()) * 0.5;
        float pitch = rider.getLocation().getPitch();
        double vertical = -((double) pitch / 90.0);

        if (forward == 0.0) {
            strafe *= 0.5;
            vertical = 0.0;
        } else if (forward < 0.0) {
            forward = 0.0;
            vertical = 0.0;
        }

        double modifier = this.getControllerModifier(mount);
        forward *= modifier;
        strafe *= modifier;
        vertical *= modifier;

        double acceleration = this.getWaterAcceleration(mount, modifier) * this.getWaterCorrection(mount);
        Vector impulse = LandMountController.relativeInputToWorld(
                strafe, vertical, forward, rider.getLocation().getYaw(), acceleration
        );
        Vector velocity = mount.getVelocity().add(impulse);

        if (mount instanceof Dolphin dolphin) {
            this.applyDolphinBuoyancyAndLowAirAssist(dolphin, velocity, pitch);
        }

        double maxHoriz = mount instanceof Dolphin ? MAX_DOLPHIN_HORIZONTAL_SPEED : MAX_AQUATIC_HORIZONTAL_SPEED;
        boolean nearSurface = !mount.getEyeLocation().clone().add(0.0, 0.75, 0.0).getBlock().isLiquid();
        if (nearSurface && velocity.getY() > 0.0) {
            velocity.setY(Math.min(velocity.getY(), MAX_BREACH_UPWARD_SPEED));
            maxHoriz = Math.min(maxHoriz, MAX_BREACH_HORIZONTAL_SPEED);
        } else {
            velocity.setY(LandMountController.clamp(velocity.getY(), -MAX_WATER_VERTICAL_SPEED, MAX_WATER_VERTICAL_SPEED));
        }
        LandMountController.clampHorizontal(velocity, maxHoriz);

        mount.setVelocity(velocity);
        mount.setRotation(rider.getLocation().getYaw(), pitch);
    }

    private void handleOutOfWater(Player rider, LivingEntity mount) {
        Vector velocity = mount.getVelocity();
        if (mount.isOnGround()) {
            // Prevent fish/dolphins/squids from sliding across dry land
            velocity.setX(velocity.getX() * 0.4);
            velocity.setZ(velocity.getZ() * 0.4);
            if (Math.abs(velocity.getX()) < 0.01) {
                velocity.setX(0.0);
            }
            if (Math.abs(velocity.getZ()) < 0.01) {
                velocity.setZ(0.0);
            }
        } else {
            // Mid-air (e.g. dolphin surface breach): no mid-air propulsion, clamp breach speed
            if (velocity.getY() > MAX_BREACH_UPWARD_SPEED) {
                velocity.setY(MAX_BREACH_UPWARD_SPEED);
            }
            LandMountController.clampHorizontal(velocity, MAX_BREACH_HORIZONTAL_SPEED);
        }
        mount.setVelocity(velocity);
        mount.setRotation(rider.getLocation().getYaw(), Math.max(-30.0f, Math.min(30.0f, rider.getLocation().getPitch())));
    }

    private void applyDolphinBuoyancyAndLowAirAssist(Dolphin dolphin, Vector velocity, float riderPitch) {
        boolean blockedByCeiling = this.hasCeilingAbove(dolphin);
        if (dolphin.getRemainingAir() < DOLPHIN_LOW_AIR_THRESHOLD) {
            // Only assist surfacing when there is no solid ceiling overhead and the rider isn't diving down to escape.
            // Never lock out rider steering, avoiding ceiling softlocks.
            if (!blockedByCeiling && riderPitch < 20.0f) {
                velocity.setY(Math.max(velocity.getY(), 0.08));
            } else if (blockedByCeiling && velocity.getY() > 0.0) {
                velocity.setY(0.0);
            }
        } else if (!blockedByCeiling) {
            velocity.add(new Vector(0.0, 0.005, 0.0));
        }
    }

    private boolean hasCeilingAbove(LivingEntity mount) {
        BoundingBox box = mount.getBoundingBox();
        Location loc = mount.getLocation();
        int checkY1 = (int) Math.floor(box.getMaxY() + 0.15);
        int checkY2 = (int) Math.floor(box.getMaxY() + 1.0);
        int minX = (int) Math.floor(box.getMinX());
        int maxX = (int) Math.floor(box.getMaxX());
        int minZ = (int) Math.floor(box.getMinZ());
        int maxZ = (int) Math.floor(box.getMaxZ());

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                Block b1 = loc.getWorld().getBlockAt(x, checkY1, z);
                Block b2 = loc.getWorld().getBlockAt(x, checkY2, z);
                if (!b1.isPassable() || !b2.isPassable()) {
                    return true;
                }
            }
        }
        return false;
    }

    private double getWaterAcceleration(LivingEntity mount, double modifier) {
        AttributeInstance attribute = mount.getAttribute(Attribute.MOVEMENT_SPEED);
        double movementSpeed = attribute == null ? 0.1 : Math.min(attribute.getValue(), MAX_EFFECTIVE_SPEED_ATTR);
        return movementSpeed * modifier * 0.1;
    }

    private double getWaterCorrection(LivingEntity mount) {
        if (mount instanceof Dolphin) {
            return DOLPHIN_WATER_CORRECTION;
        }
        return 1.0;
    }

    private double getControllerModifier(LivingEntity mount) {
        return switch (mount.getType()) {
            case DOLPHIN -> 1.0;
            case AXOLOTL, FROG -> 0.5;
            case TURTLE -> 0.25;
            default -> 1.0;
        };
    }
}
