package net.prason.xaeronav.pathfinding.navgraph;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.astar.SectionMoves;
import net.prason.xaeronav.pathfinding.cost.ActionCosts;
import net.prason.xaeronav.pathfinding.world.CellSource;
import net.prason.xaeronav.util.MonotonicTime;
import net.prason.xaeronav.util.PackedXZ;

/**
 * 1つの目的地に対する航法グラフ。読み込み済みの範囲をセクション（16³）ごとに、探索と同じ移動生成で組んで覚える。
 *
 * <p><b>目的地の列ごとに作り直すこと。</b>奈落の上の橋は目的地へ近づく向きにしか張られないので
 * （{@code BuildMoves#addBridge}）、辺そのものが目的地の列(x, z)に依存する。高さは辺に効かない（{@link #retarget}）。
 *
 * <p>セクションの構築（{@link #build}）はワーカースレッドから並行に呼んでよい。ただし{@link CellSource}は
 * 呼び出しごとに、そのスレッドが占有するものを渡すこと。
 */
public final class NavGraph {

    private BlockPos goal;
    private final int minSectionY;
    private final int maxSectionY;
    private final NaturalColumns naturals;
    private final MoveTable moves = new MoveTable();
    private final ConcurrentHashMap<Long, SectionEdges> sections = new ConcurrentHashMap<>();

    /**
     * 読み込み範囲の縁で、周りが欠けたまま組んだセクションと、組んだときに読めていた列の数。
     * 今の読み込み範囲の方が多く読めるなら組み直す。
     *
     * <p><b>縁を組まずに空けておいてはいけない。</b>空けた帯ではガイドが外の値（無ければ幾何下限）へ落ち、
     * 内側の正確な値より低くなって探索と部分経路の終点選びを吸い寄せる（実測: エンド1.009→1.068倍）。
     *
     * <p><b>読める列が増えたら、少しでも組み直す。</b>古い辺のまま残すと、縁の帯を通る細い通路がそこで切れ、窓が8ブロック動いただけで
     * ガイドの値が跳ねる（実測: 同じ窓をまっさらに組むと3747のところが5806）。跳ねたガイドで継ぎ足した区間は、後の正しいガイドでは
     * 引き直されない（ネザー長距離で2.660→1.095倍）。読める列が4分の1増えるまで待つと、組み直しの98回中16回で値が食い違う。
     */
    private final ConcurrentHashMap<Long, Integer> provisional = new ConcurrentHashMap<>();

    /**
     * 辺が目的地の向きに依存するセクション。深い縦穴（{@code ColumnScans#SCAN_DEPTH}超）の上の橋も奈落と同じく目的地の側へしか
     * 張られないので、奈落の無い次元にもわずかにある。捨てたセクションの鍵が残っていてもよい。
     */
    private final Set<Long> goalDirected = ConcurrentHashMap.newKeySet();

    /** セクションの外を読む幅（ブロック）。殻の水平幅と、移動が隣のセルを読む数ブロック。 */
    static final int READ_MARGIN = SectionShell.HORIZONTAL + 4;

    /** @param minY グラフに入れる最小の高さ（世界の底）。{@code maxY}まで含む */
    public NavGraph(BlockPos goal, int minY, int maxY) {
        this.goal = goal.immutable();
        this.minSectionY = Math.floorDiv(minY, SectionMoves.SIZE);
        this.maxSectionY = Math.floorDiv(maxY, SectionMoves.SIZE);
        this.lowSectionY = minSectionY;
        this.naturals = new NaturalColumns(minY, maxY);
    }

    public BlockPos goal() {
        return goal;
    }

    /**
     * プレイヤーと目的地の低い方から、この深さより下はグラフに入れない（{@link #floorBelow}）。
     * 地上を行く経路が下る谷・峡谷・水底はこの幅に収まる（実機の海沿い・地上の広域で、切らないときと経路の値段が全ルート一致）。
     */
    public static final int FLOOR_DEPTH_BLOCKS = 24;

