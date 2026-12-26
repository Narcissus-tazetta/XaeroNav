package net.prason.xaeronav.client;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.prason.xaeronav.config.XaeroNavConfig;
import net.prason.xaeronav.pathfinding.astar.Heuristic;
import net.prason.xaeronav.pathfinding.coarse.VoxelTerrain;
import net.prason.xaeronav.pathfinding.navgraph.WindowField;
import net.prason.xaeronav.pathfinding.world.CellData;
import net.prason.xaeronav.util.MonotonicTime;
import net.prason.xaeronav.util.PackedXZ;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * 統合サーバーがあるとき（シングル・LAN公開中のホスト）のネザーで、経路の先のチャンクを生成させ、その床を3D粗層
 * （{@link NetherVoxelGuide}）へ渡す。
 *
 * <p>初見のネザーでは窓の外の推定がXaeroの地図（歩いた高さ帯の薄い記録）しか持たず、出口の選び違いが損の大半になる。
 * 地形そのものを粗層に入れると、bench 4種48本で最悪の真値比が約1.2から1.1未満になった
 * （{@code RandomSweepBenchTest}の{@code genReach=512 genRate=50}）。マルチのゲストには統合サーバーが無いので何もしない＝今までと同じ。
 *
 * <p>頼み方: 自前の札で{@code FULL}まで進め（半径0の札）、届いたら床を抜いて札を外す。札を外したチャンクは
 * サーバーが保存して降ろすので、ワールドの保存は経路の先の分だけ増える（1チャンク約11KB、実測）。
 * 同時に頼む数は{@link #IN_FLIGHT}まで。
 * 粗層が捨てる範囲（{@link NetherVoxelGuide#keeps}が偽）のチャンクは頼まない。
 *
 * <p>何を頼んだかはクライアントスレッドだけが持つ（{@link #pending}・{@link #failed}）。サーバースレッドは結果を
 * {@link #arrived}へ積むだけにして、数え違いの元になる共有カウンタを持たない。
 *
 * <p>最初の計画だけは、生成が届く前の推定で回廊を取り違えることがある（目的地と逆向きの出口を選ぶ）。その回は
 * {@link #holdFirstPlan}で出口の帯を先に生成し、粗層と航法グラフを組み直してから探索を始める。
 */
final class NetherPrefetch {

    private static final Logger LOGGER = LogManager.getLogger();

    /** 生成させる四角の辺の半分。中心はプレイヤーから目的地の方へこの半分だけ寄せる（bench {@code genReach}）。 */
    private static final int REACH_BLOCKS = 512;
    /**
     * 同時に札を付けておくチャンク数。歩いている間は航法グラフの組み直しとワーカーを取り合い、32では未生成のネザーで
     * 毎秒8〜17枚に落ちて四角が埋まらなかった。64なら歩き出す前に四角を埋め、歩行中も需要（毎秒約20枚）を上回る
     * （実機2回ずつ。サーバー20tps・描画のフレーム数は32と同じ）。128は止まっていても遅くなった（毎秒41枚、tick平均75ms）
     */
    private static final int IN_FLIGHT = 64;
    /** 札を付けてもこの時間で{@code FULL}に届かないチャンクは諦めて札を外す。 */
    private static final long GIVE_UP_MILLIS = 30_000L;
    /**
     * 1回の見回り（サーバーの1tickに1回）で床を抜くチャンクの上限。読み込み済みのチャンクが{@link #IN_FLIGHT}枚一度に揃うと、
     * 走査は1回で約52万セルになりtickを食う。生成は速いときで毎秒約120枚＝1tickに6枚なので、8枚あれば追いつく
     */
    private static final int SCANS_PER_POLL = 8;
    /** 頼む順を並べ直す移動量。四角の中心がこれだけ動いたら並べ直す。 */
    private static final int REORDER_MOVE_BLOCKS = 16;
    /** 届く前に札を外したチャンクの生成が、まだ動いているかもしれない時間。 */
    private static final long UNWIND_MILLIS = 5_000L;
    /** ワールドを閉じるとき、頼んだ生成が終わるのを待つ上限。 */
    private static final long SETTLE_MILLIS = 10_000L;

    /** 閉じる前、サーバースレッドの仕事がこの間1つも来なければ生成は静まったとみなす（{@link #settle}）。 */
    private static final long QUIET_MILLIS = 200L;
    private static final int SAMPLE_STEP = VoxelTerrain.FLOOR_SAMPLE_BLOCKS;
    /** 床として数える頭上の空き。1マスの隙間は立てない（bench {@code genHeadroom=2}）。 */
    private static final int HEADROOM = 2;
    private static final int MAX_LAYERS = 8;

    /**
     * 最初の計画で待つ判定: 窓のガイドを下った出口で、目的地への水平距離がこの割合も縮まないなら待つ。
     * bench 48本で当たったのは生成で回廊が入れ替わる1本だけ（前進−16、他は直線距離の約10%以上）
     */
    private static final double HOLD_PROGRESS_FRACTION = 0.05;
    /** 待つ間に届ける、出口の帯に近い順のチャンク数（bench: 50チャンク/秒で1秒）。 */
    private static final int HOLD_CHUNKS = 50;
    /** 待ちの上限。生成が遅い機械で案内が始まらないままにしない。 */
    private static final long HOLD_GIVE_UP_MILLIS = 12_000L;
    private static final int BEAM_BINS = 12;
    private static final int BEAMS = 2;

    //? if <1.21.5 {
    private static final TicketType<ChunkPos> TICKET = TicketType.create("xaeronav_prefetch",
            Comparator.comparingLong(pos -> PackedXZ.pack(pos.x, pos.z)));
    //?} else if <1.21.10 {
    /*// 登録しない札。persistしないので保存には載らない
    private static final TicketType TICKET = new TicketType(0L, false, TicketType.TicketUse.LOADING);
    *///?} else {
    /*// 登録しない札。persistしないので保存には載らない
    private static final TicketType TICKET = new TicketType(0L, TicketType.FLAG_LOADING);
    *///?}

    /** 頼んだチャンクの結果。{@code floors}が{@code null}なら諦めた。{@code serial}が今のものでなければ捨てる。 */
    private record Arrived(long serial, long chunk, long @Nullable [] floors) {
    }

    /** サーバースレッドだけが触る、札を付けて待っているチャンク。目的地ごと（{@link #serial}ごと）に作り直す。 */
    private static final class ServerSide {
        final LongOpenHashSet waiting = new LongOpenHashSet();
        final Long2LongOpenHashMap since = new Long2LongOpenHashMap();
    }

    /** サーバースレッドだけが触る。{@link #request}が最後に札を付けた先。 */
    private ServerSide requested = new ServerSide();
    /** サーバースレッドだけが触る。いまのワールドで1度でも生成を頼んだか。 */
    private boolean requestedAny;
    /** サーバースレッドだけが触る。{@code FULL}に届く前に札を外したチャンクと、その時刻。 */
    private final Long2LongOpenHashMap abandoned = new Long2LongOpenHashMap();

    private final ConcurrentLinkedQueue<Arrived> arrived = new ConcurrentLinkedQueue<>();
    private final AtomicLong serial = new AtomicLong();
    private ServerSide serverSide = new ServerSide();
    private @Nullable IntegratedServer server;
    private @Nullable BlockPos goal;
    private @Nullable BlockPos lastPlayer;
    /** 頼んで、まだ結果が返っていないチャンク。 */
    private final LongOpenHashSet pending = new LongOpenHashSet();
    /** 諦めたチャンク。この目的地では頼み直さない。 */
    private final LongOpenHashSet failed = new LongOpenHashSet();
    private final LongArrayList queue = new LongArrayList();
    private int queueAt;
    private int orderedCenterX = Integer.MIN_VALUE;
    private int orderedCenterZ = Integer.MIN_VALUE;
    /** 出口の帯（チャンク座標の線分 x0,z0,x1,z1 を並べたもの）。あれば帯に近い順に頼む。 */
    private double @Nullable [] beams;

    private enum Hold { UNJUDGED, WAITING, DONE }

    private Hold hold = Hold.UNJUDGED;
    /** 進み具合のログの間隔。生成の速さとサーバーが回せたtick数を実機で見るためのもの。 */
    private static final long PROGRESS_LOG_MILLIS = 10_000L;
    private long progressLoggedMillis;
    private long progressLoggedTotal;
    private int progressLoggedTicks;
    /** 最初の計画を先行窓で出した。プレイヤー中心の窓が出来たら、そこで待つかを決める。 */
    private boolean judgeOnFullWindow;
    private long holdStartedMillis;
    private long generatedAtHold;
    /** 待ちの間に届くのを待つ、出口の帯のチャンク。届くか諦めるたびに減る。 */
    private final LongOpenHashSet holdChunks = new LongOpenHashSet();
    /** 粗層に組み込ませる生成の数（{@link NetherVoxelGuide#generatedTotal}）。負なら帯の到着を待っている。 */
    private long generatedTarget = -1L;
    /** 帯の生成を含めて組んだ粗層の表。航法グラフがこのどれかで組み直されたら待ちを解く。 */
    private final Set<Object> qualifiedVoxels = Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * 毎tick。目的地がネザーで統合サーバーがあるときだけ頼む。届いた床は{@code voxel}へ渡す。
     * <b>メインスレッドから呼ぶこと。</b>
     *
     * @param yieldToPlayer 新しく頼むのを見合わせる。最初の線がプレイヤーの周りのチャンクを待っている間に頼むと、
     *                      同じ生成ワーカーを取り合って線が遅れる（実機の未生成ネザー: 約2秒→約10秒）
     */
    void tick(Minecraft mc, BlockPos player, BlockPos currentGoal, NetherVoxelGuide voxel, boolean yieldToPlayer) {
        IntegratedServer running = mc.getSingleplayerServer();
        if (running == null || mc.level == null || mc.level.dimension() != Level.NETHER
                || !XaeroNavConfig.INSTANCE.netherPrefetchEnabled() || voxel.tooLarge()) {
            clear();
            return;
        }
        if (running != server || !currentGoal.equals(goal)) {
            clear();
            server = running;
            goal = currentGoal;
        }
        lastPlayer = player;
        long current = serial.get();
        Arrived next;
        while ((next = arrived.poll()) != null) {
            if (next.serial() != current) {
                continue;
            }
            pending.remove(next.chunk());
            holdChunks.remove(next.chunk());
            long[] floors = next.floors();
            if (floors == null) {
                failed.add(next.chunk());
            } else {
                voxel.addGenerated(next.chunk(), floors);
            }
        }
        reorderIfMoved(player, currentGoal, voxel, false);
        while (!yieldToPlayer && pending.size() < IN_FLIGHT && queueAt < queue.size()) {
            long chunk = queue.getLong(queueAt++);
            if (wanted(chunk, voxel)) {
                pending.add(chunk);
                request(running, serverSide, current, chunk);
            } else {
                // 頼まないチャンクを待ち続けると、待ちが上限の時間まで解けない
                holdChunks.remove(chunk);
            }
        }
        ServerSide side = serverSide;
        running.execute(() -> poll(running, side, current));
        logProgress(running, voxel);
    }

    private void logProgress(IntegratedServer running, NetherVoxelGuide voxel) {
        long now = MonotonicTime.millis();
        if (progressLoggedMillis == 0L) {
            progressLoggedMillis = now;
            progressLoggedTotal = voxel.generatedTotal();
            progressLoggedTicks = running.getTickCount();
            return;
        }
        if (now - progressLoggedMillis < PROGRESS_LOG_MILLIS || !LOGGER.isDebugEnabled()) {
            return;
        }
        double seconds = (now - progressLoggedMillis) / 1000.0;
        LOGGER.debug("XaeroNav: nether prefetch ({} chunks/s, {} arrived for this goal, {} in flight, {} given up, "
                        + "{} queued, server {} ticks/s)",
                String.format(java.util.Locale.ROOT, "%.1f", (voxel.generatedTotal() - progressLoggedTotal) / seconds),
                voxel.generatedTotal(), pending.size(), failed.size(), queue.size() - queueAt,
                String.format(java.util.Locale.ROOT, "%.1f", (running.getTickCount() - progressLoggedTicks) / seconds));
        progressLoggedMillis = now;
        progressLoggedTotal = voxel.generatedTotal();
        progressLoggedTicks = running.getTickCount();
    }

    /** 生成が動いているか（統合サーバーのネザーで目的地がある）。 */
    boolean active() {
        return server != null && goal != null;
    }

    /** 最初の計画を待たせている間か。 */
    boolean holding() {
        return hold == Hold.WAITING;
    }

    /** 先行窓で最初の線を出した後、プレイヤー中心の窓で待つかをまだ決めていないか。 */
    boolean wantsFullWindowJudgement() {
        return hold == Hold.UNJUDGED && judgeOnFullWindow;
    }

    /** 目的地が変わった・案内を止めた・ネザーを出た。待っている札はサーバー側で外す。 */
    void clear() {
        IntegratedServer running = server;
        if (running == null && goal == null) {
            return;
        }
        ServerSide side = serverSide;
        if (running != null) {
            // 頼んだ札はまだサーバーの列に並んでいるかもしれない。列は先着順なので、外すのもその後ろに並べる
            running.execute(() -> releaseAll(running, side));
        }
        serial.incrementAndGet();
        serverSide = new ServerSide();
        arrived.clear();
        server = null;
        goal = null;
        lastPlayer = null;
        pending.clear();
        failed.clear();
        queue.clear();
        queueAt = 0;
        orderedCenterX = Integer.MIN_VALUE;
        orderedCenterZ = Integer.MIN_VALUE;
        beams = null;
        hold = Hold.UNJUDGED;
        judgeOnFullWindow = false;
        progressLoggedMillis = 0L;
        holdChunks.clear();
        generatedTarget = -1L;
        qualifiedVoxels.clear();
    }

    private boolean wanted(long chunk, NetherVoxelGuide voxel) {
        return !pending.contains(chunk) && !failed.contains(chunk) && !voxel.hasGenerated(chunk) && voxel.keeps(chunk);
    }

    /**
     * 最初の計画を出口の帯の生成まで待たせるか。待つ間は{@code true}を返し続ける（呼び出し側は探索を投げずに戻る）。
     * 待つのは1回だけで、判定はこの目的地で最初に出来たプレイヤー中心の窓（{@code fullWindow}）で行う。
     *
     * <p>最初の組み立てでは目的地へ寄せた小さい先行窓が先に出る。そこで判定するとプレイヤーが窓の縁寄りになり、
     * 下った出口が後ろ向きになりやすい（bench 7種84本: プレイヤー中心の窓で当たるのは1本、先行窓では11本）。
     * なので先行窓では判定せず最初の線を出し、プレイヤー中心の窓が出来た時点で決める
     * （{@link #wantsFullWindowJudgement}。待つと決まれば表示中の線のまま生成を待ち、解けてから引き直す）。
     * 先行窓を経ずに経路をもう出している（{@code firstPlan}が偽＝航法グラフ待ちが時間切れになり、粗層だけで歩き出した）なら待たない。
     *
     * <p>待ちの終わりは「帯に近い{@link #HOLD_CHUNKS}枚が届く→それを含めて粗層を組み直す→その粗層で航法グラフを組み直す」。
     * 届くまでの時間は機械の速さで変わるので、秒ではなく届いた物で決める。組み立て中だった古い表の出来上がりで
     * 解かないよう、どちらも「何で組んだ表か」で見る。
     */
    boolean holdFirstPlan(WindowField field, boolean fullWindow, BlockPos start, BlockPos currentGoal,
                          boolean firstPlan, NetherVoxelGuide voxel, NavGraphGuide navGraph) {
        if (hold == Hold.DONE || !active()) {
            return false;
        }
        long now = MonotonicTime.millis();
        if (hold == Hold.UNJUDGED) {
            if (!fullWindow) {
                judgeOnFullWindow |= firstPlan;
                return false;
            }
            hold = Hold.DONE;
            if (!firstPlan && !judgeOnFullWindow) {
                return false;
            }
            WindowField.Descent descent = field.descend(start.getX(), start.getY(), start.getZ());
            if (descent == null || descent.reachedGoal()) {
                return false;
            }
            BlockPos exit = descent.exit();
            double toGoal = Math.hypot(currentGoal.getX() - start.getX(), currentGoal.getZ() - start.getZ());
            double progress = toGoal - Math.hypot(currentGoal.getX() - exit.getX(), currentGoal.getZ() - exit.getZ());
            if (progress >= HOLD_PROGRESS_FRACTION * toGoal) {
                return false;
            }
            beams = beamsFrom(field, start, currentGoal);
            reorderIfMoved(lastPlayer == null ? start : lastPlayer, currentGoal, voxel, true);
            for (int i = queueAt; i < queue.size() && holdChunks.size() < HOLD_CHUNKS; i++) {
                holdChunks.add(queue.getLong(i));
            }
            hold = Hold.WAITING;
            holdStartedMillis = now;
            generatedAtHold = voxel.generatedTotal();
            LOGGER.debug("XaeroNav: holding the first nether plan to generate {} chunks of the exit bands first "
                            + "(exit {} gains {} of {} blocks toward the goal)", holdChunks.size(), exit.toShortString(),
                    Math.round(progress), Math.round(toGoal));
            return true;
        }
        if (now - holdStartedMillis > HOLD_GIVE_UP_MILLIS) {
            // 待ちを諦めた回は生成を待たずに引く＝この1回だけ先読み無しと同じ質になる。遅い機械で起きるので利用者のログに残す
            LOGGER.info("XaeroNav: started the first nether route without waiting for chunk generation "
                            + "(waited {}ms, {} chunks arrived, {} of the exit bands still missing)",
                    now - holdStartedMillis, voxel.generatedTotal() - generatedAtHold, holdChunks.size());
            endHold();
            return false;
        }
        if (generatedTarget < 0L) {
            if (!holdChunks.isEmpty()) {
                return true;
            }
            generatedTarget = voxel.generatedTotal();
            voxel.requestRebuild();
            return true;
        }
        Object built = voxel.current();
        if (built != null && voxel.generatedInBuilt() >= generatedTarget && qualifiedVoxels.add(built)) {
            // 帯を含む粗層が新しく出来た。航法グラフをそれで組ませる（さらに組み直されたら、そちらでもよい）
            navGraph.requestRebuild();
        }
        Object usedFar = navGraph.latestFarSource(currentGoal);
        if (usedFar == null || !qualifiedVoxels.contains(usedFar)) {
            return true;
        }
        LOGGER.debug("XaeroNav: released the first nether plan after {}ms ({} chunks arrived)",
                now - holdStartedMillis, voxel.generatedTotal() - generatedAtHold);
        endHold();
        return false;
    }

    private void endHold() {
        hold = Hold.DONE;
        beams = null;
        holdChunks.clear();
        qualifiedVoxels.clear();
        orderedCenterX = Integer.MIN_VALUE;
    }

    /** 四角の中心（プレイヤーから目的地へ{@link #REACH_BLOCKS}の半分寄せた点）が動いたら、頼む順を並べ直す。 */
    private void reorderIfMoved(BlockPos player, BlockPos currentGoal, NetherVoxelGuide voxel, boolean force) {
        double dx = currentGoal.getX() - player.getX();
        double dz = currentGoal.getZ() - player.getZ();
        double len = Math.max(1.0, Math.hypot(dx, dz));
        double shift = Math.min(len, REACH_BLOCKS / 2.0);
        int centerX = (int) Math.floor(player.getX() + dx / len * shift);
        int centerZ = (int) Math.floor(player.getZ() + dz / len * shift);
        if (!force && orderedCenterX != Integer.MIN_VALUE && Math.abs(centerX - orderedCenterX) < REORDER_MOVE_BLOCKS
                && Math.abs(centerZ - orderedCenterZ) < REORDER_MOVE_BLOCKS) {
            return;
        }
        orderedCenterX = centerX;
        orderedCenterZ = centerZ;
        int cx = centerX >> 4;
        int cz = centerZ >> 4;
        int reach = REACH_BLOCKS >> 4;
        LongArrayList wantedNow = new LongArrayList();
        for (int x = cx - reach; x <= cx + reach; x++) {
            for (int z = cz - reach; z <= cz + reach; z++) {
                long chunk = PackedXZ.pack(x, z);
                if (wanted(chunk, voxel)) {
                    wantedNow.add(chunk);
                }
            }
        }
        double[] segments = beams;
        long[] sorted = wantedNow.toLongArray();
        double[] keys = new double[sorted.length];
        for (int i = 0; i < sorted.length; i++) {
            int x = PackedXZ.x(sorted[i]);
            int z = PackedXZ.z(sorted[i]);
            keys[i] = segments != null ? beamDistanceSq(x + 0.5, z + 0.5, segments)
                    : (double) (x - cx) * (x - cx) + (double) (z - cz) * (z - cz);
        }
        Integer[] order = new Integer[sorted.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, Comparator.comparingDouble(i -> keys[i]));
        queue.clear();
        queueAt = 0;
        for (int i : order) {
            queue.add(sorted[i]);
        }
        // 並べ直しで外れた待ちのチャンクはもう頼まれないので、待ち続けると上限の時間まで解けない
        if (!holdChunks.isEmpty()) {
            LongOpenHashSet still = new LongOpenHashSet(sorted);
            LongIterator held = holdChunks.iterator();
            while (held.hasNext()) {
                long chunk = held.nextLong();
                if (!still.contains(chunk) && !pending.contains(chunk)) {
                    held.remove();
                }
            }
        }
    }

    private void request(IntegratedServer running, ServerSide side, long mySerial, long chunk) {
        running.execute(() -> {
            ServerLevel nether = running.getLevel(Level.NETHER);
            // 閉じている最中のサーバーも残った列を流す。そこで札を付けると、settleで終わらせた生成がまた始まる
            if (nether == null || !running.isRunning()) {
                arrived.add(new Arrived(mySerial, chunk, null));
                return;
            }
            ChunkPos pos = new ChunkPos(PackedXZ.x(chunk), PackedXZ.z(chunk));
            addTicket(nether.getChunkSource(), pos);
            requested = side;
            requestedAny = true;
            side.waiting.add(chunk);
            side.since.put(chunk, MonotonicTime.millis());
        });
    }

    /** サーバースレッド。{@code FULL}に届いたチャンクの床を抜き、札を外す。 */
    private void poll(IntegratedServer running, ServerSide side, long mySerial) {
        if (side.waiting.isEmpty()) {
            return;
        }
        ServerLevel nether = running.getLevel(Level.NETHER);
        if (nether == null) {
            return;
        }
        ServerChunkCache cache = nether.getChunkSource();
        long now = MonotonicTime.millis();
        List<Long> finished = new ArrayList<>();
        int scanned = 0;
        LongIterator waiting = side.waiting.iterator();
        while (waiting.hasNext()) {
            long chunk = waiting.nextLong();
            int x = PackedXZ.x(chunk);
            int z = PackedXZ.z(chunk);
            LevelChunk loaded = scanned < SCANS_PER_POLL ? cache.getChunkNow(x, z) : null;
            if (loaded != null) {
                scanned++;
                arrived.add(new Arrived(mySerial, chunk, floors(loaded, x, z, nether)));
                finished.add(chunk);
            } else if (now - side.since.get(chunk) > GIVE_UP_MILLIS) {
                LOGGER.debug("XaeroNav: gave up generating nether chunk {},{}", x, z);
                arrived.add(new Arrived(mySerial, chunk, null));
                finished.add(chunk);
                abandoned.put(chunk, now);
            }
        }
        for (long chunk : finished) {
            side.waiting.remove(chunk);
            side.since.remove(chunk);
            removeTicket(cache, new ChunkPos(PackedXZ.x(chunk), PackedXZ.z(chunk)));
        }
    }

    private void releaseAll(IntegratedServer running, ServerSide side) {
        ServerLevel nether = running.getLevel(Level.NETHER);
        if (nether == null) {
            return;
        }
        long now = MonotonicTime.millis();
        abandoned.values().removeIf((long at) -> now - at > UNWIND_MILLIS);
        LongIterator waiting = side.waiting.iterator();
        while (waiting.hasNext()) {
            long chunk = waiting.nextLong();
            abandoned.put(chunk, now);
            removeTicket(nether.getChunkSource(), new ChunkPos(PackedXZ.x(chunk), PackedXZ.z(chunk)));
        }
        side.waiting.clear();
        side.since.clear();
    }

    /**
     * サーバースレッドで、ワールドを閉じる処理に入る直前に1度。頼んだ生成を終わらせてから保存へ渡す。
     *
     * <p>1.21以降のバニラは、降ろしかけたチャンクが隣の生成のために呼び戻されると、降ろす処理を「生成が終わるまで
     * 積み直す」形で残す。普段は1tickの時間で打ち切られるが、閉じるときの{@code ChunkMap#processUnloads}には打ち切りが
     * 無い。生成はサーバースレッドの番を待ち、サーバースレッドは積み直しを回し続けて、「ワールドを保存中」のまま
     * 止まる（実機のスレッドダンプで確認）。先読みは札の付け外しを続けるので、この形を作りやすい。
     */
    void settle(MinecraftServer stopping) {
        ServerLevel nether = stopping.getLevel(Level.NETHER);
        long began = MonotonicTime.millis();
        LongOpenHashSet unfinished = new LongOpenHashSet(requested.waiting);
        abandoned.long2LongEntrySet().forEach(entry -> {
            if (began - entry.getLongValue() <= UNWIND_MILLIS) {
                unfinished.add(entry.getLongKey());
            }
        });
        requested = new ServerSide();
        abandoned.clear();
        boolean everRequested = requestedAny;
        requestedAny = false;
        if (nether == null || !everRequested) {
            return;
        }
        ServerChunkCache cache = nether.getChunkSource();
        int asked = unfinished.size();
        long[] tickets = unfinished.toLongArray();
        for (long chunk : tickets) {
            // 札が残っているチャンクには重ねても1枚のまま
            addTicket(cache, new ChunkPos(PackedXZ.x(chunk), PackedXZ.z(chunk)));
        }
        while (!unfinished.isEmpty() && MonotonicTime.millis() - began < SETTLE_MILLIS) {
            if (cache.pollTask()) {
                continue;
            }
            unfinished.removeIf((long chunk) -> cache.getChunkNow(PackedXZ.x(chunk), PackedXZ.z(chunk)) != null);
            LockSupport.parkNanos(1_000_000L);
        }
        for (long chunk : tickets) {
            removeTicket(cache, new ChunkPos(PackedXZ.x(chunk), PackedXZ.z(chunk)));
        }
        // チャンクが出来ても、生成が周りのチャンクを手放すのはその後。手放す前に保存へ渡すと上の形で止まる。
        // 頼んだ分が全部届いていても残っていることがあるので、待つものが無くても飛ばさない
        long quietSince = MonotonicTime.millis();
        while (MonotonicTime.millis() - quietSince < QUIET_MILLIS && MonotonicTime.millis() - began < SETTLE_MILLIS) {
            if (cache.pollTask()) {
                quietSince = MonotonicTime.millis();
            } else {
                LockSupport.parkNanos(1_000_000L);
            }
        }
        if (unfinished.isEmpty()) {
            LOGGER.debug("XaeroNav: finished generating {} nether chunks before the world closes ({}ms)", asked,
                    MonotonicTime.millis() - began);
        } else {
            LOGGER.warn("XaeroNav: {} of {} nether chunks were still generating when the world closed", unfinished.size(),
                    asked);
        }
    }

    private static void addTicket(ServerChunkCache cache, ChunkPos pos) {
        //? if <1.21.5 {
        cache.addRegionTicket(TICKET, pos, 0, pos);
        //?} else {
        /*cache.addTicketWithRadius(TICKET, pos, 0);
        *///?}
    }

    private static void removeTicket(ServerChunkCache cache, ChunkPos pos) {
        //? if <1.21.5 {
        cache.removeRegionTicket(TICKET, pos, 0, pos);
        //?} else {
        /*cache.removeTicketWithRadius(TICKET, pos, 0);
        *///?}
    }

    /**
     * 2ブロックおきの柱を論理高さの上から辿り、頭上に{@link #HEADROOM}マス以上の空きがある面を床として抜く
     * （柱あたり最大{@link #MAX_LAYERS}枚、溶岩の面は溶岩印つき）。benchの{@code XaeroMapModel#scanColumn}と同じ規則。
     */
    private static long[] floors(LevelChunk chunk, int chunkX, int chunkZ, ServerLevel level) {
        int top = net.prason.xaeronav.util.GameCompat.minBuildHeight(level) + level.dimensionType().logicalHeight() - 1;
        int bottom = net.prason.xaeronav.util.GameCompat.minBuildHeight(level);
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        LongArrayList found = new LongArrayList();
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        for (int dx = Math.floorMod(-baseX, SAMPLE_STEP); dx < 16; dx += SAMPLE_STEP) {
            for (int dz = Math.floorMod(-baseZ, SAMPLE_STEP); dz < 16; dz += SAMPLE_STEP) {
                int x = baseX + dx;
                int z = baseZ + dz;
                int air = 0;
                int layers = 0;
                for (int y = top; y >= bottom && layers < MAX_LAYERS; y--) {
                    long cell = CellData.flagsOf(chunk.getBlockState(at.set(x, y, z)));
                    if (CellData.passableEmpty(cell)) {
                        air++;
                        continue;
                    }
                    if (air >= HEADROOM) {
                        found.add(NetherVoxelGuide.packFloor(x, z, y, CellData.lava(cell)));
                        layers++;
                    }
                    air = 0;
                }
            }
        }
        return found.toLongArray();
    }

    /**
     * 窓の縁の値を持つノードを向き（30度刻み）ごとに「幾何下限で寄る値段＋その点の値」の最小で選び、良い順に
     * {@link #BEAMS}本（互いに60度以上離す）。出口から目的地への線分をチャンク座標で並べて返す。
     */
    private static double[] beamsFrom(WindowField field, BlockPos player, BlockPos goal) {
        double[] best = new double[BEAM_BINS];
        int[][] at = new int[BEAM_BINS][];
        Arrays.fill(best, Double.POSITIVE_INFINITY);
        int edge = field.radius() - 8;
        field.forEachLatticeValue(2, (x, y, z, value) -> {
            if (Math.max(Math.abs(x - field.centerX()), Math.abs(z - field.centerZ())) < edge || !Double.isFinite(value)) {
                return;
            }
            double f = value + Heuristic.estimate(player.getX(), player.getY(), player.getZ(), x, y, z);
            double angle = Math.atan2(z - player.getZ(), x - player.getX());
            int bin = Math.floorMod((int) Math.floor((angle + Math.PI) / (2 * Math.PI) * BEAM_BINS), BEAM_BINS);
            if (f < best[bin]) {
                best[bin] = f;
                at[bin] = new int[] {x, z};
            }
        });
        Integer[] order = new Integer[BEAM_BINS];
        for (int i = 0; i < BEAM_BINS; i++) {
            order[i] = i;
        }
        Arrays.sort(order, Comparator.comparingDouble(i -> best[i]));
        List<Integer> chosen = new ArrayList<>();
        for (int i : order) {
            if (at[i] == null || chosen.size() >= BEAMS) {
                continue;
            }
            boolean far = true;
            for (int c : chosen) {
                int d = Math.floorMod(i - c, BEAM_BINS);
                if (Math.min(d, BEAM_BINS - d) < 2) {
                    far = false;
                }
            }
            if (far) {
                chosen.add(i);
            }
        }
        double[] segments = new double[chosen.size() * 4];
        for (int c = 0; c < chosen.size(); c++) {
            int[] e = at[chosen.get(c)];
            segments[c * 4] = e[0] / 16.0;
            segments[c * 4 + 1] = e[1] / 16.0;
            segments[c * 4 + 2] = goal.getX() / 16.0;
            segments[c * 4 + 3] = goal.getZ() / 16.0;
        }
        return segments;
    }

    private static double beamDistanceSq(double x, double z, double[] segments) {
        double best = Double.POSITIVE_INFINITY;
        for (int b = 0; b + 3 < segments.length; b += 4) {
            double sx = segments[b];
            double sz = segments[b + 1];
            double vx = segments[b + 2] - sx;
            double vz = segments[b + 3] - sz;
            double lenSq = vx * vx + vz * vz;
            double t = lenSq <= 0.0 ? 0.0 : Math.max(0.0, Math.min(1.0, ((x - sx) * vx + (z - sz) * vz) / lenSq));
            double px = sx + t * vx - x;
            double pz = sz + t * vz - z;
            best = Math.min(best, px * px + pz * pz);
        }
        return best;
    }
}
