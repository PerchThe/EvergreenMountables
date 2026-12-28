package evergreen.Mountables.MovementControllers;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Input;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

public final class LandMountController {
    private static final int COYOTE_TIME_TICKS = 4;
    private static final double REFERENCE_MOVEMENT_SPEED = 0.25;
    private static final double MAX_SPEED_FACTOR = 2.2;
    private static final double MAX_LAND_HORIZONTAL_SPEED = 0.70;
    private static final double MAX_WATER_HORIZONTAL_SPEED = 0.22;
    private static final double MAX_WATER_UPWARD_SPEED = 0.30;
    private static final int CRITICAL_DROWNING_AIR_TICKS = 60;

    private final Map<UUID, Integer> coyoteTicksRemaining = new HashMap<>();

    public void tick(Player rider, LivingEntity mount, Input input) {
        boolean inWater = mount.isInWater() || mount.isInBubbleColumn();

        // Safety ejection if a land mount is somehow trapped underwater and close to drowning
        if (inWater && mount.getRemainingAir() < CRITICAL_DROWNING_AIR_TICKS && mount.isUnderWater()) {
            rider.leaveVehicle();
            mount.removePassenger(rider);
            return;
        }

        double forward = axis(input.isForward(), input.isBackward()) * 0.5;
        double strafe = axis(input.isLeft(), input.isRight()) * 0.25;
        if (forward <= 0.0) {
            forward *= 0.5;
        }

        float yawOffset = 0.0f;
        if (strafe != 0.0) {
            if (forward == 0.0) {
                yawOffset += strafe > 0.0 ? -90.0f : 90.0f;
                forward = Math.abs(strafe * 2.0);
            } else {
                yawOffset += strafe > 0.0 ? -30.0f : 30.0f;
                strafe /= 2.0;
                if (forward < 0.0) {
                    yawOffset += strafe > 0.0 ? -110.0f : 110.0f;
                    forward *= -1.0;
                }
            }
        } else if (forward < 0.0) {
            yawOffset -= 180.0f;
            forward *= -1.0;
        }

        float yaw = rider.getLocation().getYaw() + yawOffset;
        UUID mountId = mount.getUniqueId();

        if (inWater) {
            double waterAccel = 0.025 * Math.min(getMovementSpeedFactor(mount), 1.5);
            Vector impulse = relativeInputToWorld(0.0, 0.0, forward, yaw, waterAccel);
            Vector velocity = mount.getVelocity().add(impulse);

            // Clamp horizontal swimming speed
            clampHorizontal(velocity, MAX_WATER_HORIZONTAL_SPEED);

            // Maintain buoyancy so land mounts float/swim instead of sinking & drowning
            boolean headSubmerged = mount.isUnderWater() || mount.getEyeLocation().getBlock().isLiquid();
            boolean midSubmerged = mount.getLocation().add(0.0, mount.getHeight() * 0.45, 0.0).getBlock().isLiquid();

            if (input.isJump()) {
                double swimUp = headSubmerged ? 0.16 : 0.26;
                velocity.setY(Math.min(Math.max(velocity.getY() + 0.05, swimUp), MAX_WATER_UPWARD_SPEED));
            } else if (headSubmerged) {
                velocity.setY(Math.min(Math.max(velocity.getY() + 0.03, 0.08), MAX_WATER_UPWARD_SPEED));
            } else if (midSubmerged) {
                velocity.setY(Math.min(Math.max(velocity.getY(), 0.04), MAX_WATER_UPWARD_SPEED));
            }

            this.coyoteTicksRemaining.remove(mountId);
            mount.setVelocity(velocity);
            mount.setRotation(yaw, rider.getLocation().getPitch());
            return;
        }

        double speedFactor = getMovementSpeedFactor(mount);
        Vector impulse = relativeInputToWorld(0.0, 0.0, forward, yaw, getBaseLandAcceleration(mount) * speedFactor);
        Vector velocity = mount.getVelocity().add(impulse);

        // Cap land horizontal speed cleanly to prevent runaway acceleration on slippery blocks or fast mobs
        double maxHorizontal = Math.min(MAX_LAND_HORIZONTAL_SPEED, 0.42 * Math.max(0.6, speedFactor));
        clampHorizontal(velocity, maxHorizontal);

        int coyoteTicks = mount.isOnGround() ? COYOTE_TIME_TICKS : this.coyoteTicksRemaining.getOrDefault(mountId, 0);
        if (input.isJump() && coyoteTicks > 0) {
            velocity.setY(Math.max(velocity.getY(), this.getJumpVelocity(mount)));
            this.coyoteTicksRemaining.remove(mountId);
        } else if (mount.isOnGround()) {
            this.coyoteTicksRemaining.put(mountId, COYOTE_TIME_TICKS);
        } else if (coyoteTicks > 1) {
            this.coyoteTicksRemaining.put(mountId, coyoteTicks - 1);
        } else {
            this.coyoteTicksRemaining.remove(mountId);
        }

        mount.setVelocity(velocity);
        mount.setRotation(yaw, rider.getLocation().getPitch());
    }