    /** グラフに入れる最も低いセクション。{@link #floorBelow}で上げ下げする。 */
    private volatile int lowSectionY;

    /**
     * プレイヤーの高さ{@code playerY}と目的地の低い方から{@link #FLOOR_DEPTH_BLOCKS}より下のセクションを組まない。
     *
     * <p>現世は地下に洞窟が何層も続き、窓224のノードの約4分の3が地表より下の洞窟とその周りの掘れる岩になる（実機の海沿いで
     * ノード1480万・グラフ約900MB、ガイド1回4〜5秒）。地上の2点を結ぶ経路がはるか下の洞窟を通ることはまず無い。
     * プレイヤーが洞窟に降りれば、下端もそこまで下がる。
     */
    public void floorBelow(int playerY) {
        int low = Math.max(minSectionY,
                Math.floorDiv(Math.min(playerY, goal.getY()) - FLOOR_DEPTH_BLOCKS, SectionMoves.SIZE));
        if (low == lowSectionY) {
            return;
        }
        lowSectionY = low;
        sections.keySet().removeIf(key -> BlockPos.getY(key) < low);
        provisional.keySet().removeIf(key -> BlockPos.getY(key) < low);
    }

    int lowSectionY() {
        return lowSectionY;
    }

    /** 殻が目的地の列に依存するか（奈落に、目的地へ近づく橋だけを見込んだ）。依存しなければ、別の目的地へ引き継げる（{@link #retarget}）。 */
    public boolean dependsOnGoal() {
        return naturals.towardGoal();
    }

    /**
     * 目的地を差し替える。組んだセクションは使い回す（列が変わったら{@link #goalDirected}だけ捨てる）。
     * 列まで変えてよいのは{@link #dependsOnGoal}が偽のときだけ。
     * {@link #build}・{@link #refresh}と並行に呼ばないこと。
     */
    public void retarget(BlockPos goal) {
        if (goal.getX() != this.goal.getX() || goal.getZ() != this.goal.getZ()) {
            if (dependsOnGoal()) {
                throw new IllegalArgumentException("Goal column differs: " + this.goal.toShortString() + " → "
                        + goal.toShortString());
            }
            for (Long key : goalDirected) {
                sections.remove(key);
                provisional.remove(key);
            }
            goalDirected.clear();
        }
        this.goal = goal.immutable();
    }

    static long key(int sectionX, int sectionY, int sectionZ) {
        return BlockPos.asLong(sectionX, sectionY, sectionZ);
    }

    /**
     * 窓（中心から水平{@code radius}の正方形）に掛かるセクションのうち、組む必要があるものの鍵。
     * まだ組んでいないものと、周りが欠けたまま組んだが今の方が多く読める（{@link #readableColumns}）もの。
     */
    public long[] missingSections(int centerX, int centerZ, int radius, LoadedArea loaded) {
        LongArrayList missing = new LongArrayList();
        forEachWindowSection(centerX, centerZ, radius, (sx, sy, sz) -> {
            long key = key(sx, sy, sz);
            if (!sections.containsKey(key)) {
                missing.add(key);
                return;
            }
            Integer readable = provisional.get(key);
            if (readable == null) {
                return;
            }
            if (readableColumns(sx, sz, loaded) > readable) {
                missing.add(key);
            }
        });
        return missing.toLongArray();
    }

    /** セクションの列とその外を読む幅のうち、読める列の数。全部読めれば{@link #FULLY_READABLE}。 */
    static int readableColumns(int sectionX, int sectionZ, LoadedArea loaded) {
        return loaded.columns(sectionX * SectionMoves.SIZE - READ_MARGIN,
                (sectionX + 1) * SectionMoves.SIZE - 1 + READ_MARGIN, sectionZ * SectionMoves.SIZE - READ_MARGIN,
                (sectionZ + 1) * SectionMoves.SIZE - 1 + READ_MARGIN);
    }

