package net.prason.xaeronav.pathfinding.astar;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.coarse.CoarseMap;
import net.prason.xaeronav.pathfinding.corridor.SurfaceCostToGo;
import net.prason.xaeronav.pathfinding.corridor.SurfaceGrid;
import net.prason.xaeronav.pathfinding.corridor.SurfaceGridBuilder;
import net.prason.xaeronav.pathfinding.cost.ActionCosts;
import net.prason.xaeronav.pathfinding.coarse.CoarseMapBuilder;
import net.prason.xaeronav.pathfinding.coarse.CoarseRouter;
import net.prason.xaeronav.pathfinding.coarse.LiveCoarseSampler;
import net.prason.xaeronav.pathfinding.coarse.XaeroMapModel;
import net.prason.xaeronav.pathfinding.navgraph.FarField;
import net.prason.xaeronav.pathfinding.navgraph.LearnedFar;
import net.prason.xaeronav.pathfinding.navgraph.LoadedArea;
import net.prason.xaeronav.pathfinding.navgraph.NavGraph;
import net.prason.xaeronav.pathfinding.navgraph.WindowField;
import net.prason.xaeronav.pathfinding.world.CellData;
import net.prason.xaeronav.pathfinding.world.FakeCells;
import net.prason.xaeronav.pathfinding.world.SearchBounds;
import net.prason.xaeronav.pathfinding.world.StanceFinder;
import net.prason.xaeronav.pathfinding.world.WindowedCells;

/** 保存ワールドから書き出した箱の中で、ランダムな始点・目的地を本番の設定で歩き通す。 */
@Tag("bench")
public class RandomSweepBenchTest {

    /** 書き出した箱（{@code <箱>.txt.gz}）を置いたディレクトリ。{@code -Pxaeronav.sweepDir=...}で渡す。 */
    private static final Path DIR = Path.of(System.getProperty("xaeronav.sweepDir", "."));
    private static final int WINDOW = Integer.getInteger("xaeronav.window", 224);
    /** 箱全体を1つの窓で覆った航法グラフを真値にして、損を「どのガイドが引いた手か」で分ける。 */
    private static final boolean TRUTH = Boolean.getBoolean("xaeronav.sweepTruth");
    /** 窓の外の推定を真値そのものにする（窓の外を完璧に知っていたらの上界）。{@code sweepTruth}と一緒に使う。 */
    private static final boolean PERFECT_FAR = Boolean.getBoolean("xaeronav.sweepPerfectFar");
    /** 組み直しの集計（組んだセクション数・組む時間ms・組み直し全体ms・回数・覚える時間ms・覚えた点）。ルートごとに0へ戻す。 */
    private static final long[] BUILD_STATS = new long[6];
    /** 窓の値を覚えて窓の外の推定の下限にする（{@link LearnedFar}、本番はネザーで有効）。 */
    private static final boolean LEARN = Boolean.parseBoolean(System.getProperty("xaeronav.sweepLearn", "true"));
    /** ネザーの窓の外の推定（3D粗層）に掛ける倍率。本番は{@code NavGraphGuide.VOXEL_FAR_SCALE}。 */
    private static final double FAR_SCALE = Double.parseDouble(System.getProperty("xaeronav.navGraphFarScale", "1.0"));
    /**
     * 0より大きければ、ネザーの3D粗層を「歩いた所からこの距離（ブロック）以内のチャンクだけ地図が持っている」状態で組む。
     * 実機の地図は歩くうちに埋まり、組み直すたびに推定が下がる。0なら全チャンクを知っている。
     */
    private static final int MAP_REACH = Integer.getInteger("xaeronav.netherMapReach", 0);
    /**
     * {@link #MAP_REACH}のときに地図が持つ洞窟レイヤー。既定の{@code walked}は実機のXaeroと同じく、歩いた各点の
     * {@code caveStart}のレイヤーを周りのチャンクへ書く（{@link WalkedMap}）。番号の列（例{@code 5}）ならどのチャンクも
     * そのレイヤーだけ、{@code all}なら地図ありと同じく全高の床（{@code null}）。
     */
    private static final String CAVE_LAYER_MODE = System.getProperty("xaeronav.netherCaveLayers", "walked");
    private static final boolean WALKED_LAYERS = "walked".equals(CAVE_LAYER_MODE);
    private static final int[] CAVE_LAYERS = WALKED_LAYERS || "all".equals(CAVE_LAYER_MODE)
            ? null
            : java.util.Arrays.stream(CAVE_LAYER_MODE.split(",")).mapToInt(Integer::parseInt).toArray();
    /** {@link #MAP_REACH}のとき、歩いた範囲に関係なく全チャンクを地図が持っているとみなす（洞窟レイヤーの効きだけを測る）。 */
    private static final boolean MAP_ALL = Boolean.getBoolean("xaeronav.netherMapAll");
    /** ネザーの3D粗層を組み直す歩行距離（本番の{@code NetherVoxelGuide#REBUILD_MOVE_BLOCKS}と同じ既定）。 */
    private static final int VOXEL_REBUILD = Integer.getInteger("xaeronav.voxelRebuild", 128);
    private static final int ROUTES = Integer.getInteger("xaeronav.routes", 8);
    private static final boolean UNKNOWN_MAP = Boolean.getBoolean("xaeronav.unknownMap");
    private static final int MIN_BLOCKS = Integer.getInteger("xaeronav.sweepMin", 100);
    private static final int MAX_BLOCKS = Integer.getInteger("xaeronav.sweepMax", 350);
    /** {@code random}なら実行ごとに変える。引いた値は出力の見出しに残すので、同じ組を後から再現できる。 */
    private static final long SEED = seed(System.getProperty("xaeronav.sweepSeed", "0"));
    /** 始点・目的地を置く範囲（箱の中心からの半径）。窓が箱の外を見ないよう、既定は768四方の箱で±200。 */
    private static final int SPREAD = Integer.getInteger("xaeronav.sweepSpread", 200);
    private static final String TAG = System.getProperty("xaeronav.sweepTag", "");
    /** 各ルートでガイド無し・重み1のA*（許容な下限だけ）を回して厳密な最適を出す。{@code sweepExactOnly}なら歩きは省く。 */
    private static final boolean EXACT = Boolean.getBoolean("xaeronav.sweepExact");
    private static final boolean EXACT_ONLY = Boolean.getBoolean("xaeronav.sweepExactOnly");
    private static final int EXACT_NODES = Integer.getInteger("xaeronav.exactNodes", 60_000_000);
    private static final int EXACT_SECONDS = Integer.getInteger("xaeronav.exactSeconds", 1800);

