package net.prason.xaeronav.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;

/** 上限越えの許可が、尋ねた目的地の外へ広がらない。 */
class LimitsWaiverTest {

    private static final BlockPos HERE = new BlockPos(100, 64, 0);
    private static final BlockPos ELSEWHERE = new BlockPos(-300, 64, 0);

    private final LimitsWaiver waiver = new LimitsWaiver();

    @Test
    void nothingIsAllowedWithoutBeingAsked() {
        assertFalse(waiver.allow(HERE));
        assertFalse(waiver.allows(HERE));
        assertFalse(waiver.allow(null));
        assertFalse(waiver.allows(null));
    }

    @Test
    void allowsOnlyTheDestinationItWasAskedFor() {
        waiver.offer(HERE);
        assertFalse(waiver.allow(ELSEWHERE), "古いボタンが別の目的地に効いた");
        assertTrue(waiver.allow(HERE));
        assertTrue(waiver.allows(HERE));
        assertFalse(waiver.allows(ELSEWHERE));
        assertFalse(waiver.allow(HERE), "2回目の押下で引き直さない");
    }

    @Test
    void clearingTakesThePermissionBack() {
        waiver.offer(HERE);
        waiver.allow(HERE);
        waiver.clear();
        assertFalse(waiver.allows(HERE));
        assertFalse(waiver.allow(HERE));
    }
}
