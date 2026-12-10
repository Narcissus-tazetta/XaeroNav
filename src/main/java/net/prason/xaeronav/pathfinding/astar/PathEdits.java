package net.prason.xaeronav.pathfinding.astar;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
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
 * 変化を列ごとの表に集める。地形を変えた手がなければ表を作らない。遠い手のまとまりは梯子（{@link #link}）で飛ばす。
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
    private static final int DIAMETER = 2 * REACH + 1;
    private static final int COLUMNS = DIAMETER * DIAMETER;

    private final AStarPathfinder owner;
    private final AStarPathfinder.DigCellSink digCells = this::recordDig;
    private PathNode settling;
    private long digMask;

    private boolean tracking = true;
    private PathNode prepared;
    private PathNode head;
    /** 表が集め終えている、{@link #prepared}からの距離。 */
    private int builtReach;

    /** 変更は同じ高さの近くに集まる。長い縦穴でも別の高さを読み替えないよう、64マスを超えた分だけ別に持つ。 */
    private final int[] baseYs = new int[COLUMNS];
    private final long[] editedHeights = new long[COLUMNS];
    private final long[] placedHeights = new long[COLUMNS];
    private final boolean[] hasDistantEdits = new boolean[COLUMNS];
    private final Long2LongOpenHashMap distantEdits = new Long2LongOpenHashMap();
    private final int[] editedColumns = new int[COLUMNS];
    private int editedCount;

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
        head = tracking ? settle(current) : null;
        if (head != null) {
            build(NEAR_REACH);
        }
    }

    private void build(int reach) {
        PathNode current = prepared;
        builtReach = reach;
        // 近場だけなら最大9列なので、使った列だけを消す
        for (int i = 0; i < editedCount; i++) {
            int column = editedColumns[i];
            editedHeights[column] = 0L;
            hasDistantEdits[column] = false;
        }
        editedCount = 0;
        distantEdits.clear();
        PathNode n = head;
        if (n == current) {
            addOwn(current, current, reach);
            n = current.priorEdit;
        }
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
            int column = index(n.x - current.x, n.z - current.z);
            if (places(n.kind)) {
                add(column, n.y - 1, true);
            }
            addDug(column, (int) n.digMask, n.y);
        }
        // 踏み切り地点の列は到着した列の隣。遠い手のためにpreviousを読みに行かない
        int fromBits = (int) (n.digMask >>> FROM_COLUMN_SHIFT);
        if (fromBits != 0 && near(current, n.x, n.z, reach + 1)) {
            PathNode p = n.previous;
            if (near(current, p.x, p.z, reach)) {
                addDug(index(p.x - current.x, p.z - current.z), fromBits, p.y + 2);
            }
        }
    }

    /**
     * 展開する節点の、掘ったセルと前の変えた手を書く。親が決まるのは展開するときなので、付け替え（relax）のたびには
     * 計算しない——付け替えごとに掘るセルを数え直していた版は、それだけで追加の時間の2割を食っていた。
     * 親は展開済み（ここを通った）か、乗り物に乗った節点か始点で、乗った節点と始点は地形を変えていない。
     */
    private PathNode settle(PathNode node) {
        PathNode from = node.previous;
        if (from == null) {
            return null;
        }
        node.priorEdit = from.editDepth != 0 ? from : from.priorEdit;
        // 乗り物の節点は座標の意味が徒歩と違い（RiddenMoves）、地形も変えない。掘るセルを数えると別の場所を掘ったことになる
        if (node.mounted || node.kind == MoveKind.CART_RIDE) {
            node.digMask = 0L;
        } else {
            settling = node;
            digMask = 0L;
            owner.collectDigCells(from, node, digCells);
            node.digMask = digMask;
        }
        if (node.digMask != 0L || !node.mounted && places(node.kind)) {
            link(node);
            return node;
        }
        return node.priorEdit;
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

    private void recordDig(int x, int y, int z) {
        PathNode to = settling;
        if (x == to.x && z == to.z) {
            digMask |= 1L << offset(x, y, z, y - to.y);
            return;
        }
        PathNode from = to.previous;
        if (to.kind == MoveKind.ASCEND && x == from.x && z == from.z) {
            digMask |= 1L << (FROM_COLUMN_SHIFT + offset(x, y, z, y - (from.y + 2)));
            return;
        }
        throw new IllegalStateException("dig cell " + x + "," + y + "," + z + " is outside the columns of " + to.kind
                + " from " + from.x + "," + from.y + "," + from.z + " to " + to.x + "," + to.y + "," + to.z);
    }

    /** {@code from}まで歩いた時点の({@code x},{@code y},{@code z})。{@code from}は{@link #prepare}した節点。 */
    long cell(PathNode from, int x, int y, int z) {
        if (head == null) {
            return owner.view.cell(x, y, z);
        }
        int column = columnIndex(from, x, z);
        long edits = editedHeights[column];
        return edits == 0L ? owner.view.cell(x, y, z) : cellInColumn(column, edits, x, y, z);
    }

    private long cellInColumn(int column, long edits, int x, int y, int z) {
        int dy = y - baseYs[column];
        if (dy >= 0 && dy < Long.SIZE) {
            long bit = 1L << dy;
            if ((edits & bit) != 0L) {
                return (placedHeights[column] & bit) != 0L ? PlannedCellSource.PLACED : PlannedCellSource.REMOVED;
            }
        } else if (hasDistantEdits[column]) {
            long edit = distantEdits.get(distantKey(column, y));
            if (edit != CellData.ABSENT) {
                return edit;
            }
        }
        return owner.view.cell(x, y, z);
    }

    /**
     * {@link ColumnScans#firstNonAirBelow}の、{@code from}まで歩いた時点の版。経路が手を入れていない列は
     * メモをそのまま使う。
     */
    int firstNonAirBelow(PathNode from, int x, int topY, int z) {
        if (head == null) {
            return owner.scans.firstNonAirBelow(x, topY, z);
        }
        int column = columnIndex(from, x, z);
        long edits = editedHeights[column];
        if (edits == 0L) {
            return owner.scans.firstNonAirBelow(x, topY, z);
        }
        int lowestY = topY - ColumnScans.SCAN_DEPTH + 1;
        for (int y = topY; y >= lowestY; y--) {
            long cell = cellInColumn(column, edits, x, y, z);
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
        return head != null && editedHeights[columnIndex(from, x, z)] != 0L;
    }

    /** 表は{@link #prepare}した節点の周りしか持たない。外れた読みは黙って掘る前の地形を返してしまう。 */
    private int columnIndex(PathNode from, int x, int z) {
        if (from != prepared) {
            throw new IllegalStateException("read from " + from.x + "," + from.y + "," + from.z
                    + " while the edits are prepared around " + prepared.x + "," + prepared.y + "," + prepared.z);
        }
        int dx = x - from.x;
        int dz = z - from.z;
        if (Math.abs(dx) > builtReach || Math.abs(dz) > builtReach) {
            if (Math.abs(dx) > REACH || Math.abs(dz) > REACH) {
                throw new IllegalStateException("read of " + x + "," + z + " is farther than " + REACH
                        + " columns from " + from.x + "," + from.z);
            }
            build(REACH);
        }
        return index(dx, dz);
    }

    private void addDug(int column, int bits, int baseY) {
        while (bits != 0) {
            add(column, baseY + Integer.numberOfTrailingZeros(bits), false);
            bits &= bits - 1;
        }
    }

    private void add(int column, int y, boolean placed) {
        long edits = editedHeights[column];
        if (edits == 0L) {
            editedColumns[editedCount++] = column;
            baseYs[column] = y - Long.SIZE / 2;
            placedHeights[column] = 0L;
        }
        int dy = y - baseYs[column];
        if (dy >= 0 && dy < Long.SIZE) {
            // 新しい手から集めるため、先に書いたセルを上書きしない
            long bit = 1L << dy;
            if ((edits & bit) != 0L) {
                return;
            }
            editedHeights[column] = edits | bit;
            if (placed) {
                placedHeights[column] |= bit;
            }
        } else {
            hasDistantEdits[column] = true;
            distantEdits.putIfAbsent(distantKey(column, y), placed ? PlannedCellSource.PLACED : PlannedCellSource.REMOVED);
        }
    }

    private static long distantKey(int column, int y) {
        return (long) y * COLUMNS + column;
    }

    private static int index(int dx, int dz) {
        return (dx + REACH) * DIAMETER + dz + REACH;
    }

    private static boolean near(PathNode center, int x, int z, int reach) {
        return Math.abs(x - center.x) <= reach && Math.abs(z - center.z) <= reach;
    }

    private static boolean places(MoveKind kind) {
        return kind == MoveKind.BRIDGE || kind == MoveKind.PILLAR;
    }

    private static int offset(int x, int y, int z, int dy) {
        if (dy < 0 || dy >= FROM_COLUMN_SHIFT) {
            throw new IllegalStateException("dig cell " + x + "," + y + "," + z
                    + " is " + dy + " blocks from the base of its column");
        }
        return dy;
    }
}
