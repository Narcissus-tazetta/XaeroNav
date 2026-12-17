package net.prason.xaeronav.pathfinding.navgraph;

import java.util.Arrays;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/**
 * 組んだ窓の値を、窓が動いたあとも覚えておき、窓の外の推定の下限にする（LSS-LRTA*の学習を、窓全体・ノードの細かさで）。
 *
 * <p>覚えないと、窓が離れた所は元の過小な推定（ネザーの3D粗層は真値の0.3〜0.6倍）に戻る。近づいた側の出口だけが実費に置き換わるので、
 * 反対側の出口が安く見えて2つの出口を交互に指し、同じ一帯を行き来する（実測: ネザー長距離で1.841→1.189倍、踏み直し367手→0）。
 * 窓の値は「窓の中を辿った実費＋縁の外の推定」なので、推定が真値以下なら覚えた値も真値以下に留まる。
 *
 * <p>窓の全ノードを、水平{@link #STEP}おきの格子の上で覚える。粗い格子（4×4×8）の最小で覚えると壁の向こうの抜け道の安い値に
 * 埋もれ、道筋の点だけを覚えるとくぼみを1点ずつしか埋められずにうろつく。
 *
 * <p>覚え方は2通り（{@link Mode}）。値そのものを覚える（{@link Mode#ABSOLUTE}）と、早い窓の過大な値まで持ち越す: 先読み生成中の
 * ネザーでは、目的地の周りがまだ生成されていない窓の値（生成されていない所は回り込む値になる）が、生成された後も下限に残って
 * 遠回りの出口を選ばせる。差分を覚える（{@link Mode#RESIDUAL}）と、推定の側が後で下がればその分だけ下がる。
 *
 * <p>覚えた値は、格子の列ごとに高さを添字にした配列で持ち、列は覚えている範囲を覆う並びに置く。窓の縁の推定は1回の組み直しで
 * 縁の点ごと・窓から出る辺ごとに引かれ、1回引くたびに周りの4本の列の上下{@link #REACH_Y}を見る——点ごとのハッシュ表だと
 * 1回20回の表引きになり、表も3倍の大きさだった。使うのは高さの幅が狭いネザーの3D粗層だけなので、高さで添字にしても大きくならない。
 *
 * <p><b>組んだ窓が使う値は後から変えない。</b>窓の値と縁の推定が食い違うと{@link WindowField#descend}が下りきれない。
 * 覚えるたびに表を作り直し（覚え直さない列は前の表と分け合う）、{@link #over}は呼んだ時点の表を掴む。
 * {@link #record}・{@link #clear}は1本のスレッドから呼ぶこと。
 */
public final class LearnedFar {

    /** 何を覚えるか。インスタンスごとに固定する（覚えた値の意味が変わるので、切り替えるときは作り直す）。 */
    public enum Mode {
        /** 覚えない。 */
        NONE,
        /** 窓の値そのもの。引くときは推定との大きい方。 */
        ABSOLUTE,
        /**
         * 窓の値と、覚えた時点の推定の差。引くときは今の推定に、差の正の部分を足す。推定が過小だった分だけを持ち越す。
         * 差が負の点も覚える——引くときに周りの小さい方を取るので、窓の値が推定を下回った所の隣で上乗せしないため。
         */
        RESIDUAL
    }

    /** 覚える格子の水平の間隔。引くときは周りの4本の列を見る。 */
    static final int STEP = 4;

    /** 引くときに見る上下の幅。床の高さが格子の列ごとに少しずつ違っても拾えるように。 */
    private static final int REACH_Y = 2;

    /** 列の配列で、覚えていない高さ。覚える値は窓の有限の値（とその推定との差）なので、これとは重ならない。 */
    private static final float ABSENT = Float.POSITIVE_INFINITY;

