package net.prason.xaeronav.pathfinding.navgraph;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;

import it.unimi.dsi.fastutil.chars.CharArrayList;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongSet;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.astar.CostToGo;
import net.prason.xaeronav.pathfinding.astar.Heuristic;
import net.prason.xaeronav.pathfinding.astar.SectionMoves;
import net.prason.xaeronav.pathfinding.cost.ActionCosts;
import net.prason.xaeronav.rail.CartRide;
import net.prason.xaeronav.rail.RailNetwork;
import net.prason.xaeronav.util.MonotonicTime;

/**
 * 窓の中の、目的地までの残りコスト。{@link NavGraph}の辺を逆向きにDijkstraして作る。
 *
 * <p>窓の外、またはまだ組んでいないセクションへ出る辺は、その先に{@link FarField}の値を置いて種にする。
 * 外の値が分からない点は種にしない（{@link FarField}の約束）。
 *
 * <p>作った後は読むだけなので、複数のスレッドから引いてよい。
 */
public final class WindowField implements CostToGo {

    /**
     * グラフに無い点を、近くのノードの値から延ばすときに見る範囲（ブロック）。
     *
     * <p><b>ガイドを0にしてはいけない。</b>掘った・置いたブロックで生まれた立ち位置はグラフに無く、
     * そこで0を返すと探索と部分経路の終点選びがそこへ吸い寄せられる（実測: 完璧なガイドでも1.30倍に落ちた）。
     */
    private static final int NEAREST_REACH = 3;

    /**
     * プレイヤーの値にこれ（tick）を足した所でガイドの確定を打ち切る。その先は目的地から見てプレイヤーより遠い側で、
     * 探索はほぼ読まない（下る向きと逆）。組み直しまでに歩く距離（LIGHT で96ブロック）を後ろへ戻っても届く幅にしてある。
     */
    static final double SETTLE_MARGIN_TICKS = 700.0;

    /**
     * 窓の縁からこの幅（ブロック）の中にある点には、外の値を直接置く。
     *
     * <p>探索は読み込まれていないセルへの移動を作らないので、縁のセクションからは窓の外へ出る辺が1本も無い。
     * 辺の先に外の値を置くだけだと種が1つも無く、窓の中のガイドが丸ごと外の値に落ちる
     * （実測: 広域長距離で2.651倍）。
     */
    private static final int EDGE_SEED_BAND = 2;

    /**
     * 窓の縁からこの幅（ブロック）の中は、値が{@link FarField}の推定から来ているとみなす
     * （{@link #measuredInWindow}）。縁のセクションは外へ出る辺の先に外の値を置いて種にしている
     * （{@link #EDGE_SEED_BAND}）ので、その周りの値には推定がそのまま残る。
     */
    private static final int EDGE_MARGIN_BLOCKS = 32;

    /** 並べて数える小分けの大きさ（セクション数）。 */
    private static final int SLOTS_PER_TASK = 32;
    /** 色分けして回すときの小分け（列の数）。ネザーの列は8セクションなので、{@link #SLOTS_PER_TASK}と同じくらいになる。 */
    private static final int COLUMNS_PER_TASK = 4;

    private static final VarHandle INTS = MethodHandles.arrayElementVarHandle(int[].class);
    private static final VarHandle DOUBLES = MethodHandles.arrayElementVarHandle(double[].class);

    /** Dial法のバケットを並べて回す下限（入る辺の本数）。これより小さいと、並べる手間の方が高くつく。 */
    private static final long PARALLEL_BUCKET_EDGES = 1024;

    /** 並べたバケットで、1つの小分けが受け持つノードの数。 */
    private static final int NODES_PER_TASK = 128;

    /** 窓の外・まだ組んでいないセクション。 */
    private static final int OUTSIDE = -1;
    /** 組んだセクションの中だが、ノードではない（殻の外）。 */
    private static final int NOT_A_NODE = -2;

    private final BlockPos goal;
    private final FarField far;
    private final Index index;
    private final MoveTable.View moves;
    private final double[] distance;
    private final int edges;
    private final long buildMillis;
    private final long[] phaseMillis;
    private final boolean goalCut;
    private final boolean seeded;
    private final int centerX;
    private final int centerZ;
    private final int radius;
    /** トロッコに乗ると値が下がったノードと、その乗車。{@link #descend}が辿る。 */
    private final Int2ObjectMap<Ride> rides;

    /** 確定を打ち切ったときの、確定したノード。残りの値は下限でしかなく、確定値としては渡さない。打ち切らなければ{@code null}。 */
    private final @Nullable BitSet settled;

    /** 上限より長く続く橋を断って解いた値か（{@link BridgeCap}）。 */
    private final boolean withinCap;

    private final boolean overCap;

    private WindowField(BlockPos goal, FarField far, Index index, MoveTable.View moves, double[] distance, int edges,
                        long buildMillis, long[] phaseMillis, boolean goalCut, boolean seeded, int centerX, int centerZ, int radius,
                        Int2ObjectMap<Ride> rides, @Nullable BitSet settled, boolean withinCap, boolean overCap) {
        this.overCap = overCap;
        this.withinCap = withinCap;
        this.rides = rides;
        this.settled = settled;
        this.moves = moves;
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.radius = radius;
        this.goal = goal;
        this.far = far;
        this.index = index;
        this.distance = distance;
        this.edges = edges;
        this.buildMillis = buildMillis;
        this.phaseMillis = phaseMillis;
        this.goalCut = goalCut;
        this.seeded = seeded;
    }

    /**
     * プレイヤーから目的地へ向かう道に上限より長く続く橋が混じり、断って解き直すと繋がらなかったか
     * （上限を緩めない設定だけ。{@link BridgeCap}）。
     */
    public boolean overBridgeCap() {
        return overCap;
    }

    public BlockPos goal() {
        return goal;
    }

    /** 窓の中心と半径（ブロック）。 */
    public int centerX() {
        return centerX;
    }

    public int centerZ() {
        return centerZ;
    }

    public int radius() {
        return radius;
    }

    public int nodes() {
        return distance.length;
    }

    public int edges() {
        return edges;
    }

    public long buildMillis() {
        return buildMillis;
    }

    /** {@link #PHASES}の順の所要時間（ms）。実機が模型より遅い理由を段ごとに切り分けるために実機ログへ出す。 */
    public long[] phaseMillis() {
        return phaseMillis;
    }

    /** 組み立て後も覚えている配列のおおよそのバイト数。 */
    public long bytes() {
        long rideBytes = 0;
        for (Ride ride : rides.values()) {
            rideBytes += 8L * ride.cells().length + 32;
        }
        return 8L * distance.length + (settled == null ? 0 : settled.size() / 8) + index.bytes() + rideBytes;
    }

    /**
     * 組み立てにだけ使う大きな配列。区間ごとに数千万要素を作り直すと、そのたびに数十MBのごみになる。
     * 組み立て後のガイドはこれを参照しないので、次の組み立てで上書きしてよい。
     */
    static final class Buffers {
        private int[] start = new int[0];
        private int[] position = new int[0];
        private char[] inMove = new char[0];
        private final BucketQueue queue = new BucketQueue();
        private IntArrayList[] crossTargets = new IntArrayList[0];
        private CharArrayList[] crossMoves = new CharArrayList[0];
        private boolean keepCrossEdges;

        /**
         * 1周目が窓の中でセクションをまたいで入る辺を覚えて、2周目はそれを写すだけにするか。
         * 覚えると再ガイドのCPUが約7%減るが、窓224で28〜42MB余分に持つ。やめるときは覚えた分を手放す。
         */
        void keepCrossEdges(boolean keep) {
            keepCrossEdges = keep;
            if (!keep) {
                crossTargets = new IntArrayList[0];
                crossMoves = new CharArrayList[0];
            }
        }

        /**
         * 1周目が列ごと（色分けしないときは小分けごと）に覚える、窓の中でセクションをまたいで入る辺の行き先と移動。2周目はこれを写すだけで済み、
         * 全部の辺をもう一度辿って行き先を引き直さなくてよい。覚えない設定なら{@code null}。
         */
        IntArrayList @Nullable [] crossTargets(int tasks) {
            if (!keepCrossEdges) {
                return null;
            }
            if (crossTargets.length < tasks) {
                int had = crossTargets.length;
                crossTargets = Arrays.copyOf(crossTargets, tasks);
                crossMoves = Arrays.copyOf(crossMoves, tasks);
                for (int i = had; i < tasks; i++) {
                    crossTargets[i] = new IntArrayList();
                    crossMoves[i] = new CharArrayList();
                }
            }
            return crossTargets;
        }

        CharArrayList[] crossMoves() {
            return crossMoves;
        }

        int[] start(int size) {
            if (start.length < size) {
                start = new int[size + size / 4];
            }
            Arrays.fill(start, 0, size, 0);
            return start;
        }

        int[] position(int size) {
            if (position.length < size) {
                position = new int[size + size / 4];
            }
            return position;
        }

        char[] inMove(int size) {
            if (inMove.length < size) {
                inMove = new char[size + size / 4];
            }
            return inMove;
        }

