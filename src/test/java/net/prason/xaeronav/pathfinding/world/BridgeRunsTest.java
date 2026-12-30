package net.prason.xaeronav.pathfinding.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.astar.AStarPathfinder;
import net.prason.xaeronav.pathfinding.astar.PathResult;
import net.prason.xaeronav.pathfinding.astar.PathStep;
import net.prason.xaeronav.pathfinding.astar.SearchLimits;
import org.junit.jupiter.api.Test;

/** 架け終わった橋の途中から引き直しても、橋の長さの上限が0から数え直しにならないこと（{@link BridgeRuns}）。 */
class BridgeRunsTest {

    private static final SearchLimits LIMITS = new SearchLimits(200_000, 20_000, 1.5);
    private static final int CAP = 24;
    private static final BlockPos SHORE = new BlockPos(0, 65, 0);

    /** x&lt;=0の岸と、奈落{@code gap}マスを挟んだ向こう岸。 */
    private static FakeCells shores(int gap) {
        FakeCells cells = FakeCells.empty(new SearchBounds(-8, 0, -8, 80, 96, 8)).fillWith(FakeCells.AIR)
                .canPlaceBlocks(true).maxBridgeRunBlocks(CAP).strictLimits(true);
        for (int z = -4; z <= 4; z++) {
            for (int x = -6; x <= 0; x++) {
                cells.set(x, 64, z, FakeCells.BEDROCK);
            }
            for (int x = gap + 1; x <= gap + 6; x++) {
                cells.set(x, 64, z, FakeCells.BEDROCK);
            }
        }
        return cells;
    }

    private static PathResult solve(FakeCells cells, BlockPos start, BlockPos goal) {
        return new AStarPathfinder(cells, LIMITS).search(start, goal, () -> false, 0);
    }

    /** {@code length}マスの橋を案内し、案内どおり架け終えた状態にする。 */
    private static BridgeRuns build(FakeCells cells, int length) {
        FakeCells planning = shores(length);
        PathResult plan = solve(planning, SHORE, new BlockPos(length + 1, 65, 0));
        assertTrue(plan.complete());
        List<PathStep> bridge = plan.steps().stream().filter(PathStep::bridging).toList();
        assertEquals(length, bridge.size());
        BridgeRuns runs = new BridgeRuns();
        runs.note(plan.steps());
        for (PathStep step : bridge) {
            cells.set(step.placedBlockPos().getX(), 64, step.placedBlockPos().getZ(), FakeCells.BEDROCK);
        }
        return runs;
    }

    @Test
    void continuesCountingFromTheMiddleOfABuiltBridge() {
        FakeCells cells = shores(40);
        BridgeRuns runs = build(cells, 20);
        BlockPos tip = new BlockPos(20, 65, 0);
        BlockPos goal = new BlockPos(41, 65, 0);
        assertTrue(solve(cells, tip, goal).complete(), "引き継がなければ渡れてしまう地形でないと対照にならない");

        PathResult result = solve(cells.bridgeRuns(runs), tip, goal);

        assertFalse(result.complete(), "合計40マスの橋を上限24の設定で架けた");
    }

    @Test
    void steppingBackOntoTheBridgeDoesNotStartOver() {
        FakeCells cells = shores(40);
        BridgeRuns runs = build(cells, 20);

        PathResult result = solve(cells.bridgeRuns(runs), SHORE, new BlockPos(41, 65, 0));

        assertFalse(result.complete(), "岸から歩いて戻っただけで橋の長さが0から数え直された");
    }

    @Test
    void stillFinishesABridgeWithinTheLimit() {
        FakeCells cells = shores(23);
        BridgeRuns runs = build(cells, 20);

        assertTrue(solve(cells.bridgeRuns(runs), new BlockPos(20, 65, 0), new BlockPos(24, 65, 0)).complete());
    }

    /** 中間目標は半径で足りるが、奈落の橋の途中で半径に入っても着いたことにしない。 */
    @Test
    void doesNotArriveAtAWaypointWhileStillOnTheBridge() {
        BlockPos waypoint = new BlockPos(41, 65, 0);

        PathResult result = new AStarPathfinder(shores(40), LIMITS).search(SHORE, waypoint, () -> false, 20);

        assertFalse(result.complete(), "渡り切れない橋の途中で着いたことにした");
    }

    @Test
    void theNextRouteContinuesTheCount() {
        BridgeRuns runs = build(shores(40), 20);
        FakeCells extended = shores(40).maxBridgeRunBlocks(0);
        List<PathStep> rest = solve(extended, SHORE, new BlockPos(41, 65, 0)).steps().stream()
                .filter(step -> step.pos().getX() > 20).toList();

        runs.note(rest);

        assertEquals(20, runs.at(20, 65, rest.get(0).pos().getZ()));
        assertEquals(40, runs.at(40, 65, rest.get(0).pos().getZ()));
        assertEquals(0, runs.at(41, 65, 0));
    }
}
