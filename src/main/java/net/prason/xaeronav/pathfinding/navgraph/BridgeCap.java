package net.prason.xaeronav.pathfinding.navgraph;

import org.jspecify.annotations.Nullable;

import net.prason.xaeronav.pathfinding.astar.RunCaps;
import net.prason.xaeronav.pathfinding.world.CellSource;

/**
 * 続けて架けてよい橋の長さの上限と、足場を置いて立つ点かどうか。
 *
 * <p>グラフの辺は1マスずつなので、どの辺も上限の内側でも、継いだ橋は上限を超えうる。岸からの距離で絞る
 * {@link NaturalColumns#bridgeCorridor}も、別々の岸から届くセルを継いだ橋は止められない（実機のエンド: 横に島がある
 * 114ブロックの奈落を上限96で渡れると見て、行き止まりの島へ案内した）。
 */
record BridgeCap(NaturalColumns naturals, CellSource cells, int blocks) {

    /** 上限を緩めない設定で、奈落のある窓だけ。緩める設定では、上限を超える橋も最後の手段として残す。 */
    static @Nullable BridgeCap of(NaturalColumns naturals, CellSource cells) {
        int blocks = RunCaps.of(cells).effectiveVoidBridgeRun();
        return naturals.voidSeen() && cells.strictLimits() && blocks > 0 ? new BridgeCap(naturals, cells, blocks) : null;
    }

    boolean placed(int x, int y, int z) {
        return naturals.emptyFloor(cells, x, y, z);
    }
}
