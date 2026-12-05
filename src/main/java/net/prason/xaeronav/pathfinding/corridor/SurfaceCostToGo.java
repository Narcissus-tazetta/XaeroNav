package net.prason.xaeronav.pathfinding.corridor;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;

import it.unimi.dsi.fastutil.longs.LongHeapPriorityQueue;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.astar.CostToGo;
import net.prason.xaeronav.pathfinding.coarse.CoarseMap;
import net.prason.xaeronav.pathfinding.cost.ActionCosts;
import net.prason.xaeronav.pathfinding.cost.FallPhysics;

/**
 * 現世の航法グラフの窓の外の推定。Xaeroの地表（{@link SurfaceGrid}）をブロック解像度の2.5D格子として、目的地から逆に解く。
 *
 * <p>層1（{@code CoarseRouter#farEstimate}）はチャンク平均の高さと下限寄りの値段なので、窓の外の値が場所ごとにばらばらに安く、
 * 窓の縁の出口選びを誤る。保存ワールドの長距離24本（500〜1200ブロック）で、厳密な最適に対する合計の比が
 * 層1の1.117・1.266倍から1.040・1.124倍になった（窓の外を真値にした上限は1.012倍）。
 *
 * <p>1歩の値段は{@link ActionCosts}の探索の移動に合わせる。下限である必要は無い（窓の外の推定）ので、2段以上の上りは足場を積む、
 * 致死落差は掘って降りる、と実際にかかる値段で見る。地図に無い列は平地を疾走する値段で見る（層1の窓の外の推定と同じ。
 * 長距離ルートの未知の倍率{@code CoarseRouter#unknownMultiplier}を掛けると、地図が空の保存ワールド12本で1.100→1.228倍に悪化した）。
 * 地表より下の点は、その列の値に地表までの登りを層1と同じ単価で足す。
 */
public final class SurfaceCostToGo implements CostToGo {

    private static final int[] DX = {1, -1, 0, 0, 1, 1, -1, -1};
    private static final int[] DZ = {0, 0, 1, -1, 1, -1, 1, -1};
    /** 落下ダメージの無い落差。 */
    private static final int SAFE_DROP_BLOCKS = 3;
    /** これより深い落差は落ちずに掘って降りると見なす。 */
    private static final int MAX_DAMAGE_DROP_BLOCKS = 20;
    private static final double DIG_DOWN_PER_BLOCK = ActionCosts.DIG_OVERHEAD_TICKS + 10.0;
    private static final double PILLAR_PER_BLOCK = ActionCosts.ASCEND_ONE_BLOCK + ActionCosts.PLACE_BLOCK_OVERHEAD_TICKS;
    /** 地表より下にいる点の登り1ブロック（{@code CoarseRouter#farEstimate}と同じ単価）。 */
    private static final double CLIMB_FROM_BELOW_PER_BLOCK = ActionCosts.ASCEND_ONE_BLOCK - ActionCosts.SPRINT_ONE_BLOCK;

    private final int minX;
    private final int minZ;
    private final int sizeX;
    private final int sizeZ;
    /** 立つ高さ。地図に無い列は{@link SurfaceGrid#UNKNOWN_HEIGHT}。 */
    private final short[] stand;
    private final float[] cost;
    private final double goalOffset;

    private SurfaceCostToGo(int minX, int minZ, int sizeX, int sizeZ, short[] stand, float[] cost, double goalOffset) {
        this.minX = minX;
        this.minZ = minZ;
        this.sizeX = sizeX;
        this.sizeZ = sizeZ;
        this.stand = stand;
        this.cost = cost;
        this.goalOffset = goalOffset;
    }

