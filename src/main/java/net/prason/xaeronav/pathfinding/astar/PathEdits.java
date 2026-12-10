package net.prason.xaeronav.pathfinding.astar;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.world.CellData;
import net.prason.xaeronav.pathfinding.world.PlannedCellSource;

/**
 * <b>1回の探索の中で、経路が自分で掘った・置いたセルを、その後の手から見えるようにする。</b>
 *
 * <p>移動の生成は探索開始時の地形を読むので、これが無いと「掘る → 横へ1歩 → 掘った跡の上へ登る」が通る。
 * しかも1マス積むより安いので、ブロックを置ける場面でもこちらが選ばれる（実機ネザーで、掘った穴へ0.77ブロック落ちた）。
 * 逆に、掘った穴の中で積む手は「立っているセルは石」と読まれて作られない。
 *
 * <p>区間の継ぎ足しで前の区間の変化を見せる{@link PlannedCellSource}と同じ値（{@link PlannedCellSource#REMOVED}・
 * {@link PlannedCellSource#PLACED}）を返す。ただし探索中は経路が節点ごとに違うので、地形は作り替えない。
 * 展開のたびに（{@link #prepare}）変えた手だけを{@link PathNode#priorEdit}で飛び石に辿り、展開する節点の周りの
 * 変化を小さな表に集める。その展開の移動の生成は、全部この表を引く。遠い手のまとまりは梯子（{@link #link}）で飛ばす。
 *
 * <p>問い合わせごとに祖先を辿っていた版は、ネザーで探索が約2倍遅くなった。床の読みは1展開に数十回あり、
 * 節点ごとのブルームフィルタ（64ビット）は掘った跡の多い経路ですぐ埋まって、外れのたびに祖先を全部辿っていた。
 *
 * <p>読み替えるのは<b>床・立っているセル・設置先・落下の着地点</b>だけ。体が通るセルのコスト
 * （{@link AStarPathfinder#columnCost}）は掘る前の地形のまま——そちらまで変えると、結果の掘削セル
 * （{@code digCells}）も同じ読み方に揃えないと表示とコストが食い違う。
 *
 * <p>節点の同一性は座標のままなので、最安で着いた経路の変化で判定する近似になる（{@link PathNode#bridgeRun}と同じ種類）。
 * 別の経路なら使えた手を落としうるが、無効な経路は出さない。
 */
final class PathEdits {

    /**
     * 移動の生成が読む、展開する節点からの水平距離の上限。隙間跳び（{@code GroundMoves#addJumpGap}）の着地点が
     * 最も遠く、隙間3マスの先＝4マス。
     */
    static final int REACH = 4;

    /**
     * 展開のたびに最初に集める範囲。読みの大半は隣の列までで、それより遠くを読むのは隙間跳びだけ。
     * 遠くを読まれたときに{@link #REACH}まで集め直す——毎回{@link #REACH}まで集めると、9×9列に入る
     * 掘った跡を全部表に入れることになり、それが追加の時間の大半だった。
     */
    private static final int NEAR_REACH = 1;

    private static final int FROM_COLUMN_SHIFT = 32;

    private final AStarPathfinder owner;
    private final List<BlockPos> scratch = new ArrayList<>();
    private final Int2LongOpenHashMap column = new Int2LongOpenHashMap();

    private boolean tracking = true;
    private PathNode prepared;
    /** 表が集め終えている、{@link #prepared}からの距離。 */
    private int builtReach;
    /** 周りの変化。近い手から順に並ぶので、同じセルは先に見つかった方が勝つ。 */
    private int[] xs = new int[16];
    private int[] ys = new int[16];
    private int[] zs = new int[16];
    private long[] values = new long[16];
    private int count;
    /**
     * 表のセル・列を64ビットに畳んだ集合。表は1展開ぶん（平均で数件）しか持たないので埋まらず、ほとんどの読みは
     * 表を走査せずに済む——走査していた版は、これだけで探索時間の2割を食っていた。
     */
    private long cellBits;
    private long columnBits;

    PathEdits(AStarPathfinder owner) {
        this.owner = owner;
    }

    /** 以後、経路の変化を記録も反映もしない（掘る前の地形だけを読む）。 */
    void stopTracking() {
        tracking = false;
    }

    /** {@code current}を展開する前に、その周りの経路の変化を集める。 */
    void prepare(PathNode current) {
        prepared = current;
        if (tracking) {
            settle(current);
        }
        build(NEAR_REACH);
    }

    private void build(int reach) {
        PathNode current = prepared;
        builtReach = reach;
        count = 0;
        cellBits = 0L;
        columnBits = 0L;
        if (!tracking) {
            return;
        }
        if (edits(current)) {
            addOwn(current, current, reach);
        }
        PathNode n = current.priorEdit;
        while (n != null) {
            if (spanNear(n, current, reach)) {
                addOwn(current, n, reach);
                n = n.priorEdit;
            } else {
                n = n.editSkip;
            }
        }
    }