        BucketQueue queue(int buckets, int items) {
            queue.clear(buckets, items);
            return queue;
        }

        long bytes() {
            long cross = 0;
            for (int i = 0; i < crossTargets.length; i++) {
                cross += 4L * crossTargets[i].elements().length + 2L * crossMoves[i].elements().length;
            }
            return 4L * start.length + 4L * position.length + 2L * inMove.length + cross + queue.bytes();
        }
    }

    /**
     * 窓のセクションと、その中のノードの通し番号。セクション{@code s}のノードは
     * {@code offsets[s]..offsets[s+1]}。
     */
    private static final class Index {
        final long[] keys;
        final SectionEdges[] sections;
        final Long2IntOpenHashMap slotOf;
        final int[] offsets;
        /** セクション{@code s}の隣（各軸-1〜1）のセクションの番号。無ければ-1。 */
        final int[] neighbor;
        /**
         * これより下のセクションはグラフに入れていない（{@link NavGraph#floorBelow}）。窓の外（{@link #OUTSIDE}）として扱うと、
         * 窓の真ん中で下へ抜けて外の推定を読む偽の近道になるので、ノードでない所として扱う。
         */
        final int lowSectionY;
        /**
         * 目的地への道に関わらないと見て組まなかったセクション（{@link NavGraph#refreshAhead}）。窓の外として扱うと、
         * 窓の真ん中で外の推定の安い値を読む偽の出口になるので、ノードでない所として扱う。
         */
        final LongSet skipped;
        /** セクションの中で閉じる辺の本数（{@link SectionEdges#inSize}の和）。 */
        final int insideEdges;
        /**
         * 列（同じx, zのセクションの連なり）の始まりと終わりのslotを、色（x, zを3で割った余り）の順に並べたもの。
         * 辺の行き先は隣のセクションまでなので、同じ色の列はどれも行き先のセクションを共有しない。
         */
        final int[] columnFrom;
        final int[] columnTo;
        /** 色{@code c}の列は{@code colorStart[c]..colorStart[c+1]}。 */
        final int[] colorStart;

        Index(long[] keys, SectionEdges[] sections, Long2IntOpenHashMap slotOf, int[] offsets, int[] neighbor,
              int lowSectionY, LongSet skipped, int insideEdges) {
            this.keys = keys;
            int columns = 0;
            for (int s = 0; s < keys.length; s++) {
                if (s == 0 || !sameColumn(keys[s - 1], keys[s])) {
                    columns++;
                }
            }
            this.columnFrom = new int[columns];
            this.columnTo = new int[columns];
            this.colorStart = new int[COLORS + 1];
            for (int s = 0; s < keys.length; s++) {
                if (s == 0 || !sameColumn(keys[s - 1], keys[s])) {
                    colorStart[color(keys[s]) + 1]++;
                }
            }
            for (int c = 0; c < COLORS; c++) {
                colorStart[c + 1] += colorStart[c];
            }
            int[] fill = Arrays.copyOf(colorStart, COLORS);
            for (int s = 0; s < keys.length; ) {
                int end = s + 1;
                while (end < keys.length && sameColumn(keys[s], keys[end])) {
                    end++;
                }
                int k = fill[color(keys[s])]++;
                columnFrom[k] = s;
                columnTo[k] = end;
                s = end;
            }
            this.sections = sections;
            this.slotOf = slotOf;
            this.offsets = offsets;
            this.neighbor = neighbor;
            this.lowSectionY = lowSectionY;
            this.skipped = skipped;
            this.insideEdges = insideEdges;
        }

        static final int COLORS = 9;

        private static boolean sameColumn(long a, long b) {
            return BlockPos.getX(a) == BlockPos.getX(b) && BlockPos.getZ(a) == BlockPos.getZ(b);
        }

        private static int color(long key) {
            return Math.floorMod(BlockPos.getX(key), 3) * 3 + Math.floorMod(BlockPos.getZ(key), 3);
        }

        /** 窓の中の、組み終えたセクションに番号を振る。 */
        static Index of(NavGraph graph, int centerX, int centerZ, int radius, LongSet skipped) {
            LongArrayList keyList = new LongArrayList();
            graph.forEachWindowSection(centerX, centerZ, radius, (sx, sy, sz) -> {
                long key = NavGraph.key(sx, sy, sz);
                if (graph.section(key) != null) {
                    keyList.add(key);
                }
            });
            long[] keys = keyList.toLongArray();
            int slots = keys.length;
            SectionEdges[] sections = new SectionEdges[slots];
            Long2IntOpenHashMap slotOf = new Long2IntOpenHashMap(slots);
            slotOf.defaultReturnValue(-1);
            int[] offsets = new int[slots + 1];
            int insideEdges = 0;
            for (int s = 0; s < slots; s++) {
                SectionEdges edges = graph.section(keys[s]);
                // 組み立ての途中で捨てられた（チャンクの更新）なら、まだ組んでいないのと同じに扱う
                sections[s] = edges == null ? SectionEdges.EMPTY : edges;
                slotOf.put(keys[s], s);
                offsets[s + 1] = offsets[s] + sections[s].nodes;
                insideEdges += sections[s].inSize();
            }
            int[] neighbor = new int[slots * 27];
            for (int s = 0; s < slots; s++) {
                int sx = BlockPos.getX(keys[s]);
                int sy = BlockPos.getY(keys[s]);
                int sz = BlockPos.getZ(keys[s]);
                for (int k = 0; k < 27; k++) {
                    neighbor[s * 27 + k] = slotOf.get(NavGraph.key(sx + k / 9 - 1, sy + k / 3 % 3 - 1, sz + k % 3 - 1));
                }
            }
            return new Index(keys, sections, slotOf, offsets, neighbor, graph.lowSectionY(), skipped, insideEdges);
        }

        int slots() {
            return keys.length;
        }

        int nodes() {
            return offsets[keys.length];
        }

        /** 各ノードのセクション内の位置（{@link SectionEdges#positions}）を通し番号の順に書く。 */
        void positions(int[] position) {
            for (int s = 0; s < keys.length; s++) {
                sections[s].positions(position, offsets[s]);
            }
        }

        /** 各ノードの位置に、属するセクションの番号を上位ビット（12ビット目から）に足す。 */
        void tagSlots(int[] position) {
            for (int s = 0; s < keys.length; s++) {
                for (int i = offsets[s]; i < offsets[s + 1]; i++) {
                    position[i] |= s << 12;
                }
            }
        }

        /** セクション{@code slot}の原点から({@code x},{@code y},{@code z})の点のノード番号。 */
        int resolve(int slot, int x, int y, int z) {
            if (((x | y | z) & ~15) == 0) {
                // 辺の大半は同じセクションの中で閉じる
                int node = sections[slot].nodeOf(x | z << 4 | y << 8);
                return node < 0 ? NOT_A_NODE : offsets[slot] + node;
            }
            int sdx = x >> 4;
            int sdy = y >> 4;
            int sdz = z >> 4;
            int target;
            if (isNear(sdx) && isNear(sdy) && isNear(sdz)) {
                target = neighbor[slot * 27 + (sdx + 1) * 9 + (sdy + 1) * 3 + sdz + 1];
            } else {
                long key = keys[slot];
                target = slotOf.get(NavGraph.key(BlockPos.getX(key) + sdx, BlockPos.getY(key) + sdy,
                        BlockPos.getZ(key) + sdz));
            }
            if (target < 0) {
                long key = keys[slot];
                int sectionY = BlockPos.getY(key) + sdy;
                return sectionY < lowSectionY
                        || skipped.contains(NavGraph.key(BlockPos.getX(key) + sdx, sectionY, BlockPos.getZ(key) + sdz))
                        ? NOT_A_NODE : OUTSIDE;
            }
            int node = sections[target].nodeOf(x & 15 | (z & 15) << 4 | (y & 15) << 8);
            return node < 0 ? NOT_A_NODE : offsets[target] + node;
        }

        private static boolean isNear(int d) {
            return d >= -1 && d <= 1;
        }

        /**
         * 絶対座標の点のノード番号。後回しにしたセクション（{@link #skipped}）を{@link #OUTSIDE}にすると、窓の中なのに外の推定を
         * 渡す。隣のノードの数分の1に見える穴になり、探索がそこへ流れ込む（実機のエンドで、264ノードで着く道に49万ノード）。
         */
        int resolveAbsolute(int x, int y, int z) {
            int sectionY = Math.floorDiv(y, SectionMoves.SIZE);
            long key = NavGraph.key(Math.floorDiv(x, SectionMoves.SIZE), sectionY, Math.floorDiv(z, SectionMoves.SIZE));
            int slot = slotOf.get(key);
            if (slot < 0) {
                return sectionY < lowSectionY || skipped.contains(key) ? NOT_A_NODE : OUTSIDE;
            }
            int node = sections[slot].nodeOf(SectionEdges.local(x, y, z));
            return node < 0 ? NOT_A_NODE : offsets[slot] + node;
        }

