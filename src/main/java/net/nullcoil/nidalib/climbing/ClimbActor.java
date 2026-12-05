package net.nullcoil.nidalib.climbing;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * What {@link ClimbBody} needs from the thing that climbs: its body, its synced climbing state,
 * and the blocks around it. {@link WallClimbing} provides it for a mob; tests can provide it for
 * a stand-in, so the same climbing code runs in both.
 */
public interface ClimbActor {
    /** Feet: the bottom centre of its axis-aligned box. */
    Vec3 position();

    void setPosition(Vec3 pos);

    Vec3 velocity();

    void setVelocity(Vec3 velocity);

    double width();

    double height();

    boolean onGround();

    float stepHeight();

    /** Its jump strength attribute (vanilla 0.42): how far it can leap ({@link Leaps}). */
    double jumpStrength();

    /** Facing ({@code yRot}). */
    float yaw();

    /** Body yaw ({@code yBodyRot}): what its model and box turn by. */
    float bodyYaw();

    /** Sets its facing and body yaw, and its head yaw too if {@code head}. */
    void setYaw(float yaw, boolean head);

    /** Synced: the face it's on ({@code DOWN} = floor). */
    Direction surface();

    void setSurface(Direction surface);

    /** Synced: its up (unit). */
    Vec3 normal();

    void setNormal(Vec3 normal);

    /** Synced: how its box is turned. */
    Quat boxRotation();

    void setBoxRotation(Quat rotation);

    ClimbSettings settings();

    /** Collision boxes of the blocks in this area, in world coordinates. */
    List<AABB> blockBoxes(AABB area);

    /** Collision boxes of solid entities in this area (boats, shulkers). */
    List<AABB> entityBoxes(AABB area);

    void resetFallDistance();

    /** Drop whatever path it's following (it let go, so the plan is void). */
    void stopNavigation();
}
