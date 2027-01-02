package net.prason.xaeronav.pathfinding.navgraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.astar.AStarPathfinder;
import net.prason.xaeronav.pathfinding.astar.Heuristic;
import net.prason.xaeronav.pathfinding.astar.PathResult;
import net.prason.xaeronav.pathfinding.astar.PathStep;
import net.prason.xaeronav.pathfinding.astar.SearchLimits;
import net.prason.xaeronav.pathfinding.world.FakeCells;
import net.prason.xaeronav.pathfinding.world.SearchBounds;

class WindowFieldTest {

    private static final int FLOOR_Y = 64;

    /** 64×64の平らな石の床。{@code wall}なら x=32 に岩盤の壁を立て、z=8..9 だけ通れる隙間を空ける。 */
    private static FakeCells world(boolean wall) {
        FakeCells cells = FakeCells.empty(new SearchBounds(0, 48, 0, 63, 96, 63));
        for (int x = 0; x < 64; x++) {
            for (int z = 0; z < 64; z++) {
                cells.set(x, FLOOR_Y, z, FakeCells.BEDROCK);
                for (int y = 48; y < FLOOR_Y; y++) {
                    cells.set(x, y, z, FakeCells.BEDROCK);
                }
                if (wall && x == 32 && (z < 8 || z > 9)) {
                    for (int y = FLOOR_Y + 1; y <= FLOOR_Y + 4; y++) {
                        cells.set(x, y, z, FakeCells.BEDROCK);
                    }
                }
            }
        }
        return cells;
    }

    private static double optimalCost(FakeCells cells, BlockPos start, BlockPos goal) {
        PathResult result = new AStarPathfinder(cells, new SearchLimits(2_000_000, 60_000, 1.0))
                .search(start, goal, () -> false);
        assertTrue(result.complete(), "基準の探索が届かない");
        return result.steps().stream().mapToDouble(PathStep::cost).sum();
    }

