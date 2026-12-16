package net.prason.xaeronav.pathfinding.navgraph;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import it.unimi.dsi.fastutil.longs.Long2FloatMap;
import it.unimi.dsi.fastutil.longs.Long2FloatMaps;
import it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap;
import net.minecraft.core.BlockPos;

/** 列ごとに並べた表が、点ごとの表で覚えて引いたときと同じ値を返すこと。 */
class LearnedFarLayoutTest {

    @Test
    void columnsGiveTheSameValuesAsOnePointPerEntry() {
        for (LearnedFar.Mode mode : new LearnedFar.Mode[] {LearnedFar.Mode.ABSOLUTE, LearnedFar.Mode.RESIDUAL}) {
            for (long seed = 1; seed <= 40; seed++) {
                compare(mode, seed);
            }
        }
    }

    private static void compare(LearnedFar.Mode mode, long seed) {
        SplittableRandom random = new SplittableRandom(seed);
        LearnedFar columns = new LearnedFar(mode);
        PointTable points = new PointTable(mode);
        int radius = 16 + random.nextInt(48);
        int centerX = 0;
        int centerZ = 0;
        for (int round = 0; round < 12; round++) {
            centerX += random.nextInt(-radius, radius + 1);
            centerZ += random.nextInt(-radius, radius + 1);
            List<double[]> lattice = latticeAround(random, centerX, centerZ, radius);
            FarField base = estimate(random.nextInt(4), random.nextDouble() * 40.0);
            Consumer<WindowField.NodeValue> visit = visitor -> {
                for (double[] p : lattice) {
                    visitor.visit((int) p[0], (int) p[1], (int) p[2], p[3]);
                }
            };
            columns.record(centerX, centerZ, radius, visit, base);
            points.record(centerX, centerZ, radius, visit, base);
            assertEquals(points.size(), columns.size(), "点の数 seed=" + seed + " round=" + round);

            FarField query = estimate(random.nextInt(4), random.nextDouble() * 40.0);
            FarField byColumns = columns.over(query);
            FarField byPoints = points.over(query);
            for (int k = 0; k < 400; k++) {
                int x = centerX + random.nextInt(-radius * 2, radius * 2 + 1);
                int z = centerZ + random.nextInt(-radius * 2, radius * 2 + 1);
                int y = random.nextInt(-8, 24);
                double expected = byPoints.at(x, y, z);
                double actual = byColumns.at(x, y, z);
                assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(actual),
                        mode + " seed=" + seed + " round=" + round + " at " + x + "," + y + "," + z + ": "
                                + expected + " vs " + actual);
            }
        }
    }

    /** 格子の点。同じ列に高さの違う点を何段か、負の高さも混ぜる。 */
    private static List<double[]> latticeAround(SplittableRandom random, int centerX, int centerZ, int radius) {
        List<double[]> lattice = new ArrayList<>();
        int from = Math.floorDiv(centerX - radius, LearnedFar.STEP) * LearnedFar.STEP;
        int fromZ = Math.floorDiv(centerZ - radius, LearnedFar.STEP) * LearnedFar.STEP;
        for (int x = from; x <= centerX + radius; x += LearnedFar.STEP) {
            for (int z = fromZ; z <= centerZ + radius; z += LearnedFar.STEP) {
                if (random.nextInt(5) == 0) {
                    continue;
                }
                int floors = 1 + random.nextInt(4);
                for (int f = 0; f < floors; f++) {
                    int y = -4 + f * (1 + random.nextInt(6)) + random.nextInt(3);
                    if (f > 0 && y == (int) lattice.get(lattice.size() - 1)[1]) {
                        continue;
                    }
                    lattice.add(new double[] {x, y, z, random.nextDouble() * 300.0});
                }
            }
        }
        return lattice;
    }

    /** 試す推定。分からない点（無限）や負にならない程度の揺れを混ぜる。 */
    private static FarField estimate(int kind, double offset) {
        return switch (kind) {
            case 0 -> (x, y, z) -> offset;
            case 1 -> (x, y, z) -> offset + Math.abs(x) * 0.7 + Math.abs(z) * 0.3;
            case 2 -> (x, y, z) -> Math.floorMod(x * 31 + z * 17 + y, 7) == 0 ? Double.POSITIVE_INFINITY
                    : offset + Math.floorMod(x + z, 50);
            default -> (x, y, z) -> offset * 3.0 + Math.floorMod(x * 13 - z * 5 + y * 3, 90);
        };
    }

    /** 点ごとの表で覚えていた頃の実装（比べる相手）。 */
    private static final class PointTable {
        private Long2FloatOpenHashMap values = new Long2FloatOpenHashMap();
        private final LearnedFar.Mode mode;

        PointTable(LearnedFar.Mode mode) {
            this.mode = mode;
        }

        int size() {
            return values.size();
        }

        void record(int centerX, int centerZ, int radius, Consumer<WindowField.NodeValue> lattice, FarField base) {
            int reach = radius * 2;
            Long2FloatOpenHashMap next = new Long2FloatOpenHashMap();
            for (Long2FloatMap.Entry entry : Long2FloatMaps.fastIterable(values)) {
                long key = entry.getLongKey();
                if (Math.abs(BlockPos.getX(key) - centerX) <= reach && Math.abs(BlockPos.getZ(key) - centerZ) <= reach) {
                    next.put(key, entry.getFloatValue());
                }
            }
            boolean residual = mode == LearnedFar.Mode.RESIDUAL;
            lattice.accept((x, y, z, value) -> {
                double learnedValue = value;
                if (residual) {
                    double estimate = base.at(x, y, z);
                    if (!Double.isFinite(estimate)) {
                        return;
                    }
                    learnedValue = value - estimate;
                }
                long key = BlockPos.asLong(x, y, z);
                float stored = next.getOrDefault(key, Float.NaN);
                if (Float.isNaN(stored) || learnedValue > stored) {
                    next.put(key, (float) learnedValue);
                }
            });
            values = next;
        }

        FarField over(FarField base) {
            Long2FloatOpenHashMap frozen = values;
            if (frozen.isEmpty()) {
                return base;
            }
            boolean residual = mode == LearnedFar.Mode.RESIDUAL;
            return (x, y, z) -> {
                double estimate = base.at(x, y, z);
                if (!Double.isFinite(estimate)) {
                    return estimate;
                }
                int baseX = Math.floorDiv(x, 4) * 4;
                int baseZ = Math.floorDiv(z, 4) * 4;
                float best = Float.POSITIVE_INFINITY;
                for (int gx = baseX; gx <= baseX + 4; gx += 4) {
                    for (int gz = baseZ; gz <= baseZ + 4; gz += 4) {
                        for (int gy = y - 2; gy <= y + 2; gy++) {
                            float value = frozen.getOrDefault(BlockPos.asLong(gx, gy, gz), Float.POSITIVE_INFINITY);
                            if (value < best) {
                                best = value;
                            }
                        }
                    }
                }
                double learnedValue = Float.isFinite(best) ? best : 0.0;
                return residual ? estimate + Math.max(0.0, learnedValue) : Math.max(estimate, learnedValue);
            };
        }
    }
}
