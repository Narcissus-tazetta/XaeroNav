package net.prason.xaeronav.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;

/** 上限越えの許可が、尋ねた目的地の外へ広がらない。 */
class LimitsWaiverTest {

    private static final BlockPos HERE = new BlockPos(100, 64, 0);
    private static final BlockPos ELSEWHERE = new BlockPos(-300, 64, 0);

    private static final BlockPos PLAYER = new BlockPos(0, 64, 0);

    private final LimitsWaiver waiver = new LimitsWaiver();

    @Test
    void doesNotAskAgainAtTheSamePlaceButStillTakesTheAnswer() {
        assertTrue(waiver.offer(HERE, PLAYER));
        assertFalse(waiver.offer(HERE, PLAYER.east(2)));
        assertTrue(waiver.allow(HERE));
    }

    @Test
    void asksAgainAfterWalkingAwayOrForAnotherDestinationOrWhenSetAnew() {
        assertTrue(waiver.offer(HERE, PLAYER));
        assertTrue(waiver.offer(HERE, PLAYER.east(20)));
        assertTrue(waiver.offer(ELSEWHERE, PLAYER.east(20)));
        waiver.clear();
        assertTrue(waiver.offer(ELSEWHERE, PLAYER.east(20)));
    }

    @Test
    void nothingIsAllowedWithoutBeingAsked() {
        assertFalse(waiver.allow(HERE));
        assertFalse(waiver.allows(HERE));
        assertFalse(waiver.allow(null));
        assertFalse(waiver.allows(null));
    }

    @Test
    void allowsOnlyTheDestinationItWasAskedFor() {
        waiver.offer(HERE, PLAYER);
        assertFalse(waiver.allow(ELSEWHERE), "古いボタンが別の目的地に効いた");
        assertTrue(waiver.allow(HERE));
        assertTrue(waiver.allows(HERE));
        assertFalse(waiver.allows(ELSEWHERE));
        assertFalse(waiver.allow(HERE), "2回目の押下で引き直さない");
    }

    @Test
    void clearingTakesThePermissionBack() {
        waiver.offer(HERE, PLAYER);
        waiver.allow(HERE);
        waiver.clear();
        assertFalse(waiver.allows(HERE));
        assertFalse(waiver.allow(HERE));
    }
}
