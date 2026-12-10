package net.prason.xaeronav.pathfinding.astar;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.world.CellSource;
import net.prason.xaeronav.pathfinding.world.FakeCells;

/**
 * 1回の探索が、自分で先に掘ったセルを後の手の床として使わないこと。
 *
 * <p>地形は z=0 の断面だけを書き、残りは岩盤で埋める（回り込みを封じる）。ブロックを置けない2つの地形には
 * 完全な経路が無いのが正解——掘った穴の上へ立つには、掘ったセルを足場として残しておく必要があるから。
 */
class DugFloorReproTest {

    /** 実機のネザーで出た形：登りながら足元のセルを掘り、横へ1歩出て、掘ったセルの上へ登り直す。 */
    @Test
    void doesNotStandOnACellItDugWhileAscending() {
        CellSource cells = FakeCells.of(0, 60, 0, """
                BBB
                ...
                ...
                .#.
                .##
                ###""").fillWith(FakeCells.BEDROCK);

        assertNoStepStandsOnItsOwnDig(cells, new BlockPos(0, 61, 0), new BlockPos(1, 63, 0));
    }

    /** 横へ掘り進んだセルを、次の次の手の床にする形。 */
    @Test
    void doesNotStandOnACellItDugWhileWalking() {
        CellSource cells = FakeCells.of(0, 60, 0, """
                B..
                ...
                .#.
                ###""").fillWith(FakeCells.BEDROCK);

        assertNoStepStandsOnItsOwnDig(cells, new BlockPos(0, 61, 0), new BlockPos(1, 62, 0));
    }

    /** ブロックを置ける（正しい道＝掘った穴で1マス積む、がある）ときも、置かずに掘った跡の上へ登る方を選ばない。 */
    @Test
    void prefersAPillarOverStandingOnItsOwnDig() {
        CellSource cells = FakeCells.of(0, 60, 0, """
                B..
                ...
                .#.
                ###""").fillWith(FakeCells.BEDROCK).canPlaceBlocks(true);

        PathResult result = assertNoStepStandsOnItsOwnDig(cells, new BlockPos(0, 61, 0), new BlockPos(1, 62, 0));
        assertTrue(result.complete() && result.steps().stream().anyMatch(PathStep::bridging),
                "掘った穴で1マス積んで上がるはず: " + result.steps());
    }

    /**
     * 掘った穴の横(x=2)を全部塞ぐと、正しい道は「掘って、その穴で1マス積む」だけ。積めるかは立っているセルで決まるので、
     * そのセルを掘る前の石として読むと、この道が作られない。
     */
    @Test
    void pillarsInTheDugHoleWhenThereIsNoSideStep() {
        CellSource cells = FakeCells.of(0, 60, 0, """
                B.B
                ..B
                .#B
                ###""").fillWith(FakeCells.BEDROCK).canPlaceBlocks(true);

        PathResult result = assertNoStepStandsOnItsOwnDig(cells, new BlockPos(0, 61, 0), new BlockPos(1, 62, 0));
        assertTrue(result.complete() && result.steps().stream().anyMatch(PathStep::bridging),
                "掘った穴で1マス積んで上がるはず: " + result.steps());
    }

    private static PathResult assertNoStepStandsOnItsOwnDig(CellSource cells, BlockPos start, BlockPos goal) {
        PathResult result = new AStarPathfinder(cells).search(start, goal, () -> false);
        List<String> trace = new ArrayList<>();
        Set<BlockPos> dug = new HashSet<>();
        String violation = null;
        for (int i = 0; i < result.steps().size(); i++) {
            PathStep step = result.steps().get(i);
            trace.add(i + 1 + ":" + step.movement() + "@" + step.pos().toShortString() + " dig=" + step.digCells());
            if (violation == null && dug.contains(step.pos().below()) && !step.pos().below().equals(step.placedBlockPos())) {
                violation = (i + 1) + "手目 " + step.pos().toShortString() + " の床は、それより前の手で掘ったセル";
            }
            dug.addAll(step.digCells());
        }
        assertTrue(violation == null, violation + ": " + result.termination() + " " + trace);
        return result;
    }
}
