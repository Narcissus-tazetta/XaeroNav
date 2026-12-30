package net.prason.xaeronav.client;

import org.jspecify.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.astar.NavigationTuning;
import net.prason.xaeronav.pathfinding.astar.PathResult;
import net.prason.xaeronav.pathfinding.world.BridgeRuns;

/**
 * {@link PathfindingState}が持つ、経路の差し替え部品（{@link SeamRepair}・{@link Splice}・{@link Extend}）が
 * 非同期完了時に読み書きする必要のある可変状態。
 */
interface PathHost {
    /** 現在の目的地。 */
    @Nullable BlockPos goal();

    /** 現在表示中の経路。 */
    PathfindingState.DisplayedPath displayed();

    /** 表示中の経路を差し替える。 */
    void setDisplayed(PathfindingState.DisplayedPath path);

    /** {@link StuckTracker#wandersUnderLimits}。 */
    boolean wandersUnderLimits(BlockPos start, BlockPos end, PathResult result);

    /** 案内が架けた橋の連続長。 */
    BridgeRuns bridgeRuns();

    /** 今の目的地へ向かう探索に渡す値一式。目的地ごとの上限越えの許可を含む。 */
    NavigationTuning tuning();

    /** 探索中フラグを立て下げする。 */
    void setComputing(boolean computing);
}