    private static NavGraph built(FakeCells cells, BlockPos goal, int centerX, int centerZ, int radius) {
        NavGraph graph = new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY());
        LoadedArea everything = LoadedArea.square(centerX, centerZ, 1 << 20);
        long[] keys = graph.missingSections(centerX, centerZ, radius, everything);
        assertTrue(graph.build(cells, keys, 0, keys.length, everything, () -> false));
        return graph;
    }

    @Test
    void matchesTheOptimalSearchAroundAWall() {
        FakeCells cells = world(true);
        BlockPos start = new BlockPos(10, FLOOR_Y + 1, 50);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        NavGraph graph = built(cells, goal, 32, 32, 40);
        WindowField field = graph.field(32, 32, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(field);

        double optimal = optimalCost(cells, start, goal);
        // 壁の隙間まで回り込むので、直線（幾何下限）よりずっと高い
        assertTrue(optimal > 1.5 * Heuristic.estimate(start.getX(), start.getY(), start.getZ(), goal.getX(),
                goal.getY(), goal.getZ()));
        assertEquals(optimal, field.estimate(start.getX(), start.getY(), start.getZ()), optimal * 0.01);
        assertEquals(0.0, field.estimate(goal.getX(), goal.getY(), goal.getZ()), 1e-9);
    }

    @Test
    void retargetingTheGoalHeightMatchesAFreshGraph() {
        // 実機のネザー: 地図のYが岩の中に落ちた目的地を、列が読み込まれてから立てる高さへ寄せ直す
        FakeCells cells = world(true);
        BlockPos inRock = new BlockPos(54, FLOOR_Y - 8, 50);
        BlockPos standable = new BlockPos(54, FLOOR_Y + 1, 50);
        NavGraph retargeted = built(cells, inRock, 32, 32, 40);
        retargeted.retarget(standable);
        WindowField reused = retargeted.field(32, 32, 40, FarField.UNKNOWN, () -> false);
        WindowField fresh = built(cells, standable, 32, 32, 40).field(32, 32, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(reused);
        assertNotNull(fresh);
        for (int x = 0; x < 64; x += 3) {
            for (int z = 0; z < 64; z += 3) {
                assertEquals(fresh.estimate(x, FLOOR_Y + 1, z), reused.estimate(x, FLOOR_Y + 1, z), 1e-9,
                        "(" + x + ", " + z + ")");
            }
        }
    }

    @Test
    void rereadingAChunkPicksUpATunnelDugAfterTheGraphWasBuilt() {
        FakeCells cells = world(true);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        NavGraph graph = built(cells, goal, 32, 32, 40);
        LoadedArea everything = LoadedArea.square(32, 32, 1 << 20);
        graph.invalidateIfChanged(cells, 2, 3);
        assertEquals(0, graph.missingSections(32, 32, 40, everything).length);

        // 隙間まで回り込まずに、壁をまっすぐ掘り抜いた
        cells.set(32, FLOOR_Y + 1, 50, FakeCells.AIR);
        cells.set(32, FLOOR_Y + 2, 50, FakeCells.AIR);
        graph.invalidateIfChanged(cells, 2, 3);
        long[] keys = graph.missingSections(32, 32, 40, everything);
        assertTrue(graph.build(cells, keys, 0, keys.length, everything, () -> false));
        WindowField reread = graph.field(32, 32, 40, FarField.UNKNOWN, () -> false);
        WindowField fresh = built(cells, goal, 32, 32, 40).field(32, 32, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(reread);
        assertNotNull(fresh);
        for (int x = 0; x < 64; x += 3) {
            for (int z = 0; z < 64; z += 3) {
                assertEquals(fresh.estimate(x, FLOOR_Y + 1, z), reread.estimate(x, FLOOR_Y + 1, z), 1e-9,
                        "(" + x + ", " + z + ")");
            }
        }
    }

    @Test
    void keepingCrossSectionEdgesGivesTheSameValues() {
        FakeCells cells = world(true);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        NavGraph walking = built(cells, goal, 32, 32, 40);
        NavGraph keeping = built(cells, goal, 32, 32, 40);
        keeping.keepCrossEdges(true);
        WindowField expected = walking.field(32, 32, 40, FarField.UNKNOWN, () -> false);
        // 覚えた分を次の組み立てで使い回す・手放して辿り直す、の両方を同じグラフで通す
        WindowField kept = keeping.field(32, 32, 40, FarField.UNKNOWN, () -> false);
        WindowField keptAgain = keeping.field(32, 32, 40, FarField.UNKNOWN, () -> false);
        keeping.keepCrossEdges(false);
        WindowField released = keeping.field(32, 32, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(expected);
        assertNotNull(kept);
        assertNotNull(keptAgain);
        assertNotNull(released);
        for (int x = 0; x < 64; x += 3) {
            for (int z = 0; z < 64; z += 3) {
                double value = expected.estimate(x, FLOOR_Y + 1, z);
                String at = "(" + x + ", " + z + ")";
                assertEquals(value, kept.estimate(x, FLOOR_Y + 1, z), 0.0, at);
                assertEquals(value, keptAgain.estimate(x, FLOOR_Y + 1, z), 0.0, at);
                assertEquals(value, released.estimate(x, FLOOR_Y + 1, z), 0.0, at);
            }
        }
    }

    @Test
    void buildingAheadSkipsDetoursAndTheFullWindowStillMatches() {
        FakeCells cells = world(true);
        BlockPos player = new BlockPos(10, FLOOR_Y + 1, 50);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        int radius = 160;
        LoadedArea loaded = LoadedArea.square(32, 32, radius);
        // 直線の10倍の推定。目的地の反対側の遠い所ほど、通ると大きく損に見える
        FarField far = FarField.straightLineTo(goal, 10.0);
        NavGraph staged = new NavGraph(goal, 48, 96);
        NavGraph.Refreshed ahead = staged.refreshAhead(() -> cells, 32, 32, radius, loaded, far, WindowRides.NONE, player,
                null, 1, () -> false);
        NavGraph.Refreshed rest = staged.refresh(() -> cells, 32, 32, radius, loaded, far, null, 1, () -> false);
        NavGraph.Refreshed atOnce = new NavGraph(goal, 48, 96).refresh(() -> cells, 32, 32, radius, loaded, far, null, 1,
                () -> false);
        assertNotNull(ahead);
        assertNotNull(rest);
        assertNotNull(atOnce);
        assertTrue(ahead.sectionsBuilt() < atOnce.sectionsBuilt(), "遠回りのセクションを飛ばしていない");
        assertEquals(atOnce.sectionsBuilt(), ahead.sectionsBuilt() + rest.sectionsBuilt());
        double optimal = optimalCost(cells, player, goal);
        assertEquals(optimal, ahead.field().estimate(player.getX(), player.getY(), player.getZ()), optimal * 0.01);
        assertEquals(atOnce.field().exact(player.getX(), player.getY(), player.getZ()),
                ahead.field().exact(player.getX(), player.getY(), player.getZ()), 0.0);
        for (int x = 0; x < 64; x += 3) {
            for (int z = 0; z < 64; z += 3) {
                assertEquals(atOnce.field().estimate(x, FLOOR_Y + 1, z), rest.field().estimate(x, FLOOR_Y + 1, z), 0.0,
                        "(" + x + ", " + z + ")");
            }
        }
    }

    @Test
    void sectionsLeftForLaterHaveNoValueForTheSearch() {
        FakeCells cells = world(true);
        BlockPos player = new BlockPos(10, FLOOR_Y + 1, 50);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        LoadedArea loaded = LoadedArea.square(32, 32, 160);
        NavGraph.Refreshed ahead = new NavGraph(goal, 48, 96).refreshAhead(() -> cells, 32, 32, 160, loaded,
                FarField.straightLineTo(goal, 10.0), WindowRides.NONE, player, null, 1, () -> false);
        assertNotNull(ahead);
        // 目的地の反対側の、窓の中だが後回しにした所。外の推定を渡すと、窓の中の値より安く見える穴になる
        assertTrue(Double.isNaN(ahead.field().searchEstimate(-100, FLOOR_Y + 1, 32)));
        assertTrue(Double.isFinite(ahead.field().searchEstimate(-300, FLOOR_Y + 1, 32)), "窓の外は外の推定のまま");
    }

    @Test
    void aBetterEstimateArrivingWhileBuildingNarrowsWhatIsLeft() {
        FakeCells cells = world(true);
        BlockPos player = new BlockPos(10, FLOOR_Y + 1, 50);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        int radius = 160;
        LoadedArea loaded = LoadedArea.square(32, 32, radius);
        FarField late = FarField.straightLineTo(goal, 4.0);
        NavGraph.Refreshed known = new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY()).refreshAhead(
                () -> cells, 32, 32, radius, loaded, late, WindowRides.NONE, player, null, 1, () -> false);
        assertNotNull(known);

        int[] polls = {0};
        NavGraph graph = new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY());
        NavGraph.Refreshed switched = graph.refreshAhead(() -> cells, 32, 32, radius, loaded,
                new NavGraph.OutsideSource() {
                    private FarField shown = FarField.UNKNOWN;

                    @Override
                    public FarField get() {
                        shown = polls[0] > 2 ? late : FarField.UNKNOWN;
                        return shown;
                    }

                    @Override
                    public boolean replaced() {
                        return ++polls[0] > 2 && shown != late;
                    }
                }, WindowRides.NONE, player, null, 1, () -> false);
        assertNotNull(switched);

        int everything = new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY())
                .missingSections(32, 32, radius, loaded).length;
        assertTrue(switched.sectionsBuilt() < everything, switched.sectionsBuilt() + " / " + everything);
        assertEquals(known.field().estimate(player.getX(), player.getY(), player.getZ()),
                switched.field().estimate(player.getX(), player.getY(), player.getZ()), 1e-9);
    }

    @Test
    void retargetingToAnotherColumnMatchesAFreshGraph() {
        // 目的地が決まる前に組んだグラフと、前の目的地のグラフを、次の目的地へ引き継ぐ
        FakeCells cells = world(true);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        NavGraph prepared = new NavGraph(new BlockPos(10, FLOOR_Y + 1, 50), cells.bounds().minY(), cells.bounds().maxY());
        LoadedArea everything = LoadedArea.square(32, 32, 1 << 20);
        assertTrue(prepared.prepare(() -> cells, 32, 32, 40, everything, null, null, 1, () -> false) > 0);
        assertFalse(prepared.dependsOnGoal());
        // 前の目的地のガイドを作った後でも、組み立て用の配列に残ったものが混ざらない
        prepared.keepCrossEdges(true);
        assertNotNull(prepared.field(32, 32, 40, FarField.UNKNOWN, () -> false));
        prepared.retarget(goal);
        assertEquals(0, prepared.missingSections(32, 32, 40, everything).length);
        WindowField reused = prepared.field(32, 32, 40, FarField.UNKNOWN, () -> false);
        WindowField fresh = built(cells, goal, 32, 32, 40).field(32, 32, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(reused);
        assertNotNull(fresh);
        for (int x = 0; x < 64; x += 3) {
            for (int z = 0; z < 64; z += 3) {
                assertEquals(fresh.estimate(x, FLOOR_Y + 1, z), reused.estimate(x, FLOOR_Y + 1, z), 1e-9,
                        "(" + x + ", " + z + ")");
            }
        }
    }

    @Test
    void retargetingRebuildsBridgesOverADeepShaft() {
        // 落差を測る深さ（128）より深い縦穴の上の橋は、底があっても目的地の側へしか張られない
        int top = 160;
        FakeCells cells = FakeCells.empty(new SearchBounds(0, 0, 0, 63, 191, 15)).canPlaceBlocks(true)
                .maxBridgeRunBlocks(96).maxVoidBridgeRunBlocks(96);
        for (int x = 0; x < 64; x++) {
            for (int z = 0; z < 16; z++) {
                boolean shaft = x >= 28 && x < 36;
                for (int y = 0; y <= (shaft ? 0 : top); y++) {
                    cells.set(x, y, z, FakeCells.BEDROCK);
                }
            }
        }
        BlockPos start = new BlockPos(4, top + 1, 8);
        BlockPos goal = new BlockPos(60, top + 1, 8);
        NavGraph graph = built(cells, start, 32, 8, 40);
        assertFalse(graph.dependsOnGoal());
        graph.retarget(goal);
        LoadedArea everything = LoadedArea.square(32, 8, 1 << 20);
        long[] missing = graph.missingSections(32, 8, 40, everything);
        assertTrue(missing.length > 0, "橋の向きが古いまま残っている");
        assertTrue(graph.build(cells, missing, 0, missing.length, everything, () -> false));
        WindowField reused = graph.field(32, 8, 40, FarField.UNKNOWN, () -> false);
        WindowField fresh = built(cells, goal, 32, 8, 40).field(32, 8, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(reused);
        assertNotNull(fresh);
        assertTrue(Double.isFinite(fresh.exact(start.getX(), start.getY(), start.getZ())));
        assertEquals(fresh.exact(start.getX(), start.getY(), start.getZ()),
                reused.exact(start.getX(), start.getY(), start.getZ()), 1e-9);
    }

    @Test
    void refusesToRetargetToAnotherColumnOverAVoid() {
        FakeCells cells = FakeCells.empty(new SearchBounds(0, 48, 0, 63, 96, 63));
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 64; z++) {
                cells.set(x, FLOOR_Y, z, FakeCells.BEDROCK);
            }
        }
        NavGraph graph = built(cells, new BlockPos(2, FLOOR_Y + 1, 50), 32, 32, 40);
        assertTrue(graph.dependsOnGoal());
        assertThrows(IllegalArgumentException.class, () -> graph.retarget(new BlockPos(5, FLOOR_Y + 1, 50)));
    }

    @Test
    void neverReturnsZeroOffTheGraph() {
        FakeCells cells = world(true);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        WindowField field = built(cells, goal, 32, 32, 40).field(32, 32, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(field);
        // 殻（立てる高さの上下2）より高い空中。グラフのノードではない
        double high = field.estimate(10, FLOOR_Y + 12, 50);
        assertTrue(high >= Heuristic.estimate(10, FLOOR_Y + 12, 50, goal.getX(), goal.getY(), goal.getZ()),
                "グラフに無い点が幾何下限を下回った: " + high);
        // 立ち位置の真上1マス（置いたブロックの上に立つ形）。近くのノードの値から延びて、壁の回り込みを知っている
        double onPlacedBlock = field.estimate(10, FLOOR_Y + 2, 50);
        assertTrue(onPlacedBlock > field.estimate(10, FLOOR_Y + 1, 50) * 0.9, "近くの値から延びていない: " + onPlacedBlock);
    }

    @Test
    void descendsToTheGoalInsideTheWindow() {
        FakeCells cells = world(true);
        BlockPos start = new BlockPos(10, FLOOR_Y + 1, 50);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        WindowField field = built(cells, goal, 32, 32, 40).field(32, 32, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(field);
        WindowField.Descent descent = field.descend(start.getX(), start.getY(), start.getZ());
        assertNotNull(descent);
        assertTrue(descent.reachedGoal());
        assertEquals(field.estimate(start.getX(), start.getY(), start.getZ()), descent.inside(), 1e-6);
    }

    @Test
    void cuttingPastThePlayerKeepsTheValuesUpToTheCut() {
        FakeCells cells = world(true);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        BlockPos player = new BlockPos(40, FLOOR_Y + 1, 50);
        BlockPos behindTheWall = new BlockPos(10, FLOOR_Y + 1, 50);
        WindowField full = built(cells, goal, 32, 32, 40).field(32, 32, 40, FarField.UNKNOWN, () -> false);
        double margin = 20.0;
        WindowField cut = built(cells, goal, 32, 32, 40).field(32, 32, 40, FarField.UNKNOWN, player, margin,
                () -> false);
        assertNotNull(full);
        assertNotNull(cut);
        double limit = full.exact(player.getX(), player.getY(), player.getZ()) + margin;
        int kept = 0;
        for (int x = 0; x < 64; x++) {
            for (int z = 0; z < 64; z++) {
                double value = full.exact(x, FLOOR_Y + 1, z);
                if (value <= limit) {
                    assertEquals(value, cut.exact(x, FLOOR_Y + 1, z), 0.0, "(" + x + ", " + z + ")");
                    kept++;
                }
            }
        }
        assertTrue(kept > 0);
        // 壁の向こうは目的地から遠すぎるので確定していない。下限を確定値として返したり、そこから下ったりしない
        assertTrue(full.exact(behindTheWall.getX(), behindTheWall.getY(), behindTheWall.getZ()) > limit);
        assertTrue(Double.isNaN(cut.exact(behindTheWall.getX(), behindTheWall.getY(), behindTheWall.getZ())));
        assertNull(cut.descend(behindTheWall.getX(), behindTheWall.getY(), behindTheWall.getZ()));
        WindowField.Descent descent = cut.descend(player.getX(), player.getY(), player.getZ());
        assertNotNull(descent);
        assertTrue(descent.reachedGoal());
        assertEquals(full.exact(player.getX(), player.getY(), player.getZ()), descent.inside(), 1e-6);
    }

    @Test
    void descendsToTheWindowEdgeWhenTheGoalIsOutside() {
        FakeCells cells = world(false);
        BlockPos start = new BlockPos(8, FLOOR_Y + 1, 32);
        BlockPos goal = new BlockPos(60, FLOOR_Y + 1, 32);
        FarField far = (x, y, z) -> Heuristic.estimate(x, y, z, goal.getX(), goal.getY(), goal.getZ());
        WindowField field = built(cells, goal, 12, 32, 24).field(12, 32, 24, far, () -> false);
        assertNotNull(field);
        WindowField.Descent descent = field.descend(start.getX(), start.getY(), start.getZ());
        assertNotNull(descent);
        assertFalse(descent.reachedGoal());
        // 窓は x=-12..36。出どころは目的地の側の縁
        assertTrue(descent.exit().getX() >= 12 + 24 - 3, "縁で止まっていない: " + descent.exit());
        assertEquals(field.estimate(start.getX(), start.getY(), start.getZ()), descent.inside() + descent.outside(), 1e-6);
    }

    @Test
    void seedsTheWindowEdgeFromTheFarField() {
        FakeCells cells = world(false);
        BlockPos start = new BlockPos(8, FLOOR_Y + 1, 32);
        BlockPos goal = new BlockPos(60, FLOOR_Y + 1, 32);
        // 窓は x=-16..40 付近まで。目的地は外
        NavGraph graph = built(cells, goal, 12, 32, 24);
        // 平らな床の上では直線（幾何下限）がそのまま最適なので、外の値として正確
        FarField far = (x, y, z) -> Heuristic.estimate(x, y, z, goal.getX(), goal.getY(), goal.getZ());
        WindowField field = graph.field(12, 32, 24, far, () -> false);
        assertNotNull(field);
        double optimal = optimalCost(cells, start, goal);
        assertEquals(optimal, field.estimate(start.getX(), start.getY(), start.getZ()), optimal * 0.01);
    }

    @Test
    void hasNoValuesUntilTheChunksAtTheEdgeArrive() {
        FakeCells cells = world(false);
        BlockPos start = new BlockPos(32, FLOOR_Y + 1, 32);
        BlockPos goal = new BlockPos(400, FLOOR_Y + 1, 32);
        FarField far = FarField.straightLineTo(goal);
        // 床は x=0..63 だけ＝半径40の窓の縁（x=72）はまだ届いていない
        WindowField missing = built(cells, goal, 32, 32, 40).field(32, 32, 40, far, () -> false);
        assertNotNull(missing);
        assertTrue(missing.reachesGoal());
        assertFalse(missing.seeded());
        assertNull(missing.descend(start.getX(), start.getY(), start.getZ()));
        assertTrue(Double.isNaN(missing.searchEstimate(start.getX(), start.getY(), start.getZ())));

        WindowField arrived = built(cells, goal, 32, 32, 24).field(32, 32, 24, far, () -> false);
        assertNotNull(arrived);
        assertTrue(arrived.seeded());
        assertNotNull(arrived.descend(start.getX(), start.getY(), start.getZ()));
    }

    @Test
    void tellsASealedPocketApart() {
        // 地面の16ブロック下に、掘らないと出られない小部屋。殻は立てる点の上下2までなので、地表と繋がらない
        FakeCells cells = FakeCells.empty(new SearchBounds(0, 40, 0, 63, 96, 63));
        for (int x = 0; x < 64; x++) {
            for (int z = 0; z < 64; z++) {
                for (int y = 40; y <= FLOOR_Y; y++) {
                    cells.set(x, y, z, FakeCells.STONE);
                }
            }
        }
        int pocketY = FLOOR_Y - 16;
        for (int x = 9; x <= 11; x++) {
            for (int z = 49; z <= 51; z++) {
                cells.set(x, pocketY, z, FakeCells.AIR);
                cells.set(x, pocketY + 1, z, FakeCells.AIR);
            }
        }
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        WindowField field = built(cells, goal, 32, 32, 40).field(32, 32, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(field);
        assertTrue(field.connects(10, FLOOR_Y + 1, 50), "地表の点が繋がっていない");
        assertFalse(field.connects(10, pocketY, 50), "地表と繋がっていない小部屋を繋がっているとした");
        // 殻の外の空中（置いたブロックの上など）は、近くの値を延ばせばよいので断らない
        assertTrue(field.connects(10, FLOOR_Y + 12, 50));
    }

    @Test
    void bridgesAVoidWiderThanTheShell() {
        // ジ・エンドの外側の島。間の奈落（40ブロック）は殻の水平幅の2倍より広く、橋の途中が殻に入らない
        FakeCells cells = FakeCells.empty(new SearchBounds(0, 40, 0, 79, 96, 31)).canPlaceBlocks(true)
                .maxVoidBridgeRunBlocks(96);
        for (int x = 0; x < 80; x++) {
            if (x >= 16 && x < 56) {
                continue;
            }
            for (int z = 0; z < 32; z++) {
                for (int y = FLOOR_Y - 4; y <= FLOOR_Y; y++) {
                    cells.set(x, y, z, FakeCells.STONE);
                }
            }
        }
        BlockPos start = new BlockPos(4, FLOOR_Y + 1, 16);
        BlockPos goal = new BlockPos(72, FLOOR_Y + 1, 16);
        WindowField field = built(cells, goal, 40, 16, 40).field(40, 16, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(field);
        assertTrue(field.connects(start.getX(), start.getY(), start.getZ()), "向こう岸の島が目的地へ繋がっていない");
        double optimal = optimalCost(cells, start, goal);
        assertEquals(optimal, field.exact(start.getX(), start.getY(), start.getZ()), optimal * 0.01);
    }

    @Test
    void aVoidWiderThanTheLimitConnectsOnlyWithoutTheLimit() {
        SearchBounds bounds = new SearchBounds(0, 40, 0, 159, 96, 31);
        BlockPos start = new BlockPos(4, FLOOR_Y + 1, 16);
        BlockPos goal = new BlockPos(152, FLOOR_Y + 1, 16);
        for (int cap : new int[]{96, 0}) {
            FakeCells cells = FakeCells.empty(bounds).canPlaceBlocks(true).maxVoidBridgeRunBlocks(cap);
            for (int x = 0; x < 160; x++) {
                if (x >= 16 && x < 136) {
                    continue;
                }
                for (int z = 0; z < 32; z++) {
                    for (int y = FLOOR_Y - 4; y <= FLOOR_Y; y++) {
                        cells.set(x, y, z, FakeCells.STONE);
                    }
                }
            }
            WindowField field = built(cells, goal, 80, 16, 80).field(80, 16, 80, FarField.UNKNOWN, () -> false);
            assertNotNull(field);
            assertTrue(field.seeded());
            assertEquals(cap == 0, field.connects(start.getX(), start.getY(), start.getZ()), "cap=" + cap);
        }
    }

    @Test
    void strictLimitsReachOverBridgesAwayFromTheGoal() {
        // 岸から岸まで120ブロックで、まっすぐな橋は上限96を超える。横の小島の岸から届くセルを継ぐと繋がって見えるが、
        // その小島へは目的地から遠ざかる橋でしか渡れない
        FakeCells cells = FakeCells.empty(new SearchBounds(0, 48, 0, 159, 80, 31)).canPlaceBlocks(true)
                .maxVoidBridgeRunBlocks(96).strictLimits(true);
        for (int x = 0; x < 160; x++) {
            for (int z = 0; z < 32; z++) {
                boolean shore = (x < 16 || x >= 136) && z >= 14;
                boolean islet = x >= 60 && x < 64 && z >= 2 && z < 5;
                for (int y = FLOOR_Y - 4; (shore || islet) && y <= FLOOR_Y; y++) {
                    cells.set(x, y, z, FakeCells.STONE);
                }
            }
        }
        BlockPos start = new BlockPos(12, FLOOR_Y + 1, 16);
        BlockPos goal = new BlockPos(145, FLOOR_Y + 1, 20);
        assertTrue(anchored(cells, start, goal).overBridgeCap(), "上限を超える橋に気付いていない");

        cells.backwardVoidBridges(true);
        WindowField field = anchored(cells, start, goal);
        assertFalse(field.overBridgeCap());
        int[] run = {0, 0};
        long air = cells.cell(30, FLOOR_Y, 16);
        WindowField.Descent descent = field.descend(start.getX(), start.getY(), start.getZ(), (x, y, z) -> {
            run[0] = cells.cell(x, y - 1, z) == air ? run[0] + 1 : 0;
            run[1] = Math.max(run[1], run[0]);
        });
        assertNotNull(descent);
        assertTrue(descent.reachedGoal());
        assertTrue(run[1] <= 96, "上限96の所に" + run[1] + "ブロック続く橋");
        double optimal = optimalCost(cells, start, goal);
        assertEquals(optimal, field.exact(start.getX(), start.getY(), start.getZ()), optimal * 0.01);

        // どの向きの橋も見込んだグラフは、反対側の目的地へもそのまま引き継げる
        NavGraph graph = new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY());
        anchored(graph, cells, start);
        assertFalse(graph.dependsOnGoal());
        graph.retarget(start);
        assertEquals(anchored(cells, goal, start).exact(goal.getX(), goal.getY(), goal.getZ()),
                anchored(graph, cells, goal).exact(goal.getX(), goal.getY(), goal.getZ()));
    }

    private static WindowField anchored(FakeCells cells, BlockPos start, BlockPos goal) {
        return anchored(new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY()), cells, start);
    }

    private static WindowField anchored(NavGraph graph, FakeCells cells, BlockPos start) {
        NavGraph.Refreshed refreshed = graph.refresh(() -> cells, 80, 16, 80, LoadedArea.square(80, 16, 1 << 20),
                FarField.UNKNOWN, WindowRides.NONE, start, null, 1, () -> false);
        assertNotNull(refreshed);
        return refreshed.field();
    }

    @Test
    void bridgesALavaSeaWiderThanTheShell() {
        // ネザーの溶岩の海を挟んだ島。間の溶岩（20ブロック）は殻の水平幅の2倍より広く、橋の上限（30）より狭い
        FakeCells cells = FakeCells.empty(new SearchBounds(0, 40, 0, 63, 96, 31)).canPlaceBlocks(true)
                .maxBridgeRunBlocks(96).maxLavaBridgeRunBlocks(30);
        for (int x = 0; x < 64; x++) {
            for (int z = 0; z < 32; z++) {
                boolean sea = x >= 22 && x < 42;
                for (int y = 40; y <= FLOOR_Y; y++) {
                    cells.set(x, y, z, sea && y > FLOOR_Y - 8 ? FakeCells.LAVA : FakeCells.STONE);
                }
                if (!sea) {
                    for (int y = FLOOR_Y + 1; y <= FLOOR_Y + 6; y++) {
                        cells.set(x, y, z, FakeCells.STONE);
                    }
                }
            }
        }
        // 島の上面は溶岩の面より7ブロック高い
        BlockPos start = new BlockPos(4, FLOOR_Y + 7, 16);
        BlockPos goal = new BlockPos(58, FLOOR_Y + 7, 16);
        WindowField field = built(cells, goal, 32, 16, 40).field(32, 16, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(field);
        assertTrue(Double.isFinite(field.exact(start.getX(), start.getY(), start.getZ())),
                "溶岩の海の向こうの島が目的地へ繋がっていない");
        double optimal = optimalCost(cells, start, goal);
        assertEquals(optimal, field.exact(start.getX(), start.getY(), start.getZ()), optimal * 0.02);
    }

    /** 奈落に浮く2つの島。床は区画のいちばん下にあり、すぐ下の区画は空気だけ。 */
    private static FakeCells islands() {
        FakeCells cells = FakeCells.empty(new SearchBounds(0, 0, 0, 79, 127, 47)).canPlaceBlocks(true)
                .maxVoidBridgeRunBlocks(96);
        for (int x = 0; x < 80; x++) {
            for (int z = 0; z < 48; z++) {
                if (x < 20 || x >= 50) {
                    for (int y = 32; y <= 32 + x % 3; y++) {
                        cells.set(x, y, z, FakeCells.STONE);
                    }
                }
                if (x >= 8 && x < 30 && z > 20) {
                    cells.set(x, 79, z, FakeCells.STONE);
                }
                if (x >= 60 && z < 10) {
                    cells.set(x, 96, z, FakeCells.LAVA);
                }
            }
        }
        return cells;
    }

    @Test
    void skippingEmptySectionsReadsTheSameColumns() {
        BlockPos goal = new BlockPos(72, 33, 24);
        WindowField read = built(islands(), goal, 40, 24, 48).field(40, 24, 48, FarField.UNKNOWN, () -> false);
        WindowField skipped = built(islands().airSections(true), goal, 40, 24, 48).field(40, 24, 48, FarField.UNKNOWN,
                () -> false);
        assertNotNull(read);
        assertNotNull(skipped);
        int nodes = 0;
        for (int x = 0; x < 80; x++) {
            for (int y = 0; y < 128; y++) {
                for (int z = 0; z < 48; z++) {
                    double value = read.exact(x, y, z);
                    assertEquals(value, skipped.exact(x, y, z), 0.0, "(" + x + ", " + y + ", " + z + ")");
                    nodes += Double.isNaN(value) ? 0 : 1;
                }
            }
        }
        assertTrue(nodes > 1000, "比べたノードが少なすぎる: " + nodes);
    }

    @Test
    void valuesOffTheGraphExtendFromTheNearestNodeAcrossSections() {
        BlockPos goal = new BlockPos(72, 33, 24);
        WindowField field = built(islands(), goal, 40, 24, 48).field(40, 24, 48, FarField.UNKNOWN, () -> false);
        assertNotNull(field);
        int compared = 0;
        for (int x = 4; x < 76; x++) {
            for (int y = 24; y < 40; y++) {
                for (int z = 12; z < 20; z++) {
                    if (!Double.isNaN(field.exact(x, y, z))) {
                        continue;
                    }
                    double nearest = Double.POSITIVE_INFINITY;
                    for (int nx = x - 3; nx <= x + 3; nx++) {
                        for (int ny = y - 3; ny <= y + 3; ny++) {
                            for (int nz = z - 3; nz <= z + 3; nz++) {
                                double value = field.exact(nx, ny, nz);
                                if (!Double.isNaN(value)) {
                                    nearest = Math.min(nearest, value + Heuristic.estimate(x, y, z, nx, ny, nz));
                                }
                            }
                        }
                    }
                    if (Double.isFinite(nearest)) {
                        assertEquals(nearest, field.estimate(x, y, z), 0.0, "(" + x + ", " + y + ", " + z + ")");
                        compared++;
                    }
                }
            }
        }
        assertTrue(compared > 1000, "比べた点が少なすぎる: " + compared);
    }

    @Test
    void buildingAheadSkipsDetoursWithAForwardOnlyEstimate() {
        FakeCells cells = world(true);
        BlockPos player = new BlockPos(10, FLOOR_Y + 1, 50);
        BlockPos goal = new BlockPos(54, FLOOR_Y + 1, 50);
        LoadedArea loaded = LoadedArea.square(32, 32, 160);
        FarField far = FarField.forwardOf(FarField.straightLineTo(goal, 10.0), player.getX(), player.getY(), player.getZ());
        NavGraph graph = new NavGraph(goal, 48, 96);
        int everything = graph.missingSections(32, 32, 160, loaded).length;
        NavGraph.Refreshed ahead = graph.refreshAhead(() -> cells, 32, 32, 160, loaded, far, WindowRides.NONE, player,
                null, 1, () -> false);
        assertNotNull(ahead);
        assertTrue(ahead.sectionsBuilt() < everything, ahead.sectionsBuilt() + " / " + everything);
        double optimal = optimalCost(cells, player, goal);
        assertEquals(optimal, ahead.field().estimate(player.getX(), player.getY(), player.getZ()), optimal * 0.01);
    }

    @Test
    void refusesToGuideWhenTheGoalIsCutOff() {
        FakeCells cells = world(false);
        // 目的地は窓の中だが、岩盤に埋まっていて殻のどこからも入れない
        BlockPos goal = new BlockPos(40, FLOOR_Y - 10, 32);
        WindowField field = built(cells, goal, 32, 32, 40).field(32, 32, 40, FarField.UNKNOWN, () -> false);
        assertNotNull(field);
        assertFalse(field.reachesGoal());
    }
}
