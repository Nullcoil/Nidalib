package net.nullcoil.nidalib.climbing;

/**
 * Optional: implement on your own mob class to make it climb, instead of registering its type
 * with {@link WallClimbers#register}. Useful when the settings change at runtime (a mob that
 * loses its grip on ceilings after being hit, say): this is asked every time.
 *
 * <p>Nothing else is needed. Nidalib swaps in {@link WallClimberNavigation} and
 * {@link WallClimberMoveControl}; its paths say which face each step is on, and it climbs when
 * its path wants a wall or ceiling it's touching (or it falls past one), held against it with
 * no gravity, rounding edges and corners smoothly ({@link ClimbBody}). Its model and its
 * {@link OrientedBox} hitbox tilt and turn with it (collision, hits, suffocation by volume).
 * Jumps go off the surface; when stuck it hops, then lets go; it never takes fall damage. Its
 * state is at {@link WallClimbing#get}.
 */
public interface WallClimber {
    default ClimbSettings getClimbSettings() {
        return ClimbSettings.WALLS;
    }
}
