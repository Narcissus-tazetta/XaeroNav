package net.prason.xaeronav.pathfinding.async;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.astar.AStarPathfinder;
import net.prason.xaeronav.pathfinding.astar.CostToGo;
import net.prason.xaeronav.pathfinding.astar.Carryover;
import net.prason.xaeronav.pathfinding.astar.PathResult;
import net.prason.xaeronav.pathfinding.astar.PathStep;
import net.prason.xaeronav.pathfinding.astar.SearchLimits;
import net.prason.xaeronav.pathfinding.world.FakeCells;
import net.prason.xaeronav.pathfinding.world.SearchBounds;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 上限（橋の連続長・潜水・落下ダメージ）を段階的に緩める梯子が、<b>予算切れで終わった探索でも</b>
 * 走ることの検証。
 *
 * <p>以前は{@code EXHAUSTED}（範囲内の到達可能セルを舐め尽くした）でしか緩めていなかった。
 * それだと「舐め尽くせるほど狭い地形」でしか緩和が発動せず、広い地形では上限のせいで道が
 * 無いのに上限を緩めないまま失敗し続ける。
 */
@Tag("slow")
class PathfindingExecutorLooseningTest {

    /** 橋の連続長の上限（実機の既定値）。 */
    private static final int BRIDGE_RUN_CAP = 30;

    /** 上限のままでは絶対に渡れない幅の奈落。 */
    private static final int VOID_GAP = 45;

    /**
     * 到達可能セルだけで展開ノード数の上限を使い切る大きさの島。ジ・エンドの島はこちら側で、
     * この違いだけで緩和が走ったり走らなかったりしていた。
     */
    private static final int LARGE_ISLAND_RADIUS = 80;

    /**
     * 時間上限は実機（2秒）より緩く取る。ここで測りたいのは「緩和の段が走るか」であって
     * 実行速度ではなく、CIの速度差で結果が変わるテストにしたくない。
     *
     * <p><b>展開ノード数の上限は削らない。</b>速くしようと下げてみたが、
     * {@link #crossesTheSameVoidThroughTheCoarseGuidedChain}は区間ごとに予算を割るので
     * 190,000を切ると渡れなくなる（160,000で失敗）。崖から1.2倍しか離れていない値に座らせると、
     * コストモデルを触るたびにここが落ちる。遅さは{@code @Tag("slow")}で引き受ける。
     */
    private static final SearchLimits LIMITS =
            new SearchLimits(300_000, 20_000, AStarPathfinder.DEFAULT_HEURISTIC_WEIGHT);

    /**
     * <b>実機で踏んだ形</b>（ジ・エンド、2026-08-27）。大きい島の崖ぎわから、上限より広い奈落の
     * 向こうを目指す。予算は到達可能セルだけで尽きるので探索は{@code NODE_BUDGET}で終わり、
     * 梯子が{@code EXHAUSTED}限定だった頃は<b>ステップ数0＝線が1本も出ない</b>で終わっていた。
     */
    @Test
    void crossesAVoidWiderThanTheBridgeCapFromTheEdgeOfALargeIsland() throws Exception {
        FakeCells cells = twoIslands(LARGE_ISLAND_RADIUS);
        BlockPos start = new BlockPos(LARGE_ISLAND_RADIUS, 61, LARGE_ISLAND_RADIUS);
        BlockPos goal = new BlockPos(LARGE_ISLAND_RADIUS + VOID_GAP + 5, 61, LARGE_ISLAND_RADIUS);

        // 対照。この島が予算切れで終わることがこのテストの前提そのもので、EXHAUSTEDへ倒れると
        // 「舐め尽くせる地形」を検証するだけの空振りになる（島の大きさか予算が動いたとき）
        PathResult bare = new PathfindingExecutor().submitRaw(cells, start, goal, LIMITS).get();
        assertEquals(PathResult.Termination.NODE_BUDGET, bare.termination(),
                "大きい島の探索が予算切れで終わっていない＝この地形が対照になっていない");

        PathResult result = new PathfindingExecutor().submit(cells, start, goal, LIMITS, true, 0).get();

        assertTrue(result.complete(), "崖ぎわからでも渡れるはず: " + result.termination());
        assertTrue(longestBridgeRun(result) > BRIDGE_RUN_CAP,
                "上限を超える橋が架かっている＝緩和の段が走った: " + longestBridgeRun(result));
    }