        long bytes() {
            return 8L * keys.length + 12L * sections.length + 4L * offsets.length + 4L * neighbor.length;
        }
    }

    /**
     * アンカーから各ノードまでの値段の下限（水平距離×{@link #rate}）。確定の順番に足すと、目的地からプレイヤーへ向かう帯だけが先に確定し、
     * 道に関わらない側を解かずにプレイヤーの値が出る（A*と同じ理屈で、値そのものは変わらない）。
     */
    private static final class Toward {
        private final int[] dx;
        private final int[] dz;
        /** グラフの移動のうち、水平1ブロックあたり最も安いもの。ボートや氷は疾走より安いので、疾走では下限にならない。 */
        private final double rate;

        Toward(Index index, MoveTable.View moves, int x, int z) {
            double cheapest = Double.POSITIVE_INFINITY;
            for (int m = 0; m < moves.cost.length; m++) {
                double length = octile(Math.abs(moves.dx[m]), Math.abs(moves.dz[m]));
                // 振っていない欄は0なので、ここで落ちる
                if (length > 0) {
                    cheapest = Math.min(cheapest, moves.cost[m] / length);
                }
            }
            // 水平に動く移動が1つも無ければ下限は0
            rate = Double.isFinite(cheapest) ? cheapest : 0.0;
            dx = new int[index.slots()];
            dz = new int[index.slots()];
            for (int s = 0; s < dx.length; s++) {
                dx[s] = BlockPos.getX(index.keys[s]) * SectionMoves.SIZE - x;
                dz[s] = BlockPos.getZ(index.keys[s]) * SectionMoves.SIZE - z;
            }
        }

        /** {@code packed}は{@link Index#tagSlots}の後の位置。 */
        double from(int packed) {
            int slot = packed >>> 12;
            int x = Math.abs(dx[slot] + (packed & 15));
            int z = Math.abs(dz[slot] + (packed >> 4 & 15));
            return rate * octile(x, z);
        }

        private static double octile(int x, int z) {
            return Math.max(x, z) + (ActionCosts.DIAGONAL_DISTANCE - 1.0) * Math.min(x, z);
        }
    }

    /** 組み立ての段。{@link #phaseMillis}の添字と対応する。 */
    public static final String[] PHASES = {"index", "count", "fill", "settle"};

    static @Nullable WindowField build(NavGraph graph, Buffers buffers, int centerX, int centerZ, int radius,
                                       FarField givenFar, WindowRides windowRides, @Nullable BlockPos anchor,
                                       double margin, boolean towardAnchor, LongSet skipped,
                                       @Nullable BridgeCap bridgeCap, Parallel parallel, BooleanSupplier cancelled) {
        long began = MonotonicTime.millis();
        BlockPos goal = graph.goal();
        // 縁の近くの目的地は窓の外として扱う。縁のセクションは周りが読めないまま仮に組むので、目的地へ入る辺が生成されず、
        // 窓の中なのに繋がらないと判定して従来の探索へ落ちる（実測: エンドで目的地が縁から5ブロックの区間が2回、1.022→1.050倍）
        boolean goalInWindow = Math.abs(goal.getX() - centerX) <= radius - NavGraph.READ_MARGIN
                && Math.abs(goal.getZ() - centerZ) <= radius - NavGraph.READ_MARGIN;
        FarField far = goalInWindow ? givenFar.whenGoalInside() : givenFar;
        Index index = Index.of(graph, centerX, centerZ, radius, skipped);
        // 辺の移動の番号は、セクションを覚える前に表へ載っている。セクションを集め終えてから表を取れば全部引ける
        MoveTable.View moves = graph.moves().view();
        long indexed = MonotonicTime.millis();

        int n = index.nodes();
        int[] position = buffers.position(n);
        index.positions(position);
        double[] distance = new double[n];
        Arrays.fill(distance, Double.POSITIVE_INFINITY);
        int goalId = index.resolveAbsolute(goal.getX(), goal.getY(), goal.getZ());
        if (goalId >= 0) {
            distance[goalId] = 0.0;
        }
        // 辺を覚えるかどうかによらず、行き先を共有しない列ごとに色を分けて回し、原子的に足さずに済ませる。
        // 覚える置き場は、色分けなら列ごと、そうでなければ小分けごと
        boolean colored = parallel.workers() > 1 && withinNeighbors(moves);
        IntArrayList @Nullable [] crossTargets = buffers.crossTargets(colored ? index.columnFrom.length
                : (index.slots() + SLOTS_PER_TASK - 1) / SLOTS_PER_TASK);
        Assembly assembly = new Assembly(index, moves, position, distance, buffers.start(n + 2), far, goal,
                centerX, centerZ, radius, parallel.workers() > 1, new AtomicBoolean(), crossTargets,
                crossTargets == null ? null : buffers.crossMoves(), null);

        // 1周目: 窓の中でセクションをまたいで入る辺を行き先ごとに数え（start[行き先+2]）、窓から出る辺は種にする。
        // セクションの中で閉じる入る辺はセクションが覚えている（SectionEdges#inFirst）
        if (colored ? !forEachColor(index, parallel, cancelled, (column, from, to) -> assembly.count(from, to, column, false))
                : !parallel.forEach(index.slots(), SLOTS_PER_TASK, cancelled,
                        (from, to) -> assembly.count(from, to, from / SLOTS_PER_TASK, assembly.concurrent()))) {
            return null;
        }
        long countedAt = MonotonicTime.millis();
        int[] start = assembly.start();
        for (int i = 2; i <= n + 1; i++) {
            start[i] += start[i - 1];
        }
        int m = start[n + 1];
        char[] inMove = buffers.inMove(m);
        // 2周目: 行き先ごとに、セクションをまたいで入ってくる辺の移動を埋める。出発点は行き先から移動を引き戻せば分かる。
        // 並べると入る辺の並び順は変わるが、距離は変わらない
        if (colored ? !forEachColor(index, parallel, cancelled, (column, from, to) -> assembly.fill(from, to, column, inMove, false))
                : !parallel.forEach(index.slots(), SLOTS_PER_TASK, cancelled,
                        (from, to) -> assembly.fill(from, to, from / SLOTS_PER_TASK, inMove, assembly.concurrent()))) {
            return null;
        }
        long filledAt = MonotonicTime.millis();
        // 埋め終えると start[t]..start[t+1] が行き先tへ入る辺になる
        index.tagSlots(position);

        BitSet settled = new BitSet(n);
        Int2ObjectOpenHashMap<Ride> rides = new Int2ObjectOpenHashMap<>();
        // 乗車は値を下げて解き直すので、一度打ち切ると下がった先の値が揃わない
        int anchorId = anchor == null || windowRides.usable() ? -1 : nearestNode(index, anchor);
        Toward toward = towardAnchor && anchorId >= 0 ? new Toward(index, moves, anchor.getX(), anchor.getZ()) : null;
        double[] seeds = bridgeCap != null && anchorId >= 0 ? distance.clone() : null;
        double cutFloor = assembly.solve(inMove, settled, rides, buffers, windowRides, anchorId, margin, toward, parallel,
                cancelled);
        if (Double.isNaN(cutFloor)) {
            return null;
        }
        boolean withinCap = false;
        boolean overCap = false;
        if (seeds != null && assembly.bridgesTooFar(anchorId, bridgeCap)) {
            Assembly counting = assembly.counting(seeds, new Runs(bridgeCap, new short[n]));
            BitSet settledWithin = new BitSet(n);
            double cutWithin = counting.solve(inMove, settledWithin, rides, buffers, windowRides, anchorId, margin, toward,
                    parallel, cancelled);
            if (Double.isNaN(cutWithin)) {
                return null;
            }
            // 長さは各ノードの最も安い道のものしか覚えないので、届かなくても道が無い証明にはならない。届かなければ元の値を使う
            if (Double.isFinite(seeds[anchorId])) {
                withinCap = true;
                distance = seeds;
                settled = settledWithin;
                cutFloor = cutWithin;
            } else {
                overCap = true;
            }
        }
        if (cutFloor != Double.POSITIVE_INFINITY) {
            for (int i = 0; i < n; i++) {
                if (!settled.get(i) && Double.isFinite(distance[i])) {
                    distance[i] = toward == null ? cutFloor : cutFloor - toward.from(position[i]);
                }
            }
        }
        boolean cut = cutFloor != Double.POSITIVE_INFINITY;
        long finished = MonotonicTime.millis();
        long[] phaseMillis = {indexed - began, countedAt - indexed, filledAt - countedAt, finished - filledAt};
        return new WindowField(goal, far, index, moves, distance, m + index.insideEdges, finished - began, phaseMillis,
                goalInWindow && !assembly.goalEntered().get(), !settled.isEmpty(), centerX, centerZ, radius, rides, cut ? settled : null, withinCap, overCap);
    }

    /** どの移動も水平に隣のセクションまでしか届かないか。届かない移動があると、同じ色の列が行き先を共有しうる。 */
    private static boolean withinNeighbors(MoveTable.View moves) {
        // 振っていない欄は0なので、配列ごと見てよい
        for (int i = 0; i < moves.dx.length; i++) {
            if (Math.abs(moves.dx[i]) > SectionMoves.SIZE || Math.abs(moves.dz[i]) > SectionMoves.SIZE) {
                return false;
            }
        }
        return true;
    }