    public enum Dim { OVERWORLD, NETHER, END }

    @Test
    void overworld() throws IOException {
        sweep(Dim.OVERWORLD, boxes("ow1,ow2,ow3"));
    }

    @Test
    void nether() throws IOException {
        sweep(Dim.NETHER, boxes("ne1,ne2,ne3"));
    }

    @Test
    void end() throws IOException {
        sweep(Dim.END, boxes("en0,en1,en2,en3,en4"));
    }

    /** {@code -Pxaeronav.alongPoints=箱:x,y,z:x,y,z;...}のルートを1本ずつ、全視界の最適と比べて歩く。 */
    @Test
    void focus() throws IOException {
        Path out = Path.of(System.getProperty("xaeronav.profileOut", "."), "sweep-focus.txt");
        Files.deleteIfExists(out);
        for (String spec : System.getProperty("xaeronav.alongPoints", "").split(";")) {
            String[] p = spec.split(":");
            Dim dim = p[0].startsWith("ow") ? Dim.OVERWORLD : p[0].startsWith("ne") ? Dim.NETHER : Dim.END;
            ProgressiveWalk.END_LANDING = dim == Dim.END;
            FakeCells cells = load(DIR.resolve(p[0] + ".txt.gz"), dim);
            BlockPos start = parse(p[1]);
            BlockPos goal = parse(p[2]);
            long began = System.currentTimeMillis();
            double best = Double.NaN;
            if (!Boolean.getBoolean("xaeronav.skipClosure")) {
                PathResult full = new net.prason.xaeronav.pathfinding.async.PathfindingExecutor().submit(cells,
                        StanceFinder.resolveStart(cells, start), StanceFinder.resolveGoal(cells, goal),
                        new SearchLimits(3_000_000, 300_000, 1.0), true, 0, Carryover.NONE, null).join();
                best = full.complete() ? ProgressiveWalk.cost(full.steps()) : Double.POSITIVE_INFINITY;
                log(out, String.format(Locale.ROOT, "  全視界 %s 展開%d 手%d 値段%.0f", full.termination(),
                        full.expandedNodes(), full.steps().size(), best));
                StringBuilder path = new StringBuilder("  最適の道筋");
                for (int i = 0; i < full.steps().size(); i += 40) {
                    path.append(' ').append(full.steps().get(i).pos().toShortString().replace(" ", ""));
                }
                log(out, path.toString());
            }
            log(out, String.format(Locale.ROOT, "# %s %s→%s 全視界の最適%.0f (%ds)", p[0], start.toShortString(),
                    goal.toShortString(), best, (System.currentTimeMillis() - began) / 1000));
            CoarseMap sampled = dim == Dim.NETHER ? null : LiveCoarseSampler.sample(cells, cells.bounds());
            BlockPos resolvedStart = StanceFinder.resolveStart(cells, start);
            BlockPos resolvedGoal = StanceFinder.resolveGoal(cells, goal);
            LossBook book = TRUTH ? new LossBook(cells, resolvedStart, resolvedGoal) : null;
            Function<BlockPos, CostToGo> guide = guide(cells, dim, resolvedStart, resolvedGoal, sampled, null);
            ProgressiveWalk.Trace trace;
            try {
                trace = ProgressiveWalk.trace(cells, resolvedStart, resolvedGoal, WINDOW, ProgressiveWalk.Mode.REPAIR,
                        ProgressiveWalk.Aim.GOAL, player -> {
                            CostToGo g = guide.apply(player);
                            if (book != null) {
                                book.guide(g, player, g instanceof WindowField f
                                        ? f.descend(player.getX(), player.getY(), player.getZ()) : null);
                            }
                            return g;
                        }, 1.0);
            } finally {
                ProgressiveWalk.LEG_LISTENER = steps -> { };
                ProgressiveWalk.STEP_LISTENER = pos -> { };
            }
            double cost = trace.steps().isEmpty() ? Double.POSITIVE_INFINITY : ProgressiveWalk.cost(trace.steps());
            log(out, String.format(Locale.ROOT, "  歩き通し 値段%.0f 最適比%.3f 後退%.0f 重複%d %s", cost, cost / best,
                    worstRetreat(trace.steps(), goal), ProgressiveWalk.selfOverlaps(trace.steps()), trace.stopped()));
            if (book != null && !trace.steps().isEmpty()) {
                log(out, book.report(resolvedStart, trace.steps()));
            }
        }
    }

    private static BlockPos parse(String s) {
        String[] v = s.split(",");
        return new BlockPos(Integer.parseInt(v[0].trim()), Integer.parseInt(v[1].trim()), Integer.parseInt(v[2].trim()));
    }

    private static long seed(String value) {
        return value.equals("random") ? new Random().nextLong() : Long.parseLong(value);
    }

    private static List<String> boxes(String defaults) {
        return List.of(System.getProperty("xaeronav.sweepBoxes", defaults).split(","));
    }