    /**
     * <b>実機で実際に走っているのはこちら</b>。粗い経由地チェーンの区間探索は
     * {@code COARSE_GUIDED_LEG_TIME_LIMIT_MILLIS}(800ms)しか持っていないので、緩和の期限を
     * 区間の時間上限で取ると最初の探索がそれを使い切って<b>緩和の段が一度も走らない</b>。
     * 緩和はチェーン全体の期限で縛る。
     */
    @Test
    void crossesTheSameVoidThroughTheCoarseGuidedChain() throws Exception {
        FakeCells cells = twoIslands(LARGE_ISLAND_RADIUS);
        BlockPos start = new BlockPos(LARGE_ISLAND_RADIUS, 61, LARGE_ISLAND_RADIUS);
        BlockPos goal = new BlockPos(LARGE_ISLAND_RADIUS + VOID_GAP + 5, 61, LARGE_ISLAND_RADIUS);

        PathResult result = new PathfindingExecutor()
                .submitCoarseGuided(cells, cells.bounds(), start, goal, LIMITS, true, 0).get();

        assertTrue(result.complete(), "区間探索からでも渡れるはず: " + result.termination());
        assertTrue(longestBridgeRun(result) > BRIDGE_RUN_CAP,
                "上限を超える橋が架かっている＝緩和の段が走った: " + longestBridgeRun(result));
    }

    /** 島が小さいうち（{@code EXHAUSTED}に届く側）も従来どおり渡れる。 */
    @Test
    void stillCrossesFromASmallIslandWhereTheSearchExhaustsInstead() throws Exception {
        FakeCells cells = twoIslands(20);
        BlockPos start = new BlockPos(20, 61, 20);
        BlockPos goal = new BlockPos(20 + VOID_GAP + 5, 61, 20);

        // 対照。上の大きい島と分かれるのはここ——両方NODE_BUDGETになったら差が消えている
        PathResult bare = new PathfindingExecutor().submitRaw(cells, start, goal, LIMITS).get();
        assertEquals(PathResult.Termination.EXHAUSTED, bare.termination(),
                "小さい島の探索が舐め尽くしで終わっていない＝大小の対照が崩れている");

        PathResult result = new PathfindingExecutor().submit(cells, start, goal, LIMITS, true, 0).get();

        assertTrue(result.complete(), "小さい島からは元から渡れていた: " + result.termination());
    }

    /**
     * 上限の内側を舐め尽くした後は、途中まで緩めた段が予算切れで終わっても、上限を外した段まで試す（実機のエンドで、上限を
     * 超える許可を出した後も線が出なかった形）。少し緩めただけでは向こう岸に届かず、奈落の上に広がった手で予算が尽きる。
     */
    @Test
    void reachesTheStageWithoutLimitsEvenWhenAnEarlierStageRunsOutOfBudget() throws Exception {
        int cap = 8;
        int budget = 15_000;
        SearchLimits limits = new SearchLimits(budget, 20_000, AStarPathfinder.DEFAULT_HEURISTIC_WEIGHT);
        BlockPos start = new BlockPos(20, 61, 20);
        BlockPos goal = new BlockPos(20 + VOID_GAP + 5, 61, 20);
        CostToGo guide = (x, y, z) -> 36.0 * Math.max(0, 20 + VOID_GAP - Math.max(x, 20))
                + 4.6 * (Math.abs(goal.getX() - x) + Math.abs(z - goal.getZ()));

        // 対照。上限のままなら予算の内側で舐め尽くし、2倍に緩めると予算が尽きる地形であることがこのテストの前提
        assertEquals(PathResult.Termination.EXHAUSTED, new PathfindingExecutor()
                .submitRaw(twoIslands(20).maxBridgeRunBlocks(cap), start, goal, limits).get().termination());
        assertEquals(PathResult.Termination.NODE_BUDGET, new PathfindingExecutor()
                .submitRaw(twoIslands(20).maxBridgeRunBlocks(cap * 2), start, goal, limits).get().termination());

        PathResult result = new PathfindingExecutor().submit(twoIslands(20).maxBridgeRunBlocks(cap), start, goal,
                limits, true, 0, Carryover.NONE, guide).get();

        assertTrue(result.complete(), "上限を外せば渡れるはず: " + result.termination());
        assertTrue(longestBridgeRun(result) > cap * 4, "途中の段で渡れている: " + longestBridgeRun(result));
    }