    /** 色ごとに、その色の列を並べて回す。色の間で待ち合わせるので、別の色の列とは同時に走らない。 */
    private static boolean forEachColor(Index index, Parallel parallel, BooleanSupplier cancelled, ColumnRange slots) {
        for (int c = 0; c < Index.COLORS; c++) {
            int first = index.colorStart[c];
            if (!parallel.forEach(index.colorStart[c + 1] - first, COLUMNS_PER_TASK, cancelled, (from, to) -> {
                for (int k = first + from; k < first + to; k++) {
                    if (!slots.run(k, index.columnFrom[k], index.columnTo[k])) {
                        return false;
                    }
                }
                return true;
            })) {
                return false;
            }
        }
        return true;
    }

    /** 列{@code column}（slot {@code from..to}）を回す。 */
    @FunctionalInterface
    private interface ColumnRange {
        boolean run(int column, int from, int to);
    }

    /** {@code at}に一番近い（{@link #NEAREST_REACH}以内、マンハッタン距離で）ノード。無ければ-1。 */
    private static int nearestNode(Index index, BlockPos at) {
        int best = -1;
        int bestDistance = Integer.MAX_VALUE;
        for (int dx = -NEAREST_REACH; dx <= NEAREST_REACH; dx++) {
            for (int dy = -NEAREST_REACH; dy <= NEAREST_REACH; dy++) {
                for (int dz = -NEAREST_REACH; dz <= NEAREST_REACH; dz++) {
                    int d = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                    if (d < bestDistance) {
                        int node = index.resolveAbsolute(at.getX() + dx, at.getY() + dy, at.getZ() + dz);
                        if (node >= 0) {
                            best = node;
                            bestDistance = d;
                        }
                    }
                }
            }
        }
        return best;
    }