    private static void sweep(Dim dim, List<String> boxes) throws IOException {
        ProgressiveWalk.END_LANDING = dim == Dim.END;
        Path out = Path.of(System.getProperty("xaeronav.profileOut", "."), "sweep-" + dim + (UNKNOWN_MAP ? "-unknown" : "") + TAG + ".txt");
        Files.deleteIfExists(out);
        for (String box : boxes) {
            FakeCells cells = load(DIR.resolve(box + ".txt.gz"), dim);
            List<BlockPos[]> routes = routes(cells, dim, box.hashCode() + SEED);
            log(out, String.format(Locale.ROOT, "# 箱%s %s ルート%d本 種%d", box, cells.bounds(), routes.size(), SEED));
            CoarseMap sampled = dim == Dim.NETHER ? null : LiveCoarseSampler.sample(cells, cells.bounds());
            // 同じ組のうち一部だけ回す（{@code -Pxaeronav.sweepOnly=4,5,7}、0始まり）。重い条件で悪いルートだけ測り直す用
            List<String> only = List.of(System.getProperty("xaeronav.sweepOnly", "").split(","));
            for (int index = 0; index < routes.size(); index++) {
                if (!only.get(0).isEmpty() && !only.contains(Integer.toString(index))) {
                    continue;
                }
                BlockPos[] route = routes.get(index);
                BlockPos start = StanceFinder.resolveStart(cells, route[0]);
                BlockPos goal = StanceFinder.resolveGoal(cells, route[1]);
                if (EXACT) {
                    // 航法グラフの真値は掘る区間を安く見るので、ガイド無し（Heuristicだけ＝許容）・重み1のA*を物差しにする
                    long t0 = System.currentTimeMillis();
                    PathResult exact = new AStarPathfinder(cells, new SearchLimits(EXACT_NODES, EXACT_SECONDS * 1000L, 1.0))
                            .search(start, goal, () -> false);
                    log(out, String.format(Locale.ROOT, "%s %s→%s 厳密 %s 展開%d 値段%.0f %ds", box, start.toShortString(),
                            goal.toShortString(), exact.termination(), exact.expandedNodes(),
                            exact.complete() ? ProgressiveWalk.cost(exact.steps()) : Double.NaN,
                            (System.currentTimeMillis() - t0) / 1000));
                    if (EXACT_ONLY) {
                        continue;
                    }
                }
                LossBook book = TRUTH ? new LossBook(cells, start, goal) : null;
                SURFACE_CACHE.clear();
                Function<BlockPos, CostToGo> guide = guide(cells, dim, start, goal, sampled,
                        PERFECT_FAR && book != null ? book.truth : null);
                int[] unguided = {0};
                long began = System.currentTimeMillis();
                ProgressiveWalk.UNGUIDED_LEGS.set(0);
                java.util.Arrays.fill(BUILD_STATS, 0);
                ProgressiveWalk.Trace trace;
                try {
                    trace = ProgressiveWalk.trace(cells, start, goal, WINDOW, ProgressiveWalk.Mode.REPAIR,
                            ProgressiveWalk.Aim.GOAL, player -> {
                                CostToGo g = guide.apply(player);
                                WindowField.Descent d = g instanceof WindowField f
                                        ? f.descend(player.getX(), player.getY(), player.getZ()) : null;
                                if (g instanceof WindowField && d == null) {
                                    unguided[0]++;
                                }
                                if (book != null) {
                                    book.guide(g, player, d);
                                }
                                return g;
                            }, 1.0);
                } catch (RuntimeException | OutOfMemoryError e) {
                    log(out, String.format(Locale.ROOT, "%s→%s 例外 %s", start.toShortString(), goal.toShortString(), e));
                    continue;
                } finally {
                    ProgressiveWalk.LEG_LISTENER = steps -> { };
                    ProgressiveWalk.STEP_LISTENER = pos -> { };
                }
                long secs = (System.currentTimeMillis() - began) / 1000;
                List<PathStep> steps = trace.steps();
                double lower = Heuristic.estimate(start.getX(), start.getY(), start.getZ(), goal.getX(), goal.getY(), goal.getZ());
                double cost = steps.isEmpty() ? Double.POSITIVE_INFINITY : ProgressiveWalk.cost(steps);
                int edge = edgeSteps(cells, start, steps);
                log(out, String.format(Locale.ROOT,
                        "%s %s→%s 直線%.0f 到達=%s 値段%.0f 下限比%.2f 手%d 後退%.0f 重複%d 描き変わり%d(足元%d) 繋ぎ目%d ガイド無し区間%d 空のガイド%d 置く%d 掘る%d 縁%d 割増抜き%.0f %ds %s",
                        box, start.toShortString(), goal.toShortString(), ProgressiveWalk.horizontal(start, goal),
                        !steps.isEmpty(), cost, cost / lower, steps.size(), worstRetreat(steps, goal),
                        ProgressiveWalk.selfOverlaps(steps), trace.redraws(), trace.nearRedraws(), trace.joints().size(),
                        ProgressiveWalk.UNGUIDED_LEGS.get(), unguided[0],
                        steps.stream().filter(s -> s.placedBlockPos() != null).count(),
                        steps.stream().filter(PathStep::digging).count(), edge, cost - edge * ActionCosts.EDGE_HAZARD_PENALTY_TICKS,
                        secs, trace.stopped()));
                log(out, String.format(Locale.ROOT, "  組み直し%d回 組んだセクション%d 組む%dms 全体%dms 覚える%dms 覚えた点%d",
                        BUILD_STATS[3], BUILD_STATS[0], BUILD_STATS[1], BUILD_STATS[2], BUILD_STATS[4], BUILD_STATS[5]));
                if (book != null && !steps.isEmpty()) {
                    log(out, book.report(start, steps));
                }
            }
        }
    }

    /**
     * 歩いた経路の損（値段 − 真値の減り）を、その手を引いたときのガイド（何回目の組み直しか）ごとに分ける。
     * 0回目のガイドが引いた手の損が「最初の計画の出口選び」、それ以降が「窓が動いてからの選び直し」。
     */
    private static final class LossBook {
        final WindowField truth;
        private final java.util.IdentityHashMap<PathStep, Integer> plannedBy = new java.util.IdentityHashMap<>();
        private final List<String> refreshes = new ArrayList<>();
        private final List<BlockPos> exits = new ArrayList<>();
        private CostToGo current;

