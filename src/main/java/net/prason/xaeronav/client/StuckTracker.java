package net.prason.xaeronav.client;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.XaeroNav;
import net.prason.xaeronav.pathfinding.astar.PathResult;
import net.prason.xaeronav.util.BlockDistance;

/**
 * 「目的地へ行けない」の判定。{@code PathfindingState}から詰み判定だけを切り出したもの
 * ——他の状態遷移と絡みが薄く、単体テストしやすい形に独立させてある。
 *
 * <p>詰みは「<b>狙った先へ届きもせず、目的地へ近づきもしなかった</b>探索」が
 * {@link #SEARCH_STREAK}回続いたこと、と定義する。
 *
 * <p>経路が引けたかどうかでは判定できない。予算切れの探索は行き止まりへ向かう部分経路を毎回
 * 返すので、実機ログではステップ数55→23→5→18→93→0…が5分間続く間ずっと同じ溶岩の海の縁に
 * 居た。逆に「近づいたか」だけで見ると、溶岩の海を大きく迂回する区間（目的地から遠ざかりながら
 * 正しく進んでいる）を詰みと誤判定する——そこでは探索は狙った中間目標へ<b>届いている</b>ので、
 * 2つを併せて初めて正しく切り分けられる。
 *
 * <p>近さの測り方にプレイヤー自身の位置も入れる。部分経路を辿って歩いて前進するのも正常な
 * 進み方なので、その間に投げた探索が何回失敗していようと詰みではない。
 *
 * <p><b>連続として数えるのは、ほぼ同じ場所から投げた探索だけ</b>（{@link #RETRY_MOVE_BLOCKS}）。
 * 詰みの根拠は「同じ実験を繰り返しても結果が変わらない」ことなので、始点が動いていれば
 * 別の実験——読み込み済みチャンクも層1の地図も変わり、実際に結果が変わりうる。実機
 * （ジ・エンドの崖ぎわ、06:36）では、プレイヤーが崖に沿って26ブロック行き来する間の失敗が
 * 連続として数えられ「行けません」が出たが、その16秒後に橋49本で渡り切っている。
 */
final class StuckTracker {

    private static final int SEARCH_STREAK = 4;
    /**
     * 範囲を舐め尽くして、上限が道を塞いでいると証明できたときの連続回数。早く伝える（線が消えてから伝えるまで、実機の
     * エンドで1分以上掛かった）。予算切れの探索が挙げた理由では早めない——次の探索で上限の内側の道が見つかることがある。
     */
    private static final int LIMITS_SEARCH_STREAK = 2;
    private static final double PROGRESS_BLOCKS = 8.0;
    private static final double RETRY_MOVE_BLOCKS = 16.0;
    /** 最接近に並んだとみなす差。広げると、塞がれた縁から横へ逸れて戻るだけの線が通る。 */
    private static final double SAME_SPOT_BLOCKS = 1.0;

    private volatile double bestApproachBlocks = Double.MAX_VALUE;
    /** {@link #bestApproachBlocks}を縮められないまま終わった探索の連続回数。 */
    private volatile int stalledSearches;
    /** 直近で「前進しなかった」と数えた探索の始点。 */
    private volatile BlockPos lastStalledAt;
    /**
     * 最後に前進してから、設定の上限が理由だった探索があったか。探索ごとに狙う先と予算が違い、読み込み範囲の外を狙う回は
     * 理由を突き止められないので、最後の1回だけで決めない。前進していない間は、歩いて場所を変えても塞いでいるものは同じ。
     */
    private volatile boolean limitsHeldSinceProgress;
    /** そのうち、プレイヤーの位置から範囲を舐め尽くして証明できたものがあったか。 */
    private volatile boolean limitsProvenSinceProgress;
    /** 最後に前進してから、目的地そのものへの道が上限で塞がれていると証明できた探索の始点。 */
    private volatile BlockPos goalBlockedFrom;
    /** 最後に前進してから、上限が理由で継ぎ足せなかった線の末端。 */
    private volatile BlockPos limitsHeldExtensionAt;
    private volatile PathfindingState.StuckReason reason;
    private volatile PathfindingState.StuckReason pendingNotice;

    /** 目的地ごとの全リセット（{@code PathfindingState#clear()}用）。 */
    void reset() {
        bestApproachBlocks = Double.MAX_VALUE;
        stalledSearches = 0;
        lastStalledAt = null;
        limitsHeldSinceProgress = false;
        limitsProvenSinceProgress = false;
        goalBlockedFrom = null;
        limitsHeldExtensionAt = null;
        reason = null;
        pendingNotice = null;
    }

    /**
     * 詰みの判定だけを取り下げる（到着時用）。連続カウントや最接近距離までは戻さない
     * ——到着表示が終わるまでは同じ目的地が続く可能性があり、そこは{@link #reset()}の仕事にする。
     */
    void clearReason() {
        reason = null;
        pendingNotice = null;
    }