    /**
     * 組み立て中の入力と配列。並べて回す1周目・2周目の中身と、最後の解き（{@link #settle}）をここに置く。
     *
     * @param start       1周目で行き先ごとの入る辺の数、2周目以降は行き先ごとの入る辺の始まり
     * @param concurrent  並べて回すか。並べるときだけ配列へ原子的に書く
     * @param goalEntered 目的地そのものへ入る辺が1本でもあったか
     * @param crossTargets 1周目が列ごと（色分けしないときは小分けごと）に覚える、セクションをまたいで入る辺の行き先（{@link Buffers#crossTargets}）。
     *                     覚えないなら{@code null}で、2周目は辺を辿り直す
     * @param crossMoves  その辺の移動
     */
    private record Assembly(Index index, MoveTable.View moves, int[] position, double[] distance, int[] start,
                            FarField far, BlockPos goal, int centerX, int centerZ, int radius, boolean concurrent,
                            AtomicBoolean goalEntered, IntArrayList @Nullable [] crossTargets,
                            CharArrayList @Nullable [] crossMoves, @Nullable Runs runs) {

        /** 同じ辺を、橋の長さを数えながら{@code seeds}から解き直す組み立て。長さは確定の順に決まるので、1本で回す。 */
        Assembly counting(double[] seeds, Runs runs) {
            return new Assembly(index, moves, position, seeds, start, far, goal, centerX, centerZ, radius, false,
                    goalEntered, null, null, runs);
        }

        /** 解いた値を{@code node}から下った道に、上限より長く続く橋があるか。 */
        boolean bridgesTooFar(int node, BridgeCap cap) {
            int run = 0;
            while (Double.isFinite(distance[node])) {
                int slot = position[node] >>> 12;
                int lx = position[node] & 15;
                int ly = position[node] >> 8 & 15;
                int lz = position[node] >> 4 & 15;
                SectionEdges section = index.sections[slot];
                int own = node - index.offsets[slot];
                double best = Double.POSITIVE_INFINITY;
                int next = -1;
                for (int e = section.first(own), end = section.end(own); e < end; e++) {
                    int move = section.move[e];
                    int target = index.resolve(slot, lx + moves.dx[move], ly + moves.dy[move], lz + moves.dz[move]);
                    if (target >= 0 && moves.cost[move] + distance[target] < best) {
                        best = moves.cost[move] + distance[target];
                        next = target;
                    }
                }
                // 種（目的地の手前・窓の縁）は、どの辺よりも安い値を自分で持つ
                if (next < 0 || best > distance[node] + 1e-6) {
                    return false;
                }
                run = runs(next, cap) ? run + 1 : 0;
                if (run > cap.blocks()) {
                    return true;
                }
                node = next;
            }
            return false;
        }

        private boolean runs(int node, BridgeCap cap) {
            long key = index.keys[position[node] >>> 12];
            return cap.placed(BlockPos.getX(key) * SectionMoves.SIZE + (position[node] & 15),
                    BlockPos.getY(key) * SectionMoves.SIZE + (position[node] >> 8 & 15),
                    BlockPos.getZ(key) * SectionMoves.SIZE + (position[node] >> 4 & 15));
        }

        /**
         * 1周目。セクション{@code fromSlot..toSlot}について、窓の中でセクションをまたいで入る辺を行き先ごとに数え、
         * 窓の縁の点と窓から出る辺を種にする。種はセクションの自分のノードにしか書かないので、数える所だけ
         * 並べたときに原子的に足す。
         *
         * @param list   覚える辺の置き場の番号（{@link Buffers#crossTargets}）
         * @param atomic 行き先の数を原子的に足すか。同じ行き先へ同時に書く小分けが無いなら要らない
         */
        boolean count(int fromSlot, int toSlot, int list, boolean atomic) {
            Index index = this.index;
            MoveTable.View moves = this.moves;
            int[] position = this.position;
            double[] distance = this.distance;
            int[] start = this.start;
            int goalX = goal.getX();
            int goalY = goal.getY();
            int goalZ = goal.getZ();
            IntArrayList targets = null;
            CharArrayList crossing = null;
            if (crossTargets != null && crossMoves != null) {
                targets = crossTargets[list];
                crossing = crossMoves[list];
                targets.clear();
                crossing.clear();
            }
            for (int s = fromSlot; s < toSlot; s++) {
                SectionEdges section = index.sections[s];
                long key = index.keys[s];
                int baseX = BlockPos.getX(key) * SectionMoves.SIZE;
                int baseY = BlockPos.getY(key) * SectionMoves.SIZE;
                int baseZ = BlockPos.getZ(key) * SectionMoves.SIZE;
                if (touchesSeedBand(baseX, baseZ, centerX, centerZ, radius)) {
                    for (int i = 0; i < section.nodes; i++) {
                        int from = index.offsets[s] + i;
                        int local = position[from];
                        int lx = local & 15;
                        int ly = local >> 8 & 15;
                        int lz = local >> 4 & 15;
                        if (inSeedBand(baseX + lx, baseZ + lz, centerX, centerZ, radius)) {
                            double value = far.at(baseX + lx, baseY + ly, baseZ + lz);
                            if (Double.isFinite(value)) {
                                distance[from] = Math.min(distance[from], value);
                            }
                        }
                    }
                }
                // 中で閉じる辺が見るのは目的地だけなので、目的地が無いセクションは外へ出る辺を持つノードだけ辿る
                boolean goalHere = goalX - baseX >>> 4 == 0 && goalY - baseY >>> 4 == 0 && goalZ - baseZ >>> 4 == 0;
                char[] cross = section.crossNodes;
                for (int k = 0, walk = goalHere ? section.nodes : cross.length; k < walk; k++) {
                    int i = goalHere ? k : cross[k];
                    int from = index.offsets[s] + i;
                    int local = position[from];
                    int lx = local & 15;
                    int ly = local >> 8 & 15;
                    int lz = local >> 4 & 15;
                    for (int e = section.first(i), end = section.end(i); e < end; e++) {
                        int m = section.move[e];
                        int tx = lx + moves.dx[m];
                        int ty = ly + moves.dy[m];
                        int tz = lz + moves.dz[m];
                        if (baseX + tx == goalX && baseY + ty == goalY && baseZ + tz == goalZ) {
                            // 目的地そのものは殻の外（展開しないセル）にあってもよい。そこへ入る辺は目的地までの値段そのもの
                            distance[from] = Math.min(distance[from], moves.cost[m]);
                            goalEntered.set(true);
                        }
                        if (((tx | ty | tz) & ~15) == 0) {
                            continue;
                        }
                        int target = index.resolve(s, tx, ty, tz);
                        if (target >= 0) {
                            if (atomic) {
                                INTS.getAndAdd(start, target + 2, 1);
                            } else {
                                start[target + 2]++;
                            }
                            if (targets != null) {
                                targets.add(target);
                                crossing.add((char) m);
                            }
                        } else if (target == OUTSIDE) {
                            double value = far.at(baseX + tx, baseY + ty, baseZ + tz);
                            if (Double.isFinite(value)) {
                                distance[from] = Math.min(distance[from], moves.cost[m] + value);
                            }
                        }
                    }
                }
            }
            return true;
        }

        /** 2周目。セクション{@code fromSlot..toSlot}から出てセクションをまたぐ辺の移動を、行き先の入る辺の欄へ埋める。 */
        boolean fill(int fromSlot, int toSlot, int list, char[] inMove, boolean atomic) {
            int[] start = this.start;
            if (crossTargets == null || crossMoves == null) {
                return fillByWalking(fromSlot, toSlot, inMove, atomic);
            }
            IntArrayList targetList = crossTargets[list];
            int[] targets = targetList.elements();
            char[] crossing = crossMoves[list].elements();
            for (int k = 0, size = targetList.size(); k < size; k++) {
                int target = targets[k];
                int slot = atomic ? (int) INTS.getAndAdd(start, target + 1, 1) : start[target + 1]++;
                inMove[slot] = crossing[k];
            }
            return true;
        }

        /** 覚えていないときの2周目。辺を全部辿り直して行き先を引く。 */
        boolean fillByWalking(int fromSlot, int toSlot, char[] inMove, boolean atomic) {
            Index index = this.index;
            MoveTable.View moves = this.moves;
            int[] position = this.position;
            int[] start = this.start;
            for (int s = fromSlot; s < toSlot; s++) {
                SectionEdges section = index.sections[s];
                for (int i : section.crossNodes) {
                    int local = position[index.offsets[s] + i];
                    for (int e = section.first(i), end = section.end(i); e < end; e++) {
                        int move = section.move[e];
                        int tx = (local & 15) + moves.dx[move];
                        int ty = (local >> 8 & 15) + moves.dy[move];
                        int tz = (local >> 4 & 15) + moves.dz[move];
                        if (((tx | ty | tz) & ~15) == 0) {
                            continue;
                        }
                        int target = index.resolve(s, tx, ty, tz);
                        if (target >= 0) {
                            int slot = atomic ? (int) INTS.getAndAdd(start, target + 1, 1) : start[target + 1]++;
                            inMove[slot] = (char) move;
                        }
                    }
                }
            }
            return true;
        }

        /**
         * 種から目的地までの残りコストを確定させる。乗車があれば、乗り継ぎが出尽くすまで値を下げては解き直す。
         *
         * @param anchor 0以上なら、このノードが確定した後、その値＋{@code margin}を超えた所で確定を打ち切る
         * @return 確定を打ち切った値（打ち切らなければ無限）。中断されたら{@link Double#NaN}
         */
        double solve(char[] inMove, BitSet settled, Int2ObjectOpenHashMap<Ride> rides, Buffers buffers,
                     WindowRides windowRides, int anchor, double margin, @Nullable Toward toward,
                     Parallel parallel, BooleanSupplier cancelled) {
            double base = Double.POSITIVE_INFINITY;
            double top = Double.NEGATIVE_INFINITY;
            int seeds = 0;
            for (int i = 0; i < distance.length; i++) {
                if (Double.isFinite(distance[i])) {
                    double value = order(i, distance[i], toward);
                    base = Math.min(base, value);
                    top = Math.max(top, value);
                    seeds++;
                }
            }
            if (!Double.isFinite(base)) {
                return Double.POSITIVE_INFINITY;
            }
            // 振った移動の値段はどれもこの幅以上なので、バケットを前から空にするだけで確定順になる。
            // 窓の外のセクションの移動も含む最小値だが、幅が狭いぶんには正しさは変わらない
            double width = moves.minCost;
            BucketQueue queue = buffers.queue((int) ((top - base) / width) + 1, seeds);
            for (int i = 0; i < distance.length; i++) {
                if (Double.isFinite(distance[i])) {
                    queue.push((int) ((order(i, distance[i], toward) - base) / width), i);
                }
            }
            double cutFloor = settle(queue, settled, inMove, base, width, anchor, margin, toward, parallel, cancelled);
            if (!windowRides.usable() || Double.isNaN(cutFloor)) {
                return cutFloor;
            }
            // 乗車は1手で何百ブロックも跳ぶので、窓の辺と同じ表には載せない。確定した値で乗る点の値を下げ、
            // 下がったノードから解き直すのを、乗り継ぎ（乗って歩いてまた乗る）が出尽くすまで繰り返す
            List<Boarding> boardings = boardings(windowRides, index, centerX, centerZ, radius);
            for (int pass = 0; pass < MAX_RIDE_PASSES && !boardings.isEmpty(); pass++) {
                IntArrayList lowered = lowerByRides(boardings, distance, far, rides);
                if (lowered.isEmpty()) {
                    break;
                }
                for (int i = 0; i < lowered.size(); i++) {
                    int node = lowered.getInt(i);
                    settled.clear(node);
                    queue.push(Math.max(0, (int) ((distance[node] - base) / width)), node);
                }
                if (Double.isNaN(settle(queue, settled, inMove, base, width, -1, 0, null, parallel, cancelled))) {
                    return Double.NaN;
                }
            }
            return Double.POSITIVE_INFINITY;
        }

        /** ノードを確定させる順番の値。 */
        private double order(int node, double value, @Nullable Toward toward) {
            return toward == null ? value : value + toward.from(position[node]);
        }

        /**
         * バケットを前から空にして距離を確定させる（Dial法）。
         *
         * <p>大きいバケットは中のノードの緩和を並べる。辺の値段はどれもバケット幅以上なので、あるバケットのノードから
         * 緩和した先は後ろのバケットへ行き、同じバケットの中どうしは互いの値を使わない（丸めで同じバケットへ戻った
         * 改善は、そのバケットをもう一度回して拾う）。距離は小さくなるときだけ書くので、並べても1本で回したときと
         * 同じ最短距離に落ち着く——各経路の値は目的地側から同じ順に足して作られるので、ビットまで一致する。
         *
         * @param anchor 0以上なら、このノードが確定した後、その値＋{@code margin}を超えるバケットで止める
         * @return 止めたバケットの下端（止めなければ無限）。中断されたら{@link Double#NaN}
         */
        double settle(BucketQueue queue, BitSet settled, char[] inMove, double base, double width, int anchor,
                      double margin, @Nullable Toward toward, Parallel parallel, BooleanSupplier cancelled) {
            Frontier frontier = new Frontier();
            int cursor = 0;
            double limit = Double.POSITIVE_INFINITY;
            while (cursor >= 0) {
                if (anchor >= 0 && limit == Double.POSITIVE_INFINITY && settled.get(anchor)) {
                    limit = distance[anchor] + margin;
                }
                // 前のバケットまでで確定した値はどれもこの下端より小さく、残りの真の値はどれもこの下端以上
                double floor = base + cursor * width;
                if (floor > limit) {
                    return floor;
                }
                frontier.drain(queue, cursor, settled, index, position, start);
                if (frontier.size == 0) {
                    cursor = queue.nextNonEmpty(cursor + 1);
                    continue;
                }
                if (cancelled.getAsBoolean()) {
                    return Double.NaN;
                }
                // 小分け1つに収まるバケットは Parallel も1本で回すので、原子的な書き込みと集め直しの手間だけが残る
                if (!concurrent || frontier.size <= NODES_PER_TASK || frontier.edges < PARALLEL_BUCKET_EDGES) {
                    relaxInOrder(frontier, cursor, queue, settled, inMove, base, width, toward);
                } else if (!relaxInParallel(frontier, cursor, queue, settled, inMove, base, width, toward,
                        parallel, cancelled)) {
                    return Double.NaN;
                }
            }
            return Double.POSITIVE_INFINITY;
        }

        /** 1本で回す緩和。小さいバケット、または並べないとき。 */
        private void relaxInOrder(Frontier frontier, int bucket, BucketQueue queue, BitSet settled, char[] inMove,
                                  double base, double width, @Nullable Toward toward) {
            Index index = this.index;
            MoveTable.View moves = this.moves;
            double[] distance = this.distance;
            int[] position = this.position;
            int[] start = this.start;
            int[] nodes = frontier.nodes;
            for (int i = 0, size = frontier.size; i < size; i++) {
                int node = nodes[i];
                double d = distance[node];
                int packed = position[node];
                int slot = packed >>> 12;
                int lx = packed & 15;
                int ly = packed >> 8 & 15;
                int lz = packed >> 4 & 15;
                int local = packed & 4095;
                SectionEdges section = index.sections[slot];
                int offset = index.offsets[slot];
                int own = node - offset;
                int run = 0;
                if (runs != null) {
                    run = runs(node, runs.cap()) ? runs.ahead()[node] + 1 : 0;
                    if (run > runs.cap().blocks()) {
                        continue;
                    }
                }
                for (int k = section.inFirst(own), end = section.inEnd(own); k < end; k++) {
                    int move = section.inMove[k];
                    int p = offset + section.nodeOf(local - moves.local[move]);
                    double candidate = d + moves.cost[move];
                    if (candidate < distance[p]) {
                        distance[p] = candidate;
                        if (runs != null) {
                            runs.ahead()[p] = (short) run;
                        }
                        // 丸めで同じバケットへ戻ってきた改善は、確定を取り消して解き直す
                        settled.clear(p);
                        queue.push(Math.max(bucket, (int) ((order(p, candidate, toward) - base) / width)), p);
                    }
                }
                for (int k = start[node]; k < start[node + 1]; k++) {
                    int move = inMove[k];
                    int p = index.resolve(slot, lx - moves.dx[move], ly - moves.dy[move], lz - moves.dz[move]);
                    double candidate = d + moves.cost[move];
                    if (candidate < distance[p]) {
                        distance[p] = candidate;
                        if (runs != null) {
                            runs.ahead()[p] = (short) run;
                        }
                        settled.clear(p);
                        queue.push(Math.max(bucket, (int) ((order(p, candidate, toward) - base) / width)), p);
                    }
                }
            }
        }

        /**
         * 並べて回す緩和。距離は小さくなるときだけ原子的に書き（{@link #lower}）、下げたノードは小分けごとに集めて、
         * 全部終えてから1本でキューへ戻す。
         *
         * @return 打ち切られたら{@code false}
         */
        private boolean relaxInParallel(Frontier frontier, int bucket, BucketQueue queue, BitSet settled,
                                        char[] inMove, double base, double width, @Nullable Toward toward,
                                        Parallel parallel,
                                        BooleanSupplier cancelled) {
            Index index = this.index;
            MoveTable.View moves = this.moves;
            double[] distance = this.distance;
            int[] position = this.position;
            int[] start = this.start;
            int[] nodes = frontier.nodes;
            ConcurrentLinkedQueue<int[]> improved = new ConcurrentLinkedQueue<>();
            boolean relaxed = parallel.forEach(frontier.size, NODES_PER_TASK, cancelled, (from, to) -> {
                IntArrayList lowered = new IntArrayList();
                for (int i = from; i < to; i++) {
                    int node = nodes[i];
                    double d = (double) DOUBLES.getOpaque(distance, node);
                    int packed = position[node];
                    int slot = packed >>> 12;
                    int lx = packed & 15;
                    int ly = packed >> 8 & 15;
                    int lz = packed >> 4 & 15;
                    int local = packed & 4095;
                    SectionEdges section = index.sections[slot];
                    int offset = index.offsets[slot];
                    int own = node - offset;
                    for (int k = section.inFirst(own), end = section.inEnd(own); k < end; k++) {
                        int move = section.inMove[k];
                        int p = offset + section.nodeOf(local - moves.local[move]);
                        if (lower(distance, p, d + moves.cost[move])) {
                            lowered.add(p);
                        }
                    }
                    for (int k = start[node]; k < start[node + 1]; k++) {
                        int move = inMove[k];
                        int p = index.resolve(slot, lx - moves.dx[move], ly - moves.dy[move], lz - moves.dz[move]);
                        if (lower(distance, p, d + moves.cost[move])) {
                            lowered.add(p);
                        }
                    }
                }
                improved.add(lowered.toIntArray());
                return true;
            });
            if (!relaxed) {
                return false;
            }
            for (int[] lowered : improved) {
                for (int p : lowered) {
                    settled.clear(p);
                    queue.push(Math.max(bucket, (int) ((order(p, distance[p], toward) - base) / width)), p);
                }
            }
            return true;
        }
    }