    private double getJumpVelocity(LivingEntity mount) {
        double jumpVelocity = 0.42;
        PotionEffect jumpBoost = mount.getPotionEffect(PotionEffectType.JUMP_BOOST);
        if (jumpBoost != null) {
            jumpVelocity += 0.1 * (double) (jumpBoost.getAmplifier() + 1);
        }
        return Math.min(jumpVelocity, 0.9);
    }

    public static double getLandAcceleration(LivingEntity mount) {
        return getBaseLandAcceleration(mount) * getMovementSpeedFactor(mount);
    }

    public static double getBaseLandAcceleration(LivingEntity mount) {
        if (!mount.isOnGround()) {
            return 0.02;
        }
        Material materialBelow = mount.getLocation().subtract(0.0, 0.5, 0.0).getBlock().getType();
        double friction = (double) materialBelow.getSlipperiness() * 0.91;
        double compensation = 0.16277137 / (friction * friction * friction);
        return Math.min(0.1 * compensation, 0.18);
    }

    private static double getMovementSpeedFactor(LivingEntity mount) {
        AttributeInstance attribute = mount.getAttribute(Attribute.MOVEMENT_SPEED);
        if (attribute == null) {
            return 1.0;
        }
        return clamp(attribute.getValue() / REFERENCE_MOVEMENT_SPEED, 0.25, MAX_SPEED_FACTOR);
    }

    static double clamp(double value, double minimum, double maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    static void clampHorizontal(Vector velocity, double maxSpeed) {
        double horizSq = velocity.getX() * velocity.getX() + velocity.getZ() * velocity.getZ();
        if (horizSq > maxSpeed * maxSpeed) {
            double scale = maxSpeed / Math.sqrt(horizSq);
            velocity.setX(velocity.getX() * scale);
            velocity.setZ(velocity.getZ() * scale);
        }
    }

    static Vector relativeInputToWorld(double strafe, double vertical, double forward, float yaw, double acceleration) {
        double lengthSquared = strafe * strafe + vertical * vertical + forward * forward;
        if (lengthSquared < 1.0E-7) {
            return new Vector();
        }
        if (lengthSquared > 1.0) {
            double normalization = 1.0 / Math.sqrt(lengthSquared);
            strafe *= normalization;
            vertical *= normalization;
            forward *= normalization;
        }
        double radians = Math.toRadians(yaw);
        double sin = Math.sin(radians);
        double cos = Math.cos(radians);
        forward *= acceleration;
        vertical *= acceleration;
        strafe *= acceleration;
        return new Vector(strafe * cos - forward * sin, vertical, forward * cos + strafe * sin);
    }

    static double axis(boolean positive, boolean negative) {
        if (positive == negative) {
            return 0.0;
        }
        return positive ? 1.0 : -1.0;
    }

    public void clearMount(UUID mountId) {
        this.coyoteTicksRemaining.remove(mountId);
    }
}
