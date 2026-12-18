package net.prason.xaeronav.pathfinding.astar;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.coarse.CoarseRouter;
import net.prason.xaeronav.pathfinding.coarse.LiveCoarseSampler;
import net.prason.xaeronav.pathfinding.coarse.VoxelTerrain;
import net.prason.xaeronav.pathfinding.coarse.XaeroMapModel;
import net.prason.xaeronav.pathfinding.navgraph.FarField;
import net.prason.xaeronav.pathfinding.navgraph.LoadedArea;
import net.prason.xaeronav.pathfinding.navgraph.NavGraph;
import net.prason.xaeronav.pathfinding.navgraph.WindowField;
import net.prason.xaeronav.pathfinding.navgraph.WindowRides;
import net.prason.xaeronav.pathfinding.world.CellSource;
import net.prason.xaeronav.pathfinding.world.FakeCells;
import net.prason.xaeronav.pathfinding.world.SearchBounds;
import net.prason.xaeronav.pathfinding.world.StanceFinder;
import net.prason.xaeronav.pathfinding.world.TerrainFixture;
import net.prason.xaeronav.pathfinding.world.WindowedCells;

/**
 * 本番の{@link NavGraph}を歩き通しに組み込み、実測した「窓は正確＋外は推定」と同じ質が出るか、構築とガイドに
 * 何msかかるかを測る。判定を持たない計測。
 *
 * <p>窓の縁のセクションは周りが欠けたまま仮に組み、窓が動いて周りが読めるようになったら組み直す（{@link NavGraph}）。
 */
@Tag("bench")
class NavGraphWalkBenchTest {

    /** 実機の既定（{@code NavGraphGuide.WINDOW_BLOCKS}）。{@code -Pxaeronav.window=128}で振れる。 */
    private static final int WINDOW = Integer.getInteger("xaeronav.window", 224);

    private static final long SEED = 20260917L;

    /**
     * 基準（{@link ProgressiveWalk#fullVisibilityBest}の300万ノード）では返らないルートの最適。3000万ノード・重み1.0の
     * 全視界の探索で測った値で、地形・設定（{@link #netherTerrain}・{@code NetherTrapBenchTest#cells}）を変えたら測り直すこと。
     */
    private static final java.util.Map<String, Double> KNOWN_BEST = java.util.Map.of(
            "-271, 64, 395→-333, 59, 694", 3931.0,
            "-261, 66, 448→-333, 59, 694", 3685.0,
            "-212, 49, 553→-333, 59, 694", 4399.0,
            "-12, 64, 349→-53, 68, 716", 3944.0,
            "72, 69, 439→-53, 68, 716", 3008.0);

    /** 初回だけ目的地の側の半径これの窓で先にガイドを出す（0なら出さない）。{@code -Pxaeronav.firstPreview=160}。 */
    private static final int FIRST_PREVIEW = Integer.getInteger("xaeronav.firstPreview", 0);

    /** 初回の全体の組み立ての時間を出す（先出しと比べる基準）。 */
    private static final boolean FIRST_REPORT = FIRST_PREVIEW > 0 || Boolean.getBoolean("xaeronav.firstReport");

    /** 本番（{@code NavGraphGuide}）と同じく、地上系の次元では航法グラフの下端を{@link NavGraph#floorBelow}で切る。 */
    private static boolean OVERWORLD_FLOOR;

    private record Stats(long[] buildMillis, long[] fieldMillis, int[] maxEdges, long[] maxBytes, long[] phaseMillis) {
    }

    /**
     * 3D粗層を本番（{@code NetherVoxelGuide}）と同じくプレイヤーの位置で組み直す。{@code -Pxaeronav.voxelFollow=false}で
     * 始点で1回だけ組む（離れるほど箱が広がってセル辺が粗くなる効果が模型に出なくなる）。
     */
    private static final boolean VOXEL_FOLLOW =
            Boolean.parseBoolean(System.getProperty("xaeronav.voxelFollow", "true"));

    /** 本番の{@code NetherVoxelGuide.REBUILD_MOVE_BLOCKS}・{@code REBUILD_INSET_BLOCKS}。 */
    private static final double VOXEL_REBUILD_MOVE_BLOCKS = 128.0;
    private static final int VOXEL_REBUILD_INSET_BLOCKS = 32;