    /**
     * 橋の長さの上限と、各ノードから目的地へ向かって次に着地するまでに続けて架けるブロック数。
     */
    private record Runs(BridgeCap cap, short[] ahead) {
    }

    /** {@link Assembly#settle}が1つのバケットから取り出した、まだ確定していなかったノード。 */
    private static final class Frontier {
        int[] nodes = new int[1024];
        int size;
        /** 取り出したノードへ入る辺の本数。並べるかどうかの目安。 */
        long edges;

        /** バケット{@code cursor}を空にし、まだ確定していなかったノードを確定させて集める。 */
        void drain(BucketQueue queue, int cursor, BitSet settled, Index index, int[] position, int[] start) {
            size = 0;
            edges = 0;
            for (int node = queue.pop(cursor); node >= 0; node = queue.pop(cursor)) {
                if (settled.get(node)) {
                    continue;
                }
                settled.set(node);
                if (size == nodes.length) {
                    nodes = Arrays.copyOf(nodes, size * 2);
                }
                nodes[size++] = node;
                int slot = position[node] >>> 12;
                int own = node - index.offsets[slot];
                edges += start[node + 1] - start[node] + index.sections[slot].inEnd(own)
                        - index.sections[slot].inFirst(own);
            }
        }
    }

    /** 乗り継ぎを解き直す回数の上限。乗って歩いてまた乗る、の段数。 */
    private static final int MAX_RIDE_PASSES = 4;

    /** 1回の乗車で模擬する長さ（tick）。{@code CartMoves}と同じ。 */
    private static final int MAX_RIDE_TICKS = 2400;

    /** 一直線に走るよりこれ以上遅い乗車は使わない（{@code CartMoves}と同じ）。 */
    private static final double MAX_DETOUR_FACTOR = 2.0;

    /**
     * 乗る点1つ。向き2つぶんの走りを1回ずつ模擬して覚えておく（値を下げる回をまたいで変わらない）。
     *
     * @param cells   向きごとの、通るレール（乗る点の次から）
     * @param ticks   各セルへ着くtick
     * @param targets 各セルで降りたときのノード。窓の外なら{@link #OUTSIDE}、降りられないなら{@link #NOT_A_NODE}
     */
    private record Boarding(int node, double enter, double stow, long[][] cells, int[][] ticks, int[][] targets) {
    }

    /**
     * ノードの値を作った乗車。{@code cells[0..alight]}を走って{@code cells[alight]}で降りる。
     *
     * @param cost 乗る手間・走り・降りる手間の和
     */
    private record Ride(long[] cells, int alight, double cost) {
    }

    private static List<Boarding> boardings(WindowRides windowRides, Index index, int centerX, int centerZ,
                                            int radius) {
        RailNetwork network = windowRides.network();
        List<Boarding> boardings = new ArrayList<>();
        network.forEachIn(centerX - radius, centerZ - radius, centerX + radius, centerZ + radius, (x, y, z, cell) -> {
            boolean parked = windowRides.parked().contains(BlockPos.asLong(x, y, z));
            if (!parked && !windowRides.carrying()) {
                return;
            }
            int node = index.resolveAbsolute(x, y, z);
            if (node < 0) {
                return;
            }
            // 置いてあったトロッコは乗るだけで、降りたらそのまま残して行く
            double enter = parked ? ActionCosts.CART_ENTER_TICKS : ActionCosts.CART_BOARD_TICKS;
            double stow = parked ? 0.0 : ActionCosts.CART_STOW_TICKS;
            long[][] cells = new long[2][];
            int[][] ticks = new int[2][];
            int[][] targets = new int[2][];
            for (int exit = 0; exit < 2; exit++) {
                LongArrayList path = new LongArrayList();
                IntArrayList arrivals = new IntArrayList();
                IntArrayList nodes = new IntArrayList();
                CartRide.ride(network::track, x, y, z, exit, 0.0, true, MAX_RIDE_TICKS,
                        (rx, ry, rz, tick, forcedExit) -> {
                            path.add(BlockPos.asLong(rx, ry, rz));
                            arrivals.add(tick);
                            double total = enter + tick + stow;
                            double dx = rx - x;
                            double dz = rz - z;
                            boolean worth = total <= MAX_DETOUR_FACTOR * Math.sqrt(dx * dx + dz * dz)
                                    * ActionCosts.SPRINT_ONE_BLOCK;
                            nodes.add(worth ? index.resolveAbsolute(rx, ry, rz) : NOT_A_NODE);
                            return true;
                        });
                cells[exit] = path.toLongArray();
                ticks[exit] = arrivals.toIntArray();
                targets[exit] = nodes.toIntArray();
            }
            boardings.add(new Boarding(node, enter, stow, cells, ticks, targets));
        });
        return boardings;
    }

    /** 乗ると安くなる乗る点の値を下げる。下げたノードを返す。 */
    private static IntArrayList lowerByRides(List<Boarding> boardings, double[] distance, FarField far,
                                             Int2ObjectOpenHashMap<Ride> rides) {
        IntArrayList lowered = new IntArrayList();
        for (Boarding boarding : boardings) {
            double best = distance[boarding.node()];
            int bestExit = -1;
            int bestIndex = -1;
            for (int exit = 0; exit < 2; exit++) {
                int[] targets = boarding.targets()[exit];
                for (int k = 0; k < targets.length; k++) {
                    double after = valueAfterAlighting(targets[k], boarding.cells()[exit][k], distance, far);
                    double candidate = rideCost(boarding, exit, k) + after;
                    if (candidate < best) {
                        best = candidate;
                        bestExit = exit;
                        bestIndex = k;
                    }
                }
            }
            if (bestExit >= 0) {
                distance[boarding.node()] = best;
                rides.put(boarding.node(), new Ride(boarding.cells()[bestExit], bestIndex,
                        rideCost(boarding, bestExit, bestIndex)));
                lowered.add(boarding.node());
            }
        }
        return lowered;
    }

