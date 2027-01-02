package net.prason.xaeronav.pathfinding.astar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.world.FakeCells;

class WindowEdgeTest {

    private static final String FLAT = "#".repeat(40);

    /** x=0..39 の岩盤の床（{@code floor}の'.'は深い割れ目）。断面の外も岩盤で埋めて、床の上を進むしかない。 */
    private static FakeCells strip(String floor) {
        FakeCells cells = FakeCells.of(0, 60, 0, "B".repeat(40)).fillWith(FakeCells.BEDROCK);
        for (int x = 0; x < 40; x++) {
            for (int y = 61; y <= 63; y++) {
                cells.set(x, y, 0, FakeCells.AIR);
            }
            if (floor.charAt(x) == '.') {
                for (int y = 40; y <= 60; y++) {
                    cells.set(x, y, 0, FakeCells.AIR);
                }
            }
        }
        return cells;
    }

    private static PathResult search(String floor, BlockPos start, BlockPos goal, WindowEdge edge) {
        AStarPathfinder pathfinder = new AStarPathfinder(strip(floor));
        pathfinder.windowEdge(edge);
        return pathfinder.search(start, goal, () -> false);
    }

    private static PathResult search(BlockPos start, WindowEdge edge) {
        return search(FLAT, start, new BlockPos(39, 61, 0), edge);
    }

    private static int endX(PathResult result) {
        return result.steps().get(result.steps().size() - 1).pos().getX();
    }

    @Test
    void stopsOnTheFirstFloorInTheBand() {
        PathResult result = search(new BlockPos(0, 61, 0), new WindowEdge(0, 0, 20, 100));
        assertEquals(PathResult.Termination.REACHED_EDGE, result.termination());
        assertFalse(result.complete());
        assertEquals(20, endX(result));
    }

    @Test
    void theGoalComesFirst() {
        PathResult result = search(FLAT, new BlockPos(0, 61, 0), new BlockPos(20, 61, 0), new WindowEdge(0, 0, 20, 100));
        assertEquals(PathResult.Termination.REACHED_GOAL, result.termination());
    }

    @Test
    void doesNotStopOverAGap() {
        // x=20 は床が無い（跳び越す）。帯の中でも、元からある床に着くまでは終えない
        String floor = "#".repeat(20) + "." + "#".repeat(19);
        PathResult result = search(floor, new BlockPos(0, 61, 0), new BlockPos(39, 61, 0), new WindowEdge(0, 0, 20, 100));
        assertEquals(PathResult.Termination.REACHED_EDGE, result.termination());
        assertEquals(21, endX(result));
    }

    @Test
    void doesNotStopOutsideTheWindow() {
        // 帯は x=20..24。始点がその外（古い窓）なら縁では終えない
        PathResult result = search(new BlockPos(30, 61, 0), new WindowEdge(0, 0, 20, 24));
        assertEquals(PathResult.Termination.REACHED_GOAL, result.termination());
    }

    @Test
    void stopsAfterDiggingThroughAWall() {
        // x=10 の岩の壁を掘って抜けた経路（経路の編集がある）でも、帯の床で終える
        FakeCells cells = strip(FLAT);
        for (int y = 61; y <= 63; y++) {
            cells.set(10, y, 0, FakeCells.STONE);
        }
        AStarPathfinder pathfinder = new AStarPathfinder(cells);
        pathfinder.windowEdge(new WindowEdge(0, 0, 20, 100));
        PathResult result = pathfinder.search(new BlockPos(0, 61, 0), new BlockPos(39, 61, 0), () -> false);
        assertEquals(PathResult.Termination.REACHED_EDGE, result.termination());
        assertEquals(20, endX(result));
    }

    @Test
    void stopsOnTheWaterSurface() {
        // 帯がすべて水（海の上の窓）。床が1つも無くても、水面で終える
        FakeCells cells = strip("#".repeat(15) + ".".repeat(24) + "#");
        for (int x = 15; x < 39; x++) {
            for (int y = 40; y <= 60; y++) {
                cells.set(x, y, 0, FakeCells.WATER);
            }
        }
        AStarPathfinder pathfinder = new AStarPathfinder(cells);
        pathfinder.windowEdge(new WindowEdge(0, 0, 20, 30));
        PathResult result = pathfinder.search(new BlockPos(0, 61, 0), new BlockPos(39, 61, 0), () -> false);
        assertEquals(PathResult.Termination.REACHED_EDGE, result.termination());
        assertEquals(20, endX(result));
    }

    @Test
    void ignoresTheBandWhenStartingInIt() {
        PathResult result = search(new BlockPos(25, 61, 0), new WindowEdge(0, 0, 20, 100));
        assertEquals(PathResult.Termination.REACHED_GOAL, result.termination());
    }
}