    /**
     * @param forwardOnly 本番の{@code NavGraphGuide.Far#forwardOnly}（エンドだけ）と同じく、組み直すたびに窓の中心より
     *                    推定の上で遠い縁を種から外す
     */
    private static Function<BlockPos, CostToGo> guide(FakeCells cells, BlockPos goal, Function<BlockPos, FarField> farAt,
                                                      boolean forwardOnly, Stats stats) {
        NavGraph graph = new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY());
        // 実機はガイドを作り直している間も古いガイドで探す。前に作った中心からこれだけ歩くまで作り直さない
        int lag = Integer.getInteger("xaeronav.navGraphLag", 0);
        BlockPos[] last = {null};
        CostToGo[] cached = {null};
        boolean[] previewed = {false};
        return player -> {
            if (last[0] == null && FIRST_PREVIEW > 0) {
                // 実機の初回の先出し: 目的地の側に寄せた小さい窓だけを組んでガイドを出し、次の呼び出しで窓全体を組む
                // （ProgressiveWalkは16ブロック歩くごとに呼ぶ＝全体が組み上がるまでに歩く数秒ぶん）
                int cpus = Runtime.getRuntime().availableProcessors();
                int[] center = NavGraph.aheadCenter(player.getX(), player.getZ(), goal.getX(), goal.getZ(), WINDOW,
                        FIRST_PREVIEW);
                if (OVERWORLD_FLOOR) {
                    graph.floorBelow(player.getY());
                }
                FarField far = farAt.apply(player);
                if (forwardOnly) {
                    far = FarField.forwardOf(far, player.getX(), player.getY(), player.getZ());
                }
                CellSource window = new WindowedCells(cells, player, WINDOW);
                NavGraph.Refreshed preview = graph.refreshAhead(() -> window, center[0], center[1], FIRST_PREVIEW,
                        LoadedArea.square(player.getX(), player.getZ(), WINDOW), far, WindowRides.NONE, player,
                        ForkJoinPool.commonPool(), Math.max(1, cpus - 1), () -> false);
                System.out.printf(Locale.ROOT, "  先出し %s 中心%d,%d 半径%d セクション%d 構築%dms ガイド%dms%n",
                        player.toShortString(), center[0], center[1], FIRST_PREVIEW, preview.sectionsBuilt(),
                        preview.buildMillis(), preview.field().buildMillis());
                stats.buildMillis()[0] += preview.buildMillis();
                stats.fieldMillis()[0] += preview.field().buildMillis();
                cached[0] = preview.field();
                last[0] = player;
                previewed[0] = true;
                return cached[0];
            }
            // 同じtickの中の呼び出し（見直しと区間の計画）には先出しのガイドを返し続ける
            if (last[0] == null || !player.equals(last[0]) && (previewed[0]
                    || Math.max(Math.abs(player.getX() - last[0].getX()), Math.abs(player.getZ() - last[0].getZ())) >= lag)) {
                boolean afterPreview = previewed[0];
                previewed[0] = false;
                CellSource window = new WindowedCells(cells, player, WINDOW);
                if (OVERWORLD_FLOOR) {
                    graph.floorBelow(player.getY());
                }
                FarField far = farAt.apply(player);
                if (forwardOnly) {
                    far = FarField.forwardOf(far, player.getX(), player.getY(), player.getZ());
                }
                // 実機と同じく並列に組む。FakeCellsは読むだけなら共有してよい。並列度は本番のNavGraphGuide.WORKERS（初回）と
                // REBUILD_WORKERS（歩きながら）に揃える
                int cpus = Runtime.getRuntime().availableProcessors();
                int workers = last[0] == null || afterPreview ? Math.max(1, cpus - 1) : Math.max(1, cpus / 2 - 1);
                NavGraph.Refreshed refreshed = graph.refresh(() -> window, player.getX(), player.getZ(), WINDOW,
                        LoadedArea.square(player.getX(), player.getZ(), WINDOW), far, ForkJoinPool.commonPool(),
                        workers, () -> false);
                WindowField field = refreshed.field();
                if (afterPreview || last[0] == null && FIRST_REPORT) {
                    System.out.printf(Locale.ROOT, "  %s %s セクション%d 構築%dms ガイド%dms%n",
                            afterPreview ? "先出しの後の全体" : "初回の全体", player.toShortString(),
                            refreshed.sectionsBuilt(), refreshed.buildMillis(), field.buildMillis());
                }
                if (Boolean.getBoolean("xaeronav.navGraphVerbose")) {
                    System.out.printf(Locale.ROOT, "  組み直し %s セクション%d 構築%dms ガイド%dms%n", player.toShortString(),
                            refreshed.sectionsBuilt(), refreshed.buildMillis(), field.buildMillis());
                }
                stats.buildMillis()[0] += refreshed.buildMillis();
                stats.fieldMillis()[0] += field.buildMillis();
                stats.fieldMillis()[1] = Math.max(stats.fieldMillis()[1], field.buildMillis());
                for (int i = 0; i < WindowField.PHASES.length; i++) {
                    stats.phaseMillis()[i] += field.phaseMillis()[i];
                }
                stats.maxEdges()[0] = Math.max(stats.maxEdges()[0], field.edges());
                stats.maxBytes()[0] = Math.max(stats.maxBytes()[0], graph.bytes());
                stats.maxBytes()[1] = Math.max(stats.maxBytes()[1], field.bytes());
                cached[0] = field;
                last[0] = player;
            }
            return cached[0];
        };
    }

    /** 頭の上に空が見えているか。実機は地中から始まる案内を先に地上へ出す区間（ガイドを使わない）で解く。 */
    private static boolean underSky(FakeCells cells, BlockPos pos) {
        for (int y = pos.getY() + 2; y <= cells.bounds().maxY(); y++) {
            long cell = cells.cell(pos.getX(), y, pos.getZ());
            if (!net.prason.xaeronav.pathfinding.world.CellData.passableEmpty(cell)
                    && !net.prason.xaeronav.pathfinding.world.CellData.water(cell)) {
                return false;
            }
        }
        return true;
    }

    /** 列の地表から8ブロック以上下で、掘らずに立てる洞窟の床。無ければ{@code null}。 */
    private static BlockPos caveBelow(FakeCells cells, BlockPos surface) {
        for (int y = surface.getY() - 8; y > cells.bounds().minY() + 1; y--) {
            long below = cells.cell(surface.getX(), y - 1, surface.getZ());
            long feet = cells.cell(surface.getX(), y, surface.getZ());
            long head = cells.cell(surface.getX(), y + 1, surface.getZ());
            if (net.prason.xaeronav.pathfinding.world.CellData.standable(below)
                    && net.prason.xaeronav.pathfinding.world.CellData.passableEmpty(feet)
                    && net.prason.xaeronav.pathfinding.world.CellData.passableEmpty(head)
                    && !underSky(cells, new BlockPos(surface.getX(), y, surface.getZ()))) {
                return new BlockPos(surface.getX(), y, surface.getZ());
            }
        }
        return null;
    }

    /** 始点・終点とも空の下にあるルート。 */
    static List<BlockPos[]> surfaceRoutes(FakeCells cells, int count, int min, int max) {
        List<BlockPos[]> routes = new ArrayList<>();
        for (BlockPos[] route : TerrainFixture.randomRoutes(cells, cells.bounds(), SEED, count * 10, min, max)) {
            if (routes.size() < count && underSky(cells, route[0]) && underSky(cells, route[1])) {
                routes.add(route);
            }
        }
        return routes;
    }

    /** 閉包で作った窓のガイドで歩く。閉包は大きいので、航法グラフを測る前に手放せるよう分けてある。 */
    private static ProgressiveWalk.Trace closureWalk(FakeCells cells, BlockPos start, BlockPos goal,
                                                     ProgressiveWalk.Mode mode, FarField far) {
        ClosureGraph closure = ClosureGraph.build(cells, start, goal,
                ClosureGraph.box(cells, start, goal, 224, cells.bounds().minY(), cells.bounds().maxY()));
        BlockPos[] lastPlayer = {null};
        CostToGo[] closureGuide = {null};
        return ProgressiveWalk.trace(cells, start, goal, WINDOW, mode, ProgressiveWalk.Aim.GOAL,
                (Function<BlockPos, CostToGo>) player -> {
                    if (!player.equals(lastPlayer[0])) {
                        closureGuide[0] = closure.windowGuide(goal, player, WINDOW, far::at);
                        lastPlayer[0] = player;
                    }
                    return closureGuide[0];
                }, 1.0);
    }

    private static void measure(String name, FakeCells cells, List<BlockPos[]> routes, ProgressiveWalk.Mode mode,
                                ProgressiveWalk.Aim currentAim, boolean forwardOnly, Function<BlockPos[], FarField> farFor,
                                Function<BlockPos[], Function<BlockPos, CostToGo>> lightFor) {
        measureFollowing(name, cells, routes, mode, currentAim, forwardOnly, route -> {
            FarField far = farFor.apply(route);
            return player -> far;
        }, lightFor);
    }

    /**
     * 航法グラフを組まずに、粗い見積もりだけをガイドに目的地をそのまま狙って歩く（軽量モードの候補）。
     * {@code -Pxaeronav.light=true}で測る。重みは本番の{@code GoalGuide(..., navGraph=false)}と同じ設定値の既定。
     */
    private static final boolean LIGHT = Boolean.getBoolean("xaeronav.light");

    private static final double LIGHT_WEIGHT = Double.parseDouble(System.getProperty("xaeronav.lightWeight",
            String.valueOf(AStarPathfinder.DEFAULT_HEURISTIC_WEIGHT)));

    /** 現世の候補: 地図全体の層1の見積もり（本番は窓の外の推定に使っているもの）。 */
    private static Function<BlockPos[], Function<BlockPos, CostToGo>> layer1Light(FakeCells cells) {
        return route -> {
            CostToGo estimate = CoarseRouter.farEstimate(LiveCoarseSampler.sample(cells, cells.bounds(),
                    route[0].getY(), () -> false), route[1], false, CoarseRouter.BridgePolicy.BRIDGE);
            return player -> estimate;
        };
    }

    private static String traceSummary(ProgressiveWalk.Trace trace, double best, long millis) {
        double ratio = trace.steps().isEmpty() ? Double.POSITIVE_INFINITY : ProgressiveWalk.cost(trace.steps()) / best;
        return String.format(Locale.ROOT, "%.3f 描き変わり%d(足元%d) 捨てた線%.0fブロック 歩き%dms %s", ratio,
                trace.redraws(), trace.nearRedraws(), trace.redrawnBlocks(), millis, trace.stopped());
    }

    private static long gcPauseMillis() {
        long total = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            total += Math.max(0, bean.getCollectionTime());
        }
        return total;
    }

    /** 歩き通しの各点で「それまでの最接近」から目的地へ水平に何ブロック遠ざかったかの最大。 */
    private static double worstRetreat(List<PathStep> steps, BlockPos goal) {
        double closest = Double.POSITIVE_INFINITY;
        double worst = 0;
        for (PathStep step : steps) {
            double left = Math.hypot(step.pos().getX() - goal.getX(), step.pos().getZ() - goal.getZ());
            closest = Math.min(closest, left);
            worst = Math.max(worst, left - closest);
        }
        return worst;
    }

    /**
     * 3D粗層×{@code scale}の窓の外の推定。{@link #VOXEL_FOLLOW}なら本番と同じ引き金（組んだ所から128歩いた・箱の縁から32以内）で
     * プレイヤーの位置から組み直す。
     */
    private static Function<BlockPos, FarField> voxelFar(FakeCells cells, BlockPos start, BlockPos goal, double scale) {
        Function<BlockPos, CostToGo> voxel = voxelFollowing(cells, start, goal);
        return player -> {
            CostToGo current = voxel.apply(player);
            return FarField.of((x, y, z) -> scale * current.estimate(x, y, z));
        };
    }

    /** 3D粗層そのもの。{@link #VOXEL_FOLLOW}なら本番の{@code NetherVoxelGuide}と同じ引き金でプレイヤーの位置から組み直す。 */
    private static Function<BlockPos, CostToGo> voxelFollowing(FakeCells cells, BlockPos start, BlockPos goal) {
        CostToGo[] voxel = {XaeroMapModel.guide(cells, start, goal, NetherLiveWalkTest.NETHER_MIN_Y,
                NetherLiveWalkTest.NETHER_MAX_Y, 1.0, 0L)};
        if (!VOXEL_FOLLOW) {
            return player -> voxel[0];
        }
        BlockPos[] builtAt = {start};
        return player -> {
            SearchBounds box = XaeroMapModel.guideBox(builtAt[0], goal, NetherLiveWalkTest.NETHER_MIN_Y,
                    NetherLiveWalkTest.NETHER_MAX_Y);
            boolean inside = player.getX() >= box.minX() + VOXEL_REBUILD_INSET_BLOCKS
                    && player.getX() <= box.maxX() - VOXEL_REBUILD_INSET_BLOCKS
                    && player.getZ() >= box.minZ() + VOXEL_REBUILD_INSET_BLOCKS
                    && player.getZ() <= box.maxZ() - VOXEL_REBUILD_INSET_BLOCKS;
            if (!inside || Math.hypot(player.getX() - builtAt[0].getX(), player.getZ() - builtAt[0].getZ())
                    >= VOXEL_REBUILD_MOVE_BLOCKS) {
                builtAt[0] = player;
                voxel[0] = XaeroMapModel.guide(cells, player, goal, NetherLiveWalkTest.NETHER_MIN_Y,
                        NetherLiveWalkTest.NETHER_MAX_Y, 1.0, 0L);
                if (Boolean.getBoolean("xaeronav.navGraphVerbose")) {
                    System.out.printf(Locale.ROOT, "  3D粗層を組み直し %s 辺%d%n", player.toShortString(),
                            VoxelTerrain.cellBlocksFor(XaeroMapModel.guideBox(player, goal,
                                    NetherLiveWalkTest.NETHER_MIN_Y, NetherLiveWalkTest.NETHER_MAX_Y)));
                }
            }
            return voxel[0];
        };
    }

    private static void measureFollowing(String name, FakeCells cells, List<BlockPos[]> routes, ProgressiveWalk.Mode mode,
                                         ProgressiveWalk.Aim currentAim, boolean forwardOnly,
                                         Function<BlockPos[], Function<BlockPos, FarField>> farFor,
                                         Function<BlockPos[], Function<BlockPos, CostToGo>> lightFor) {
        List<List<Double>> ratios = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        List<Double> retreats = new ArrayList<>();
        for (BlockPos[] route : routes.subList(Math.min(routes.size(), Integer.getInteger("xaeronav.routeSkip", 0)),
                Math.min(routes.size(), Integer.getInteger("xaeronav.routeLimit", 99)))) {
            BlockPos start = StanceFinder.resolveStart(cells, route[0]);
            BlockPos goal = StanceFinder.resolveGoal(cells, route[1]);
            double best = ProgressiveWalk.fullVisibilityBest(cells, start, goal);
            if (!Double.isFinite(best)) {
                best = KNOWN_BEST.getOrDefault(start.toShortString() + "→" + goal.toShortString(), best);
            }
            Function<BlockPos, FarField> farAt = farFor.apply(new BlockPos[] {start, goal});
            FarField far = farAt.apply(start);

            // 航法グラフの実装だけを測り直すときは、重い2本（現行・閉包の窓）を飛ばす
            boolean graphOnly = Boolean.getBoolean("xaeronav.navGraphOnly");
            long currentBegan = System.nanoTime();
            ProgressiveWalk.Trace current = graphOnly ? null
                    : ProgressiveWalk.trace(cells, start, goal, WINDOW, mode, currentAim, null);
            long currentMillis = (System.nanoTime() - currentBegan) / 1_000_000L;
            ProgressiveWalk.Trace light = null;
            long lightMillis = 0;
            if (LIGHT && lightFor != null) {
                long lightBegan = System.nanoTime();
                light = ProgressiveWalk.trace(cells, start, goal, WINDOW, mode, ProgressiveWalk.Aim.GOAL,
                        lightFor.apply(new BlockPos[] {start, goal}), LIGHT_WEIGHT);
                lightMillis = (System.nanoTime() - lightBegan) / 1_000_000L;
            }
            if (current != null || light != null) {
                System.out.printf(Locale.ROOT, "%s %s→%s 基準%.0f 現行 %s 軽量 %s%n", name, start.toShortString(),
                        goal.toShortString(), best, current == null ? "-" : traceSummary(current, best, currentMillis),
                        light == null ? "-" : traceSummary(light, best, lightMillis));
            }
            ProgressiveWalk.Trace closureWalk = graphOnly || Boolean.getBoolean("xaeronav.skipClosure") ? null
                    : closureWalk(cells, start, goal, mode, far);

            Stats stats = new Stats(new long[1], new long[2], new int[1], new long[2], new long[WindowField.PHASES.length]);
            long gcBefore = gcPauseMillis();
            long walkBegan = System.nanoTime();
            ProgressiveWalk.UNGUIDED_LEGS.set(0);
            ProgressiveWalk.REVIEWS.set(0);
            ProgressiveWalk.Trace graphWalk = ProgressiveWalk.trace(cells, start, goal, WINDOW, mode,
                    ProgressiveWalk.Aim.GOAL, guide(cells, goal, farAt, forwardOnly, stats), 1.0);
            long walkMillis = (System.nanoTime() - walkBegan) / 1_000_000L;
            long gcMillis = gcPauseMillis() - gcBefore;
            double retreat = worstRetreat(graphWalk.steps(), goal);
            retreats.add(retreat);
            double[] values = new double[4];
            ProgressiveWalk.Trace[] traces = {current, closureWalk, graphWalk, light};
            for (int i = 0; i < 4; i++) {
                values[i] = traces[i] == null || traces[i].steps().isEmpty() ? Double.POSITIVE_INFINITY
                        : ProgressiveWalk.cost(traces[i].steps()) / best;
                ratios.get(i).add(values[i]);
            }
            System.out.printf(Locale.ROOT,
                    "%s %s→%s 基準%.0f tick 現行%.3f 閉包の窓%.3f 航法グラフ%.5f(%.0f tick) 最大の後退%.0f 使えない区間%d 見直し%d 描き変わり%d(足元%d) 繋ぎ目%d 構築計%dms ガイド計%dms(最大%dms index%d/count%d/fill%d/settle%d) 歩き全体%dms GC%dms cpus%d 辺最大%d グラフ最大%dMB ガイド最大%dMB %s%n",
                    name, start.toShortString(), goal.toShortString(), best, values[0], values[1], values[2],
                    graphWalk.steps().isEmpty() ? Double.POSITIVE_INFINITY : ProgressiveWalk.cost(graphWalk.steps()),
                    retreat,
                    ProgressiveWalk.UNGUIDED_LEGS.get(), ProgressiveWalk.REVIEWS.get(), graphWalk.redraws(),
                    graphWalk.nearRedraws(), graphWalk.joints().size(), stats.buildMillis()[0], stats.fieldMillis()[0], stats.fieldMillis()[1],
                    stats.phaseMillis()[0], stats.phaseMillis()[1], stats.phaseMillis()[2], stats.phaseMillis()[3],
                    walkMillis, gcMillis, Runtime.getRuntime().availableProcessors(),
                    stats.maxEdges()[0], stats.maxBytes()[0] >> 20, stats.maxBytes()[1] >> 20, graphWalk.stopped());
        }
        String[] names = {"現行", "閉包の窓", "航法グラフ", "軽量"};
        for (int i = 0; i < 4; i++) {
            List<Double> list = ratios.get(i);
            System.out.printf(Locale.ROOT, "== %s %s 平均%.3f 最悪%.3f%n", name, names[i],
                    list.stream().filter(Double::isFinite).mapToDouble(Double::doubleValue).average().orElse(0),
                    list.stream().mapToDouble(Double::doubleValue).max().orElse(0));
        }
        System.out.printf(Locale.ROOT, "== %s 航法グラフ 最大の後退 %s (forwardOnly=%s voxelFollow=%s)%n", name,
                retreats.stream().map(r -> String.format(Locale.ROOT, "%.0f", r)).toList(), forwardOnly, VOXEL_FOLLOW);
    }

    /** {@link NetherLiveWalkTest#terrain}を実機の既定（溶岩の橋30ブロック・落下ダメージを許さない）に揃えたもの。 */
    private static FakeCells netherTerrain() throws IOException {
        return NetherLiveWalkTest.terrain().maxLavaBridgeRunBlocks(30).maxFallDamagePoints(0);
    }

    /** 設定は実機の既定（落下ダメージを許さない）。 */
    private static FakeCells overworld(String resource) throws IOException {
        return TerrainFixture.load(resource, bounds -> FakeCells.empty(bounds)
                .canPlaceBlocks(true).maxBridgeRunBlocks(96).maxFallDamagePoints(0));
    }

    @Test
    void wideLong() throws IOException {
        OVERWORLD_FLOOR = true;
        FakeCells cells = overworld("/overworld_wide.txt.gz");
        measure("地上/広域(長)", cells, surfaceRoutes(cells, 4, 200, 450), ProgressiveWalk.Mode.EXTEND,
                ProgressiveWalk.Aim.HORIZON, false, route -> layer1Far(CoarseRouter.farEstimate(LiveCoarseSampler.sample(
                        cells, cells.bounds(), route[0].getY(), () -> false), route[1], false,
                        CoarseRouter.BridgePolicy.BRIDGE)), layer1Light(cells));
    }

    /**
     * 始点が空の下に無い（洞窟・水中・岩の下）ルート。地中の始点は殻に繋がらないことがあり、そのときは航法グラフを使わず
     * 従来の区間で解く（{@link ProgressiveWalk#trace}の{@code unguided}）。
     */
    @Test
    void wideLongUnderground() throws IOException {
        OVERWORLD_FLOOR = true;
        FakeCells cells = overworld("/overworld_wide.txt.gz");
        List<BlockPos[]> routes = new ArrayList<>();
        for (BlockPos[] route : TerrainFixture.randomRoutes(cells, cells.bounds(), SEED, 400, 200, 450)) {
            BlockPos cave = caveBelow(cells, route[0]);
            if (routes.size() < 4 && cave != null) {
                routes.add(new BlockPos[] {cave, route[1]});
            }
        }
        measure("地上/広域(長・地中始点)", cells, routes, ProgressiveWalk.Mode.EXTEND, ProgressiveWalk.Aim.HORIZON,
                false, route -> layer1Far(CoarseRouter.farEstimate(LiveCoarseSampler.sample(cells, cells.bounds(),
                        route[0].getY(), () -> false), route[1], false, CoarseRouter.BridgePolicy.BRIDGE)), layer1Light(cells));
    }

    @Test
    void end() throws IOException {
        FakeCells cells = overworld("/end_terrain_columns.txt.gz");
        measure("エンド", cells, TerrainFixture.randomRoutes(cells, cells.bounds(), SEED, 4, 120, 220),
                ProgressiveWalk.Mode.EXTEND, ProgressiveWalk.Aim.HORIZON, true,
                route -> "unknown".equals(System.getProperty("xaeronav.navGraphFar")) ? FarField.UNKNOWN
                        : endFar(cells, route), null);
    }

    /**
     * 本番（{@code PathfindingState#goalGuide}）のエンドの窓の外: 目的地までの直線距離に、長距離ルートの地図が未知のセルに
     * 付ける倍率（{@link CoarseRouter#unknownMultiplier}）を掛ける。地図は地形ファイル全体から取る。
     */
    private static FarField endFar(FakeCells cells, BlockPos[] route) {
        return FarField.straightLineTo(route[1], CoarseRouter.unknownMultiplier(
                LiveCoarseSampler.sample(cells, cells.bounds(), route[0].getY(), () -> false)));
    }

    /** 実機のエンドの外側の島（島の間が16ブロックを超える奈落）。実機で詰まった地点から。 */
    @Test
    void endOuterIslands() throws IOException {
        FakeCells cells = TerrainFixture.load("/end_outer_islands.txt.gz", bounds -> FakeCells.empty(bounds)
                .canPlaceBlocks(true).maxFallDamagePoints(0).maxBridgeRunBlocks(96).maxVoidBridgeRunBlocks(96));
        List<BlockPos[]> routes = List.of(
                new BlockPos[] {new BlockPos(2298, 57, 1149), new BlockPos(2440, 60, 1160)},
                new BlockPos[] {new BlockPos(2163, 54, 1047), new BlockPos(2298, 57, 1149)},
                new BlockPos[] {new BlockPos(2028, 57, 1098), new BlockPos(2440, 60, 1160)});
        measure("エンド外側の島", cells, routes, ProgressiveWalk.Mode.EXTEND, ProgressiveWalk.Aim.HORIZON, true,
                route -> endFar(cells, route), null);
    }

    /** 実機のネザーで溶岩の海の周りを行き来した区間。溶岩を挟んだ小島を渡れないと、外周へ出ては引き返す。 */
    @Test
    void netherLavaSea() throws IOException {
        FakeCells cells = netherTerrain();
        double scale = Double.parseDouble(System.getProperty("xaeronav.navGraphFarScale", "1.0"));
        List<BlockPos[]> routes = List.of(
                new BlockPos[] {new BlockPos(-271, 64, 395), new BlockPos(-333, 59, 694)},
                new BlockPos[] {new BlockPos(-261, 66, 448), new BlockPos(-333, 59, 694)},
                new BlockPos[] {new BlockPos(-212, 48, 553), new BlockPos(-333, 59, 694)});
        measureFollowing("ネザー溶岩の海", cells, routes, ProgressiveWalk.Mode.REPAIR, ProgressiveWalk.Aim.GOAL, false,
                route -> voxelFar(cells, route[0], route[1], scale), route -> voxelFollowing(cells, route[0], route[1]));
    }

    @Test
    void nether() throws IOException {
        FakeCells cells = netherTerrain();
        // 本番のNavGraphGuide.VOXEL_FAR_SCALE
        double scale = Double.parseDouble(System.getProperty("xaeronav.navGraphFarScale", "1.0"));
        measureFollowing("ネザー(外=3D粗層x" + scale + ")", cells, NetherLiveWalkTest.routes(), ProgressiveWalk.Mode.REPAIR,
                ProgressiveWalk.Aim.GOAL, false, route -> voxelFar(cells, route[0], route[1], scale), route -> voxelFollowing(cells, route[0], route[1]));
    }

    /** 実機で罠(-65,47,521)へ入っては引き返した溶岩の多い地形（{@link NetherTrapBenchTest}）。条件は実機の既定に揃える。 */
    @Test
    void netherTrap() throws IOException {
        FakeCells cells = NetherTrapBenchTest.cells();
        double scale = Double.parseDouble(System.getProperty("xaeronav.navGraphFarScale", "1.0"));
        List<BlockPos[]> routes = NetherTrapBenchTest.STARTS.stream()
                .map(start -> new BlockPos[] {start, NetherTrapBenchTest.GOAL}).toList();
        measureFollowing("ネザー罠", cells, routes, ProgressiveWalk.Mode.REPAIR, ProgressiveWalk.Aim.GOAL, false,
                route -> voxelFar(cells, route[0], route[1], scale), route -> voxelFollowing(cells, route[0], route[1]));
    }

    /** 地下まで書き出した実機の海沿い（{@code tools/dump_terrain_columns.py ... --depth 0}）。洞窟が何層もある。 */
    @Test
    void overworldOceanFull() throws IOException {
        OVERWORLD_FLOOR = true;
        FakeCells cells = overworld("/overworld_ocean_full.txt.gz");
        List<BlockPos[]> routes = new ArrayList<>(surfaceRoutes(cells, 4, 150, 300));
        for (BlockPos[] route : TerrainFixture.randomRoutes(cells, cells.bounds(), SEED, 400, 150, 300)) {
            BlockPos cave = caveBelow(cells, route[0]);
            if (routes.size() < 7 && cave != null) {
                routes.add(new BlockPos[] {cave, route[1]});
            }
        }
        measure("地上/海沿い(地下込み)", cells, routes, ProgressiveWalk.Mode.EXTEND, ProgressiveWalk.Aim.HORIZON,
                false, route -> layer1Far(CoarseRouter.farEstimate(LiveCoarseSampler.sample(cells, cells.bounds(),
                        route[0].getY(), () -> false), route[1], false, CoarseRouter.BridgePolicy.BRIDGE)), layer1Light(cells));
    }

    private static FarField layer1Far(CostToGo estimate) {
        return FarField.byGoal(FarField.of(estimate), FarField.UNKNOWN);
    }
}
