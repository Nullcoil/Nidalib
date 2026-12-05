package net.nullcoil.nidalib.climbing;

import net.minecraft.core.Direction;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.control.MoveControl;
import net.minecraft.world.phys.Vec3;

/**
 * Move control for mobs that can climb (see {@link WallClimbers}). Nidalib puts it on them
 * automatically. Walking, it's vanilla's. Climbing, it steers along the surface toward where it
 * wants to go, pressed against it so it stays on, and turns to face its way in its frame
 * ({@link ClimbBody#steer}).
 *
 * <p>It also runs the climbing logic every tick ({@link WallClimbing#serverTick}), telling it
 * which face its path wants next and whether the next step is a leap. In the air on a leap it
 * doesn't steer at all. A mob with its own move control should extend this one and
 * call {@code super.tick()}, or call {@code serverTick} itself.
 */
public class WallClimberMoveControl<T extends Mob> extends MoveControl<T> {
    public WallClimberMoveControl(T mob) {
        super(mob);
    }

    @Override
    public void tick() {
        WallClimbing climbing = WallClimbing.get(this.mob);
        if (climbing == null) {
            super.tick();
            return;
        }
        boolean moving = this.operation == Operation.MOVE_TO;
        Vec3 want = moving ? new Vec3(this.wantedX - this.mob.getX(), this.wantedY - this.mob.getY(), this.wantedZ - this.mob.getZ()) : null;
        Direction wantedFace = null;
        boolean leapStep = false;
        if (moving && this.mob.getNavigation() instanceof WallClimberNavigation navigation) {
            wantedFace = navigation.getWantedFace();
            leapStep = navigation.isLeapStep();
        }

        climbing.serverTick(want, wantedFace, leapStep);
        ClimbBody body = climbing.body();
        if (!body.isClimbing() && !body.isLeaping()) {
            super.tick();
            return;
        }

        // Climbing or leaping: no walking input; climbing sets velocity directly, a leap is ballistic
        this.operation = Operation.WAIT;
        this.mob.setSpeed(0.0F);
        this.mob.setXxa(0.0F);
        this.mob.setYya(0.0F);
        this.mob.setZza(0.0F);
        if (body.isLeaping()) return;

        double speed = this.speedModifier * this.mob.getAttributeValue(Attributes.MOVEMENT_SPEED) * climbing.getSettings().speedFactor();
        climbing.body().steer(want, speed);
    }
}
