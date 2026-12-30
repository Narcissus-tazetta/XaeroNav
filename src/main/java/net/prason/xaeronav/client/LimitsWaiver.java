package net.prason.xaeronav.client;

import org.jspecify.annotations.Nullable;

import net.minecraft.core.BlockPos;

/**
 * 「上限を厳守する」設定のまま、1つの目的地に限って上限越えを許す許可。設定ファイルは書き換えない。
 *
 * <p>許可は尋ねた目的地にだけ効く。チャットに残った古いボタンを、別の目的地へ向かっている間に押しても効かせない。
 */
final class LimitsWaiver {

    private volatile @Nullable BlockPos offeredFor;
    private volatile @Nullable BlockPos allowedFor;

    /** {@code destination}へ上限の内側では行けないと知らせ、許可を尋ねた。 */
    void offer(@Nullable BlockPos destination) {
        offeredFor = destination;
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
    }
}
