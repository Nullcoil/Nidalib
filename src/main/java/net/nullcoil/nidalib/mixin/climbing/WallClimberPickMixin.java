package net.nullcoil.nidalib.mixin.climbing;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.nullcoil.nidalib.climbing.OrientedBox;
import net.nullcoil.nidalib.climbing.WallClimbing;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;

/**
 * Hitting a climber (crosshair, melee aim, arrows and other projectiles) goes by its oriented box,
 * not the axis-aligned box around it, so a tilted climber can't be hit in the empty corners.
 *
 * <p>Both {@code getEntityHitResult} overloads grow each candidate's box by its pick radius and
 * {@code clip} the ray against it; this swaps that clip for one against the oriented box grown
 * the same amount. Which entity a clip is for comes from its own {@code getBoundingBox()} call
 * just before (remembered per thread, since the client and server both pick), so this doesn't
 * depend on the method's local variables. Optional ({@code require = 0}): if 26.2's code
 * differs, picking just stays on the box around it.
 */
@Mixin(ProjectileUtil.class)
public abstract class WallClimberPickMixin {
    @Unique
    private static final ThreadLocal<Entity> NIDALIB$CANDIDATE = new ThreadLocal<>();

    @WrapOperation(
            method = "getEntityHitResult*",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getBoundingBox()Lnet/minecraft/world/phys/AABB;"),
            require = 0
    )
    private static AABB nidalib$rememberCandidate(Entity entity, Operation<AABB> original) {
        NIDALIB$CANDIDATE.set(entity);
        return original.call(entity);
    }

    @WrapOperation(
            method = "getEntityHitResult*",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/phys/AABB;clip(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;)Ljava/util/Optional;"),
            require = 0
    )
    private static Optional<Vec3> nidalib$clipOrientedBox(AABB box, Vec3 from, Vec3 to, Operation<Optional<Vec3>> original) {
        Entity entity = NIDALIB$CANDIDATE.get();
        NIDALIB$CANDIDATE.remove();
        WallClimbing climbing = entity != null ? WallClimbing.get(entity) : null;
        if (climbing == null || !climbing.hasOrientedBox()) return original.call(box, from, to);
        // However much the caller grew the box (pick radius, projectile margin), grow the oriented one the same
        AABB around = entity.getBoundingBox();
        double grown = Math.max(0.0, ((box.maxX - box.minX) - (around.maxX - around.minX)) / 2);
        OrientedBox oriented = climbing.getOrientedBox(entity.position());
        if (grown > 0.0) oriented = oriented.inflate(grown);
        return Optional.ofNullable(oriented.clip(from, to));
    }
}