    /**
     * @param grid 解く範囲の地表。目的地の列を含むこと
     * @return 打ち切られたら{@code null}
     */
    public static @Nullable SurfaceCostToGo solve(SurfaceGrid grid, BlockPos goal, BooleanSupplier cancelled) {
        int minX = grid.minX();
        int minZ = grid.minZ();
        int sizeX = grid.sizeX();
        int sizeZ = grid.sizeZ();
        int cells = sizeX * sizeZ;
        byte[] kind = new byte[cells];
        short[] stand = new short[cells];
        for (int z = 0; z < sizeZ; z++) {
            for (int x = 0; x < sizeX; x++) {
                int i = x + z * sizeX;
                BlockPos at = grid.resolveStandable(minX + x, minZ + z);
                kind[i] = grid.kindAt(minX + x, minZ + z);
                stand[i] = at == null ? SurfaceGrid.UNKNOWN_HEIGHT : (short) at.getY();
            }
        }
        float[] cost = new float[cells];
        Arrays.fill(cost, Float.POSITIVE_INFINITY);
        int goalIndex = (goal.getX() - minX) + (goal.getZ() - minZ) * sizeX;
        double goalOffset = stand[goalIndex] == SurfaceGrid.UNKNOWN_HEIGHT ? 0.0
                : Math.max(0, stand[goalIndex] - goal.getY()) * CLIMB_FROM_BELOW_PER_BLOCK;
        cost[goalIndex] = 0f;
        LongHeapPriorityQueue open = new LongHeapPriorityQueue();
        open.enqueue(goalIndex);
        int polled = 0;
        while (!open.isEmpty()) {
            if ((++polled & 0xFFFF) == 0 && cancelled.getAsBoolean()) {
                return null;
            }
            long top = open.dequeueLong();
            int i = (int) top;
            // 値段は非負なのでfloatのビット列の大小が値の大小と一致し、上位32ビットに置けば並びになる
            float c = Float.intBitsToFloat((int) (top >>> 32));
            if (c > cost[i]) {
                continue;
            }
            int x = i % sizeX;
            int z = i / sizeX;
            for (int d = 0; d < DX.length; d++) {
                int nx = x + DX[d];
                int nz = z + DZ[d];
                if (nx < 0 || nz < 0 || nx >= sizeX || nz >= sizeZ) {
                    continue;
                }
                int j = nx + nz * sizeX;
                // 逆向きに解くので、値段はjからiへ進む1歩
                float next = (float) (c + step(kind, stand, j, i, d >= 4));
                if (next < cost[j]) {
                    cost[j] = next;
                    open.enqueue((long) Float.floatToIntBits(next) << 32 | j);
                }
            }
        }
        return new SurfaceCostToGo(minX, minZ, sizeX, sizeZ, stand, cost, goalOffset);
    }

    private static double step(byte[] kind, short[] stand, int from, int to, boolean diagonal) {
        byte a = kind[from];
        byte b = kind[to];
        if (a == CoarseMap.LAVA || b == CoarseMap.LAVA) {
            return Double.POSITIVE_INFINITY;
        }
        double distance = diagonal ? ActionCosts.DIAGONAL_DISTANCE : 1.0;
        if (stand[from] == SurfaceGrid.UNKNOWN_HEIGHT || stand[to] == SurfaceGrid.UNKNOWN_HEIGHT) {
            return distance * ActionCosts.SPRINT_ONE_BLOCK;
        }
        if (b == CoarseMap.WATER) {
            int drop = stand[from] - stand[to];
            return distance * ActionCosts.SWIM_ONE_BLOCK + (drop > 0 ? FallPhysics.ticksToFall(drop) : 0.0);
        }
        int rise = stand[to] - stand[from];
        if (rise == 0) {
            return distance * ActionCosts.SPRINT_ONE_BLOCK;
        }
        if (rise > 0) {
            double first = diagonal ? ActionCosts.DIAGONAL_ASCEND_ONE_BLOCK : ActionCosts.ASCEND_ONE_BLOCK;
            return first + (rise - 1) * PILLAR_PER_BLOCK;
        }
        int drop = -rise;
        if (drop == 1) {
            return diagonal ? ActionCosts.DIAGONAL_DESCEND_ONE_BLOCK : ActionCosts.DESCEND_ONE_BLOCK;
        }
        if (drop > MAX_DAMAGE_DROP_BLOCKS) {
            return distance * ActionCosts.SPRINT_ONE_BLOCK + drop * DIG_DOWN_PER_BLOCK;
        }
        double fall = distance * ActionCosts.SPRINT_ONE_BLOCK + ActionCosts.STEP_TRANSITION_TICKS
                + FallPhysics.ticksToFall(drop);
        return drop <= SAFE_DROP_BLOCKS ? fall
                : fall + (drop - SAFE_DROP_BLOCKS) * ActionCosts.FALL_DAMAGE_PENALTY_PER_POINT;
    }

    /** 範囲の外と、目的地へ繋がらない列は0（{@code FarField#of}が不明として扱う）。 */
    @Override
    public double estimate(int x, int y, int z) {
        int localX = x - minX;
        int localZ = z - minZ;
        if (localX < 0 || localZ < 0 || localX >= sizeX || localZ >= sizeZ) {
            return 0.0;
        }
        int i = localX + localZ * sizeX;
        float c = cost[i];
        if (!Float.isFinite(c)) {
            return 0.0;
        }
        double climb = stand[i] == SurfaceGrid.UNKNOWN_HEIGHT ? 0.0
                : Math.max(0, stand[i] - y) * CLIMB_FROM_BELOW_PER_BLOCK;
        return c + climb + goalOffset;
    }
}
