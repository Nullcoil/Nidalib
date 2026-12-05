package net.nullcoil.nidalib.mixin.climbing;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.core.Direction;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.control.MoveControl;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.nullcoil.nidalib.climbing.WallClimberMoveControl;
import net.nullcoil.nidalib.climbing.WallClimberNavigation;
import net.nullcoil.nidalib.climbing.WallClimbers;
import net.nullcoil.nidalib.climbing.WallClimbing;
import net.nullcoil.nidalib.climbing.WallClimbingHolder;
import net.minecraft.world.phys.Vec3;
import net.nullcoil.nidalib.climbing.Quat;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wall climbing for any mob: the synced climbing state (defined for every mob, since synced data
 * IDs are per class; only sent once it changes from the default), plus the climbing navigation
 * and move control for mobs that can climb.
 */
@Mixin(Mob.class)
public abstract class WallClimberMobMixin implements WallClimbingHolder {
    /** The face it stands on (its 3D data value); see {@link WallClimbing}. */
    @Unique
    private static final EntityDataAccessor<Byte> NIDALIB$DATA_SURFACE =
            SynchedEntityData.defineId(Mob.class, EntityDataSerializers.BYTE);
    /** Its up (unit; default straight up). */
    @Unique
    private static final EntityDataAccessor<Float> NIDALIB$DATA_NORMAL_X =
            SynchedEntityData.defineId(Mob.class, EntityDataSerializers.FLOAT);
    @Unique
    private static final EntityDataAccessor<Float> NIDALIB$DATA_NORMAL_Y =
            SynchedEntityData.defineId(Mob.class, EntityDataSerializers.FLOAT);
    @Unique
    private static final EntityDataAccessor<Float> NIDALIB$DATA_NORMAL_Z =
            SynchedEntityData.defineId(Mob.class, EntityDataSerializers.FLOAT);
    /** How its oriented box is turned, as a quaternion (x, y, z, w; unturned = vanilla's box). */
    @Unique
    private static final EntityDataAccessor<Float> NIDALIB$DATA_ROT_X =
            SynchedEntityData.defineId(Mob.class, EntityDataSerializers.FLOAT);
    @Unique
    private static final EntityDataAccessor<Float> NIDALIB$DATA_ROT_Y =
            SynchedEntityData.defineId(Mob.class, EntityDataSerializers.FLOAT);
    @Unique
    private static final EntityDataAccessor<Float> NIDALIB$DATA_ROT_Z =
            SynchedEntityData.defineId(Mob.class, EntityDataSerializers.FLOAT);
    @Unique
    private static final EntityDataAccessor<Float> NIDALIB$DATA_ROT_W =
            SynchedEntityData.defineId(Mob.class, EntityDataSerializers.FLOAT);

    @Unique
    private static final String NIDALIB$ROT_KEY = "nidalib:climb_box_rotation";

    @Unique
    private static final String NIDALIB$SURFACE_KEY = "nidalib:climb_surface";

    @Unique
    private static final String NIDALIB$NORMAL_KEY = "nidalib:climb_normal";

    @Shadow protected MoveControl<?> moveControl;

    @Unique private @Nullable WallClimbing nidalib$climbing;
    @Unique private boolean nidalib$climbingChecked;

    @Override
    public @Nullable WallClimbing nidalib$getWallClimbing() {
        if (!this.nidalib$climbingChecked) {
            this.nidalib$climbingChecked = true;
            Mob self = (Mob) (Object) this;
            if (WallClimbers.canClimb(self)) {
                this.nidalib$climbing = new WallClimbing(self, new WallClimbing.SyncedData(NIDALIB$DATA_SURFACE,
                        NIDALIB$DATA_NORMAL_X, NIDALIB$DATA_NORMAL_Y, NIDALIB$DATA_NORMAL_Z,
                        NIDALIB$DATA_ROT_X, NIDALIB$DATA_ROT_Y, NIDALIB$DATA_ROT_Z, NIDALIB$DATA_ROT_W));
            }
        }
        return this.nidalib$climbing;
    }

