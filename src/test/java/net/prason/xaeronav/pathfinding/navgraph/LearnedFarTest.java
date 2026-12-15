package net.prason.xaeronav.pathfinding.navgraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.world.FakeCells;
import net.prason.xaeronav.pathfinding.world.SearchBounds;

class LearnedFarTest {

    private static final int FLOOR_Y = 64;
    private static final int Y = FLOOR_Y + 1;
    // 目的地から離れた格子点。覚えた値（目的地までの実費）が推定の定数より十分大きい
    private static final int PX = 40;
    private static final int PZ = 40;
    private static final double EPS = 1e-3;

    /** 64×64の平らな石の床に、窓の中の目的地へ向けて組んだ窓。 */
    private static WindowField field() {
        FakeCells cells = FakeCells.empty(new SearchBounds(0, 48, 0, 63, 96, 63));
        for (int x = 0; x < 64; x++) {
            for (int z = 0; z < 64; z++) {
                for (int y = 48; y <= FLOOR_Y; y++) {
                    cells.set(x, y, z, FakeCells.BEDROCK);
                }
            }
        }
        BlockPos goal = new BlockPos(8, Y, 8);
        NavGraph graph = new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY());
        LoadedArea everything = LoadedArea.square(32, 32, 1 << 20);
        long[] keys = graph.missingSections(32, 32, 30, everything);
        assertTrue(graph.build(cells, keys, 0, keys.length, everything, () -> false));
        WindowField field = graph.field(32, 32, 30, FarField.UNKNOWN, () -> false);
        assertNotNull(field);
        return field;
    }

    private static FarField constant(double value) {
        return (x, y, z) -> value;
    }

    /** 引いたときの、周りの格子で覚えた窓の値の最小。 */
    private static double learnedAt(WindowField field) {
        LearnedFar absolute = new LearnedFar(LearnedFar.Mode.ABSOLUTE);
        absolute.record(field, constant(0.0));
        double value = absolute.over(constant(0.0)).at(PX, Y, PZ);
        assertTrue(value > 30.0, "目的地から離れた点の値が小さすぎる: " + value);
        return value;
    }

    @Test
    void residualFollowsTheEstimateDownWhereAbsoluteKeepsTheOldValue() {
        WindowField field = field();
        double learned = learnedAt(field);
        LearnedFar absolute = new LearnedFar(LearnedFar.Mode.ABSOLUTE);
        LearnedFar residual = new LearnedFar(LearnedFar.Mode.RESIDUAL);
        absolute.record(field, constant(20.0));
        residual.record(field, constant(20.0));

        // 推定が下がった: 値そのものは前の窓の値を持ち越し、差分は下がった分だけ下がる
        assertEquals(learned, absolute.over(constant(5.0)).at(PX, Y, PZ), EPS);
        assertEquals(5.0 + learned - 20.0, residual.over(constant(5.0)).at(PX, Y, PZ), EPS);
        // 推定が上がった: 値そのものは推定に追い越され、差分は上乗せが残る
        double high = learned + 50.0;
        assertEquals(high, absolute.over(constant(high)).at(PX, Y, PZ), EPS);
        assertEquals(high + learned - 20.0, residual.over(constant(high)).at(PX, Y, PZ), EPS);
    }

    @Test
    void residualKeepsTheLargestDifference() {
        WindowField field = field();
        double learned = learnedAt(field);
        LearnedFar residual = new LearnedFar(LearnedFar.Mode.RESIDUAL);
        residual.record(field, constant(10.0));
        residual.record(field, constant(25.0));
        assertEquals(7.0 + learned - 10.0, residual.over(constant(7.0)).at(PX, Y, PZ), EPS);
    }

    @Test
    void negativeDifferencesAddNothing() {
        WindowField field = field();
        LearnedFar residual = new LearnedFar(LearnedFar.Mode.RESIDUAL);
        residual.record(field, constant(1.0e6));
        assertTrue(residual.size() > 0);
        assertEquals(7.0, residual.over(constant(7.0)).at(PX, Y, PZ), EPS);
    }

    @Test
    void aNegativeNeighbourHoldsBackThePositiveOne() {
        WindowField field = field();
        LearnedFar residual = new LearnedFar(LearnedFar.Mode.RESIDUAL);
        // x<=40 の列は推定が過小（差が正）、x=44 の列は推定が過大（差が負）
        residual.record(field, (x, y, z) -> x <= PX ? 0.0 : 1.0e6);
        assertTrue(residual.over(constant(7.0)).at(PX - 2, Y, PZ - 2) > 7.0 + EPS);
        // x=42 は x=40 と x=44 の列の間。小さい方（負）を取るので上乗せしない
        assertEquals(7.0, residual.over(constant(7.0)).at(PX + 2, Y, PZ - 2), EPS);
    }

    @Test
    void noneLearnsNothing() {
        LearnedFar none = new LearnedFar(LearnedFar.Mode.NONE);
        none.record(field(), constant(0.0));
        FarField base = constant(7.0);
        assertSame(base, none.over(base));
    }

    @Test
    void pointsWithoutAnEstimateAreNotLearned() {
        WindowField field = field();
        LearnedFar residual = new LearnedFar(LearnedFar.Mode.RESIDUAL);
        residual.record(field, constant(Double.POSITIVE_INFINITY));
        assertEquals(0, residual.size());
        FarField base = constant(7.0);
        assertSame(base, residual.over(base));
    }

    @Test
    void aBuiltEstimateIgnoresLaterRecordsAndClears() {
        WindowField field = field();
        double learned = learnedAt(field);
        LearnedFar residual = new LearnedFar(LearnedFar.Mode.RESIDUAL);
        residual.record(field, constant(20.0));
        FarField frozen = residual.over(constant(5.0));
        residual.record(field, constant(0.0));
        residual.clear();
        assertEquals(5.0 + learned - 20.0, frozen.at(PX, Y, PZ), EPS);
    }

    @Test
    void unknownEstimatesStayUnknown() {
        WindowField field = field();
        LearnedFar residual = new LearnedFar(LearnedFar.Mode.RESIDUAL);
        residual.record(field, constant(20.0));
        assertEquals(Double.POSITIVE_INFINITY,
                residual.over(constant(Double.POSITIVE_INFINITY)).at(PX, Y, PZ));
    }
}