    /** 上限を厳守する設定では、緩めれば渡れる奈落でも渡らず、上限のせいだと結果に残す。 */
    @Test
    void strictLimitsNeverLoosenAndSayWhy() throws Exception {
        FakeCells cells = twoIslands(20).strictLimits(true);
        BlockPos start = new BlockPos(20, 61, 20);
        BlockPos goal = new BlockPos(20 + VOID_GAP + 5, 61, 20);

        PathResult result = new PathfindingExecutor().submit(cells, start, goal, LIMITS, true, 0).get();

        assertFalse(result.complete(), "上限を超える橋を架けて渡ってしまった");
        assertTrue(longestBridgeRun(result) <= BRIDGE_RUN_CAP, "上限を超える橋: " + longestBridgeRun(result));
        assertEquals(PathResult.Termination.EXHAUSTED, result.termination());
        assertTrue(result.limitsHeld(), "上限が手を捨てたことが結果に残っていない");
    }

    /** 島が大きく、舐め尽くす前に予算が尽きても、緩めれば渡れるなら上限のせいだと結果に残す。 */
    @Test
    void strictLimitsSayWhyEvenWhenTheBudgetRunsOutFirst() throws Exception {
        FakeCells cells = twoIslands(LARGE_ISLAND_RADIUS).strictLimits(true);
        BlockPos start = new BlockPos(LARGE_ISLAND_RADIUS, 61, LARGE_ISLAND_RADIUS);
        BlockPos goal = new BlockPos(LARGE_ISLAND_RADIUS + VOID_GAP + 5, 61, LARGE_ISLAND_RADIUS);

        PathResult result = new PathfindingExecutor().submit(cells, start, goal, LIMITS, true, 0).get();

        assertEquals(PathResult.Termination.NODE_BUDGET, result.termination());
        assertTrue(longestBridgeRun(result) <= BRIDGE_RUN_CAP, "確かめるために引いた経路を返した");
        assertTrue(result.limitsHeld(), "上限が理由だと残っていない");
    }

    /** 中間目標が奈落の上にあっても、上限が無ければそこまで行けるなら上限のせいだと残す。 */
    @Test
    void strictLimitsSayWhyWhenTheWaypointIsOverTheVoid() throws Exception {
        FakeCells cells = twoIslands(LARGE_ISLAND_RADIUS).strictLimits(true);
        BlockPos start = new BlockPos(LARGE_ISLAND_RADIUS, 61, LARGE_ISLAND_RADIUS);
        BlockPos waypoint = new BlockPos(LARGE_ISLAND_RADIUS + VOID_GAP - 5, 61, LARGE_ISLAND_RADIUS);

        PathResult result = new PathfindingExecutor().submit(cells, start, waypoint, LIMITS, true, 4).get();

        assertFalse(result.complete());
        assertEquals(PathResult.Termination.NODE_BUDGET, result.termination());
        assertTrue(result.limitsHeld(), "上限が理由だと残っていない");
    }

