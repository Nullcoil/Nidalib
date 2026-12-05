package net.nullcoil.nidalib.mixin.climbing;

import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.nullcoil.nidalib.climbing.WallClimbing;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
public abstract class WallClimberEntityMixin {
    @Shadow public abstract Vec3 position();
    @Shadow public abstract void setBoundingBox(AABB box);
    @Shadow protected abstract AABB makeBoundingBox(Vec3 pos);
    @Shadow public double xo;
    @Shadow public double yo;
    @Shadow public double zo;
    @Shadow public boolean noPhysics;

    /**
     * No gravity while it's climbing (it's held against its surface instead). Leaping it has
     * gravity, even though it may already be turned onto the face it's leaping at.
     */
    @Inject(method = "getGravity", at = @At("HEAD"), cancellable = true)
    private void nidalib$noGravityWhileClimbing(CallbackInfoReturnable<Double> cir) {
        WallClimbing climbing = WallClimbing.get((Entity) (Object) this);
        if (climbing != null && climbing.body().isClimbing()) cir.setReturnValue(0.0);
    }

    /** Its bounding box is the axis-aligned box around its oriented box (see {@link WallClimbing#getOrientedBox}). */
    @Inject(method = "makeBoundingBox(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/AABB;", at = @At("HEAD"), cancellable = true)
    private void nidalib$turnedBoundingBox(Vec3 pos, CallbackInfoReturnable<AABB> cir) {
        WallClimbing climbing = WallClimbing.get((Entity) (Object) this);
        if (climbing != null && climbing.hasOrientedBox()) cir.setReturnValue(climbing.makeBoundingBox(pos));
    }

    /**
     * It collides with its oriented box, not the box around it (see {@link WallClimbing#collide}).
     * {@code move} uses the result exactly as it uses vanilla's: sets the position, the collision
     * flags and {@code onGround} from it.
     */
    @Inject(method = "collide(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/Vec3;", at = @At("HEAD"), cancellable = true)
    private void nidalib$orientedCollide(Vec3 movement, CallbackInfoReturnable<Vec3> cir) {
        WallClimbing climbing = WallClimbing.get((Entity) (Object) this);
        if (climbing != null && climbing.hasOrientedBox()) cir.setReturnValue(climbing.collide(movement));
    }

    // ---- Eyes: inside its oriented box, along its "up" (see WallClimbing#getEyePosition)

    @Inject(method = "getEyePosition()Lnet/minecraft/world/phys/Vec3;", at = @At("HEAD"), cancellable = true)
    private void nidalib$turnedEyePosition(CallbackInfoReturnable<Vec3> cir) {
        WallClimbing climbing = WallClimbing.get((Entity) (Object) this);
        if (climbing != null && climbing.hasOrientedBox()) cir.setReturnValue(climbing.getEyePosition(this.position()));
    }

    @Inject(method = "getEyePosition(F)Lnet/minecraft/world/phys/Vec3;", at = @At("HEAD"), cancellable = true)
    private void nidalib$turnedEyePositionLerped(float partialTick, CallbackInfoReturnable<Vec3> cir) {
        WallClimbing climbing = WallClimbing.get((Entity) (Object) this);
        if (climbing != null && climbing.hasOrientedBox()) {
            Vec3 pos = this.position();
            Vec3 lerped = new Vec3(Mth.lerp(partialTick, this.xo, pos.x), Mth.lerp(partialTick, this.yo, pos.y), Mth.lerp(partialTick, this.zo, pos.z));
            cir.setReturnValue(climbing.getEyePosition(lerped));
        }
    }

    @Inject(method = "getEyeY", at = @At("HEAD"), cancellable = true)
    private void nidalib$turnedEyeY(CallbackInfoReturnable<Double> cir) {
        WallClimbing climbing = WallClimbing.get((Entity) (Object) this);
        if (climbing != null && climbing.hasOrientedBox()) cir.setReturnValue(climbing.getEyePosition(this.position()).y);
    }

    /**
     * Suffocation by volume: it's "in a wall" once more than
     * {@link net.nullcoil.nidalib.climbing.ClimbSettings#suffocationFill} of its oriented box is
     * inside suffocating blocks (see {@link WallClimbing#isSuffocating}).
     */
    @Inject(method = "isInWall", at = @At("HEAD"), cancellable = true)
    private void nidalib$turnedInWall(CallbackInfoReturnable<Boolean> cir) {
        WallClimbing climbing = WallClimbing.get((Entity) (Object) this);
        if (climbing == null || !climbing.hasOrientedBox() || this.noPhysics) return;
        cir.setReturnValue(climbing.isSuffocating());
    }

    /** Its surface or box rotation changed (on the client, from the server): rebuild the box in its new shape. */
    @Inject(method = "onSyncedDataUpdated(Lnet/minecraft/network/syncher/EntityDataAccessor;)V", at = @At("TAIL"))
    private void nidalib$refreshTurnedBox(EntityDataAccessor<?> accessor, CallbackInfo ci) {
        WallClimbing climbing = WallClimbing.get((Entity) (Object) this);
        if (climbing != null && climbing.isSurfaceData(accessor)) {
            this.setBoundingBox(this.makeBoundingBox(this.position()));
        }
    }
}