    /** {@code n}自身が変えたセルのうち、{@code current}から{@code reach}列以内にあるものを表に足す。 */
    private void addOwn(PathNode current, PathNode n, int reach) {
        if (near(current, n.x, n.z, reach)) {
            if (places(n.kind)) {
                add(n.x, n.y - 1, n.z, PlannedCellSource.PLACED);
            }
            addDug((int) n.digMask, n.x, n.y, n.z);
        }
        // 踏み切り地点の列は到着した列の隣。遠い手のためにpreviousを読みに行かない
        if (n.kind == MoveKind.ASCEND && near(current, n.x, n.z, reach + 1)) {
            PathNode p = n.previous;
            if (near(current, p.x, p.z, reach)) {
                addDug((int) (n.digMask >>> FROM_COLUMN_SHIFT), p.x, p.y + 2, p.z);
            }
        }
    }

    /**
     * 展開する節点の、掘ったセルと前の変えた手を書く。親が決まるのは展開するときなので、付け替え（relax）のたびには
     * 計算しない——付け替えごとに掘るセルを数え直していた版は、それだけで追加の時間の2割を食っていた。
     * 親は展開済み（ここを通った）か、乗り物に乗った節点か始点で、乗った節点と始点は地形を変えていない。
     */
    private void settle(PathNode node) {
        PathNode from = node.previous;
        if (from == null) {
            return;
        }
        node.priorEdit = edits(from) ? from : from.priorEdit;
        node.digMask = node.mounted || node.kind == MoveKind.CART_RIDE ? 0L : digMask(from, node);
        if (edits(node)) {
            link(node);
        }
    }

    /**
     * 飛ばし読みの梯子を張る。変えた手を古い方から数えた番号（{@link PathNode#editDepth}）の最下位ビットの数だけ、
     * 自分から遡った変えた手をまとめ、その列の範囲を{@link PathNode#editSpan}に、まとめた先の次を
     * {@link PathNode#editSkip}に持つ（2進カウンタの桁と同じ組み方で、どの手からも対数回で始点まで飛べる）。
     * 範囲が展開する節点から遠ければ、まとめた手を1つずつ見ずに飛ばす。
     */
    private static void link(PathNode node) {
        PathNode head = node.priorEdit;
        int depth = (head == null ? 0 : head.editDepth) + 1;
        int minX = node.x;
        int maxX = node.x;
        int minZ = node.z;
        int maxZ = node.z;
        if (node.kind == MoveKind.ASCEND) {
            minX = Math.min(minX, node.previous.x);
            maxX = Math.max(maxX, node.previous.x);
            minZ = Math.min(minZ, node.previous.z);
            maxZ = Math.max(maxZ, node.previous.z);
        }
        PathNode m = head;
        for (int rest = (depth & -depth) - 1; rest > 0; rest -= m.editDepth & -m.editDepth, m = m.editSkip) {
            long span = m.editSpan;
            minX = Math.min(minX, spanMin(m.x, span, 0));
            maxX = Math.max(maxX, spanMax(m.x, span, 16));
            minZ = Math.min(minZ, spanMin(m.z, span, 32));
            maxZ = Math.max(maxZ, spanMax(m.z, span, 48));
        }
        node.editDepth = depth;
        node.editSkip = m;
        node.editSpan = packMin(minX - node.x) | packMax(maxX - node.x) << 16
                | packMin(minZ - node.z) << 32 | packMax(maxZ - node.z) << 48;
    }

    private static boolean spanNear(PathNode n, PathNode current, int reach) {
        long span = n.editSpan;
        return current.x >= spanMin(n.x, span, 0) - reach && current.x <= spanMax(n.x, span, 16) + reach
                && current.z >= spanMin(n.z, span, 32) - reach && current.z <= spanMax(n.z, span, 48) + reach;
    }

    // 範囲は節点からの16ビットの差で持つ。収まらない差は「果てまで」として読む（範囲を広げる側なので飛ばし損ねるだけ）
    private static long packMin(int offset) {
        return Math.max(offset, Short.MIN_VALUE) & 0xFFFFL;
    }

    private static long packMax(int offset) {
        return Math.min(offset, Short.MAX_VALUE) & 0xFFFFL;
    }

    private static int spanMin(int base, long span, int shift) {
        short offset = (short) (span >>> shift);
        return offset == Short.MIN_VALUE ? Integer.MIN_VALUE / 2 : base + offset;
    }

    private static int spanMax(int base, long span, int shift) {
        short offset = (short) (span >>> shift);
        return offset == Short.MAX_VALUE ? Integer.MAX_VALUE / 2 : base + offset;
    }

    private long digMask(PathNode from, PathNode to) {
        MoveKind kind = to.kind;
        long mask = 0L;
        scratch.clear();
        owner.collectDigCells(from, to.x, to.y, to.z, kind, scratch);
        for (BlockPos cell : scratch) {
            if (cell.getX() == to.x && cell.getZ() == to.z) {
                mask |= 1L << offset(cell.getY() - to.y, cell);
            } else if (kind == MoveKind.ASCEND && cell.getX() == from.x && cell.getZ() == from.z) {
                mask |= 1L << (FROM_COLUMN_SHIFT + offset(cell.getY() - (from.y + 2), cell));
            } else {
                throw new IllegalStateException("dig cell " + cell + " is outside the columns of " + kind
                        + " from " + from.x + "," + from.y + "," + from.z + " to " + to.x + "," + to.y + "," + to.z);
            }
        }
        return mask;
    }

