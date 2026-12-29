package net.prason.xaeronav.pathfinding.astar;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.async.PathfindingExecutor;
import net.prason.xaeronav.pathfinding.coarse.CoarseMap;
import net.prason.xaeronav.pathfinding.coarse.CoarseRouter;
import net.prason.xaeronav.pathfinding.coarse.LiveCoarseSampler;
import net.prason.xaeronav.pathfinding.navgraph.WindowField;
import net.prason.xaeronav.pathfinding.world.CellSource;
import net.prason.xaeronav.pathfinding.world.PlannedCellSource;
import net.prason.xaeronav.pathfinding.world.StanceFinder;
import net.prason.xaeronav.pathfinding.world.SearchBounds;
import net.prason.xaeronav.pathfinding.navgraph.RouteReview;
import net.prason.xaeronav.pathfinding.world.WindowedCells;

/**
 * 層1ガイド・区間分割・末端からの継ぎ足しを、保存地形と移動する読み込み窓で検証する。
 * 1回のA*で全区間を解く測定とは異なる。実機の初回並列探索やtick・描画、
 * Xaero地図の欠損は再現しないので、ゲーム全体と完全に同じ経路を保証するものではない。
 * 歩行後と継ぎ足し前の掘削・設置は反映するが、継ぎ足しでも空なら深い予算を使う差がある。
 * 本体のPlannedCellSourceの統合検証として使ってはならない。
 * 停止位置で地形変更も反映する対照実験はNetherStallReproTestを参照。
 *
 * <p>{@code ProgressiveDiscoveryTest}と{@code LongRouteOptimalityTest}などで共有する。
 */
final class ProgressiveWalk {

    private static final BooleanSupplier NEVER = () -> false;

    /** {@code PathfindingState#detailHorizonBlocks}の既定。 */
    static final int DETAIL_HORIZON = 96;

    /** {@code PathfindingState#MIN_DETAIL_REACH_BLOCKS}。これだけ先へ窓が届いていれば継ぎ足す。 */
    static final int MIN_DETAIL_REACH = 24;

    /** {@code PathfindingState#MIN_EXTEND_PROGRESS_BLOCKS}。これ未満しか前へ出ない尻尾は繋がない。 */
    static final double MIN_EXTEND_PROGRESS = 12.0;

    /**
     * 1回の歩き通しで解いてよい区間の総数。<b>これが無いと測定そのものが暴走する</b>——
     * 400tickのループは「1tickでも前へ出れば続く」ので、探索がほとんど進まない条件に入ると
     * 400tick×数秒＝数時間走り続ける（実際に9時間と1時間の実行を2回作った）。
     * 経路1本は実測で10〜20区間なので、その3倍を天井に置く。
     */
    private static final int MAX_LEGS = 60;

    /**
     * 1回の歩き通しに使ってよい壁時計（ミリ秒）。区間数の天井だけでは足りない——
     * 1区間が深い予算(80万ノード)まで積むと数秒かかるので、天井いっぱいまで解くと数十分になる。
     * <b>結果の値ではなく暴走の歯止め</b>なので、CIの速度で答えが変わる心配はしなくてよい
     * （ここへ当たった時点でその測定は「届かなかった」として捨てる）。
     */
    private static final long TRACE_BUDGET_MILLIS = Long.getLong("xaeronav.traceBudgetSeconds", 120L) * 1000L;

    /** {@code DetailTargets#INTERPOLATED_GOAL_RADIUS_BLOCKS}。補間した中間目標は領域で狙う。 */
    static final int INTERPOLATED_GOAL_RADIUS = 16;

    /** 1回の計画のあいだにプレイヤーが歩く距離（ブロック）。 */
    static final int WALK_PER_TICK = 16;

    /**
     * 窓を掛けない＝世界が丸ごと見えている状態を表す半径。どのフィクスチャの箱よりも大きいので、
     * {@link WindowedCells}が何も隠さず、継ぎ足しも一度に目的地まで届く。
     */
    static final int NO_WINDOW = 4096;

    /** 1区間の探索に渡す予算（{@code PathfindingState}の既定）。 */
    private static final int LEG_NODE_BUDGET = 100_000;

    /** 最初の探索の取り分（{@code PathfindingExecutor#FIRST_PASS_PERCENT}）。 */
    private static final int FIRST_PASS_NODE_BUDGET = LEG_NODE_BUDGET * 40 / 100;

    /** 届かなかったときに順に試す重み（{@code PathfindingExecutor#GREEDY_RETRY_WEIGHTS}）。 */
    private static final double[] GREEDY_RETRY_WEIGHTS = {2.5, 3.0};

    /** 基準の探索に渡す予算。 */
    private static final int UNLIMITED_NODE_BUDGET = 3_000_000;

    private ProgressiveWalk() {
    }