    /**
     * 覚えた表。覚えている範囲を覆う格子の列の並び（{@code width}×{@code depth}、角の列が{@code originX, originZ}）。
     * 列{@code i}の値は{@code grid[i][y - bottoms[i]]}、覚えていない列は{@code null}。作ったあとは書き換えない。
     */
    private record Table(int originX, int originZ, int width, int depth, float @Nullable [][] grid, int[] bottoms,
                         int points) {
        static final Table EMPTY = new Table(0, 0, 0, 0, new float[0][], new int[0], 0);

        /** 列{@code x, z}の並びの中の番号。並びの外なら-1。 */
        int slot(int x, int z) {
            int ix = (x - originX) / STEP;
            int iz = (z - originZ) / STEP;
            return ix >= 0 && ix < width && iz >= 0 && iz < depth ? ix * depth + iz : -1;
        }
    }

    private volatile Table table = Table.EMPTY;

    private final Mode mode;

    public LearnedFar(Mode mode) {
        this.mode = mode;
    }

    public Mode mode() {
        return mode;
    }

    /**
     * 窓の中心から窓の半径のこの倍より遠い点は忘れる。行き来は窓2つぶんの幅に収まり、全部覚えると長距離で260万点・
     * 1回の記録に約100msかかっていた。
     */
    private static final int RETAIN_WINDOWS = 2;

    /**
     * 窓の値を覚える。同じ点を前にも覚えていたら大きい方を残す。
     *
     * @param base 窓の外の推定（覚えた値を重ねる前のもの）。{@link Mode#RESIDUAL}で差を取る相手。推定の無い点は覚えない
     */
    public void record(WindowField field, FarField base) {
        record(field.centerX(), field.centerZ(), field.radius(),
                visitor -> field.forEachLatticeValue(STEP, visitor), base);
    }

    /** {@link #record(WindowField, FarField)}の中身。窓の値は{@code lattice}が格子の点ごとに渡す。 */
    void record(int centerX, int centerZ, int radius, Consumer<WindowField.NodeValue> lattice, FarField base) {
        int reach = radius * RETAIN_WINDOWS;
        boolean residual = mode == Mode.RESIDUAL;
        Long2ObjectOpenHashMap<Fresh> fresh = new Long2ObjectOpenHashMap<>();
        lattice.accept((x, y, z, value) -> {
            double learnedValue = value;
            if (residual) {
                double estimate = base.at(x, y, z);
                if (!Double.isFinite(estimate)) {
                    return;
                }
                learnedValue = value - estimate;
            }
            fresh.computeIfAbsent(columnKey(x, z), k -> new Fresh()).add(y, learnedValue);
        });

        // 覚えておく範囲（中心から reach 以内の列）と、今回覚える列を覆う並びを作る
        int minX = Math.floorDiv(centerX - reach + STEP - 1, STEP) * STEP;
        int minZ = Math.floorDiv(centerZ - reach + STEP - 1, STEP) * STEP;
        int maxX = Math.floorDiv(centerX + reach, STEP) * STEP;
        int maxZ = Math.floorDiv(centerZ + reach, STEP) * STEP;
        for (long key : fresh.keySet()) {
            minX = Math.min(minX, columnX(key));
            maxX = Math.max(maxX, columnX(key));
            minZ = Math.min(minZ, columnZ(key));
            maxZ = Math.max(maxZ, columnZ(key));
        }
        int width = (maxX - minX) / STEP + 1;
        int depth = (maxZ - minZ) / STEP + 1;
        float[][] grid = new float[width * depth][];
        int[] bottoms = new int[width * depth];
        Table current = table;
        int points = 0;
        for (int ix = 0; ix < width; ix++) {
            int x = minX + ix * STEP;
            if (Math.abs(x - centerX) > reach) {
                continue;
            }
            for (int iz = 0; iz < depth; iz++) {
                int z = minZ + iz * STEP;
                int from = Math.abs(z - centerZ) <= reach ? current.slot(x, z) : -1;
                if (from >= 0 && current.grid()[from] != null) {
                    int to = ix * depth + iz;
                    grid[to] = current.grid()[from];
                    bottoms[to] = current.bottoms()[from];
                    points += count(grid[to]);
                }
            }
        }
        for (Long2ObjectMap.Entry<Fresh> entry : Long2ObjectMaps.fastIterable(fresh)) {
            long key = entry.getLongKey();
            int slot = (columnX(key) - minX) / STEP * depth + (columnZ(key) - minZ) / STEP;
            Fresh column = entry.getValue();
            float[] before = grid[slot];
            int bottom = before == null ? column.minY : Math.min(column.minY, bottoms[slot]);
            int top = before == null ? column.maxY : Math.max(column.maxY, bottoms[slot] + before.length - 1);
            float[] merged = new float[top - bottom + 1];
            Arrays.fill(merged, ABSENT);
            if (before != null) {
                System.arraycopy(before, 0, merged, bottoms[slot] - bottom, before.length);
            }
            for (int i = 0; i < column.size; i++) {
                int at = column.ys[i] - bottom;
                float stored = merged[at];
                if (stored == ABSENT) {
                    merged[at] = (float) column.values[i];
                    points++;
                } else if (column.values[i] > stored) {
                    merged[at] = (float) column.values[i];
                }
            }
            grid[slot] = merged;
            bottoms[slot] = bottom;
        }
        table = new Table(minX, minZ, width, depth, grid, bottoms, points);
    }