        LossBook(FakeCells cells, BlockPos start, BlockPos goal) {
            SearchBounds world = cells.bounds();
            int centerX = (world.minX() + world.maxX()) / 2;
            int centerZ = (world.minZ() + world.maxZ()) / 2;
            int radius = Math.max(world.maxX() - world.minX(), world.maxZ() - world.minZ()) / 2 + 40;
            // 長距離の箱は全体を覆うと重すぎるので、始点・目的地の外接箱に回り込みの余白を足した窓にする
            int fit = Math.max(Math.abs(start.getX() - goal.getX()), Math.abs(start.getZ() - goal.getZ())) / 2
                    + Integer.getInteger("xaeronav.truthMargin", 240);
            if (fit < radius) {
                radius = fit;
                centerX = (start.getX() + goal.getX()) / 2;
                centerZ = (start.getZ() + goal.getZ()) / 2;
            }
            WindowedCells window = new WindowedCells(cells, new BlockPos(centerX, 64, centerZ), radius);
            truth = new NavGraph(goal, world.minY(), world.maxY()).refresh(() -> window, centerX, centerZ,
                    radius, LoadedArea.square(centerX, centerZ, radius), FarField.of((x, y, z) -> 0.0),
                    ForkJoinPool.commonPool(), Runtime.getRuntime().availableProcessors(), () -> false).field();
            ProgressiveWalk.LEG_LISTENER = steps -> {
                for (PathStep step : steps) {
                    plannedBy.put(step, refreshes.size() - 1);
                }
            };
        }

        void guide(CostToGo g, BlockPos player, WindowField.Descent d) {
            if (g == current) {
                return;
            }
            current = g;
            exits.add(d == null ? null : d.exit());
            String edge = "";
            if (g instanceof WindowField f && Boolean.getBoolean("xaeronav.navGraphVerbose")) {
                // 窓の縁の帯のノードのうち、真値のグラフで値が無いもの（辺ごと: 北・南・西・東）
                int[] nodes = new int[4];
                int[] missing = new int[4];
                int r = f.radius() - 1;
                for (int t = -r; t <= r; t++) {
                    int[][] at = {{f.centerX() + t, f.centerZ() - r}, {f.centerX() + t, f.centerZ() + r},
                            {f.centerX() - r, f.centerZ() + t}, {f.centerX() + r, f.centerZ() + t}};
                    for (int side = 0; side < 4; side++) {
                        for (int y = 0; y < 128; y++) {
                            if (Double.isFinite(f.exact(at[side][0], y, at[side][1]))) {
                                nodes[side]++;
                                if (!Double.isFinite(truth.exact(at[side][0], y, at[side][1]))) {
                                    missing[side]++;
                                }
                            }
                        }
                    }
                }
                edge = String.format(Locale.ROOT, " 縁の真値欠け 北%d/%d 南%d/%d 西%d/%d 東%d/%d",
                        missing[0], nodes[0], missing[1], nodes[1], missing[2], nodes[2], missing[3], nodes[3]);
            }
            refreshes.add(String.format(Locale.ROOT, "%s 真%.0f 推%.0f 出口%s(中%.0f+外%.0f→出口の真%.0f)",
                    player.toShortString(), truth.exact(player.getX(), player.getY(), player.getZ()),
                    g.estimate(player.getX(), player.getY(), player.getZ()),
                    d == null ? "-" : d.exit().toShortString(), d == null ? Double.NaN : d.inside(),
                    d == null ? Double.NaN : d.outside(),
                    d == null ? Double.NaN : truth.exact(d.exit().getX(), d.exit().getY(), d.exit().getZ())) + edge);
        }

        String report(BlockPos start, List<PathStep> steps) {
            double best = truth.exact(start.getX(), start.getY(), start.getZ());
            java.util.TreeMap<Integer, Double> lossBy = new java.util.TreeMap<>();
            // 真値はノードの上でしか引けないので、引ける点から次の引ける点までをまとめて1区間にする
            double lastValue = best;
            double spent = 0;
            int pending = -1;
            for (PathStep step : steps) {
                spent += step.cost();
                Integer by = plannedBy.getOrDefault(step, -1);
                pending = Math.max(pending, by);
                double value = truth.exact(step.pos().getX(), step.pos().getY(), step.pos().getZ());
                if (Double.isFinite(value)) {
                    lossBy.merge(pending, spent - (lastValue - value), Double::sum);
                    lastValue = value;
                    spent = 0;
                    pending = -1;
                }
            }
            double cost = ProgressiveWalk.cost(steps);
            double first = lossBy.getOrDefault(0, 0.0);
            int flips = 0;
            for (int i = 1; i < exits.size(); i++) {
                BlockPos a = exits.get(i - 1);
                BlockPos b = exits.get(i);
                if (a != null && b != null && ProgressiveWalk.horizontal(a, b) > 64) {
                    flips++;
                }
            }
            StringBuilder s = new StringBuilder(String.format(Locale.ROOT,
                    "  真値%.0f 真値比%.3f 損%.0f 初回の計画%.0f 以後%.0f 組み直し%d 出口の跳び%d",
                    best, cost / best, cost - best, first, cost - best - first, refreshes.size(), flips));
            lossBy.entrySet().stream().filter(e -> Math.abs(e.getValue()) >= 40).forEach(e -> s.append(String.format(
                    Locale.ROOT, "%n    損%.0f ガイド%d %s", e.getValue(), e.getKey(),
                    e.getKey() >= 0 ? refreshes.get(e.getKey()) : "(修復・不明)")));
            if (Boolean.getBoolean("xaeronav.navGraphVerbose")) {
                for (int i = 0; i < refreshes.size(); i++) {
                    s.append(String.format(Locale.ROOT, "%n      g%d %s", i, refreshes.get(i)));
                }
            }
            return s.toString();
        }
    }