    /** 上限を緩めても届かないなら、上限が手を捨てていても上限のせいとは言わない。 */
    @Test
    void strictLimitsAreNotBlamedForAGoalNothingCanReach() throws Exception {
        FakeCells cells = twoIslands(LARGE_ISLAND_RADIUS).strictLimits(true);
        BlockPos start = new BlockPos(LARGE_ISLAND_RADIUS, 61, LARGE_ISLAND_RADIUS);
        BlockPos goal = new BlockPos(LARGE_ISLAND_RADIUS + VOID_GAP + 5, 61, LARGE_ISLAND_RADIUS);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx != 0 || dz != 0 || dy < 0 || dy > 1) {
                        cells.set(goal.getX() + dx, goal.getY() + dy, goal.getZ() + dz, FakeCells.BEDROCK);
                    }
                }
            }
        }

        PathResult result = new PathfindingExecutor().submit(cells, start, goal, LIMITS, true, 0).get();

        assertFalse(result.complete());
        assertEquals(PathResult.Termination.NODE_BUDGET, result.termination());
        assertFalse(result.limitsHeld(), "緩めても届かないのに上限のせいにした");
    }

    /**
     * 目的地が読める範囲の外でも、上限のせいで1手も出ないなら緩めて次の島まで進む（実機のエンドで、架けた橋の途中から
     * 先の案内が出なくなった形）。厳守の設定では進まず、上限のせいだと残す。
     */
    @Test
    void loosensToReachTheNextIslandWhenTheGoalIsOutOfSight() throws Exception {
        FakeCells cells = twoIslands(20);
        // 出発の島を消して、上限の長さだけ残った橋の先端に立たせる
        FakeCells tip = FakeCells.empty(cells.bounds()).canPlaceBlocks(true).maxBridgeRunBlocks(BRIDGE_RUN_CAP);
        tip.set(20, 60, 20, FakeCells.BEDROCK);
        for (int x = 20 + VOID_GAP + 1; x <= 48 + VOID_GAP; x++) {
            for (int z = 0; z <= 40; z++) {
                tip.set(x, 60, z, FakeCells.BEDROCK);
            }
        }
        BlockPos start = new BlockPos(20, 61, 20);
        BlockPos goal = new BlockPos(400, 61, 20);

        PathResult result = new PathfindingExecutor().submit(tip, start, goal, LIMITS, true, 0).get();
        assertFalse(result.steps().isEmpty(), "先へ進む線が出ない: " + result.termination());
        assertTrue(result.steps().get(result.steps().size() - 1).pos().getX() > 20 + VOID_GAP, "次の島に着いていない");

        PathResult strict = new PathfindingExecutor().submit(tip.strictLimits(true), start, goal, LIMITS, true, 0).get();
        assertTrue(strict.steps().isEmpty());
        assertTrue(strict.limitsHeld(), "上限が理由だと残っていない");
    }

    /** 目的地が範囲の外で予算が先に尽きても、上限を外せば次の島へ進めるなら上限のせい。先に島が無ければ言わない。 */
    @Test
    void strictLimitsSayWhyWhenTheGoalIsOutOfSightAndTheBudgetRunsOut() throws Exception {
        BlockPos start = new BlockPos(LARGE_ISLAND_RADIUS, 61, LARGE_ISLAND_RADIUS);
        BlockPos goal = new BlockPos(900, 61, LARGE_ISLAND_RADIUS);
        FakeCells islands = twoIslands(LARGE_ISLAND_RADIUS).strictLimits(true);
        FakeCells alone = FakeCells.empty(islands.bounds()).canPlaceBlocks(true).maxBridgeRunBlocks(BRIDGE_RUN_CAP)
                .strictLimits(true);
        for (int x = 0; x <= LARGE_ISLAND_RADIUS; x++) {
            for (int z = 0; z <= LARGE_ISLAND_RADIUS * 2; z++) {
                alone.set(x, 60, z, FakeCells.BEDROCK);
            }
        }

        // 範囲の外を狙う探索には、実機では航法グラフのガイドが付く。奈落を橋の値段、陸を徒歩の値段で測る
        CostToGo guide = (x, y, z) -> 36.0 * Math.max(0, LARGE_ISLAND_RADIUS + VOID_GAP - Math.max(x, LARGE_ISLAND_RADIUS))
                + 4.6 * (goal.getX() - x + Math.abs(z - goal.getZ()));

        PathResult held = new PathfindingExecutor().submit(islands, start, goal, LIMITS, true, 0, Carryover.NONE, guide).get();
        assertEquals(PathResult.Termination.NODE_BUDGET, held.termination());
        assertTrue(longestBridgeRun(held) <= BRIDGE_RUN_CAP, "確かめるために引いた経路を返した");
        assertTrue(held.limitsHeld(), "上限が理由だと残っていない");

        PathResult nothingBeyond = new PathfindingExecutor().submit(alone, start, goal, LIMITS, true, 0, Carryover.NONE, guide).get();
        assertEquals(PathResult.Termination.NODE_BUDGET, nothingBeyond.termination());
        assertFalse(nothingBeyond.limitsHeld(), "先に足場が無いのに上限のせいにした");
    }

    /** 上限の内側で届くなら、厳守の設定でも普通に届き、上限のせいとは言わない。 */
    @Test
    void strictLimitsStillReachWhatFitsWithinThem() throws Exception {
        int narrowGap = BRIDGE_RUN_CAP - 10;
        SearchBounds bounds = new SearchBounds(-8, 20, -8, 40 + narrowGap + 24, 93, 48);
        FakeCells cells = FakeCells.empty(bounds).canPlaceBlocks(true).maxBridgeRunBlocks(BRIDGE_RUN_CAP)
                .strictLimits(true);
        for (int z = 0; z <= 40; z++) {
            for (int x = 0; x <= 20; x++) {
                cells.set(x, 60, z, FakeCells.BEDROCK);
            }
            for (int x = 21 + narrowGap; x <= 40 + narrowGap; x++) {
                cells.set(x, 60, z, FakeCells.BEDROCK);
            }
        }
        BlockPos start = new BlockPos(20, 61, 20);
        BlockPos goal = new BlockPos(20 + narrowGap + 5, 61, 20);

        PathResult result = new PathfindingExecutor().submit(cells, start, goal, LIMITS, true, 0).get();

        assertTrue(result.complete(), "上限の内側で渡れるはず: " + result.termination());
        assertFalse(result.limitsHeld());
    }

    /** 出発の島 → 奈落{@link #VOID_GAP}マス → 同じ高さの島。始点は出発の島の崖ぎわに置く。 */
    private static FakeCells twoIslands(int islandRadius) {
        SearchBounds bounds = new SearchBounds(-8, 20, -8,
                islandRadius * 2 + VOID_GAP + 16, 93, islandRadius * 2 + 8);
        FakeCells cells = FakeCells.empty(bounds).canPlaceBlocks(true).maxBridgeRunBlocks(BRIDGE_RUN_CAP);
        for (int x = 0; x <= islandRadius; x++) {
            for (int z = 0; z <= islandRadius * 2; z++) {
                cells.set(x, 60, z, FakeCells.BEDROCK);
            }
        }
        for (int x = islandRadius + VOID_GAP + 1; x <= islandRadius * 2 + VOID_GAP + 8; x++) {
            for (int z = 0; z <= islandRadius * 2; z++) {
                cells.set(x, 60, z, FakeCells.BEDROCK);
            }
        }
        return cells;
    }

    private static int longestBridgeRun(PathResult result) {
        int longest = 0;
        int run = 0;
        for (PathStep step : result.steps()) {
            run = step.bridging() ? run + 1 : 0;
            longest = Math.max(longest, run);
        }
        return longest;
    }
}
