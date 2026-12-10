package net.prason.xaeronav.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.astar.MovementType;
import net.prason.xaeronav.pathfinding.astar.PathResult;
import net.prason.xaeronav.pathfinding.astar.PathRisk;
import net.prason.xaeronav.pathfinding.astar.PathStep;

/** 天井のある次元では、経路をプレイヤーから決めた距離までしか確定させない。 */
class CommitLeadTest {

    private static PathResult straightEast(int from, int to) {
        List<PathStep> steps = new ArrayList<>();
        for (int x = from; x <= to; x++) {
            steps.add(new PathStep(new BlockPos(x, 64, 0), MovementType.TRAVERSE, 4.0, List.of(), List.of(),
                    PathRisk.NONE, null));
        }
        return new PathResult(steps, PathResult.Termination.NODE_BUDGET, steps.size(), steps.size());
    }

    @Test
    void leavesTerrainInSightBeyondTheCommittedEnd() {
        // 窓224なら先端の先に96ブロック見えるよう128で切る。窓が狭くても、継ぎ足しが末端の引き直しより先に走る距離は確定させる
        assertEquals(128, PathfindingState.commitLead(true, 224));
        assertEquals(112, PathfindingState.commitLead(true, 160));
        assertEquals(Integer.MAX_VALUE, PathfindingState.commitLead(false, 224));
    }

    @Test
    void cutsAtTheFirstStepBeyondTheLead() {
        PathResult committed = PathfindingState.withinCommitLead(straightEast(1, 200), BlockPos.ZERO, 128);

        assertEquals(128, committed.steps().size());
        assertEquals(new BlockPos(128, 64, 0), committed.steps().get(127).pos());
        assertEquals(PathResult.Termination.NODE_BUDGET, committed.termination());
    }

    @Test
    void aCutPathNoLongerCountsAsReachingItsTarget() {
        // 届いた扱いのままだと、目的地への経路として見せたとき切った所で到着になる
        PathResult reached = new PathResult(straightEast(1, 200).steps(), PathResult.Termination.REACHED_GOAL, 200, 200);

        assertEquals(PathResult.Termination.NODE_BUDGET,
                PathfindingState.withinCommitLead(reached, BlockPos.ZERO, 128).termination());
    }

    @Test
    void keepsAPathThatStaysWithinTheLead() {
        PathResult result = straightEast(1, 100);

        assertSame(result, PathfindingState.withinCommitLead(result, BlockPos.ZERO, 128));
    }
}
