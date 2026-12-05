package net.prason.xaeronav.util;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

public final class BlockDistance {

    private BlockDistance() {
    }

    public static double horizontal(BlockPos a, BlockPos b) {
        return Math.sqrt(horizontalSq(a, b));
    }

    public static double horizontalSq(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dz = a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }

    /** {@code position}から{@code block}の中心までの水平距離。 */
    public static double horizontalToCenter(Vec3 position, BlockPos block) {
        return Math.sqrt(horizontalSqToCenter(position, block));
    }

    public static double horizontalSqToCenter(Vec3 position, BlockPos block) {
        double dx = block.getX() + 0.5 - position.x;
        double dz = block.getZ() + 0.5 - position.z;
        return dx * dx + dz * dz;
    }
}