    static double cost(List<PathStep> steps) {
        return steps.stream().mapToDouble(PathStep::cost).sum();
    }

    static double horizontal(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dz = a.getZ() - b.getZ();
        return Math.sqrt(dx * dx + dz * dz);
    }

    /** 目的地そのもの、または遠すぎるならその方向へ{@code reach}だけ進んだ点（実装と同じ）。 */
    private static BlockPos aimToward(BlockPos from, BlockPos goal, int reach) {
        double distance = horizontal(from, goal);
        if (distance <= reach) {
            return goal;
        }
        double t = reach / distance;
        return new BlockPos(from.getX() + (int) Math.round((goal.getX() - from.getX()) * t),
                from.getY() + (int) Math.round((goal.getY() - from.getY()) * t),
                from.getZ() + (int) Math.round((goal.getZ() - from.getZ()) * t));
    }

    /**
     * 1区間を解く。届かなければ重みを上げて引き直すのは{@code PathfindingExecutor#retryGreedier}と
     * 同じで、<b>これが無いとジ・エンドの島渡りは1本も返らない</b>（実測6本中5本）。
     */
    private static PathResult leg(CellSource view, BlockPos from, BlockPos goal) {
        BlockPos aim = aimToward(from, goal, DETAIL_HORIZON);
        int radius = aim.equals(goal) ? 0 : INTERPOLATED_GOAL_RADIUS;
        CoarseMap map = LiveCoarseSampler.sample(view, view.bounds(), from.getY(), NEVER);
        CostToGo guide = CoarseRouter.costToGo(map, aim, false, CoarseRouter.BridgePolicy.BRIDGE);
        PathResult first = search(view, guide, from, aim, radius,
                AStarPathfinder.DEFAULT_HEURISTIC_WEIGHT, FIRST_PASS_NODE_BUDGET);
        if (first.complete()) {
            return first;
        }
        for (double weight : GREEDY_RETRY_WEIGHTS) {
            PathResult attempt = search(view, guide, from, aim, radius, weight, LEG_NODE_BUDGET);
            if (attempt.complete()) {
                return attempt;
            }
        }
        return first;
    }

    private static PathResult search(CellSource view, CostToGo guide, BlockPos from, BlockPos aim,
                                     int radius, double weight, int budget) {
        return new AStarPathfinder(view, new SearchLimits(budget, 30_000, weight), guide)
                .search(from, aim, NEVER, Carryover.NONE, radius);
    }

    /** 詳細探索が何を狙うか。実装の{@code DetailTargets#selectDetailTarget}の2つの姿。 */
    enum Aim {
        /** 遠い目的地は{@link #DETAIL_HORIZON}ぶん手前で切って狙う（{@code goalOrPointToward}）。 */
        HORIZON,
        /**
         * 常に最終目的地を狙い、箱で切られた部分経路を継ぎ足す（天井のある次元での動き）。
         * 3D粗層を掛けて測るときも、狙い方はこちら。
         */
        GOAL
    }

    /** {@code XaeroNavConfig#searchHorizontalMargin}の既定。 */
    private static final int SEARCH_HORIZONTAL_MARGIN = Integer.getInteger("xaeronav.searchMargin", 64);

    /** {@code PathfindingState#DESCENT_BOX_PAD_BLOCKS}。 */
    private static final int DESCENT_BOX_PAD_BLOCKS = 16;

    /** 1区間に渡す予算（{@code XaeroNavConfig#searchLimits}の既定）。 */
    private static final SearchLimits LIVE_LIMITS =
            new SearchLimits(LEG_NODE_BUDGET, 30_000, AStarPathfinder.DEFAULT_HEURISTIC_WEIGHT);

    /**
     * 1手も返らなかったときに積む予算（{@code PathfindingState#DEEP_SEARCH_BUDGET_FACTOR}=8）。
     * このモデルでは継ぎ足しにも適用する。本体のextendPathは通常予算のみであり、
     * 深い再検索をするrecalculateとは異なるため、この結果は実機の到達保証ではない。
     */
    private static final SearchLimits DEEP_LIVE_LIMITS =
            new SearchLimits(LEG_NODE_BUDGET * 8, 30_000, AStarPathfinder.DEFAULT_HEURISTIC_WEIGHT);

    /**
     * 実機の探索の箱（{@code SearchBounds#around}と同じ切り方）。<b>これを渡さないと測れない</b>——
     * 目的地が箱の外にあることで層1ガイドが無効になるのが、目的地を狙う設計の実際の姿だから。
     */
    static SearchBounds searchBox(CellSource all, BlockPos from, BlockPos to, int radius) {
        SearchBounds world = all.bounds();
        return new SearchBounds(
                Math.max(from.getX() - radius, Math.min(from.getX(), to.getX()) - SEARCH_HORIZONTAL_MARGIN),
                world.minY(),
                Math.max(from.getZ() - radius, Math.min(from.getZ(), to.getZ()) - SEARCH_HORIZONTAL_MARGIN),
                Math.min(from.getX() + radius, Math.max(from.getX(), to.getX()) + SEARCH_HORIZONTAL_MARGIN),
                world.maxY(),
                Math.min(from.getZ() + radius, Math.max(from.getZ(), to.getZ()) + SEARCH_HORIZONTAL_MARGIN));
    }