    /** 詰みと判断済みならその理由、まだなら{@code null}。 */
    PathfindingState.StuckReason reason() {
        return reason;
    }

    /** 詰まりかけている（連続失敗が1回以上ある）か。まだ確定はしていない。 */
    boolean stranded() {
        return stalledSearches > 0;
    }

    /**
     * 同じ場所から探し直せば「行けない」と決められるか。
     *
     * <p>目的地のそばまで届いた後は、どの探索も前進に数えて決めないので（{@link #noteOutcome}）、急いで探し直しても終わらない。
     */
    boolean confirming() {
        return reason == null && bestApproachBlocks >= PROGRESS_BLOCKS;
    }

    /** チャットへまだ知らせていない詰み通知があれば取り出して消費する。無ければ{@code null}。 */
    PathfindingState.StuckReason takePendingNotice() {
        PathfindingState.StuckReason notice = pendingNotice;
        pendingNotice = null;
        return notice;
    }

    /** 詰みと判断したあとで、もう一度探索を投げてよい頃合いか。 */
    boolean retryDue(BlockPos lastStart, BlockPos playerPos, boolean recalcIntervalElapsed) {
        return lastStart == null
                || lastStart.distSqr(playerPos) >= RETRY_MOVE_BLOCKS * RETRY_MOVE_BLOCKS
                || recalcIntervalElapsed;
    }

    /** 線の末端{@code end}からの継ぎ足しは詰みに数えないが、上限が理由だと突き止めた事実は残す。 */
    void noteLimitsHeld(BlockPos end) {
        limitsHeldSinceProgress = true;
        limitsHeldExtensionAt = end;
    }

    /** プレイヤーの位置から探した結果に、上限が理由だった事実があれば残す。 */
    void noteLimits(PathResult result) {
        if (result.limitsHeld()) {
            limitsHeldSinceProgress = true;
            limitsProvenSinceProgress |= provesLimits(result);
        }
    }

    /**
     * {@code start}から目的地そのものを狙った探索の結果を覚える。途中の経由地を狙った結果は渡さない——経由地が塞がれていても、
     * 次に選ぶ経由地からは進めることがある（実機のエンドで、歩き始めに誤って知らせた）。
     */
    void noteGoalSearch(BlockPos start, PathResult result) {
        if (provesLimits(result)) {
            goalBlockedFrom = start;
        }
    }

    private static boolean provesLimits(PathResult result) {
        return result.limitsHeld() && result.termination() == PathResult.Termination.EXHAUSTED;
    }

    /**
     * 上限が道を塞いでいると分かっている間の、どこにも近づかない途中までの経路か。見せると、島の中を歩き回らせた上に、
     * 歩いた分だけ別の場所からの探索になって、行けないと伝えるのも遅れる（実機のエンドで3分）。
     *
     * <p>これまでの最接近に並ぶか、{@code start}より目的地へ近づくなら見せる。前者は塞がれた縁まで戻る線、後者は
     * 離れて歩いた人を連れ戻す線になる。
     */
    boolean wandersUnderLimits(BlockPos start, BlockPos end, BlockPos currentGoal, PathResult result) {
        if (!limitsHeldSinceProgress || result.complete() || result.steps().isEmpty()
                || result.termination() == PathResult.Termination.REACHED_EDGE) {
            return false;
        }
        double left = BlockDistance.horizontal(end, currentGoal);
        return left > bestApproachBlocks + SAME_SPOT_BLOCKS
                && left > BlockDistance.horizontal(start, currentGoal) - PROGRESS_BLOCKS;
    }

    /** 最後に前進してから、上限が道を塞いでいると分かっているか。 */
    boolean limitsHeld() {
        return limitsHeldSinceProgress;
    }

