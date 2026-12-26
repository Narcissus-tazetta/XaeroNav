package net.prason.xaeronav.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** 始点の周りの地図が届いたことを、待ち数ではなく読めたセルの増え方で見分ける。 */
class SurroundingMapWatchTest {

    private final SurroundingMapWatch watch = new SurroundingMapWatch();

    /** 移った直後で何も読めていなかった所に、リージョンが届いた（実機: 0→820、112→1036）。 */
    @Test
    void aRegionArrivingCounts() {
        watch.onRead(0);
        assertFalse(watch.arrived(0));
        assertTrue(watch.arrived(820));
        watch.onRead(112);
        assertTrue(watch.arrived(1036));
    }

    /** 歩いて新しいチャンクが描かれただけの増え方では引き直さない。 */
    @Test
    void chunksDrawnWhileWalkingDoNotCount() {
        watch.onRead(1335);
        assertFalse(watch.arrived(1335 + 60));
    }

    /** 地図が増えない場所で、目的地に着くまで読み続けない。 */
    @Test
    void givesUpAfterAFewChecks() {
        assertFalse(watch.watching(), "地図を読む前から見直している");
        watch.onRead(0);
        int checks = 0;
        while (watch.watching() && checks < 100) {
            watch.arrived(0);
            checks++;
        }
        assertTrue(checks < 10, "見直しが止まらない");
    }
}