    /** 実機と同じ箱・同じ緩和の梯子で1区間を解く。窓はプレイヤー周り＝読み込み済みチャンク。 */
    private static CellSource boxedView(CellSource all, BlockPos player, int radius, BlockPos from,
                                        BlockPos to) {
        return new WindowedCells(all, player, radius, searchBox(all, from, to, radius));
    }

    /**
     * 実機のジ・エンドと同じく、目的地が窓の外にある間は窓のガイドを下った最後の床の上の点（{@code PathfindingState#landing}）を狙う。
     * 計測する側がジ・エンドのときだけ立てる。
     */
    static volatile boolean END_LANDING;

    /**
     * <b>最終目的地を狙う区間。</b>実機と同じく{@link PathfindingExecutor#submit}へ通す——
     * 最初の探索は予算の{@code FIRST_PASS_PERCENT}しか使わず、届かなければ重みを上げて
     * 引き直す（その部分経路は捨てられる）という梯子まで含めて再現するため。
     */
    private static PathResult legToGoal(PathfindingExecutor executor, CellSource all, BlockPos player,
                                        int radius, BlockPos from, BlockPos goal, List<PathStep> planned,
                                        CostToGo wide, double weight) {
        if (END_LANDING && wide instanceof WindowField field) {
            BlockPos[] landed = {null};
            BlockPos[] last = {null};
            WindowField.Descent descent = field.descend(from.getX(), from.getY(), from.getZ(), (x, y, z) -> {
                last[0] = new BlockPos(x, y, z);
                if (!net.prason.xaeronav.pathfinding.world.CellData.passableEmpty(all.cell(x, y - 1, z))) {
                    landed[0] = new BlockPos(x, y, z);
                }
            });
            BlockPos target = landed[0] != null && !landed[0].equals(from) ? landed[0] : last[0];
            if (descent != null && !descent.reachedGoal() && target != null && !target.equals(from)) {
                double base = field.exact(target.getX(), target.getY(), target.getZ());
                CostToGo shifted = new CostToGo() {
                    @Override
                    public double estimate(int x, int y, int z) {
                        return Math.max(0.0, field.estimate(x, y, z) - base);
                    }

                    @Override
                    public double searchEstimate(int x, int y, int z) {
                        double value = field.searchEstimate(x, y, z);
                        return Double.isNaN(value) ? value : Math.max(0.0, value - base);
                    }
                };
                // 実機の{@code navGraphBounds(wholeWindow=true)}は窓全体を見る
                SearchBounds lbox = new SearchBounds(player.getX() - radius, all.bounds().minY(), player.getZ() - radius,
                        player.getX() + radius, all.bounds().maxY(), player.getZ() + radius);
                CellSource lview = new PlannedCellSource(new WindowedCells(all, player, radius, lbox), planned, 0);
                try {
                    PathResult result = executor.submit(lview, from, target, withWeight(LIVE_LIMITS, weight), true, 0,
                            Carryover.after(planned), shifted).get();
                    if (!result.steps().isEmpty()) {
                        return result;
                    }
                    return executor.submit(lview, from, target, withWeight(DEEP_LIVE_LIMITS, weight), true, 0,
                            Carryover.after(planned), shifted).get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                } catch (ExecutionException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        // 実機のPathfindingState#navGraphBoundsと同じく、ガイドを下った道筋を箱に含める
        SearchBounds box = searchBox(all, from, goal, radius);
        int[] trail = wide instanceof WindowField field ? field.descentBox(from.getX(), from.getY(), from.getZ(),
                DESCENT_BOX_PAD_BLOCKS) : null;
        if (trail != null) {
            box = new SearchBounds(Math.min(box.minX(), trail[0]), box.minY(), Math.min(box.minZ(), trail[1]),
                    Math.max(box.maxX(), trail[2]), box.maxY(), Math.max(box.maxZ(), trail[3]));
        }
        CellSource view = new PlannedCellSource(new WindowedCells(all, player, radius, box), planned, 0);
        Carryover carried = Carryover.after(planned);
        try {
            PathResult result =
                    executor.submit(view, from, goal, withWeight(LIVE_LIMITS, weight), true, 0, carried, wide,
                            edge(wide, goal)).get();
            if (!result.steps().isEmpty()) {
                return result;
            }
            return executor.submit(view, from, goal, withWeight(DEEP_LIVE_LIMITS, weight), true, 0, carried, wide,
                    edge(wide, goal)).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 目的地が窓の外の間、探索を窓の縁から何ブロックの帯で終えるか（{@code PathfindingState#windowEdge}）。0なら終えない。 */
    private static final int EDGE_BAND = Integer.getInteger("xaeronav.edgeBand", 16);

    private static WindowEdge edge(CostToGo wide, BlockPos goal) {
        if (EDGE_BAND == 0 || !(wide instanceof WindowField field)) {
            return null;
        }
        int edge = field.radius() - EDGE_BAND;
        int fromCenter = Math.max(Math.abs(goal.getX() - field.centerX()), Math.abs(goal.getZ() - field.centerZ()));
        return fromCenter > edge ? new WindowEdge(field.centerX(), field.centerZ(), edge, field.radius()) : null;
    }

    private static SearchLimits withWeight(SearchLimits limits, double weight) {
        return new SearchLimits(limits.maxExpandedNodes(), limits.timeLimitMillis(), weight);
    }

    /** 区間の始点が目的地へ繋がる殻の外にあるときも、航法グラフを使わないか（計測の切り替え）。 */
    private static final boolean REFUSE_DISCONNECTED_START = Boolean.getBoolean("xaeronav.navGraphRefuseCut");

    /** 組み直したガイドで引いてある経路を見直す閾値（{@code PathfindingState#REVIEW_MIN_EXTRA_TICKS}）。負なら見直さない。 */
    private static final double REVIEW_MIN_EXTRA_TICKS = Double.parseDouble(System.getProperty("xaeronav.reviewTicks", "40"));

    /** {@code PathfindingState#REVIEW_RETRY_MOVE_BLOCKS}。 */
    private static final double REVIEW_RETRY_MOVE = 32.0;

    /** 見直しで引き直した回数（計測用）。 */
    static final java.util.concurrent.atomic.AtomicInteger REVIEWS = new java.util.concurrent.atomic.AtomicInteger();

    /** 航法グラフが始点に届かず、従来の区間で解いた数（計測用）。 */
    static final java.util.concurrent.atomic.AtomicInteger UNGUIDED_LEGS = new java.util.concurrent.atomic.AtomicInteger();

    /** 区間を引いた（継ぎ足し・修復の差し替えを含む）たびに、足した手を渡す（計測用）。 */
    static java.util.function.Consumer<List<PathStep>> LEG_LISTENER = steps -> { };

    /** 歩き終えた手を1手ずつ渡す（計測用。地図の模型が歩いた高さを覚えるのに使う）。 */
    static java.util.function.Consumer<BlockPos> STEP_LISTENER = pos -> { };

    /** {@link #walk}のコストだけを見る版。届かなければ{@link Double#POSITIVE_INFINITY}。 */
    static double walkToGoal(CellSource all, BlockPos start, BlockPos goal, int radius,
                             boolean extending) {
        List<PathStep> walked = walk(all, start, goal, radius, extending);
        return walked.isEmpty() ? Double.POSITIVE_INFINITY : cost(walked);
    }

    /**
     * 同じ位置を2回通っているステップの数。<b>1回の探索では起きえない</b>（{@code AStarPathfinder}は
     * 同じセルを二度閉じない）ので、これが0でなければ継ぎ足しの繋ぎ目で生まれたもの。
     */
    static int selfOverlaps(List<PathStep> steps) {
        Set<BlockPos> seen = new HashSet<>();
        int overlaps = 0;
        for (PathStep step : steps) {
            if (!seen.add(step.pos())) {
                overlaps++;
            }
        }
        return overlaps;
    }

    /** 経路の組み立て方。{@link #trace}が測り分ける3通り。 */
    enum Mode {
        /** 実装どおり。末端から継ぎ足し、手前は二度と見直さない。 */
        EXTEND,
        /** 計画のたびに手前を捨ててプレイヤーから引き直す（ユーザー要望の「全部引き直す」）。 */
        REPLAN,
        /** 継ぎ足したあと、繋ぎ目をまたぐ区間だけを解き直して安ければ差し替える。 */
        REPAIR
    }

    /** {@code PathfindingState#SEAM_REPAIR_SPAN_BLOCKS}。繋ぎ目の手前・先をそれぞれ何ブロック見るか。 */
    private static final double REPAIR_SPAN_BLOCKS = 48.0;

    /** {@code PathfindingState#SEAM_REPAIR_KEEP_BLOCKS}。プレイヤーの前方これだけは描き変えない。 */
    private static final double REPAIR_KEEP_BLOCKS = 16.0;

    /** {@code PathfindingState#SEAM_REPAIR_MIN_GAIN}。これより安くならないなら線を描き変えない。 */
    private static final double REPAIR_MIN_GAIN = 0.98;

    /**
     * 修復に渡す予算。{@code PathfindingState}が1区間に渡すのと同じ（既定の{@code maxExpandedNodes}）。
     *
     * <p><b>6万で頭打ちにすると足りない。</b>実測でネザー2の修復が3回中1回落ち、
     * 繋ぎ目の局所の遠回りが最悪1.059倍→1.927倍に戻った（実機ログにも
     * 「解き直しが繋ぎ目の先へ届かなかった (NODE_BUDGET)」が出ていた）。
     */
    private static final int REPAIR_NODE_BUDGET = 100_000;

    /** 「プレイヤーの近くで線が描き変わった」とみなす距離（ブロック）。 */
    private static final double NEAR_PLAYER_BLOCKS = 32.0;

    /**
     * 歩いた経路と、その上で<b>区間が切り替わった位置</b>（＝繋ぎ目）、そして
     * <b>線がどれだけ描き変わったか</b>。
     *
     * @param joints         {@code steps}の添字。そのステップから新しい区間が始まっている
     * @param redraws        すでに引いてある線が描き変わった回数
     * @param redrawnBlocks  描き変わった区間の長さの合計（ブロック）
     * @param nearRedraws    そのうち、描き変わりの起点がプレイヤーから
     *                       {@link #NEAR_PLAYER_BLOCKS}以内だった回数
     */
    record Trace(List<PathStep> steps, List<Integer> joints, int redraws, double redrawnBlocks,
                 int nearRedraws, int repairAttempts, int repairsTaken, long repairNodes,
                 String stopped) {

        /** 目的地まで歩き通せなかった理由（診断用）。歩き通したなら空。 */
        static Trace failed(String reason) {
            return new Trace(List.of(), List.of(), 0, 0, 0, 0, 0, 0, reason);
        }
    }

    /**
     * 窓を動かしながら目的地まで歩き通し、実際に歩いた経路を返す。届かなければ空。
     *
     * @param radius    読み込み済みの窓の半径。{@link #NO_WINDOW}なら全視界
     * @param extending trueなら実装どおり末端から継ぎ足す。falseなら計画のたびに手前を捨てて
     *                  プレイヤーから引き直す。<b>歩き方は両方で同じ</b>にしてある
     */
    static List<PathStep> walk(CellSource all, BlockPos start, BlockPos goal, int radius,
                               boolean extending) {
        return trace(all, start, goal, radius, extending ? Mode.EXTEND : Mode.REPLAN).steps();
    }

    /** 線が描き変わった最初の添字。同じなら{@code -1}。 */
    private static int firstDifference(List<PathStep> before, List<PathStep> after) {
        int shared = Math.min(before.size(), after.size());
        for (int i = 0; i < shared; i++) {
            if (!before.get(i).pos().equals(after.get(i).pos())) {
                return i;
            }
        }
        // 後ろへ伸びただけ（継ぎ足し）は描き変わりではない
        return before.size() > after.size() ? shared : -1;
    }

    /** {@code steps}の{@code from}から{@code to}までの、経路に沿った長さ（ブロック）。 */
    private static double lengthBetween(List<PathStep> steps, int from, int to) {
        double length = 0;
        for (int i = from + 1; i <= to && i < steps.size(); i++) {
            length += Math.sqrt(steps.get(i).pos().distSqr(steps.get(i - 1).pos()));
        }
        return length;
    }

    /** 差し替えた線と、差し替えた区間（{@code from}以降が{@code length}ステップになった）。 */
    private record Repair(List<PathStep> steps, int from, int replaced, int length) {
    }

    /** 繋ぎ目の修復を1回試したときの値段。{@code repair}がnullなら採らなかった。 */
    private record RepairAttempt(Repair repair, long expandedNodes) {
    }

    /**
     * 繋ぎ目をまたぐ区間だけを解き直す。安くなったなら差し替えた線を、そうでなければ{@code null}。
     */
    private static RepairAttempt repairSeam(CellSource view, BlockPos player, List<PathStep> planned,
                                            int seam) {
        int first = 0;
        while (first < planned.size() && distance(player, planned.get(first).pos()) < REPAIR_KEEP_BLOCKS) {
            first++;
        }
        int from = seam;
        while (from > first && lengthBetween(planned, from - 1, seam) < REPAIR_SPAN_BLOCKS) {
            from--;
        }
        int to = seam;
        while (to < planned.size() - 1 && lengthBetween(planned, seam, to + 1) <= REPAIR_SPAN_BLOCKS) {
            to++;
        }
        if (from < 1 || from >= seam || to <= seam || to - from < 4) {
            return new RepairAttempt(null, 0);
        }
        // fromは差し替える区間の先頭なので、探索の始点はその1つ手前
        BlockPos fromPos = planned.get(from - 1).pos();
        BlockPos toPos = planned.get(to).pos();
        double current = cost(planned.subList(from, to + 1));
        // 層1のガイドは掛けない。<b>この距離では効かないことを実測した</b>——96ブロックの区間では
        // 16ブロック解像度のガイドが幾何Heuristicを下回り、maxで常に負けるので展開ノード数が
        // 1つも変わらなかった（5地形すべてで完全一致）。掛ける手間だけが増える
        CellSource future = new PlannedCellSource(view, planned.subList(0, from), 0);
        PathResult result = new AStarPathfinder(future,
                new SearchLimits(REPAIR_NODE_BUDGET, 30_000, 1.0)).search(fromPos, toPos, NEVER);
        if (!result.complete() || result.steps().isEmpty()
                || !result.steps().get(result.steps().size() - 1).pos().equals(toPos)
                || cost(result.steps()) >= current * REPAIR_MIN_GAIN) {
            return new RepairAttempt(null, result.expandedNodes());
        }
        List<PathStep> repaired = new ArrayList<>(planned.subList(0, from));
        repaired.addAll(result.steps());
        repaired.addAll(planned.subList(to + 1, planned.size()));
        return new RepairAttempt(new Repair(repaired, from, to + 1 - from, result.steps().size()),
                result.expandedNodes());
    }

    /**
     * 繋ぎ目の解き直しに渡す視界。実機は差し替える区間の両端で箱を切る（{@code repairSeam}）ので、
     * ここも繋ぎ目の周り{@link #REPAIR_SPAN_BLOCKS}＋マージンに絞る。
     */
    private static CellSource repairView(CellSource all, BlockPos player, int radius,
                                          List<PathStep> planned, int seam) {
        BlockPos at = planned.get(seam).pos();
        int reach = (int) REPAIR_SPAN_BLOCKS + SEARCH_HORIZONTAL_MARGIN;
        return boxedView(all, player, radius, at.offset(-reach, 0, -reach), at.offset(reach, 0, reach));
    }

    /** {@link #walk}と同じものを、繋ぎ目の位置と描き変わりの量つきで返す。 */
    static Trace trace(CellSource all, BlockPos start, BlockPos goal, int radius, Mode mode) {
        return trace(all, start, goal, radius, mode, Aim.HORIZON);
    }

    /** 狙い方を指定する版。{@link Aim#GOAL}は実機の{@link PathfindingExecutor}をそのまま通す。 */
    static Trace trace(CellSource all, BlockPos start, BlockPos goal, int radius, Mode mode, Aim aim) {
        return trace(all, start, goal, radius, mode, aim, null);
    }

    /** ガイドのデータ源だけを差し替え、箱・予算・継ぎ足しを揃えて比較する。 */
    static Trace trace(CellSource all, BlockPos start, BlockPos goal, int radius, Mode mode, Aim aim,
                       CostToGo wide) {
        return trace(all, start, goal, radius, mode, aim, wide, AStarPathfinder.DEFAULT_HEURISTIC_WEIGHT);
    }

    /** 区間探索の重みも指定する版。{@link Aim#GOAL}でだけ効く。 */
    static Trace trace(CellSource all, BlockPos start, BlockPos goal, int radius, Mode mode, Aim aim,
                       CostToGo wide, double weight) {
        return trace(all, start, goal, radius, mode, aim, player -> wide, weight);
    }

    /** ガイドを区間ごとに、そのときのプレイヤーの位置から組み直す版（読み込み済みの窓が動くのを再現する）。 */
    static Trace trace(CellSource all, BlockPos start, BlockPos goal, int radius, Mode mode, Aim aim,
                       java.util.function.Function<BlockPos, CostToGo> guideAt, double weight) {
        CellSource original = all;
        goal = StanceFinder.resolveGoal(all, goal);
        PathfindingExecutor executor = new PathfindingExecutor();
        List<PathStep> walked = new ArrayList<>();
        List<PathStep> planned = new ArrayList<>();
        // plannedの中で新しい区間が始まる位置。歩いた分だけ手前へ詰める
        List<Integer> plannedJoints = new ArrayList<>();
        List<Integer> joints = new ArrayList<>();
        int redraws = 0;
        int nearRedraws = 0;
        double redrawnBlocks = 0;
        int repairAttempts = 0;
        int repairsTaken = 0;
        long repairNodes = 0;
        BlockPos player = start;
        CostToGo reviewed = null;
        BlockPos reviewReplannedAt = null;
        double reviewReplannedValue = Double.POSITIVE_INFINITY;
        int legs = 0;
        long deadline = System.currentTimeMillis() + TRACE_BUDGET_MILLIS;
        for (int tick = 0; tick < 400; tick++) {
            if (System.currentTimeMillis() > deadline) {
                return Trace.failed(String.format("%d秒を使い切った（%s、目的地まで%.0f、区間%d本）",
                        TRACE_BUDGET_MILLIS / 1000, player.toShortString(),
                        horizontal(player, goal), legs));
            }
            // Each trace owns its edits; comparisons never alter the shared fixture.
            all = new PlannedCellSource(original, walked, 0);
            CellSource view = new WindowedCells(all, player, radius);
            List<PathStep> before = planned;
            if (mode == Mode.REPLAN) {
                planned = new ArrayList<>();
                plannedJoints = new ArrayList<>();
                // 引き直しでは、これから足す区間の先頭がそのまま繋ぎ目になる（手前は捨てた）
                plannedJoints.add(0);
            }
            if (aim == Aim.GOAL) {
                // 実機は区間を投げない再計算のたびにもガイドの組み直しを判定する（NavGraphGuide#forGoal）
                CostToGo latest = guideAt.apply(player);
                if (REVIEW_MIN_EXTRA_TICKS >= 0 && latest != reviewed && latest instanceof WindowField field
                        && field.reachesGoal() && !planned.isEmpty()
                        && (reviewReplannedAt == null || horizontal(player, reviewReplannedAt) >= REVIEW_RETRY_MOVE
                                && field.estimate(player.getX(), player.getY(), player.getZ()) < reviewReplannedValue)) {
                    reviewed = latest;
                    RouteReview.Detour detour = RouteReview.detour(field, player, planned, 0);
                    if (Boolean.getBoolean("xaeronav.navGraphVerbose") && detour.extraTicks() > 0) {
                        System.out.printf(java.util.Locale.ROOT, "  見直し %s 余計%.0f 区間%.0f h=%.0f 計画%d手 残りの値段%.0f%n",
                                player.toShortString(), detour.extraTicks(), detour.walkedTicks(),
                                field.exact(player.getX(), player.getY(), player.getZ()), planned.size(), cost(planned));
                    }
                    if (detour.worthReplanning(REVIEW_MIN_EXTRA_TICKS)) {
                        REVIEWS.incrementAndGet();
                        reviewReplannedAt = player;
                        reviewReplannedValue = field.estimate(player.getX(), player.getY(), player.getZ());
                        planned = new ArrayList<>();
                        plannedJoints = new ArrayList<>();
                        plannedJoints.add(0);
                    }
                }
            }
            BlockPos end = planned.isEmpty() ? player : planned.get(planned.size() - 1).pos();
            while (horizontal(player, end) <= radius - MIN_DETAIL_REACH && !end.equals(goal)) {
                if (++legs > MAX_LEGS) {
                    return Trace.failed(String.format("区間%d本を超えた（%s、目的地まで%.0f）",
                            MAX_LEGS, player.toShortString(), horizontal(player, goal)));
                }
                CostToGo guide = aim == Aim.HORIZON ? null : guideAt.apply(player);
                // 実機（PathfindingState#goalGuide）は、航法グラフが区間の始点に届いていなければ使わず、
                // 中間目標へ寄る従来の区間で解く
                boolean unguided = guide instanceof WindowField field && (!field.reachesGoal()
                        || REFUSE_DISCONNECTED_START && !field.connects(end.getX(), end.getY(), end.getZ()));
                if (unguided) {
                    if (Boolean.getBoolean("xaeronav.navGraphVerbose")) {
                        WindowField cut = (WindowField) guide;
                        System.out.printf(java.util.Locale.ROOT, "  使えない区間 プレイヤー%s 始点%s 目的地%s 窓の中心%d,%d 目的地まで%.0f%n",
                                player.toShortString(), end.toShortString(), goal.toShortString(), cut.centerX(),
                                cut.centerZ(), horizontal(player, goal));
                    }
                    UNGUIDED_LEGS.incrementAndGet();
                }
                PathResult result = aim == Aim.HORIZON || unguided
                        ? leg(new PlannedCellSource(view, planned, 0), end, goal)
                        : legToGoal(executor, all, player, radius, end, goal, planned, guide, weight);
                if (result.steps().isEmpty()) {
                    break;
                }
                if (aim != Aim.HORIZON && !planned.isEmpty() && !result.complete()
                        && horizontal(end, result.steps().get(result.steps().size() - 1).pos())
                                < MIN_EXTEND_PROGRESS) {
                    // 実機（PathfindingState#MIN_EXTEND_PROGRESS_BLOCKS）はこの尻尾を繋がずに捨て、
                    // その末端からは伸ばせないと記録する。這うだけの数ブロックを繋ぐと、
                    // 証明済みの経路まで未到達扱いになるため。
                    // <b>歯止めが掛かるのは継ぎ足しだけ</b>——プレイヤーから引き直す側（recalculate）は
                    // どれだけ短くても暫定経路として出す
                    break;
                }
                int seam = planned.size();
                if (!planned.isEmpty() || !plannedJoints.contains(0)) {
                    plannedJoints.add(seam);
                }
                planned.addAll(result.steps());
                LEG_LISTENER.accept(result.steps());
                BlockPos next = planned.get(planned.size() - 1).pos();
                if (mode == Mode.REPAIR && seam > 0) {
                    RepairAttempt attempt = repairSeam(
                            aim == Aim.HORIZON ? view : repairView(all, player, radius, planned, seam),
                            player, planned, seam);
                    repairAttempts++;
                    repairNodes += attempt.expandedNodes();
                    if (attempt.repair() != null) {
                        repairsTaken++;
                        Repair r = attempt.repair();
                        LEG_LISTENER.accept(r.steps().subList(r.from(), r.from() + r.length()));
                        planned = r.steps();
                        plannedJoints = shifted(plannedJoints, attempt.repair());
                    }
                }
                if (next.equals(end)) {
                    break;
                }
                end = next;
            }
            if (planned.isEmpty()) {
                return Trace.failed(String.format("tick%d 経路が1本も出ない（%s、目的地まで%.0f）",
                        tick, player.toShortString(), horizontal(player, goal)));
            }
            int changed = firstDifference(before, planned);
            if (changed >= 0) {
                redraws++;
                redrawnBlocks += lengthBetween(before, changed, before.size() - 1);
                if (changed < before.size()
                        && distance(player, before.get(changed).pos()) <= NEAR_PLAYER_BLOCKS) {
                    nearRedraws++;
                }
            }
            int walkTo = 0;
            while (walkTo < planned.size()
                    && horizontal(player, planned.get(walkTo).pos()) < WALK_PER_TICK) {
                walkTo++;
            }
            walkTo = Math.max(1, Math.min(walkTo, planned.size()));
            int walkedBefore = walked.size();
            for (int offset : plannedJoints) {
                if (offset < walkTo) {
                    joints.add(walkedBefore + offset);
                }
            }
            int consumed = walkTo;
            List<Integer> remaining = new ArrayList<>();
            for (int offset : plannedJoints) {
                if (offset >= consumed) {
                    remaining.add(offset - consumed);
                }
            }
            plannedJoints = remaining;
            for (PathStep step : planned.subList(0, walkTo)) {
                STEP_LISTENER.accept(step.pos());
            }
            walked.addAll(planned.subList(0, walkTo));
            planned = new ArrayList<>(planned.subList(walkTo, planned.size()));
            player = walked.get(walked.size() - 1).pos();
            if (Boolean.getBoolean("xaeronav.walkTrace")) {
                CostToGo traceGuide = aim == Aim.GOAL ? guideAt.apply(player) : null;
                System.out.printf(java.util.Locale.ROOT, "  tick%d %s 歩いた%.0f 計画%d手(末端%s) h=%.0f%n", tick, player.toShortString(),
                        cost(walked), planned.size(), planned.isEmpty() ? "-" : planned.get(planned.size() - 1).pos().toShortString(),
                        traceGuide == null ? Double.NaN : traceGuide.estimate(player.getX(), player.getY(), player.getZ()));
            }
            if (player.equals(goal)) {
                return new Trace(walked, joints, redraws, redrawnBlocks, nearRedraws,
                        repairAttempts, repairsTaken, repairNodes, "");
            }
        }
        return Trace.failed(String.format("400tickで届かず（%s、目的地まで%.0f、歩いた%d手）",
                player.toShortString(), horizontal(player, goal), walked.size()));
    }

    /** 差し替えで動いた繋ぎ目の添字を付け直す。差し替えた区間の中の繋ぎ目はその先頭にまとめる。 */
    private static List<Integer> shifted(List<Integer> joints, Repair repair) {
        int after = repair.from() + repair.replaced();
        int shift = repair.length() - repair.replaced();
        List<Integer> moved = new ArrayList<>();
        boolean inside = false;
        for (int joint : joints) {
            if (joint < repair.from()) {
                moved.add(joint);
            } else if (joint >= after) {
                moved.add(joint + shift);
            } else {
                inside = true;
            }
        }
        if (inside) {
            moved.add(repair.from());
        }
        moved.sort(Integer::compareTo);
        return moved;
    }

    private static double distance(BlockPos a, BlockPos b) {
        return Math.sqrt(a.distSqr(b));
    }

    /** 全視界・重み1.0・ガイド無しの1回の探索。届かなければ{@link Double#POSITIVE_INFINITY}。 */
    static double fullVisibilityBest(CellSource all, BlockPos start, BlockPos goal) {
        PathResult result = new AStarPathfinder(all,
                new SearchLimits(UNLIMITED_NODE_BUDGET, 120_000, 1.0)).search(start, goal, NEVER);
        return result.complete() ? cost(result.steps()) : Double.POSITIVE_INFINITY;
    }
}