    @Inject(method = "defineSynchedData", at = @At("TAIL"))
    private void nidalib$defineSurface(SynchedEntityData.Builder builder, CallbackInfo ci) {
        builder.define(NIDALIB$DATA_SURFACE, (byte) 0);
        builder.define(NIDALIB$DATA_NORMAL_X, 0.0F);
        builder.define(NIDALIB$DATA_NORMAL_Y, 1.0F);
        builder.define(NIDALIB$DATA_NORMAL_Z, 0.0F);
        builder.define(NIDALIB$DATA_ROT_X, 0.0F);
        builder.define(NIDALIB$DATA_ROT_Y, 0.0F);
        builder.define(NIDALIB$DATA_ROT_Z, 0.0F);
        builder.define(NIDALIB$DATA_ROT_W, 1.0F);
    }

    /** Swapped in before its goals are registered, so goals that set up the navigation (FloatGoal) set up this one. */
    @ModifyExpressionValue(
            method = "<init>",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Mob;createNavigation(Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/entity/ai/navigation/PathNavigation;")
    )
    private PathNavigation nidalib$climbingNavigation(PathNavigation original) {
        Mob self = (Mob) (Object) this;
        if (original instanceof WallClimberNavigation || !WallClimbers.canClimb(self)) return original;
        return new WallClimberNavigation(self, self.level());
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void nidalib$climbingMoveControl(CallbackInfo ci) {
        Mob self = (Mob) (Object) this;
        if (!(this.moveControl instanceof WallClimberMoveControl) && WallClimbers.canClimb(self)) {
            this.moveControl = new WallClimberMoveControl<>(self);
        }
    }

    /** Saved so it reloads on its wall, leaned and with its box turned as it was, instead of an upright box half inside the wall. */
    @Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
    private void nidalib$saveSurface(ValueOutput output, CallbackInfo ci) {
        WallClimbing climbing = this.nidalib$getWallClimbing();
        if (climbing == null) return;
        if (climbing.isClimbing()) {
            output.putByte(NIDALIB$SURFACE_KEY, (byte) climbing.getSurface().get3DDataValue());
        }
        if (climbing.hasOrientedBox()) {
            Vec3 normal = climbing.getUp();
            output.putFloat(NIDALIB$NORMAL_KEY + "_x", (float) normal.x);
            output.putFloat(NIDALIB$NORMAL_KEY + "_y", (float) normal.y);
            output.putFloat(NIDALIB$NORMAL_KEY + "_z", (float) normal.z);
            Quat rotation = climbing.boxRotation();
            output.putFloat(NIDALIB$ROT_KEY + "_x", (float) rotation.x());
            output.putFloat(NIDALIB$ROT_KEY + "_y", (float) rotation.y());
            output.putFloat(NIDALIB$ROT_KEY + "_z", (float) rotation.z());
            output.putFloat(NIDALIB$ROT_KEY + "_w", (float) rotation.w());
        }
    }

    @Inject(method = "readAdditionalSaveData", at = @At("TAIL"))
    private void nidalib$loadSurface(ValueInput input, CallbackInfo ci) {
        WallClimbing climbing = this.nidalib$getWallClimbing();
        if (climbing != null) {
            // Low 3 bits: older versions also stored a flag above them
            Direction surface = Direction.from3DDataValue(input.getByteOr(NIDALIB$SURFACE_KEY, (byte) 0) & 7);
            // Older saves have no up or box rotation: up comes from the face, the box starts
            // upright and turns from there
            Vec3 normal = new Vec3(
                    input.getFloatOr(NIDALIB$NORMAL_KEY + "_x", 0.0F),
                    input.getFloatOr(NIDALIB$NORMAL_KEY + "_y", 0.0F),
                    input.getFloatOr(NIDALIB$NORMAL_KEY + "_z", 0.0F));
            Quat rotation = new Quat(
                    input.getFloatOr(NIDALIB$ROT_KEY + "_x", 0.0F),
                    input.getFloatOr(NIDALIB$ROT_KEY + "_y", 0.0F),
                    input.getFloatOr(NIDALIB$ROT_KEY + "_z", 0.0F),
                    input.getFloatOr(NIDALIB$ROT_KEY + "_w", 1.0F));
            climbing.restore(surface, normal, rotation);
        }
    }

    /** After the look control: aim the head in its frame instead of the world's. */
    @Inject(method = "serverAiStep", at = @At("TAIL"))
    private void nidalib$alignClimbingHead(CallbackInfo ci) {
        WallClimbing climbing = this.nidalib$getWallClimbing();
        if (climbing != null) climbing.alignHead();
    }
}