    /** {@code from}まで歩いた時点の({@code x},{@code y},{@code z})。{@code from}は{@link #prepare}した節点。 */
    long cell(PathNode from, int x, int y, int z) {
        check(from, x, z);
        if ((cellBits & cellBit(x, y, z)) == 0L) {
            return owner.view.cell(x, y, z);
        }
        for (int i = 0; i < count; i++) {
            if (xs[i] == x && ys[i] == y && zs[i] == z) {
                return values[i];
            }
        }
        return owner.view.cell(x, y, z);
    }

    /**
     * {@link ColumnScans#firstNonAirBelow}の、{@code from}まで歩いた時点の版。経路が手を入れていない列は
     * メモをそのまま使う。
     */
    int firstNonAirBelow(PathNode from, int x, int topY, int z) {
        if (!collectColumn(from, x, z)) {
            return owner.scans.firstNonAirBelow(x, topY, z);
        }
        int lowestY = topY - ColumnScans.SCAN_DEPTH + 1;
        for (int y = topY; y >= lowestY; y--) {
            long cell = column.containsKey(y) ? column.get(y) : owner.view.cell(x, y, z);
            if (CellData.passableEmpty(cell)) {
                continue;
            }
            if (CellData.present(cell)) {
                return y;
            }
            return owner.view.isInBounds(x, y, z) ? ColumnScans.UNREADABLE_BELOW : ColumnScans.NOTHING_BELOW;
        }
        return ColumnScans.NOTHING_BELOW;
    }

    /** 経路がこの列({@code x},{@code z})のどこかを掘ったか置いたか。 */
    boolean columnEdited(PathNode from, int x, int z) {
        return collectColumn(from, x, z);
    }

    private boolean collectColumn(PathNode from, int x, int z) {
        check(from, x, z);
        if ((columnBits & columnBit(x, z)) == 0L) {
            return false;
        }
        column.clear();
        for (int i = 0; i < count; i++) {
            if (xs[i] == x && zs[i] == z) {
                column.putIfAbsent(ys[i], values[i]);
            }
        }
        return !column.isEmpty();
    }

    /** 表は{@link #prepare}した節点の周りしか持たない。外れた読みは黙って掘る前の地形を返してしまう。 */
    private void check(PathNode from, int x, int z) {
        if (from != prepared) {
            throw new IllegalStateException("read from " + from.x + "," + from.y + "," + from.z
                    + " while the edits are prepared around " + prepared.x + "," + prepared.y + "," + prepared.z);
        }
        if (near(from, x, z, builtReach)) {
            return;
        }
        if (!near(from, x, z, REACH)) {
            throw new IllegalStateException("read of " + x + "," + z + " is farther than " + REACH
                    + " columns from " + from.x + "," + from.y + "," + from.z);
        }
        build(REACH);
    }

    private void addDug(int bits, int x, int baseY, int z) {
        while (bits != 0) {
            add(x, baseY + Integer.numberOfTrailingZeros(bits), z, PlannedCellSource.REMOVED);
            bits &= bits - 1;
        }
    }

    private void add(int x, int y, int z, long value) {
        if (count == xs.length) {
            int size = count * 2;
            xs = Arrays.copyOf(xs, size);
            ys = Arrays.copyOf(ys, size);
            zs = Arrays.copyOf(zs, size);
            values = Arrays.copyOf(values, size);
        }
        xs[count] = x;
        ys[count] = y;
        zs[count] = z;
        values[count] = value;
        count++;
        cellBits |= cellBit(x, y, z);
        columnBits |= columnBit(x, z);
    }

    private static long cellBit(int x, int y, int z) {
        int h = x * 0x9E3779B1 + y * 0x7FEB352D + z * 0x85EBCA77;
        return 1L << (h ^ (h >>> 16));
    }

    private static long columnBit(int x, int z) {
        int h = x * 0x9E3779B1 + z * 0x85EBCA77;
        return 1L << (h ^ (h >>> 16));
    }

    private static boolean near(PathNode center, int x, int z, int reach) {
        return Math.abs(x - center.x) <= reach && Math.abs(z - center.z) <= reach;
    }

    /** 着いた手が地形を変えたか。 */
    private static boolean edits(PathNode node) {
        return node.digMask != 0L || !node.mounted && places(node.kind);
    }

    private static boolean places(MoveKind kind) {
        return kind == MoveKind.BRIDGE || kind == MoveKind.PILLAR;
    }

    private static int offset(int dy, BlockPos cell) {
        if (dy < 0 || dy >= FROM_COLUMN_SHIFT) {
            throw new IllegalStateException("dig cell " + cell + " is " + dy + " blocks from the base of its column");
        }
        return dy;
    }
}