    private boolean explains(Ride ride, double value) {
        long cell = ride.cells()[ride.alight()];
        double after = valueAfterAlighting(
                index.resolveAbsolute(BlockPos.getX(cell), BlockPos.getY(cell), BlockPos.getZ(cell)), cell, distance, far);
        return Math.abs(ride.cost() + after - value) <= 1e-6 * Math.max(1.0, value);
    }

    /**
     * 乗る手間・走り・降りる手間の和。窓の外へ出たところでは降りる手間を数えない——線路はその先へ続いていて
     * そこで降りるとは限らず、外の推定（層1の乗車）がもう一度乗り降りを数える。
     */
    private static double rideCost(Boarding boarding, int exit, int k) {
        double stow = boarding.targets()[exit][k] == OUTSIDE ? 0.0 : boarding.stow();
        return boarding.enter() + boarding.ticks()[exit][k] + stow;
    }

    /** {@code cell}で降りた後の値。窓の外なら外の推定、降りられないなら無限大。 */
    private static double valueAfterAlighting(int target, long cell, double[] distance, FarField far) {
        if (target >= 0) {
            return distance[target];
        }
        if (target == OUTSIDE) {
            return far.at(BlockPos.getX(cell), BlockPos.getY(cell), BlockPos.getZ(cell));
        }
        return Double.POSITIVE_INFINITY;
    }

    /** {@code distance[p]}を{@code candidate}へ下げる。下げられたら{@code true}。 */
    private static boolean lower(double[] distance, int p, double candidate) {
        double current = (double) DOUBLES.getOpaque(distance, p);
        while (candidate < current) {
            if (DOUBLES.compareAndSet(distance, p, current, candidate)) {
                return true;
            }
            current = (double) DOUBLES.getOpaque(distance, p);
        }
        return false;
    }

    /**
     * 窓の中にある目的地へ、殻のどこかから入れるか。入れなければ窓全体の値が縁の外の推定だけから来るので、
     * このガイドで探してはいけない。目的地が窓の外なら常に{@code true}。
     */
    public boolean reachesGoal() {
        return !goalCut;
    }

    /**
     * 値を持つノードが1つでもあるか。目的地が窓の外のとき、値は窓の縁の床からしか入らない（{@link #EDGE_SEED_BAND}）ので、
     * 縁のチャンクがまだ届いていないと窓のどこにも値が無く、探索は手がかり無しで予算を使い切る。
     */
    public boolean seeded() {
        return seeded;
    }

    /**
     * ({@code x},{@code y},{@code z})が、目的地へ繋がる殻の中にあるか。
     *
     * <p>殻（{@link SectionShell}）は自然に立てる点の周りの体積しか持たないので、閉じた洞窟の中や、16ブロックを超える奈落で
     * 隔てられた島からは繋がらない。そこでは近くのノードがどれも値を持たず、値は外の推定か幾何下限へ落ちる。
     *
     * <p><b>近くにノードが1つも無い点は繋がっているものとして扱う。</b>奈落の上に架けた橋の先など、置いたブロックの上は
     * 殻の外にあるのが普通で、そこでは近くの値を延ばす（{@link #estimate}）。
     */
    public boolean connects(int x, int y, int z) {
        boolean nodeNearby = false;
        for (int dx = -NEAREST_REACH; dx <= NEAREST_REACH; dx++) {
            for (int dy = -NEAREST_REACH; dy <= NEAREST_REACH; dy++) {
                for (int dz = -NEAREST_REACH; dz <= NEAREST_REACH; dz++) {
                    int near = index.resolveAbsolute(x + dx, y + dy, z + dz);
                    if (near >= 0) {
                        if (Double.isFinite(distance[near])) {
                            return true;
                        }
                        nodeNearby = true;
                    }
                }
            }
        }
        return !nodeNearby;
    }

    /**
     * ガイドの値がどこから来たか。{@code exit}は値の出どころ——目的地そのもの、または窓の外の推定を読んだ点。
     *
     * @param inside {@code from}から{@code exit}の手前まで、窓の中を辿った値段
     * @param outside {@code exit}で読んだ窓の外の推定（目的地なら0）
     */
    public record Descent(BlockPos exit, double inside, double outside, boolean reachedGoal) {
    }

    /**
     * {@code (x, y, z)}から、ガイドの値を作った辺を下って値の出どころを探す。ノードでない・値が無いなら{@code null}。
     *
     * <p>経路の向きがガイドのどの推定に引かれて決まったかを実機のログで見るためのもの。値は辺の値段の和で確定しているので、
     * 各ノードで「値段＋行き先の値」が自分の値に一致する辺を辿れば出どころに着く。
     */
    public @Nullable Descent descend(int x, int y, int z) {
        return descend(x, y, z, null);
    }

    /** 下る途中で踏む点。 */
    @FunctionalInterface
    public interface Trail {
        void visit(int x, int y, int z);
    }

    /** {@link #descend(int, int, int)}と同じ。踏んだ点を始点から順に{@code trail}へ渡す（窓の外の出口は渡さない）。 */
    public @Nullable Descent descend(int x, int y, int z, @Nullable Trail trail) {
        int id = index.resolveAbsolute(x, y, z);
        // 打ち切った値は下限なので、それを作った辺が無い。平らに並んだ所を行き来しうる
        if (id < 0 || !isExact(id)) {
            return null;
        }
        double inside = 0;
        for (int guard = 0; guard < distance.length; guard++) {
            if (trail != null) {
                trail.visit(x, y, z);
            }
            if (x == goal.getX() && y == goal.getY() && z == goal.getZ()) {
                return new Descent(goal, inside, 0, true);
            }
            int slot = index.slotOf.get(NavGraph.key(x >> 4, y >> 4, z >> 4));
            int lx = x & 15;
            int ly = y & 15;
            int lz = z & 15;
            SectionEdges section = index.sections[slot];
            int node = section.nodeOf(lx | lz << 4 | ly << 8);
            int here = index.offsets[slot] + node;
            Ride ride = rides.get(here);
            // 乗車を記録した後の回で、歩いた方が安くなっていることがある。値を作ったのが乗車のときだけ辿る
            if (ride != null && explains(ride, distance[here])) {
                if (trail != null) {
                    visitRide(trail, ride);
                }
                long cell = ride.cells()[ride.alight()];
                inside += ride.cost();
                int target = index.resolveAbsolute(BlockPos.getX(cell), BlockPos.getY(cell), BlockPos.getZ(cell));
                if (target < 0) {
                    BlockPos exit = BlockPos.of(cell);
                    return new Descent(exit, inside, far.at(exit.getX(), exit.getY(), exit.getZ()), false);
                }
                x = BlockPos.getX(cell);
                y = BlockPos.getY(cell);
                z = BlockPos.getZ(cell);
                continue;
            }
            double best = Double.POSITIVE_INFINITY;
            int bestMove = -1;
            int bestTarget = OUTSIDE;
            if (inSeedBand(x, z, centerX, centerZ, radius)) {
                best = far.at(x, y, z);
            }
            for (int e = section.first(node), end = section.end(node); e < end; e++) {
                int m = section.move[e];
                int tx = x + moves.dx[m];
                int ty = y + moves.dy[m];
                int tz = z + moves.dz[m];
                int target = index.resolve(slot, lx + moves.dx[m], ly + moves.dy[m], lz + moves.dz[m]);
                double candidate = stepValue(m, target, tx, ty, tz);
                // 橋の長さで断った辺は、自分の値より安く見える
                if (candidate < best && (!withinCap || candidate > distance[here] - 1e-6)) {
                    best = candidate;
                    bestMove = m;
                    bestTarget = target;
                }
            }
            if (bestMove < 0) {
                return new Descent(new BlockPos(x, y, z), inside, best, false);
            }
            int tx = x + moves.dx[bestMove];
            int ty = y + moves.dy[bestMove];
            int tz = z + moves.dz[bestMove];
            if (tx == goal.getX() && ty == goal.getY() && tz == goal.getZ()) {
                return new Descent(goal, inside + moves.cost[bestMove], 0, true);
            }
            inside += moves.cost[bestMove];
            if (bestTarget < 0) {
                return new Descent(new BlockPos(tx, ty, tz), inside, best - moves.cost[bestMove], false);
            }
            x = tx;
            y = ty;
            z = tz;
        }
        throw new IllegalStateException("Could not descend the guide to the end: " + x + ", " + y + ", " + z);
    }

    /** 乗車で通るレールを、乗った点の次から降りる点の手前まで順に{@code trail}へ渡す。 */
    private static void visitRide(Trail trail, Ride ride) {
        long[] cells = ride.cells();
        for (int k = 0; k < ride.alight(); k++) {
            trail.visit(BlockPos.getX(cells[k]), BlockPos.getY(cells[k]), BlockPos.getZ(cells[k]));
        }
    }