    static final int FULLY_READABLE = (SectionMoves.SIZE + 2 * READ_MARGIN) * (SectionMoves.SIZE + 2 * READ_MARGIN);

    /**
     * {@code keys[from..to)}のセクションを組む。{@code cells}はこの呼び出しのスレッドが占有するビュー。
     * 周り{@link #READ_MARGIN}の列が全部は読めないセクションは、周りが欠けた仮のものとして覚える。
     *
     * @return 打ち切られたら{@code false}（組み終えたセクションは覚えている）
     */
    public boolean build(CellSource cells, long[] keys, int from, int to, LoadedArea loaded,
                         BooleanSupplier cancelled) {
        SectionShell shell = null;
        SectionMoves.Reads reads = null;
        int shellX = Integer.MIN_VALUE;
        int shellZ = Integer.MIN_VALUE;
        for (int i = from; i < to; i++) {
            if (cancelled.getAsBoolean()) {
                return false;
            }
            long key = keys[i];
            int sx = BlockPos.getX(key);
            int sy = BlockPos.getY(key);
            int sz = BlockPos.getZ(key);
            // 殻は列（sx, sz）ごとに同じ。鍵は列ごとに並んでいることが多いので直前のものを使い回す
            if (shell == null || sx != shellX || sz != shellZ) {
                shell = SectionShell.of(naturals, cells, sx, sz, goal.getX(), goal.getZ());
                // 同じ列のセクションは殻の周りの同じセルと列を読み直す。列ごとに作り直すので、覚える量は列1本ぶん
                reads = SectionMoves.reads(cells);
                shellX = sx;
                shellZ = sz;
            }
            SectionEdges edges = SectionEdges.build(reads, shell, moves, sx, sy, sz, goal.getX(), goal.getZ(), cancelled);
            if (edges == null) {
                return false;
            }
            sections.put(key, edges);
            if (reads.goalDirected()) {
                goalDirected.add(key);
            }
            int readable = readableColumns(sx, sz, loaded);
            if (readable >= FULLY_READABLE) {
                provisional.remove(key);
            } else {
                provisional.put(key, readable);
            }
        }
        return true;
    }

    /**
     * チャンクの中身が変わった。そのチャンクと周りのチャンクの列のセクションを捨てる——殻は水平
     * {@link SectionShell#HORIZONTAL}ブロック先の立てる点で決まり、移動もセクションの外を読むので、
     * 変わったチャンクだけを捨てても隣の辺が古いまま残る。
     */
    public void invalidateChunk(int chunkX, int chunkZ) {
        naturals.invalidateChunk(chunkX, chunkZ);
        for (int sx = chunkX - 1; sx <= chunkX + 1; sx++) {
            for (int sz = chunkZ - 1; sz <= chunkZ + 1; sz++) {
                for (int sy = minSectionY; sy <= maxSectionY; sy++) {
                    sections.remove(key(sx, sy, sz));
                    provisional.remove(key(sx, sy, sz));
                }
            }
        }
    }

    /** チャンクを読み直し、変わっていたときだけ{@link #invalidateChunk}する。変わっていないチャンクの周りを組み直さないため。 */
    public void invalidateIfChanged(CellSource cells, int chunkX, int chunkZ) {
        if (naturals.reread(cells, chunkX, chunkZ)) {
            invalidateChunk(chunkX, chunkZ);
        }
    }

    /** 中心から水平{@code radius}より遠いセクションを捨てる。 */
    public void retainWithin(int centerX, int centerZ, int radius) {
        int minX = Math.floorDiv(centerX - radius, SectionMoves.SIZE);
        int maxX = Math.floorDiv(centerX + radius, SectionMoves.SIZE);
        int minZ = Math.floorDiv(centerZ - radius, SectionMoves.SIZE);
        int maxZ = Math.floorDiv(centerZ + radius, SectionMoves.SIZE);
        provisional.keySet().removeIf(key -> {
            int sx = BlockPos.getX(key);
            int sz = BlockPos.getZ(key);
            return sx < minX || sx > maxX || sz < minZ || sz > maxZ;
        });
        sections.keySet().removeIf(key -> {
            int sx = BlockPos.getX(key);
            int sz = BlockPos.getZ(key);
            return sx < minX || sx > maxX || sz < minZ || sz > maxZ;
        });
    }