    /**
     * この探索の結果を詰みの判定へ反映する。
     *
     * @param hasCompleteGroundRoute 完走した地上経路が今も表示中か（中継区間{@code TO_SURFACE}は
     *         含めない）。trueなら詰みではないとみなし、状態を戻す——実機（22:42）では、110ステップ・
     *         橋47本の経路を表示したまま「目的地へ行けません」が出ていた
     * @param routeUnmapped 層1（Xaeroの地図、橋を架ける前提の梯子の最終段）が今の目的地まで
     *         届いていないか。詰みの理由を確度の高い順に決めるのに使う——ここが最も情報量が多く、
     *         それでも届かないなら詳細探索をいくら回しても届かない
     */
    void noteOutcome(BlockPos start, BlockPos planEnd, BlockPos currentGoal, boolean hasCompleteGroundRoute,
                      PathResult result, boolean routeUnmapped, Runnable onStalled) {
        double approach = Math.min(BlockDistance.horizontal(start, currentGoal),
                BlockDistance.horizontal(planEnd, currentGoal));
        if (hasCompleteGroundRoute) {
            // 近づいた分は覚える。覚えないと、この線を歩き終えた直後の失敗が古い値と比べて前進に見え、上限が理由だった事実まで消える
            bestApproachBlocks = Math.min(bestApproachBlocks, approach);
            stalledSearches = 0;
            reason = null;
            return;
        }
        // 高水位がPROGRESS_BLOCKSを切ったら、そこから更にその幅ぶん近づいた探索は
        // 原理的に出せない（距離は0未満にならない）。一度でも目的地のそばまで届いた目的地では
        // 以後どんな探索も前進と認められず、未到達がSEARCH_STREAK回続くだけで「行けません」になる
        // ——改善しえない値を歯止めに使うと永久に外れない
        boolean improvable = bestApproachBlocks >= PROGRESS_BLOCKS;
        // 窓の縁まで解き切った探索（REACHED_EDGE）は詰まっていない。窓のガイドが目的地へ繋がると言っている回だけ縁で終えるので、
        // 溶岩の海を横や後ろへ回り込む区間で目的地に近づかなくても前進に数える
        boolean progressed = result.complete() || result.termination() == PathResult.Termination.REACHED_EDGE
                || !improvable || approach <= bestApproachBlocks - PROGRESS_BLOCKS;
        bestApproachBlocks = Math.min(bestApproachBlocks, approach);
        if (progressed) {
            stalledSearches = 0;
            limitsHeldSinceProgress = false;
            limitsProvenSinceProgress = false;
            goalBlockedFrom = null;
            limitsHeldExtensionAt = null;
            reason = null;
            return;
        }
        // 薄い地図で組んだ3D粗層や、地形が変わる前の航法グラフが、詰まったまま更新されずに残るのを防ぐ。
        // ここを通るのは「狙った先へ届きも目的地へ近づきもしなかった」探索だけなので、組み直しの引き金として
        // ちょうどよい（実際に組み直すかはガイド側が間引く）
        onStalled.run();
        BlockPos previouslyStalledAt = lastStalledAt;
        boolean sameSpot = previouslyStalledAt != null
                && previouslyStalledAt.distSqr(start) < RETRY_MOVE_BLOCKS * RETRY_MOVE_BLOCKS;
        stalledSearches = sameSpot ? stalledSearches + 1 : 1;
        noteLimits(result);
        lastStalledAt = start;
        if (stalledSearches < requiredStreak(start, currentGoal, result) || reason != null) {
            return;
        }
        reason = classify(result, routeUnmapped, limitsHeldSinceProgress);
        pendingNotice = reason;
        XaeroNav.LOGGER.info("XaeroNav: concluded the goal is unreachable (reason={}, closest={} blocks, goal={})",
                reason, Math.round(bestApproachBlocks), currentGoal.toShortString());
    }

    /**
     * 詰みと決めるまでの連続回数。塞がれた縁に立って失敗し、同じ縁からの継ぎ足しも歩いて来る間に上限が理由で
     * 失敗しているなら、もう別々の回で確かめてあるので待たない（待つと、線が消えたまま実機のエンドで80秒立ち尽くす）。
     * 縁に着く前は待つ。歩いて読み込みが進むと、上限の内側の道が見つかることがある。
     */
    private int requiredStreak(BlockPos start, BlockPos currentGoal, PathResult result) {
        BlockPos extension = limitsHeldExtensionAt;
        if (extension != null
                && extension.distSqr(start) < RETRY_MOVE_BLOCKS * RETRY_MOVE_BLOCKS
                && BlockDistance.horizontal(start, currentGoal) <= bestApproachBlocks + PROGRESS_BLOCKS) {
            return 1;
        }
        // 範囲を広げる再挑戦が続く探索は、終わるまで失敗に数えない（PathfindingState#noteDetailOutcome）。同じ場所から目的地へは
        // 行けないと証明した後の再挑戦も届かなかったのなら、同じ2つをもう一巡しても変わらない
        if (goalBlockedFrom != null && !provesLimits(result)
                && goalBlockedFrom.distSqr(start) < RETRY_MOVE_BLOCKS * RETRY_MOVE_BLOCKS) {
            return 1;
        }
        return limitsProvenSinceProgress ? LIMITS_SEARCH_STREAK : SEARCH_STREAK;
    }

    /**
     * 詰みの理由を、確度の高い順に見て決める。粗い地図の未到達、設定の上限、{@code EXHAUSTED}（探索範囲の中に
     * 到達手段が無いことの証明）の順で、残りは資源不足。
     */
    private static PathfindingState.StuckReason classify(PathResult result, boolean routeUnmapped,
                                                         boolean limitsHeld) {
        if (routeUnmapped) {
            return PathfindingState.StuckReason.UNMAPPED;
        }
        // 「道が無い」「複雑すぎる」と言うと、上限を緩めれば進めることが伝わらない
        if (limitsHeld) {
            return PathfindingState.StuckReason.LIMITS_HELD;
        }
        return result.termination() == PathResult.Termination.EXHAUSTED
                ? PathfindingState.StuckReason.NO_WAY_THROUGH
                : PathfindingState.StuckReason.SEARCH_TOO_HARD;
    }

}
