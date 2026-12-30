package net.prason.xaeronav.pathfinding.world;

import java.util.List;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.prason.xaeronav.pathfinding.astar.PathStep;

/**
 * 案内が架けた（架ける予定の）足場の上のセルが、それぞれ連続何個目か。
 *
 * <p>架け終わった橋は、探索からは実在の床と区別できない。覚えておかないと、橋の途中から引き直すたびに連続長が0へ戻り、
 * 継ぎ足しも「1マス戻って架け直す」だけで上限の外へ出られる（実機のエンドで、上限96に対し115〜133個続いた）。
 */
public final class BridgeRuns {

    public static final BridgeRuns NONE = new BridgeRuns();

    private final Long2IntOpenHashMap runs;

    public BridgeRuns() {
        this(new Long2IntOpenHashMap());
    }

    private BridgeRuns(Long2IntOpenHashMap runs) {
        this.runs = runs;
    }

    /** 探索のスレッドへ渡す写し。 */
    public BridgeRuns copy() {
        return new BridgeRuns(runs.clone());
    }

    public void clear() {
        runs.clear();
    }

    /** このセルに立ったときの連続長。案内の足場の上でなければ0。 */
    public int at(int x, int y, int z) {
        return runs.isEmpty() ? 0 : runs.get(BlockPos.asLong(x, y, z));
    }

    /** 案内する経路を覚える。前の経路の橋の上から始まるなら、その続きとして数える。 */
    public void note(List<PathStep> steps) {
        int run = 0;
        for (int i = 0; i < steps.size(); i++) {
            PathStep step = steps.get(i);
            BlockPos pos = step.pos();
            if (!step.bridging()) {
                run = at(pos.getX(), pos.getY(), pos.getZ());
                continue;
            }
            run = (i == 0 ? runBeside(pos) : run) + 1;
            runs.put(pos.asLong(), run);
        }
    }

    /** 経路の最初の手が設置のとき、立っていたセルの連続長。橋は水平に、柱は真上に1マス進む。 */
    private int runBeside(BlockPos first) {
        int known = at(first.getX(), first.getY(), first.getZ());
        if (known > 0) {
            return known - 1;
        }
        int longest = at(first.getX(), first.getY() - 1, first.getZ());
        for (Direction side : Direction.Plane.HORIZONTAL) {
            longest = Math.max(longest, at(first.getX() + side.getStepX(), first.getY(), first.getZ() + side.getStepZ()));
        }
        return longest;
    }
}
