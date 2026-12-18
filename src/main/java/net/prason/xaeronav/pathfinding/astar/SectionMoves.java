package net.prason.xaeronav.pathfinding.astar;

import java.util.function.BooleanSupplier;

import it.unimi.dsi.fastutil.longs.LongArrayList;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.cost.ActionCosts;
import net.prason.xaeronav.pathfinding.world.CellData;
import net.prason.xaeronav.pathfinding.world.CellSource;

/**
 * 航法グラフの1セクション（16³）から出る移動を、<b>探索とまったく同じ移動生成で</b>全部拾う。
 *
 * <p>別のコストモデルで辺を張り直さないのが要点——層1・層2はそれをやって「真のコストを粗くしたもの」ではなく
 * 「別の推測」になり、ガイドの質の天井を作っていた。
 *
 * <p>展開するのは{@code mask}に含まれるセルだけで、辺の行き先はセクションの外でもよい。
 */
public final class SectionMoves {

    public static final int SIZE = 16;

    /** 展開してよいセル（殻）。 */
    @FunctionalInterface
    public interface Mask {
        boolean contains(int x, int y, int z);
    }

    /** 拾った辺。座標は{@link BlockPos#asLong}、値段はtick。 */
    @FunctionalInterface
    public interface Sink {
        void edge(long from, long to, float cost);
    }

    /**
     * セクションをまたいで使い回す、読んだセルと列の走査。同じ列のセクションは殻の周りの同じセルと列を読み直すので、
     * 列が変わるまで分け合う。中身は地形だけで決まるので、どのセクションで読んでも値は同じ。
     * 1つのスレッドが占有し、地形が変わったら作り直すこと。
     */
    public static final class Reads {
        final MemoCells memo;
        final ColumnScans scans;
        /** 最後に組んだセクションの辺が、目的地の向きに依存するか。 */
        private boolean goalDirected;

        private Reads(CellSource cells) {
            this.memo = new MemoCells(cells);
            this.scans = new ColumnScans(memo);
        }

        public boolean goalDirected() {
            return goalDirected;
        }
    }

    public static Reads reads(CellSource cells) {
        return new Reads(cells);
    }

    /** 体の費用の箱（{@link AStarPathfinder.BodyMemo}）。セクションごとに世代を替えて使うので、スレッドに1つで足りる。 */
    private static final ThreadLocal<AStarPathfinder.BodyMemo> BODY =
            ThreadLocal.withInitial(AStarPathfinder.BodyMemo::new);

    private SectionMoves() {
    }

    /**
     * @param goalX 目的地の列。奈落の上の橋は目的地へ近づく向きにしか張られない（{@link BuildMoves#addBridge}）ので、
     *              ここで拾った辺は目的地ごとに違う
     * @return 打ち切られたら{@code false}
     */
    public static boolean build(CellSource cells, int sectionX, int sectionY, int sectionZ, Mask mask, int goalX,
                                int goalZ, Sink sink, BooleanSupplier cancelled) {
        return build(reads(cells), sectionX, sectionY, sectionZ, mask, goalX, goalZ, sink, cancelled);
    }

    public static boolean build(Reads reads, int sectionX, int sectionY, int sectionZ, Mask mask, int goalX,
                                int goalZ, Sink sink, BooleanSupplier cancelled) {
        CellSource cells = reads.memo;
        reads.goalDirected = false;
        LongArrayList seeds = new LongArrayList();
        int minX = sectionX * SIZE;
        int minY = sectionY * SIZE;
        int minZ = sectionZ * SIZE;
        // 種はこの順にそのまま展開される（AStarPathfinder#exhaust）。縦1列ずつ並べると、隣り合う種が足元・頭・落下の
        // 同じ列を読むので、セルと体の費用の記憶がよく当たる（高さを外側に回すと初回構築が1割近く遅い）
        for (int x = minX; x < minX + SIZE; x++) {
            for (int z = minZ; z < minZ + SIZE; z++) {
                for (int y = minY; y < minY + SIZE; y++) {
                    if (mask.contains(x, y, z)) {
                        seeds.add(BlockPos.asLong(x, y, z));
                    }
                }
            }
        }
        if (seeds.isEmpty()) {
            return true;
        }
        // 重み0の素のDijkstraとして回す。上限は置かない——展開はセクションの殻に閉じている
        AStarPathfinder closure = new AStarPathfinder(reads, new SearchLimits(Integer.MAX_VALUE, Long.MAX_VALUE / 4, 0.0));
        closure.expandFilter((x, y, z) -> Math.floorDiv(x, SIZE) == sectionX && Math.floorDiv(y, SIZE) == sectionY
                && Math.floorDiv(z, SIZE) == sectionZ && mask.contains(x, y, z), true);
        closure.hazardWindow(minX - 1, minY - 1, minZ - 1);
        closure.bodyMemo(BODY.get(), minX - 1, minY - 1, minZ - 1);
        closure.edgeSink((fx, fy, fz, fromBoating, tx, ty, tz, toBoating, edgeCost, kind) -> {
            // 水中の割増は探索が到達経路の息の勘定から決める。辺の値段としては「着いた先で頭が水に浸かっていて、
            // 真上へ1マス浮上するのでない」ときに掛かると見なす（AStarPathfinder#relaxと同じ免除）
            boolean surfacing = ty > fy && Math.abs(tx - fx) + Math.abs(tz - fz) <= 1;
            boolean submerged = !surfacing && CellData.water(cells.cell(tx, ty + 1, tz));
            sink.edge(BlockPos.asLong(fx, fy, fz), BlockPos.asLong(tx, ty, tz),
                    (float) ((submerged ? edgeCost * ActionCosts.SUBMERGED_TRAVEL_PENALTY : edgeCost)
                            + closure.edgeHazardPenalty(kind, tx, ty, tz)));
        });
        boolean finished = closure.exhaust(seeds.elements(), seeds.size(), goalX, goalZ, cancelled) >= 0;
        reads.goalDirected = closure.goalDirected;
        return finished;
    }
}