    /** 覚えているセクションと、ガイドの組み立て用の配列のおおよそのバイト数。 */
    public long bytes() {
        long total;
        synchronized (this) {
            total = fieldBuffers.bytes();
        }
        for (SectionEdges edges : sections.values()) {
            total += edges == SectionEdges.EMPTY ? 16 : edges.bytes();
        }
        return total;
    }

    /** 覚えている辺の総数。 */
    public long edgeCount() {
        long total = 0;
        for (SectionEdges edges : sections.values()) {
            total += edges.size();
        }
        return total;
    }

    /** 窓の外の推定の出どころ。組んでいる間に、読み終えた地図のものへ差し替わることがある。 */
    @FunctionalInterface
    public interface OutsideSource {

        /** ガイドを作るのに使う推定。まもなく差し替わるなら待ってよい。変わっていなければ同じものを返すこと。 */
        FarField get();

        /** 組むセクションを選ぶのに使う、待たずに今ある推定。 */
        default FarField now() {
            return get();
        }

        /** 最後に渡した推定が差し替わったか。ワーカースレッドから並行に呼ばれる。 */
        default boolean replaced() {
            return false;
        }

        /** {@link #refreshAhead}が飛ばすまでの余裕。推定が粗いほど広く取る。 */
        default double slackTicks() {
            return AHEAD_SLACK_TICKS;
        }
    }

    /** {@link #refresh}の結果と、実機のログに出す内訳。 */
    public record Refreshed(WindowField field, int sectionsBuilt, long buildMillis) {
    }

    /**
     * 窓（中心{@code x, z}・半径{@code window}）の中で、目的地の側の縁に寄せた半径{@code radius}の正方形の中心。
     * 斜めの目的地では角へ寄せる（チェビシェフ距離で正規化する）ので、目的地の側の縁は窓と同じ所まで届く。
     */
    public static int[] aheadCenter(int x, int z, int goalX, int goalZ, int window, int radius) {
        int dx = goalX - x;
        int dz = goalZ - z;
        int far = Math.max(Math.abs(dx), Math.abs(dz));
        if (far == 0) {
            return new int[] {x, z};
        }
        double shift = Math.min(window - radius, far) / (double) far;
        return new int[] {x + (int) Math.round(dx * shift), z + (int) Math.round(dz * shift)};
    }

    /**
     * {@link #refreshAhead}で、プレイヤーの推定の残りよりこれ（tick）を超えて高くつく所のセクションを飛ばす。
     *
     * <p>500では歩き通しの模型（全8地形32本）が絞らない先出しとすべて同じ経路になった。200では溶岩の海で描き変わりが
     * 3→6回に増え、900では組むセクションが増えて5コアで1秒を切らない。
     */
    public static final double AHEAD_SLACK_TICKS = 500.0;

    /**
     * 先に出すガイドで、プレイヤーを通る道よりどれだけ（tick）高くつく道まで値を確定させるか。プレイヤーへ向かう順に確定させる
     * ので（{@link WindowField.Toward}）、窓全体の{@link WindowField#SETTLE_MARGIN_TICKS}より狭くてよい。
     */
    private static final double AHEAD_MARGIN_TICKS = 50.0;

    /** 推定が粗くて当てにならないので、プレイヤーと目的地からこの距離（ブロック）の中のセクションは必ず組む。 */
    private static final double AHEAD_KEEP_BLOCKS = 48.0;

