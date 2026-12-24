package net.prason.xaeronav.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

class NavGraphGuideTest {

    private static final BlockPos CENTER = new BlockPos(8, 64, 8);

    @Test
    void usesTheWholeWindowWhenOnlyTheCornersAreMissing() {
        assertEquals(224, NavGraphGuide.loadedRadius(CENTER, 224, (x, z) -> x * x + z * z <= 14 * 14));
    }

    @Test
    void shrinksToTheSideThatHasNotArrived() {
        assertEquals(96, NavGraphGuide.loadedRadius(CENTER, 224, (x, z) -> x <= 6));
    }

    @Test
    void ignoresChunksBeyondAGap() {
        assertEquals(48, NavGraphGuide.loadedRadius(CENTER, 224, (x, z) -> z != 4));
    }

    @Test
    void isZeroWhenNothingAroundHasArrived() {
        assertEquals(0, NavGraphGuide.loadedRadius(CENTER, 224, (x, z) -> x == 0 && z == 0));
    }
}