    public void clear() {
        table = Table.EMPTY;
    }

    public int size() {
        return table.points();
    }

    /**
     * {@code base}を覚えた値で底上げした推定。{@link Mode#ABSOLUTE}なら覚えた値との大きい方、{@link Mode#RESIDUAL}なら覚えた差の
     * 正の部分を足したもの。{@code base}が分からない点は分からないまま。
     */
    public FarField over(FarField base) {
        Table frozen = table;
        if (frozen.points() == 0 || mode == Mode.NONE) {
            return base;
        }
        boolean residual = mode == Mode.RESIDUAL;
        return new FarField() {
            @Override
            public double at(int x, int y, int z) {
                double estimate = base.at(x, y, z);
                if (!Double.isFinite(estimate)) {
                    return estimate;
                }
                double learnedValue = lookup(frozen, x, y, z);
                return residual ? estimate + Math.max(0.0, learnedValue) : Math.max(estimate, learnedValue);
            }

            @Override
            public boolean onlyWhenGoalOutside() {
                return base.onlyWhenGoalOutside();
            }

            @Override
            public FarField whenGoalInside() {
                FarField inside = base.whenGoalInside();
                return inside == base ? this : inside;
            }
        };
    }

    /** 周りの格子の列（水平に1目、上下{@link #REACH_Y}以内）で覚えた値のうち小さい方。無ければ0。 */
    private static double lookup(Table table, int x, int y, int z) {
        int baseX = Math.floorDiv(x, STEP) * STEP;
        int baseZ = Math.floorDiv(z, STEP) * STEP;
        float best = ABSENT;
        for (int gx = baseX; gx <= baseX + STEP; gx += STEP) {
            for (int gz = baseZ; gz <= baseZ + STEP; gz += STEP) {
                int slot = table.slot(gx, gz);
                float[] column = slot < 0 ? null : table.grid()[slot];
                if (column == null) {
                    continue;
                }
                int bottom = table.bottoms()[slot];
                for (int i = Math.max(0, y - REACH_Y - bottom), end = Math.min(column.length - 1, y + REACH_Y - bottom);
                     i <= end; i++) {
                    if (column[i] < best) {
                        best = column[i];
                    }
                }
            }
        }
        return best != ABSENT ? best : 0.0;
    }

    private static int count(float[] column) {
        int points = 0;
        for (float value : column) {
            if (value != ABSENT) {
                points++;
            }
        }
        return points;
    }

    private static long columnKey(int x, int z) {
        return (long) x << 32 | z & 0xFFFF_FFFFL;
    }

    private static int columnX(long key) {
        return (int) (key >> 32);
    }

    private static int columnZ(long key) {
        return (int) key;
    }

    /** 1回の記録で1本の列に覚える点。値は丸める前の倍精度のまま持ち、前の値と比べてから丸める。 */
    private static final class Fresh {
        int[] ys = new int[8];
        double[] values = new double[8];
        int size;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;

        void add(int y, double value) {
            if (size == ys.length) {
                ys = Arrays.copyOf(ys, size * 2);
                values = Arrays.copyOf(values, size * 2);
            }
            ys[size] = y;
            values[size] = value;
            size++;
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y);
        }
    }
}
