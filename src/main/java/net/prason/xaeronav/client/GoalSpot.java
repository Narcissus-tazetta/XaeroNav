package net.prason.xaeronav.client;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.prason.xaeronav.pathfinding.corridor.SurfaceGrid;
import net.prason.xaeronav.pathfinding.world.CellData;
import net.prason.xaeronav.util.GameCompat;
import net.prason.xaeronav.xaero.XaeroMapReader;
import net.prason.xaeronav.xaero.XaeroPresence;

/**
 * 目的地・中間目標を、実際に立てる座標へ寄せる。<b>メインスレッド専用</b>（{@link Level}とXaeroの地図を読む）。
 */
final class GoalSpot {
    private static final Logger LOGGER = LogManager.getLogger();

    private GoalSpot() {
    }

    /**
     * 目的地のYを、その列で実際に立てる高さへ寄せる。到達判定は座標の完全一致（{@code AStarPathfinder}）
     * なので、Yが地面とずれているだけで探索は到達可能空間を舐め尽くして未到達に終わる。目的地のYは
     * 地図クリックでは地図側の推定値、手入力ではおおよその値で指定されるのが普通で、
     * ブロック単位で正しいことを前提にはできない。
     *
     * <p>要求されたYに最も近い立てる高さを選ぶ（最寄りの地表とは限らない — 洞窟内の目的地も指定できる）。
     * 列に立てる所が無ければ、{@link #SHORE_RADIUS_BLOCKS}内で最も近い列へ寄せる（{@link #nearestStandableColumn}）。
     * 列が未読み込みならXaeroの地図データへ、それも無ければ元の座標へ順に落とす。
     * 寄せた先が自然の木の上なら、木の下の地面へ下ろす（{@link TreeGoal}）。
     *
     * <p>天井のある次元では論理高さの内側だけを見る。岩盤の天井の上も「立てる所」なので、外まで見ると天井の下に
     * 立てる所が無い列（ネザーの溶岩の海の上・岩で埋まった列。保存ワールドのネザーでは4割）はどの高さを指しても
     * 天井の上へ寄り、岩盤は掘れないので辿り着けない目的地を追い続けた。天井の上を指したとき（そこに居て地図で
     * 指した）だけは外まで見る。
     */
    static BlockPos resolveGoalStandable(Level level, BlockPos goal) {
        int x = goal.getX();
        int z = goal.getZ();
        if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) {
            BlockPos fromMap = XaeroPresence.mapPresent() ? resolveGoalOnSurface(goal) : null;
            return fromMap != null ? fromMap : goal;
        }
        int minY = GameCompat.minBuildHeight(level) + 1;
        int maxY = standableTop(level, goal.getY());
        int requested = Mth.clamp(goal.getY(), minY, maxY);
        int y = nearestStandableY(level, x, z, requested, minY, maxY);
        if (y != NO_STANDABLE) {
            return offTree(level, new BlockPos(x, y, z));
        }
        BlockPos shore = nearestStandableColumn(level, x, z, requested, minY, maxY);
        if (shore == null) {
            return goal;
        }
        LOGGER.info("XaeroNav: goal column has nowhere to stand, moved the goal to the nearest standable column ({} -> {})",
                goal.toShortString(), shore.toShortString());
        return offTree(level, shore);
    }

    /** 立てる高さの上限。天井のある次元では、天井の上を指したときを除いて論理高さの内側（{@link #resolveGoalStandable}）。 */
    private static int standableTop(Level level, int requestedY) {
        int buildTop = GameCompat.maxBuildHeight(level) - 2;
        if (!level.dimensionType().hasCeiling()) {
            return buildTop;
        }
        int logicalTop = GameCompat.minBuildHeight(level) + level.dimensionType().logicalHeight() - 2;
        return requestedY > logicalTop + 1 ? buildTop : Math.min(buildTop, logicalTop);
    }

    private static final int NO_STANDABLE = Integer.MIN_VALUE;

    /** 列で{@code requested}に最も近い立てる高さ。同着は下を選ぶ。無ければ{@link #NO_STANDABLE}。 */
    private static int nearestStandableY(Level level, int x, int z, int requested, int minY, int maxY) {
        for (int offset = 0; offset <= maxY - minY; offset++) {
            int below = requested - offset;
            if (below >= minY && standableAt(level, x, below, z)) {
                return below;
            }
            int above = requested + offset;
            if (offset > 0 && above <= maxY && standableAt(level, x, above, z)) {
                return above;
            }
        }
        return NO_STANDABLE;
    }

    /**
     * 目的地の列に立てる所が無いときに寄せる範囲。地図で溶岩の海を指したときに岸へ向かわせるためのもので、
     * これより広い溶岩の海の真ん中は寄せずに指定のまま残す（探索が橋を架けて向かう）。
     */
    static final int SHORE_RADIUS_BLOCKS = 24;

    /**
     * {@link #SHORE_RADIUS_BLOCKS}内で、指した点{@code (x, requested, z)}に3次元で最も近い立てる所（各列では
     * {@code requested}に最も近い高さ）。読み込まれていない列は見ない。無ければ{@code null}。
     *
     * <p>水平距離だけで選ぶと、溶岩の海の水面を指したのに数ブロック先の高い崖の上へ寄った（実機: 水平8・上に41を、
     * 水平10・上に4より先に選んだ）。
     *
     * <p>内側の輪から見て、見つかった距離以下の輪を見終えたら打ち切る（外の輪はチェビシェフ距離が大きいので、
     * 高さの差を足した距離も縮まない）。見つからないと全域を走査するので、毎tick呼ばないこと。
     */
    private static @Nullable BlockPos nearestStandableColumn(Level level, int x, int z, int requested, int minY, int maxY) {
        BlockPos best = null;
        long bestDistanceSq = Long.MAX_VALUE;
        long radiusSq = (long) SHORE_RADIUS_BLOCKS * SHORE_RADIUS_BLOCKS;
        for (int ring = 1; ring <= SHORE_RADIUS_BLOCKS; ring++) {
            if (best != null && bestDistanceSq <= (long) ring * ring) {
                break;
            }
            for (int dz = -ring; dz <= ring; dz++) {
                int step = Math.abs(dz) == ring ? 1 : 2 * ring;
                for (int dx = -ring; dx <= ring; dx += step) {
                    long horizontalSq = (long) dx * dx + (long) dz * dz;
                    if (horizontalSq > radiusSq || horizontalSq >= bestDistanceSq) {
                        continue;
                    }
                    int cx = x + dx;
                    int cz = z + dz;
                    if (level.getChunkSource().getChunkNow(cx >> 4, cz >> 4) == null) {
                        continue;
                    }
                    int y = nearestStandableY(level, cx, cz, requested, minY, maxY);
                    if (y == NO_STANDABLE) {
                        continue;
                    }
                    long rise = y - requested;
                    long distanceSq = horizontalSq + rise * rise;
                    if (distanceSq < bestDistanceSq) {
                        best = new BlockPos(cx, y, cz);
                        bestDistanceSq = distanceSq;
                    }
                }
            }
        }
        return best;
    }

    /** 寄せ先の候補を見る範囲（{@link #SHORE_RADIUS_BLOCKS}）のチャンクがすべて読み込まれているか。 */
    static boolean shoreChunksLoaded(Level level, int x, int z) {
        for (int cz = (z - SHORE_RADIUS_BLOCKS) >> 4; cz <= (z + SHORE_RADIUS_BLOCKS) >> 4; cz++) {
            for (int cx = (x - SHORE_RADIUS_BLOCKS) >> 4; cx <= (x + SHORE_RADIUS_BLOCKS) >> 4; cx++) {
                if (level.getChunkSource().getChunkNow(cx, cz) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * {@code goal}の列に立てる所が無く、それより高い{@code standing}の真下にも、{@code goal}の高さまで降りられる足場が無いか。
     */
    static boolean stuckAboveMidair(Level level, BlockPos standing, BlockPos goal) {
        if (standing.getY() <= goal.getY() || !standableAt(level, standing.getX(), standing.getY(), standing.getZ())
                || level.getChunkSource().getChunkNow(goal.getX() >> 4, goal.getZ() >> 4) == null) {
            return false;
        }
        for (int y = standing.getY() - 2; y >= goal.getY() - 1; y--) {
            if (CellData.standable(CellData.flagsOf(level.getBlockState(new BlockPos(standing.getX(), y, standing.getZ()))))) {
                return false;
            }
        }
        return nearestStandableY(level, goal.getX(), goal.getZ(), goal.getY(), GameCompat.minBuildHeight(level) + 1,
                standableTop(level, goal.getY())) == NO_STANDABLE;
    }

    private static BlockPos offTree(Level level, BlockPos standable) {
        BlockPos ground = TreeGoal.groundBelow(level, standable);
        if (!ground.equals(standable)) {
            LOGGER.info("XaeroNav: goal was on a natural tree, moved it to the ground ({} -> {})",
                    standable.toShortString(), ground.toShortString());
        }
        return ground;
    }


    /** 足元に立てる地面があり、体の2セルが掘らずに入れるか。{@code AStarPathfinder}の移動の前提と同じ。 */
    static boolean standableAt(Level level, int x, int y, int z) {
        return CellData.standable(CellData.flagsOf(level.getBlockState(new BlockPos(x, y - 1, z))))
                && CellData.occupiableWithoutDigging(CellData.flagsOf(level.getBlockState(new BlockPos(x, y, z))))
                && CellData.occupiableWithoutDigging(CellData.flagsOf(level.getBlockState(new BlockPos(x, y + 1, z))));
    }

    /**
     * 層1のwaypoint（チャンク中心+代表高さ）を、層2のブロック解像度データで実際に立てる座標へ
     * 寄せる。X,Zは変えずYだけ調整する（2D地図の点線・進捗表示はwaypointの生座標のままなので、
     * Yしか変えなければ無改修でも整合する）。データが無ければ元のwaypointをそのまま返す
     * （長距離ルートの他の発動条件と同じく、層2が使えない場合は素の層1へフォールバックする）。
     */
    static BlockPos resolveWaypointOnSurface(BlockPos waypoint) {
        return resolveOnSurface(waypoint, false);
    }

    /**
     * 目的地版。水の列で<b>要求されたYに近い方</b>（水面か水底か）を選ぶ点だけが違う。
     * 中間目標は向かう方角を示すものなので水面で構わないが、目的地はユーザーが指した点そのもので、
     * 海底を指したなら水面で「到着」にしてはいけない。
     */
    private static BlockPos resolveGoalOnSurface(BlockPos goal) {
        return resolveOnSurface(goal, true);
    }

    private static BlockPos resolveOnSurface(BlockPos waypoint, boolean preferRequestedY) {
        int chunkX = waypoint.getX() >> 4;
        int chunkZ = waypoint.getZ() >> 4;
        int referenceY = waypoint.getY();
        XaeroMapReader.RegionStats stats = XaeroMapReader.surveyRegions(chunkX, chunkZ, 1, 1, referenceY);
        if (stats.pendingLoad() > 0) {
            XaeroMapReader.requestLoad(chunkX, chunkZ, 1, 1, referenceY);
        }
        SurfaceGrid grid = XaeroMapReader.readSurfaceDetailed(chunkX * 16, chunkZ * 16, 16, 16, referenceY);
        BlockPos resolved = preferRequestedY
                ? grid.resolveStandableNear(waypoint.getX(), waypoint.getZ(), referenceY)
                : grid.resolveStandable(waypoint.getX(), waypoint.getZ());
        return resolved != null ? resolved : waypoint;
    }
}