    /**
     * {@code keys}のうち、そこを通っても「プレイヤーからの直線を疾走＋目的地までの推定」がプレイヤーの推定の残り＋
     * {@code slack}に収まるもの。残りは{@code skipped}へ入れる。プレイヤーの所の推定が無ければ絞らない。
     */
    private long[] worthwhile(long[] keys, FarField far, double slack, BlockPos player, LongSet skipped) {
        double left = Double.POSITIVE_INFINITY;
        for (int dy = -4; dy <= 4; dy += 4) {
            left = Math.min(left, far.at(player.getX(), player.getY() + dy, player.getZ()));
        }
        if (!Double.isFinite(left)) {
            return alongTheWay(new LongArrayList(keys), player, goal);
        }
        double limit = left + slack;
        LongArrayList kept = new LongArrayList();
        for (long key : keys) {
            int x = BlockPos.getX(key) * SectionMoves.SIZE;
            int y = BlockPos.getY(key) * SectionMoves.SIZE;
            int z = BlockPos.getZ(key) * SectionMoves.SIZE;
            if (near(x, z, player) || near(x, z, goal) || cheapestThrough(x, y, z, far, player) <= limit) {
                kept.add(key);
            } else {
                skipped.add(key);
            }
        }
        return alongTheWay(kept, player, goal);
    }

    /**
     * プレイヤーと目的地を結ぶ線に近い列から並べる。推定が粗いうちは絞れずに組み始めるので、差し替わって選び直すまでに
     * 組んだ分がなるべく無駄にならない。
     */
    private static long[] alongTheWay(LongArrayList keys, BlockPos player, BlockPos goal) {
        // 安定な並べ替えなので、同じ列のセクションは並んだまま（殻は列ごとに使い回す）
        keys.sort((a, b) -> Double.compare(detour(a, player, goal), detour(b, player, goal)));
        return keys.toLongArray();
    }

    private static double detour(long key, BlockPos player, BlockPos goal) {
        int x = BlockPos.getX(key) * SectionMoves.SIZE + SectionMoves.SIZE / 2;
        int z = BlockPos.getZ(key) * SectionMoves.SIZE + SectionMoves.SIZE / 2;
        return Math.hypot(x - player.getX(), z - player.getZ()) + Math.hypot(x - goal.getX(), z - goal.getZ());
    }

    /** 角が{@code (x, z)}のセクションの中心が{@code at}の近くか。 */
    private static boolean near(int x, int z, BlockPos at) {
        int half = SectionMoves.SIZE / 2;
        return Math.hypot(x + half - at.getX(), z + half - at.getZ()) <= AHEAD_KEEP_BLOCKS;
    }

    /** セクションの8つの代表点で見た、{@code player}からそこを通って目的地へ行く値段の見積もりの最小。 */
    private static double cheapestThrough(int x, int y, int z, FarField far, BlockPos player) {
        double best = Double.POSITIVE_INFINITY;
        for (int corner = 0; corner < 8; corner++) {
            int px = x + 4 + (corner & 1) * 8;
            int py = y + 4 + (corner >> 1 & 1) * 8;
            int pz = z + 4 + (corner >> 2) * 8;
            double direct = Math.hypot(px - player.getX(), pz - player.getZ()) * ActionCosts.SPRINT_ONE_BLOCK;
            best = Math.min(best, direct + far.at(px, py, pz));
        }
        return best;
    }

    /** 窓からこれより離れたセクションは捨てる。窓が少し戻っただけで縁の帯を組み直さずに済む幅。 */
    static final int RETAIN_MARGIN = 32;

    /** 1つのビューで続けて組むセクションの数。セルを覚えるビューを渡されても、窓全体ぶん膨らまないように小分けで取り直す。 */
    private static final int SECTIONS_PER_VIEW = 16;

