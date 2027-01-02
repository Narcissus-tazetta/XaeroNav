package net.prason.xaeronav.client;

import org.jspecify.annotations.Nullable;

import net.minecraft.core.BlockPos;

/**
 * 「上限を厳守する」設定のまま、1つの目的地に限って上限越えを許す許可。設定ファイルは書き換えない。
 *
 * <p>許可は尋ねた目的地にだけ効く。チャットに残った古いボタンを、別の目的地へ向かっている間に押しても効かせない。
 */
final class LimitsWaiver {

    /** これより動いていなければ同じ場所とみなす。 */
    private static final double SAME_PLACE_BLOCKS = 8.0;

    private volatile @Nullable BlockPos offeredFor;
    private volatile @Nullable BlockPos allowedFor;

    private @Nullable BlockPos askedFor;
    private @Nullable BlockPos askedAt;

    /**
     * {@code destination}へ上限の内側では行けないので、許可を受け付ける。
     *
     * @return チャットで尋ねるか。{@code at}の近くで同じ目的地について尋ねたばかりなら{@code false}
     */
    boolean offer(@Nullable BlockPos destination, BlockPos at) {
        offeredFor = destination;
        if (destination != null && destination.equals(askedFor)
                && askedAt.distSqr(at) < SAME_PLACE_BLOCKS * SAME_PLACE_BLOCKS) {
            return false;
        }
        askedFor = destination;
        askedAt = at;
        return true;
    }

    /** 許可する。今の目的地について尋ねていなければ何もせず{@code false}。 */
    boolean allow(@Nullable BlockPos destination) {
        if (destination == null || !destination.equals(offeredFor)) {
            return false;
        }
        offeredFor = null;
        allowedFor = destination;
        return true;
    }

    boolean allows(@Nullable BlockPos destination) {
        return destination != null && destination.equals(allowedFor);
    }

    void clear() {
        offeredFor = null;
        allowedFor = null;
        askedFor = null;
        askedAt = null;
    }
}