    private static void log(Path out, String line) throws IOException {
        System.out.println(line);
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND))) {
            w.println(line);
        }
    }

    /** 本番の{@code PathfindingState#goalGuide}と同じ窓の外の推定で、8ブロック動くごとに組み直す。 */
    private static Function<BlockPos, CostToGo> guide(FakeCells cells, Dim dim, BlockPos start, BlockPos goal,
                                                      CoarseMap sampled, CostToGo perfect) {
        NavGraph graph = new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY());
        CoarseMap map = UNKNOWN_MAP && sampled != null ? new CoarseMapBuilder(sampled.minChunkX(), sampled.minChunkZ(),
                sampled.chunksX(), sampled.chunksZ()).build() : sampled;
        FarField fixedFar = switch (dim) {
            case OVERWORLD -> {
                if (SURFACE_GRID) {
                    if (surfaceOf == null || !surfaceBounds.equals(cells.bounds())) {
                        long t0 = System.currentTimeMillis();
                        surfaceOf = surfaceGridOf(cells);
                        surfaceBounds = cells.bounds();
                        System.out.println("地表の読み取り " + (System.currentTimeMillis() - t0) + "ms");
                    }
                    long t0 = System.currentTimeMillis();
                    SurfaceGrid window = surfaceWindow(UNKNOWN_MAP ? null : surfaceOf, start, goal);
                    CostToGo grid = window == null ? null
                            : SurfaceCostToGo.solve(window, goal, () -> false);
                    System.out.println("地表格子の解き " + (System.currentTimeMillis() - t0) + "ms");
                    if (grid != null) {
                        yield layer1Far(grid);
                    }
                }
                CostToGo layer1 = CoarseRouter.farEstimate(map, goal, false, CoarseRouter.BridgePolicy.BRIDGE);
                yield layer1Far(FAR_SCALE == 1.0 ? layer1 : (x, y, z) -> FAR_SCALE * layer1.estimate(x, y, z));
            }
            case END -> FarField.straightLineTo(goal, CoarseRouter.unknownMultiplier(map));
            case NETHER -> null;
        };
        CostToGo[] voxel = {null};
        BlockPos[] voxelAt = {null};
        BlockPos[] last = {null};
        CostToGo[] cached = {null};
        LearnedFar learned = LEARN && dim == Dim.NETHER ? new LearnedFar(LearnedFar.Mode.ABSOLUTE) : null;
        FarField[] learnBase = {FarField.UNKNOWN};
        it.unimi.dsi.fastutil.longs.LongOpenHashSet known = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        boolean walkedMap = MAP_REACH > 0 && dim == Dim.NETHER && WALKED_LAYERS;
        if (walkedMap && MAP_ALL) {
            throw new IllegalStateException("netherMapAllには-Pxaeronav.netherCaveLayers（番号の列かall）を明示する");
        }
        WalkedMap walked = walkedMap ? new WalkedMap(cells) : null;
        if (walked != null) {
            ProgressiveWalk.STEP_LISTENER = walked::see;
        }
        if (MAP_REACH > 0) {
            // 前に歩いて地図が埋まっている所（{@code -Pxaeronav.netherMapSeen=x,z;x,z;...}、歩いた高さで書く模型ではx,y,z）
            for (String spec : System.getProperty("xaeronav.netherMapSeen", "").split(";")) {
                if (!spec.isBlank()) {
                    String[] v = spec.split(",");
                    if (walked != null) {
                        if (v.length != 3) {
                            throw new IllegalArgumentException("歩いた高さで書く模型のnetherMapSeenはx,y,z: " + spec);
                        }
                        walked.see(new BlockPos(Integer.parseInt(v[0].trim()), Integer.parseInt(v[1].trim()),
                                Integer.parseInt(v[2].trim())));
                    } else {
                        see(known, Integer.parseInt(v[0].trim()), Integer.parseInt(v[1].trim()));
                    }
                }
            }
        }
        return player -> {
            if (walked != null) {
                walked.see(player);
            } else if (MAP_REACH > 0) {
                see(known, player.getX(), player.getZ());
            }
            if (last[0] != null && Math.max(Math.abs(player.getX() - last[0].getX()),
                    Math.abs(player.getZ() - last[0].getZ())) < 8) {
                return cached[0];
            }
            FarField far = fixedFar;
            if (dim == Dim.NETHER) {
                if (voxelAt[0] == null || Math.hypot(player.getX() - voxelAt[0].getX(), player.getZ() - voxelAt[0].getZ()) >= VOXEL_REBUILD) {
                    voxel[0] = walked != null ? XaeroMapModel.guide(cells, player, goal, 0, 127, walked::caveStarts)
                            : MAP_REACH > 0 ? XaeroMapModel.guide(cells, player, goal, 0, 127, CAVE_LAYERS,
                            MAP_ALL ? chunk -> true : known::contains)
                            : XaeroMapModel.guide(cells, player, goal, 0, 127, 1.0, 0L);
                    voxelAt[0] = player;
                }
                CostToGo current = voxel[0];
                // 真値はノードの上でだけ使う（estimateは真値の窓の外・ノードでない点で0を返し、穴になる）
                far = perfect instanceof WindowField truth ? FarField.of((x, y, z) -> {
                    // 真値の窓の中で値が無い点は目的地へ繋がらない（＝無限）。推定で埋めると安い穴になる
                    if (Math.abs(x - truth.centerX()) < truth.radius() - 2 && Math.abs(z - truth.centerZ()) < truth.radius() - 2) {
                        double exact = truth.exact(x, y, z);
                        return Double.isFinite(exact) ? exact : Double.POSITIVE_INFINITY;
                    }
                    return FAR_SCALE * current.estimate(x, y, z);
                }) : FarField.of((x, y, z) -> FAR_SCALE * current.estimate(x, y, z));
                learnBase[0] = far;
                if (learned != null && perfect == null) {
                    far = learned.over(far);
                }
            } else if (dim == Dim.OVERWORLD) {
                graph.floorBelow(player.getY());
                if (perfect instanceof WindowField truth && SURFACE_FAR) {
                    // 地図で分かる地表だけが完璧なときの上限: 列の地表の真値＋地表までの登り（層1と同じ単価）
                    FarField layer1 = fixedFar;
                    far = FarField.of((x, y, z) -> {
                        if (Math.abs(x - truth.centerX()) >= truth.radius() - 2 || Math.abs(z - truth.centerZ()) >= truth.radius() - 2) {
                            return layer1.at(x, y, z);
                        }
                        long column = (long) x << 32 | (z & 0xFFFFFFFFL);
                        double[] surface = SURFACE_CACHE.computeIfAbsent(column, k -> surfaceTruth(cells, truth, x, z));
                        if (!Double.isFinite(surface[1])) {
                            return Double.POSITIVE_INFINITY;
                        }
                        return surface[1] + Math.max(0, surface[0] - y) * CLIMB_RATE;
                    });
                } else if (perfect instanceof WindowField truth) {
                    FarField layer1 = fixedFar;
                    far = FarField.of((x, y, z) -> {
                        if (Math.abs(x - truth.centerX()) < truth.radius() - 2 && Math.abs(z - truth.centerZ()) < truth.radius() - 2) {
                            double exact = truth.exact(x, y, z);
                            return Double.isFinite(exact) ? exact : Double.POSITIVE_INFINITY;
                        }
                        return layer1.at(x, y, z);
                    });
                }
            }
            if (dim == Dim.END) {
                far = FarField.forwardOf(far, player.getX(), player.getY(), player.getZ());
            }
            WindowedCells window = new WindowedCells(cells, player, WINDOW);
            long began = System.nanoTime();
            NavGraph.Refreshed refreshed = graph.refresh(() -> window, player.getX(), player.getZ(), WINDOW,
                    LoadedArea.square(player.getX(), player.getZ(), WINDOW), far, ForkJoinPool.commonPool(),
                    Runtime.getRuntime().availableProcessors(), () -> false);
            WindowField field = refreshed.field();
            BUILD_STATS[0] += refreshed.sectionsBuilt();
            BUILD_STATS[1] += refreshed.buildMillis();
            BUILD_STATS[2] += (System.nanoTime() - began) / 1_000_000;
            BUILD_STATS[3]++;
            if (Boolean.getBoolean("xaeronav.checkFresh")) {
                // 使い回したグラフと、同じ窓をまっさらなグラフで組んだものを、プレイヤーの値で突き合わせる
                WindowField fresh = new NavGraph(goal, cells.bounds().minY(), cells.bounds().maxY()).refresh(() -> window,
                        player.getX(), player.getZ(), WINDOW, LoadedArea.square(player.getX(), player.getZ(), WINDOW), far,
                        ForkJoinPool.commonPool(), Runtime.getRuntime().availableProcessors(), () -> false).field();
                double reused = field.estimate(player.getX(), player.getY(), player.getZ());
                double clean = fresh.estimate(player.getX(), player.getY(), player.getZ());
                System.out.printf(Locale.ROOT, "  使い回し確認 %s 使い回し%.0f まっさら%.0f ノード%d/%d 辺%d/%d%s%n",
                        player.toShortString(), reused, clean, field.nodes(), fresh.nodes(), field.edges(), fresh.edges(),
                        Math.abs(reused - clean) > 1 ? " ★食い違い" : "");
            }
            if (learned != null) {
                long recordBegan = System.nanoTime();
                learned.record(field, learnBase[0]);
                BUILD_STATS[4] += (System.nanoTime() - recordBegan) / 1_000_000;
                BUILD_STATS[5] = learned.size();
            }
            cached[0] = field;
            last[0] = player;
            return field;
        };
    }

    /** 箱の中央±{@link #SPREAD}に始点・目的地を置く。周り48ブロックに書き出されていない列（未生成のチャンク）がある点は使わない。 */
    private static List<BlockPos[]> routes(FakeCells cells, Dim dim, long seed) {
        SearchBounds b = cells.bounds();
        int cx = (b.minX() + b.maxX()) / 2;
        int cz = (b.minZ() + b.maxZ()) / 2;
        Random random = new Random(seed);
        List<BlockPos[]> routes = new ArrayList<>();
        for (int attempt = 0; attempt < 20000 && routes.size() < ROUTES; attempt++) {
            BlockPos start = pick(cells, dim, random, cx, cz, routes.size() % 3 == 2);
            BlockPos goal = pick(cells, dim, random, cx, cz, false);
            if (start == null || goal == null) {
                continue;
            }
            double d = ProgressiveWalk.horizontal(start, goal);
            if (d >= MIN_BLOCKS && d <= MAX_BLOCKS) {
                routes.add(new BlockPos[] {start, goal});
            }
        }
        return routes;
    }

    private static BlockPos pick(FakeCells cells, Dim dim, Random random, int cx, int cz, boolean cave) {
        int x = cx - SPREAD + random.nextInt(2 * SPREAD + 1);
        int z = cz - SPREAD + random.nextInt(2 * SPREAD + 1);
        if (dim != Dim.END && !generatedAround(cells, x, z)) {
            return null;
        }
        List<Integer> floors = new ArrayList<>();
        int top = dim == Dim.NETHER ? 120 : cells.bounds().maxY() - 2;
        for (int y = top; y > cells.bounds().minY() + 1; y--) {
            if (CellData.standable(cells.cell(x, y - 1, z)) && CellData.passableEmpty(cells.cell(x, y, z))
                    && CellData.passableEmpty(cells.cell(x, y + 1, z))) {
                floors.add(y);
            }
        }
        if (floors.isEmpty()) {
            return null;
        }
        // 現世・エンドは地表（いちばん上の床）、現世の3本に1本は洞窟の始点。ネザーは床をランダムに選ぶ
        int y = switch (dim) {
            case NETHER -> floors.get(random.nextInt(floors.size()));
            case END -> floors.get(0);
            case OVERWORLD -> cave ? (floors.size() > 1 && floors.get(floors.size() - 1) < floors.get(0) - 8
                    ? floors.get(1 + random.nextInt(floors.size() - 1)) : -9999) : floors.get(0);
        };
        if (y == -9999 || dim == Dim.OVERWORLD && cave && y > floors.get(0) - 8) {
            return null;
        }
        return new BlockPos(x, y, z);
    }

    private static boolean generatedAround(FakeCells cells, int x, int z) {
        int bottom = cells.bounds().minY();
        for (int dx = -48; dx <= 48; dx += 8) {
            for (int dz = -48; dz <= 48; dz += 8) {
                boolean any = false;
                for (int y = bottom; y < bottom + 16 && !any; y++) {
                    any = !CellData.passableEmpty(cells.cell(x + dx, y, z + dz));
                }
                if (!any) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 横が溶岩・奈落・致死落差のマスへ歩いて着いた手の数（{@code AStarPathfinder#edgeHazardPenalty}と同じ判定）。
     * 落下・跳躍・橋は除くため、水平1マス以内・上下1マス以内の手だけを数える。
     */
    private static int edgeSteps(FakeCells cells, BlockPos start, List<PathStep> steps) {
        int count = 0;
        BlockPos prev = start;
        for (PathStep step : steps) {
            BlockPos pos = step.pos();
            boolean walk = switch (step.movement()) {
                case TRAVERSE, ASCEND, DESCEND -> true;
                default -> false;
            };
            if (walk && !step.bridging() && step.placedBlockPos() == null
                    && Math.abs(pos.getX() - prev.getX()) <= 1 && Math.abs(pos.getZ() - prev.getZ()) <= 1
                    && Math.abs(pos.getY() - prev.getY()) <= 1 && deadlyBeside(cells, pos)) {
                count++;
            }
            prev = pos;
        }
        return count;
    }

    private static boolean deadlyBeside(FakeCells cells, BlockPos pos) {
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            int x = pos.getX() + d[0];
            int y = pos.getY();
            int z = pos.getZ() + d[1];
            long feet = cells.cell(x, y, z);
            if (CellData.lava(feet) || CellData.lava(cells.cell(x, y + 1, z))) {
                return true;
            }
            if (!CellData.passableEmpty(feet)) {
                continue;
            }
            int below = y - 1;
            while (below >= y - ColumnScans.SCAN_DEPTH && CellData.passableEmpty(cells.cell(x, below, z))) {
                below--;
            }
            long hit = cells.cell(x, below, z);
            if (!CellData.present(hit)) {
                if (!cells.isInBounds(x, below, z)) {
                    return true;
                }
                continue;
            }
            if (CellData.lava(hit) || (!CellData.water(hit) && y - below - 1 >= cells.fatalFallBlocks())) {
                return true;
            }
        }
        return false;
    }

    private static double worstRetreat(List<PathStep> steps, BlockPos goal) {
        double closest = Double.POSITIVE_INFINITY;
        double worst = 0;
        for (PathStep step : steps) {
            double left = ProgressiveWalk.horizontal(step.pos(), goal);
            closest = Math.min(closest, left);
            worst = Math.max(worst, left - closest);
        }
        return worst;
    }

    /** 実機の既定（経路の再現用ログの設定）に揃える。ネザーは列の最下ブロックより下を石で埋める。 */
    public static FakeCells load(Path file, Dim dim) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8))) {
            String[] h = reader.readLine().trim().split(" ");
            FakeCells cells = FakeCells.empty(new SearchBounds(Integer.parseInt(h[0]), Integer.parseInt(h[1]),
                            Integer.parseInt(h[2]), Integer.parseInt(h[3]), Integer.parseInt(h[4]), Integer.parseInt(h[5])))
                    .canPlaceBlocks(true).placedBlockBudget(0).maxFallDamagePoints(0).fatalFallBlocks(23)
                    .maxBridgeRunBlocks(96).lavaBridgingEnabled(true).maxLavaBridgeRunBlocks(30)
                    .maxVoidBridgeRunBlocks(96).jumpGapEnabled(true).maxSubmergedTicks(250).canMlgWaterBucket(false)
                    .boatAvailable(true);
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                String[] parts = line.split(" ");
                int x = Integer.parseInt(parts[0]);
                int z = Integer.parseInt(parts[1]);
                short[] runs = new short[(parts.length - 2 + 1) * 3];
                int n = 0;
                for (int i = 2; i < parts.length; i++) {
                    String run = parts[i];
                    char kind = FakeCells.STONE;
                    if (!Character.isDigit(run.charAt(0)) && run.charAt(0) != '-') {
                        kind = run.charAt(0);
                        run = run.substring(1);
                    }
                    int comma = run.indexOf(',');
                    int from = Integer.parseInt(run.substring(0, comma));
                    int to = Integer.parseInt(run.substring(comma + 1));
                    if (n == 0 && dim == Dim.NETHER && from > cells.bounds().minY()) {
                        runs[n++] = (short) cells.bounds().minY();
                        runs[n++] = (short) (from - 1);
                        runs[n++] = (short) FakeCells.STONE;
                    }
                    runs[n++] = (short) from;
                    runs[n++] = (short) to;
                    runs[n++] = (short) kind;
                }
                cells.setColumn(x, z, java.util.Arrays.copyOf(runs, n));
            }
            return cells;
        }
    }

    /**
     * 実機のXaeroが書く地図の模型。歩いた各点で、その場の{@code caveStart}（{@link XaeroMapModel#caveStart}）の
     * レイヤーを{@link #MAP_REACH}以内のチャンクへ書く（洞窟モードの書き込み距離は最大16チャンク、
     * {@code MapWriter#writeMap}）。同じレイヤーは最後に書いた{@code caveStart}で上書きされる。
     *
     * <p>レイヤーを切り替えた直後に書き込み距離が4チャンクへ縮む一巡（{@code MapWriter}）は再現していない。
     */
    private static final class WalkedMap {
        private static final int LAYERS = 16;
        private final FakeCells cells;
        private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<int[]> starts =
                new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        private int lastChunkX = Integer.MIN_VALUE;
        private int lastChunkZ = Integer.MIN_VALUE;
        private int lastStart = Integer.MIN_VALUE;

        WalkedMap(FakeCells cells) {
            this.cells = cells;
        }

        void see(BlockPos player) {
            int caveStart = XaeroMapModel.caveStart(cells, player);
            int chunkX = player.getX() >> 4;
            int chunkZ = player.getZ() >> 4;
            if (chunkX == lastChunkX && chunkZ == lastChunkZ && caveStart == lastStart) {
                return;
            }
            lastChunkX = chunkX;
            lastChunkZ = chunkZ;
            lastStart = caveStart;
            int reach = MAP_REACH >> 4;
            for (int cx = chunkX - reach; cx <= chunkX + reach; cx++) {
                for (int cz = chunkZ - reach; cz <= chunkZ + reach; cz++) {
                    starts.computeIfAbsent(((long) cx << 32) | (cz & 0xFFFFFFFFL), key -> {
                        int[] layers = new int[LAYERS];
                        java.util.Arrays.fill(layers, Integer.MIN_VALUE);
                        return layers;
                    })[caveStart >> 4] = caveStart;
                }
            }
        }

        int[] caveStarts(long chunk) {
            return starts.get(chunk);
        }
    }

    private static void see(it.unimi.dsi.fastutil.longs.LongOpenHashSet known, int x, int z) {
        int reach = MAP_REACH >> 4;
        for (int cx = (x >> 4) - reach; cx <= (x >> 4) + reach; cx++) {
            for (int cz = (z >> 4) - reach; cz <= (z >> 4) + reach; cz++) {
                known.add(((long) cx << 32) | (cz & 0xFFFFFFFFL));
            }
        }
    }

    private static final boolean SURFACE_FAR = Boolean.getBoolean("xaeronav.perfectFarSurface");
    private static final boolean SURFACE_GRID = Boolean.getBoolean("xaeronav.surfaceGridFar");
    private static SurfaceGrid surfaceOf;
    private static SearchBounds surfaceBounds;
    private static final double CLIMB_RATE = Double.parseDouble(System.getProperty("xaeronav.climbRate",
            String.valueOf(ActionCosts.ASCEND_ONE_BLOCK - ActionCosts.SPRINT_ONE_BLOCK)));
    private static final java.util.Map<Long, double[]> SURFACE_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 列の地表（最上面の固体か水の1つ上）の高さと、そこでの真値。 */
    private static double[] surfaceTruth(FakeCells cells, WindowField truth, int x, int z) {
        int top = cells.bounds().maxY();
        int y = top;
        while (y > cells.bounds().minY() && CellData.passableEmpty(cells.cell(x, y, z))) {
            y--;
        }
        int stand = y + 1;
        double best = Double.POSITIVE_INFINITY;
        for (int dy = -1; dy <= 2; dy++) {
            double v = truth.exact(x, stand + dy, z);
            if (Double.isFinite(v)) {
                best = Math.min(best, v);
            }
        }
        return new double[] {stand, best};
    }

    /** Xaeroの地表レイヤーが持つのと同じ情報（列ごとの最上面の陸・水・溶岩）。 */
    private static SurfaceGrid surfaceGridOf(FakeCells cells) {
        SearchBounds b = cells.bounds();
        SurfaceGridBuilder builder = new SurfaceGridBuilder(b.minX(), b.minZ(), b.maxX() - b.minX() + 1, b.maxZ() - b.minZ() + 1);
        for (int z = b.minZ(); z <= b.maxZ(); z++) {
            for (int x = b.minX(); x <= b.maxX(); x++) {
                int y = b.maxY();
                long cell = cells.cell(x, y, z);
                while (y > b.minY() && CellData.passableEmpty(cell)) {
                    y--;
                    cell = cells.cell(x, y, z);
                }
                if (CellData.passableEmpty(cell)) {
                    continue;
                }
                if (CellData.water(cell)) {
                    int bottom = y;
                    while (bottom > b.minY() && CellData.water(cells.cell(x, bottom - 1, z))) {
                        bottom--;
                    }
                    builder.put(x, z, CoarseMap.WATER, bottom - 1, y);
                } else if (CellData.lava(cell)) {
                    builder.put(x, z, CoarseMap.LAVA, y);
                } else {
                    builder.put(x, z, CoarseMap.LAND, y);
                }
            }
        }
        return builder.build();
    }

    /** 本番の{@code CoarseRoutes#solveSurfaceFar}と同じ範囲（始点と目的地の箱＋256、1辺2048まで）。{@code full}がnullなら空の地図。 */
    private static SurfaceGrid surfaceWindow(SurfaceGrid full, BlockPos start, BlockPos goal) {
        int minX = Math.min(start.getX(), goal.getX()) - 256;
        int minZ = Math.min(start.getZ(), goal.getZ()) - 256;
        int sizeX = Math.abs(start.getX() - goal.getX()) + 1 + 512;
        int sizeZ = Math.abs(start.getZ() - goal.getZ()) + 1 + 512;
        if (sizeX > 2048 || sizeZ > 2048) {
            return null;
        }
        SurfaceGridBuilder builder = new SurfaceGridBuilder(minX, minZ, sizeX, sizeZ);
        if (full != null) {
            for (int z = minZ; z < minZ + sizeZ; z++) {
                for (int x = minX; x < minX + sizeX; x++) {
                    byte kind = full.kindAt(x, z);
                    if (kind != CoarseMap.NO_DATA) {
                        builder.put(x, z, kind, full.groundHeightAt(x, z), full.surfaceHeightAt(x, z));
                    }
                }
            }
        }
        return builder.build();
    }

    private static FarField layer1Far(CostToGo estimate) {
        return FarField.byGoal(FarField.of(estimate), FarField.UNKNOWN);
    }
}