    /**
     * 窓の中の足りないセクションを並列に組み、ガイドを作り直す。
     *
     * @param views    呼ぶたびに、そのスレッドが占有してよいビューを返す
     * @param pool     {@code null}なら呼び出し元のスレッドだけで組む。プールのスレッドから呼んではいけない
     * @param workers  呼び出し元を含めた並列度
     * @return 打ち切られたら{@code null}
     */
    public @Nullable Refreshed refresh(Supplier<CellSource> views, int centerX, int centerZ, int radius,
                                       LoadedArea loaded, FarField far, @Nullable Executor pool, int workers,
                                       BooleanSupplier cancelled) {
        return refresh(views, centerX, centerZ, radius, loaded, far, WindowRides.NONE, null, pool, workers, cancelled);
    }

    /**
     * {@code rides}の線路をトロッコで走る手もガイドに入れる版。
     *
     * @param anchor {@code null}でなければプレイヤーの位置。ここより目的地から十分遠い所はガイドの値を確定させない
     *               （{@link WindowField#SETTLE_MARGIN_TICKS}）
     */
    public @Nullable Refreshed refresh(Supplier<CellSource> views, int centerX, int centerZ, int radius,
                                       LoadedArea loaded, FarField far, WindowRides rides, @Nullable BlockPos anchor,
                                       @Nullable Executor pool, int workers, BooleanSupplier cancelled) {
        return refresh(views, centerX, centerZ, radius, loaded, () -> far, rides, anchor, pool, workers, cancelled);
    }

    /**
     * 最初の案内を早く出すための版。{@code player}から目的地への道に関わりそうなセクションだけを組む（{@link #worthwhile}）。
     * 組まなかったセクションは、続けて{@link #refresh}を呼べば組まれる。
     */
    public @Nullable Refreshed refreshAhead(Supplier<CellSource> views, int centerX, int centerZ, int radius,
                                            LoadedArea loaded, FarField far, WindowRides rides, BlockPos player,
                                            @Nullable Executor pool, int workers, BooleanSupplier cancelled) {
        return refreshAhead(views, centerX, centerZ, radius, loaded, () -> far, rides, player, pool, workers, cancelled);
    }

    /**
     * 窓の外の推定を、セクションを組み終えた時点のもので使う版。組んでいる間に推定が差し替わったら、残りを新しい推定で
     * 選び直す。
     */
    public @Nullable Refreshed refreshAhead(Supplier<CellSource> views, int centerX, int centerZ, int radius,
                                            LoadedArea loaded, OutsideSource far, WindowRides rides, BlockPos player,
                                            @Nullable Executor pool, int workers, BooleanSupplier cancelled) {
        return refresh(views, centerX, centerZ, radius, loaded, far, rides, player, true, pool, workers, cancelled);
    }

    /** 窓の外の推定を、セクションを組み終えた時点のもので使う版（{@link #refreshAhead}）。 */
    public @Nullable Refreshed refresh(Supplier<CellSource> views, int centerX, int centerZ, int radius,
                                       LoadedArea loaded, OutsideSource far, WindowRides rides,
                                       @Nullable BlockPos anchor, @Nullable Executor pool, int workers,
                                       BooleanSupplier cancelled) {
        return refresh(views, centerX, centerZ, radius, loaded, far, rides, anchor, false, pool, workers, cancelled);
    }

    /**
     * ガイドを作れるようになる前に、窓のセクションだけを組む。
     *
     * @param destination 決まっていれば、プレイヤーとそこを結ぶ線に近い列から組む。{@code null}なら近い列から
     * @return 組んだ数。打ち切られたら負（組み終えたセクションは覚えている）
     */
    public int prepare(Supplier<CellSource> views, int centerX, int centerZ, int radius, LoadedArea loaded,
                       @Nullable BlockPos destination, @Nullable Executor pool, int workers,
                       BooleanSupplier cancelled) {
        naturals.forgetIncomplete();
        retainWithin(centerX, centerZ, radius + RETAIN_MARGIN);
        LongArrayList missing = new LongArrayList(missingSections(centerX, centerZ, radius, loaded));
        BlockPos center = new BlockPos(centerX, 0, centerZ);
        long[] keys = alongTheWay(missing, center, destination == null ? center : destination);
        Parallel parallel = new Parallel(pool, workers);
        return readColumns(views, keys, parallel, cancelled) && parallel.forEach(keys.length, SECTIONS_PER_VIEW, cancelled,
                (from, to) -> build(views.get(), keys, from, to, loaded, cancelled)) ? keys.length : -1;
    }