    /**
     * 移動{@code m}で({@code tx},{@code ty},{@code tz})へ出たときの、そこから目的地までの値（移動の値段を含む）。
     * 行き先がノードでない（殻の外）なら{@code NaN}——どの値とも比べて小さくならないので、選ばれない。
     */
    private double stepValue(int m, int target, int tx, int ty, int tz) {
        if (tx == goal.getX() && ty == goal.getY() && tz == goal.getZ()) {
            return moves.cost[m];
        }
        if (target >= 0) {
            return moves.cost[m] + distance[target];
        }
        if (target == OUTSIDE) {
            return moves.cost[m] + far.at(tx, ty, tz);
        }
        return Double.NaN;
    }

    /** 窓の縁から{@link #EDGE_SEED_BAND}の帯の中か。ここの点には外の値を直接置く。 */
    private static boolean inSeedBand(int x, int z, int centerX, int centerZ, int radius) {
        return Math.abs(x - centerX) > radius - EDGE_SEED_BAND || Math.abs(z - centerZ) > radius - EDGE_SEED_BAND;
    }

    /** 角が{@code (baseX, baseZ)}のセクションの列に{@link #inSeedBand}のものがあるか。 */
    private static boolean touchesSeedBand(int baseX, int baseZ, int centerX, int centerZ, int radius) {
        int far = radius - EDGE_SEED_BAND;
        int last = SectionMoves.SIZE - 1;
        return Math.max(Math.abs(baseX - centerX), Math.abs(baseX + last - centerX)) > far
                || Math.max(Math.abs(baseZ - centerZ), Math.abs(baseZ + last - centerZ)) > far;
    }

    /**
     * {@code (x, y, z)}からガイドを下った道筋の水平の外接箱を{@code pad}広げたもの（{@code {minX, minZ, maxX, maxZ}}）。
     * 下れない、または道筋が目的地に届かず幾何下限の推定へ出るなら{@code null}。
     *
     * <p>探索の箱を始点と目標の外接箱だけで切ると、ガイドが正確でも最適な回り込みが箱の外に落ちる（実測: ネザーで箱の壁に沿って
     * 14ブロックの橋を架け1.246倍）。幾何下限が指す縁は地形を見ていないので、そこへ向かう道筋では箱を広げない
     * （エンドの外側の島で11113→15613tick）。
     */
    public int @Nullable [] descentBox(int x, int y, int z, int pad) {
        int[] box = {x, z, x, z};
        Descent descent = descend(x, y, z, (px, py, pz) -> {
            box[0] = Math.min(box[0], px);
            box[1] = Math.min(box[1], pz);
            box[2] = Math.max(box[2], px);
            box[3] = Math.max(box[3], pz);
        });
        if (descent == null || !descent.reachedGoal() && far.onlyWhenGoalOutside()) {
            return null;
        }
        return new int[] {box[0] - pad, box[1] - pad, box[2] + pad, box[3] + pad};
    }

    /**
     * この点の値が、窓の中を実際に辿った結果から来ているか。<b>2点の値を引き算するなら、どちらもこれを満たすこと</b>
     * ——縁の近くと窓の外の値は{@link FarField}の推定で、尺度が窓の中と揃っていない（ネザーの3D粗層は
     * {@code NavGraphGuide.VOXEL_FAR_SCALE}倍して置いてある）。差を取ると推定のずれがそのまま結論になる。
     */
    public boolean measuredInWindow(int x, int z) {
        int limit = radius - EDGE_MARGIN_BLOCKS;
        return Math.abs(x - centerX) <= limit && Math.abs(z - centerZ) <= limit;
    }

    /** {@link #forEachLatticeValue}が渡す、値を持つノード。 */
    @FunctionalInterface
    public interface NodeValue {
        void visit(int x, int y, int z, double value);
    }

    /** 確定した値を持つノードのうち、xとzが{@code step}の倍数のものを渡す。打ち切った先の下限は渡さない。 */
    public void forEachLatticeValue(int step, NodeValue visitor) {
        int[] local = new int[SectionMoves.SIZE * SectionMoves.SIZE * SectionMoves.SIZE];
        for (int s = 0; s < index.sections.length; s++) {
            SectionEdges section = index.sections[s];
            long key = index.keys[s];
            int baseX = BlockPos.getX(key) * SectionMoves.SIZE;
            int baseY = BlockPos.getY(key) * SectionMoves.SIZE;
            int baseZ = BlockPos.getZ(key) * SectionMoves.SIZE;
            section.positions(local, 0);
            for (int i = 0; i < section.nodes; i++) {
                int x = baseX + (local[i] & 15);
                int z = baseZ + (local[i] >> 4 & 15);
                if (Math.floorMod(x, step) != 0 || Math.floorMod(z, step) != 0) {
                    continue;
                }
                int id = index.offsets[s] + i;
                if (isExact(id)) {
                    visitor.visit(x, baseY + (local[i] >> 8 & 15), z, distance[id]);
                }
            }
        }
    }

    /** グラフのノードから直接引ける値。ノードでないか、目的地へ繋がらないか、確定を打ち切った先なら{@link Double#NaN}。 */
    public double exact(int x, int y, int z) {
        int id = index.resolveAbsolute(x, y, z);
        return id >= 0 && isExact(id) ? distance[id] : Double.NaN;
    }

    private boolean isExact(int id) {
        return settled == null ? Double.isFinite(distance[id]) : settled.get(id);
    }

    @Override
    public double estimate(int x, int y, int z) {
        int id = index.resolveAbsolute(x, y, z);
        if (id >= 0 && Double.isFinite(distance[id])) {
            return distance[id];
        }
        if (id == OUTSIDE) {
            return outside(x, y, z);
        }
        double nearest = nearest(x, y, z);
        return Double.isFinite(nearest) ? nearest : outside(x, y, z);
    }

    /**
     * 組んだセクションの中で値を持たない点（殻の外、または目的地へ繋がらないノード）で、近くにも値が無ければ{@link Double#NaN}。
     *
     * <p>そこで{@link #outside}（窓の外の推定や幾何下限）を探索の値にすると、隣の島の上のノードより数千tick安く見える穴になる。
     * 外してしまうとグラフが持たない橋（目的地へ向かないL字の橋など）を探索が架けられなくなるので、値は探索側で親から引き継ぐ。
     */
    @Override
    public double searchEstimate(int x, int y, int z) {
        int id = index.resolveAbsolute(x, y, z);
        if (id >= 0 && Double.isFinite(distance[id])) {
            return distance[id];
        }
        if (id == OUTSIDE) {
            return outside(x, y, z);
        }
        double nearest = nearest(x, y, z);
        return Double.isFinite(nearest) ? nearest : Double.NaN;
    }

    /** {@link #NEAREST_REACH}以内のノードの値から延ばした値。無ければ{@link Double#POSITIVE_INFINITY}。 */
    private double nearest(int x, int y, int z) {
        double nearest = Double.POSITIVE_INFINITY;
        // 1点ごとにセクションを引くと、奈落の上を広く探す探索の時間の6割がここになる。見る範囲に掛かる8つまでを1回ずつ引く
        for (int sx = x - NEAREST_REACH >> 4; sx <= x + NEAREST_REACH >> 4; sx++) {
            for (int sy = y - NEAREST_REACH >> 4; sy <= y + NEAREST_REACH >> 4; sy++) {
                for (int sz = z - NEAREST_REACH >> 4; sz <= z + NEAREST_REACH >> 4; sz++) {
                    int slot = index.slotOf.get(NavGraph.key(sx, sy, sz));
                    if (slot >= 0 && index.sections[slot].nodes > 0) {
                        nearest = Math.min(nearest, nearestIn(slot, sx << 4, sy << 4, sz << 4, x, y, z));
                    }
                }
            }
        }
        return nearest;
    }

    /** {@link #nearest}のうち、原点が({@code originX},{@code originY},{@code originZ})のセクションの中のノードの分。 */
    private double nearestIn(int slot, int originX, int originY, int originZ, int x, int y, int z) {
        SectionEdges section = index.sections[slot];
        double nearest = Double.POSITIVE_INFINITY;
        for (int nx = Math.max(originX, x - NEAREST_REACH); nx <= Math.min(originX + 15, x + NEAREST_REACH); nx++) {
            for (int ny = Math.max(originY, y - NEAREST_REACH); ny <= Math.min(originY + 15, y + NEAREST_REACH); ny++) {
                for (int nz = Math.max(originZ, z - NEAREST_REACH); nz <= Math.min(originZ + 15, z + NEAREST_REACH); nz++) {
                    int node = section.nodeOf(SectionEdges.local(nx, ny, nz));
                    if (node >= 0 && Double.isFinite(distance[index.offsets[slot] + node])) {
                        nearest = Math.min(nearest,
                                distance[index.offsets[slot] + node] + Heuristic.estimate(x, y, z, nx, ny, nz));
                    }
                }
            }
        }
        return nearest;
    }

    /** グラフから値を引けない点。外の値があればそれ、無ければ目的地までの幾何下限。 */
    private double outside(int x, int y, int z) {
        double value = far.at(x, y, z);
        return Double.isFinite(value) ? value : Heuristic.estimate(x, y, z, goal.getX(), goal.getY(), goal.getZ());
    }
}