    /**
     * {@code keys}のセクションの殻が読むチャンクの列を、組む前に手分けして読む。組みながら読むと、並んだ列を組むスレッドが
     * 同じチャンクを同時に読み始めて同じ仕事を重ねる（実機のエンドでは、橋の岸を後ろへ辿る{@link NaturalColumns#shore}で全スレッドが
     * 同じチャンクの並びを辿り、初回の構築の半分が列の読み込みだった）。
     */
    private boolean readColumns(Supplier<CellSource> views, long[] keys, Parallel parallel, BooleanSupplier cancelled) {
        LongLinkedOpenHashSet chunks = new LongLinkedOpenHashSet();
        for (long key : keys) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    chunks.add(PackedXZ.pack(BlockPos.getX(key) + dx, BlockPos.getZ(key) + dz));
                }
            }
        }
        long[] order = chunks.toLongArray();
        return parallel.forEach(order.length, 1, cancelled, (from, to) -> {
            naturals.read(views.get(), PackedXZ.x(order[from]), PackedXZ.z(order[from]));
            return true;
        });
    }

    private @Nullable Refreshed refresh(Supplier<CellSource> views, int centerX, int centerZ, int radius,
                                        LoadedArea loaded, OutsideSource fars, WindowRides knownRides,
                                        @Nullable BlockPos anchor, boolean ahead, @Nullable Executor pool, int workers,
                                        BooleanSupplier cancelled) {
        long began = MonotonicTime.millis();
        WindowRides rides = knownRides.within(centerX, centerZ, radius);
        naturals.forgetIncomplete();
        // 先に出す小さい窓の外にも、続けて組む窓全体で使うセクションが残っている（目的地が決まる前に組んだもの）
        if (!ahead) {
            retainWithin(centerX, centerZ, radius + RETAIN_MARGIN);
        }
        LongOpenHashSet skipped = new LongOpenHashSet();
        Parallel parallel = new Parallel(pool, workers);
        // 線路を走る手は疾走より速く、直線の下限が成り立たない
        boolean narrowed = ahead && anchor != null && !rides.usable();
        FarField far = narrowed ? fars.now() : null;
        AtomicInteger sectionsBuilt = new AtomicInteger();
        while (true) {
            skipped.clear();
            long[] all = missingSections(centerX, centerZ, radius, loaded);
            long[] missing = narrowed ? worthwhile(all, far.unrestricted(), fars.slackTicks(), anchor, skipped) : all;
            BooleanSupplier interrupted = () -> cancelled.getAsBoolean() || narrowed && fars.replaced();
            boolean built = readColumns(views, missing, parallel, interrupted) && parallel.forEach(missing.length,
                    SECTIONS_PER_VIEW, interrupted, (from, to) -> {
                        sectionsBuilt.addAndGet(to - from);
                        return build(views.get(), missing, from, to, loaded, cancelled);
                    });
            if (cancelled.getAsBoolean()) {
                return null;
            }
            if (!built) {
                far = fars.now();
                continue;
            }
            FarField latest = fars.get();
            boolean settled = !narrowed || latest == far;
            far = latest;
            if (settled) {
                break;
            }
        }
        long buildMillis = MonotonicTime.millis() - began;
        WindowField field = fieldWithin(centerX, centerZ, radius, far, rides, anchor,
                narrowed ? AHEAD_MARGIN_TICKS : WindowField.SETTLE_MARGIN_TICKS, narrowed, skipped,
                BridgeCap.of(naturals, views.get()), parallel, cancelled);
        return field == null ? null : new Refreshed(field, sectionsBuilt.get(), buildMillis);
    }

    /**
     * 窓の中を逆Dijkstraしてガイドを作る。窓の外・まだ組んでいないセクションへ出る辺の先には{@code far}の値を置く。
     *
     * @return 打ち切られたら{@code null}
     */
    public @Nullable WindowField field(int centerX, int centerZ, int radius, FarField far,
                                       BooleanSupplier cancelled) {
        return field(centerX, centerZ, radius, far, WindowRides.NONE, cancelled);
    }

    /** {@code rides}の線路をトロッコで走る手もガイドに入れる版。 */
    public @Nullable WindowField field(int centerX, int centerZ, int radius, FarField far, WindowRides rides,
                                       BooleanSupplier cancelled) {
        return field(centerX, centerZ, radius, far, rides, null, LongSets.EMPTY_SET, Parallel.INLINE, cancelled);
    }

    /** 試験用: {@code anchor}の値＋{@code margin}で確定を打ち切る版。 */
    @Nullable WindowField field(int centerX, int centerZ, int radius, FarField far, BlockPos anchor, double margin,
                                BooleanSupplier cancelled) {
        return fieldWithin(centerX, centerZ, radius, far, WindowRides.NONE, anchor, margin, false, LongSets.EMPTY_SET, null,
                Parallel.INLINE, cancelled);
    }

    private @Nullable WindowField field(int centerX, int centerZ, int radius, FarField far, WindowRides rides,
                                        @Nullable BlockPos anchor, LongSet skipped, Parallel parallel,
                                        BooleanSupplier cancelled) {
        return fieldWithin(centerX, centerZ, radius, far, rides, anchor, WindowField.SETTLE_MARGIN_TICKS, false, skipped,
                null, parallel, cancelled);
    }

    private synchronized @Nullable WindowField fieldWithin(int centerX, int centerZ, int radius, FarField far,
                                                           WindowRides rides, @Nullable BlockPos anchor, double margin,
                                                           boolean towardAnchor, LongSet skipped,
                                                           @Nullable BridgeCap bridgeCap, Parallel parallel,
                                                           BooleanSupplier cancelled) {
        return WindowField.build(this, fieldBuffers, centerX, centerZ, radius, far, rides, anchor, margin, towardAnchor, skipped,
                bridgeCap, parallel, cancelled);
    }

    /** {@link #field}の組み立て用の配列。{@code field}は同期しているので1組でよい。 */
    private final WindowField.Buffers fieldBuffers = new WindowField.Buffers();

    /** ガイドの組み立てで、セクションをまたぐ辺を覚えて2周目を写すだけにするか（{@link WindowField.Buffers#keepCrossEdges}）。 */
    public synchronized void keepCrossEdges(boolean keep) {
        fieldBuffers.keepCrossEdges(keep);
    }

    MoveTable moves() {
        return moves;
    }

    @Nullable SectionEdges section(long key) {
        return sections.get(key);
    }

    @FunctionalInterface
    interface SectionVisitor {
        void visit(int sectionX, int sectionY, int sectionZ);
    }

    void forEachWindowSection(int centerX, int centerZ, int radius, SectionVisitor visitor) {
        int minX = Math.floorDiv(centerX - radius, SectionMoves.SIZE);
        int maxX = Math.floorDiv(centerX + radius, SectionMoves.SIZE);
        int minZ = Math.floorDiv(centerZ - radius, SectionMoves.SIZE);
        int maxZ = Math.floorDiv(centerZ + radius, SectionMoves.SIZE);
        for (int sx = minX; sx <= maxX; sx++) {
            for (int sz = minZ; sz <= maxZ; sz++) {
                for (int sy = lowSectionY; sy <= maxSectionY; sy++) {
                    visitor.visit(sx, sy, sz);
                }
            }
        }
    }
}
