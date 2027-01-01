package net.prason.xaeronav.client;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.apache.logging.log4j.LogManager;
import org.jspecify.annotations.Nullable;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.prason.xaeronav.config.GuideEdgeCache;
import net.prason.xaeronav.config.RoutingMode;
import net.prason.xaeronav.config.XaeroNavConfig;
import net.prason.xaeronav.pathfinding.astar.CostToGo;
import net.prason.xaeronav.pathfinding.navgraph.FarField;
import net.prason.xaeronav.pathfinding.navgraph.LearnedFar;
import net.prason.xaeronav.pathfinding.navgraph.LoadedArea;
import net.prason.xaeronav.pathfinding.navgraph.NavGraph;
import net.prason.xaeronav.pathfinding.navgraph.WindowField;
import net.prason.xaeronav.pathfinding.navgraph.WindowRides;
import net.prason.xaeronav.pathfinding.world.ChunkView;
import net.prason.xaeronav.pathfinding.world.MovementOptions;
import net.prason.xaeronav.pathfinding.world.SearchBounds;
import net.prason.xaeronav.util.ChangeGate;
import net.prason.xaeronav.util.MonotonicTime;
import net.prason.xaeronav.util.GameCompat;
import net.prason.xaeronav.util.DaemonThreads;
import net.prason.xaeronav.util.PackedXZ;

/**
 * 航法グラフのガイドの作りかけ・出来上がりを持つ。
 *
 * <p>読み込み済みの窓の中を、探索と同じ移動生成でセクションごとに組み（{@link NavGraph}）、目的地までの残りコストを
 * 逆Dijkstraで作る（{@link WindowField}）。窓の中は正確なので、探索は目的地をそのまま重み1.0で狙える
 * （歩き通しの実測: 広域長距離1.016/1.030倍・エンド1.013/1.029倍・ネザー1.013/1.023倍。層1の中間目標へ寄る探索は
 * 1.067/1.165・1.122/未到達、3D粗層だけのネザーは1.048/1.104）。
 *
 * <p>スレッドの境目は{@link NetherVoxelGuide}と同じ形——メインスレッドでチャンクの参照だけを集め、組むのはワーカー。
 * 組み上がるまでは{@code null}を返し、呼び出し側は従来の探索で進む。
 */
final class NavGraphGuide {

    private static final Logger LOGGER = LogManager.getLogger();

    /**
     * 値の出どころ（{@link #origin}）を含む診断ログを組み立てて出すスレッド。{@link #origin}はガイドの辺を下るので、
     * メインスレッドで組むと継ぎ足しの受け取りが数十ms止まる。ガイドは組み上がった後は変わらず、探索スレッドからも
     * 読まれているので、別スレッドから読んでよい。
     */
    private static final ExecutorService DIAGNOSTIC_LOG = DaemonThreads.singleThread("xaeronav-diagnostic-log");

    /** {@link #origin}を使うログを{@link #DIAGNOSTIC_LOG}で出す。 */
    static void logOffThread(Runnable log) {
        DIAGNOSTIC_LOG.execute(log);
    }

    /**
     * 窓の半径（ブロック）。探索の箱もこれで切ること——窓の外ではガイドが層1か幾何の推定に落ちるので、
     * 箱と窓がずれると測っていない探索になる。
     */
    static int window(int renderRadius) {
        return Math.min(NavGraphWindow.BLOCKS, renderRadius);
    }

    /**
     * 組み立てに失敗したら、これだけ組み直さない。失敗する条件（メモリ不足など）はすぐには変わらないので、待たずにやり直すと
     * 案内を待っている間は毎tick、チャンク集め（メインスレッド）と窓全体の組み立てを繰り返す。
     */
    private static final long FAILURE_BACKOFF_MILLIS = 30_000L;

    /**
     * 区画をまたぐ辺を覚えるか（{@link GuideEdgeCache}）。自動は窓224を使えるヒープかどうかで決める——
     * 覚える分（最大約40MB）は窓224の最大約270MBに重なり、狭い窓に落とすほどのヒープには余裕が無い。
     */
    static boolean keepCrossEdges(GuideEdgeCache setting) {
        return switch (setting) {
            case AUTO -> !NavGraphWindow.narrowed();
            case ON -> true;
            case OFF -> false;
        };
    }

    /**
     * 組んだ中心からこれだけ歩いたら組み直す。組み直しは帯の組み足し（0.02〜0.3秒）とガイド作り（0.5〜1.3秒）で、
     * 組んでいる間は次を始めないので、実際の遅れはこれに組み直しの間に歩く分が足される。
     *
     * <p>窓224の歩き通しの模型（全8地形36本、真値比の最悪、構築＋ガイドのCPU時間）:
     * <ul>
     * <li>8: 遅れ無しと同じ経路。窓160の頃は16で1本が1.030→1.101倍に落ちた（窓の縁が区間の始点と噛み合う位相で外れる）</li>
     * <li>48: 全体の最悪は同じ1.083、地中始点1.018→1.030・溶岩の海1.019→1.025。CPUは-57%（ガイドがほぼ4分の1になる）</li>
     * <li>96: 広域1.018→1.024。CPUは-66%。この先は新しく窓に入るセクションの構築が支配して頭打ち</li>
     * </ul>
     * 模型は組み直しを待ってから歩くので、組み直しの間に古いガイドで歩く遅れは入っていない。
     */
    private static int rebuildMoveBlocks(RoutingMode mode) {
        return switch (mode.resolved()) {
            case QUALITY -> 8;
            case BALANCED -> 48;
            case LIGHT -> 96;
            case AUTO -> throw new AssertionError("resolved() never returns AUTO");
        };
    }

    /** 詰まったときに捨てるチャンクの半径。掘る・置くはたいてい自分の足元で起きる。 */
    private static final int STALL_INVALIDATE_CHUNKS = 1;

    /**
     * 詰まったことによる組み直しの下限間隔。詰まりは同じ場所で何度も続くので、間引かないと
     * 足元の数百セクションを探索のたびに組み直すことになる。
     */
    private static final long STALL_REBUILD_INTERVAL_MILLIS = 15_000L;

    /** 初回の並列度。メインスレッド（描画）に1コア残す。組み上がるまでは案内が出ないので、待たせる時間を優先する。 */
    private static final int WORKERS = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

    /**
     * 歩きながらの組み直しの並列度。{@link Thread#MIN_PRIORITY}はmacOS・Linuxでは効かないので、全コアで組むと描画と
     * 内蔵サーバーのスレッドを押しのける（実機: 10コア（高性能4）で8ブロックごとに9本が張り付き、歩いていて重かった）。
     * 組み直しの間も古いガイドで探せるので、半分で遅れても案内は途切れない。
     */
    private static final int REBUILD_WORKERS = Math.max(1, Runtime.getRuntime().availableProcessors() / 2 - 1);

    /** 軽量モードは組み直しを1本で回し、描画と内蔵サーバーへ回すコアを最大にする。組み直しが遅れても古いガイドで探せる。 */
    private static int rebuildWorkers(RoutingMode mode) {
        return mode.resolved() == RoutingMode.LIGHT ? 1 : REBUILD_WORKERS;
    }

    /**
     * この目的地のガイドが無いうちは、窓の中で目的地の側の縁へ寄せた小さい正方形（半径は窓の7分のこれ）を先に組んで
     * ガイドを出し、続けて窓全体を組む（{@link NavGraph#aheadCenter}）。窓224なら160で、セクションは約半分。
     *
     * <p>初回の構築は少コアでは数秒〜十数秒かかり、その間は最初の線が出ない（2コアの実測: ネザーの罠の地形で
     * 15.6〜21.7秒 → 先出しで9.4〜13.5秒。窓全体が組み上がるまでの合計は2〜10%延びる。組み上がったガイドは先出し無しと同じ）。
     * 歩き通しの模型（全8地形36本）では、160で32本が先出し無しと同じ経路、溶岩の海の2本で描き変わりが1回ずつ増えただけ。
     * 128では目的地の側でも縁が近すぎ、地中始点で1.002→1.366倍・ネザーで最悪1.476倍に落ちた。
     * 組む量を減らすときは半径ではなく、道に関わらないセクションを飛ばす（{@link NavGraph#refreshAhead}）。
     */
    private static final int AHEAD_RADIUS_SEVENTHS = 5;

    /**
     * 現世で先に組むセクションを選ぶ余裕（{@link NavGraph#AHEAD_SLACK_TICKS}の代わり）。地表は見えているので推定の外れが小さく、
     * 保存地形の14本すべてで500と同じ線のまま組む量が4分の3になった。ネザーで200にすると、溶岩の海で1,400tick遠回りする線が出た。
     */
    private static final double SURFACE_SLACK_TICKS = 200.0;

    /**
     * JITを温めるために組む窓の半径。初回の組み立ては、JITが冷えたままだと温まった後の2.5倍かかる（実機の保存地形で
     * 2.3〜2.7秒 → 0.9秒）。半径64を1回組んでおくと初回が約28%縮み、128に広げても縮み方は変わらなかった。
     */
    private static final int WARM_UP_WINDOW = 64;

    /**
     * 温めで、先出しのガイド（{@link NavGraph#refreshAhead}）を作る回数。窓全体のガイドとは確定させる順番の計算が違い、
     * 窓を組むだけでは温まらない（起動後1回目のガイドが実機で328〜501ms → 205〜219ms。40回にしても縮み方は同じ）。
     */
    private static final int WARM_UP_AHEAD_GUIDES = 12;

    /** 先出しのガイドを温めるときに置く、仮の目的地までの距離（ブロック）。窓の外なら何でもよい。 */
    private static final int WARM_UP_GOAL_BLOCKS = 1_000;

    /** 温めの並列度。ワールドに入った直後はチャンクの読み込みと描画で忙しいので、全力では組まない。 */
    private static final int WARM_UP_WORKERS = 2;

    /** 目的地が無くなってから（地図を開いてから）この間はグラフを残す。置き直しと、地図を閉じてからの指定に間に合う長さ。 */
    private static final long KEEP_IDLE_MILLIS = 30_000L;

    /** {@link #releaseWhenIdle}がグラフを手放す時刻。0なら手放し済み。メインスレッドだけが触る。 */
    private long releaseAtMillis;

    /** 温めたか。温まったコードはワールドを移っても残るので、1回のゲームにつき1回で足りる。 */
    private static final AtomicBoolean WARMED_UP = new AtomicBoolean();

    /** 実機のログを出す間隔。組み直しは歩くたびに走るので、毎回出すと洪水になる。 */
    private static final long LOG_INTERVAL_MILLIS = 10_000L;

    /** 負荷の集計（{@link Load}）を出す間隔。 */
    private static final long LOAD_LOG_INTERVAL_MILLIS = 300_000L;

    /** 組み立ての段取りを回す1本。探索用のワーカーを塞がないよう分ける。 */
    private final ExecutorService coordinator = DaemonThreads.singleThread("xaeronav-navgraph");

    /**
     * セクションを並べて組む手。段取りの1本も手を動かすので、これは1本少ない。優先度は描画より後に回す——
     * 組み上がりが遅れても探索は従来どおり進むが、フレームが落ちると遊べない。
     */
    private final @Nullable ExecutorService pool = WORKERS <= 1 ? null
            : DaemonThreads.fixedPool("xaeronav-navgraph", WORKERS - 1);

    private final AtomicLong generation = new AtomicLong();
    private final ChangeGate<Boolean> logGate = new ChangeGate<>();

    /**
     * どの条件に対するグラフか。ここが変われば捨てて組み直す——辺は掘れるか・置けるかで変わり
     * （{@link ChunkView}が移動生成に渡す）、奈落の上の橋は目的地へ向かう向きにしか張られない。
     */
    /** @param floored 航法グラフの下端をプレイヤーと目的地の高さで切るか（{@link NavGraph#floorBelow}） */
    /**
     * @param rides トロッコの手の材料。辺には効かない（{@link #sameEdges}）が、変わったらガイドを組み直す
     * @param levelId  ワールドの見分け。同じ次元名の別のワールドへ入り直したとき、残しておいたグラフを使わない
     * @param learning 窓の外の推定の覚え方（{@link Far#learning}）。辺には効かないが、変わったら古い窓は使わない——
     *                 ネザーの先読み生成を案内の途中で切り替えると、倍率と覚え方の違う窓のまま縁で終える探索が走る
     */
    private record Key(int levelId, ResourceKey<Level> dimension, BlockPos goal, MovementOptions options,
                       boolean canPlaceBlocks, int window, int minY, int maxY, boolean floored,
                       WindowRides rides, LearnedFar.Mode learning) {

        /**
         * {@code other}で組んだ{@code graph}の辺がこの条件でも同じになるか。目的地の高さは辺に効かず、列は奈落に当たった
         * グラフでだけ効く（{@link NavGraph#dependsOnGoal}）。
         */
        boolean sameEdges(@Nullable Key other, NavGraph graph) {
            return other != null && levelId == other.levelId && dimension.equals(other.dimension)
                    && (sameColumn(other) || !graph.dependsOnGoal()) && options.equals(other.options)
                    && canPlaceBlocks == other.canPlaceBlocks && window == other.window && minY == other.minY
                    && maxY == other.maxY;
        }

        boolean sameColumn(Key other) {
            return goal.getX() == other.goal.getX() && goal.getZ() == other.goal.getZ();
        }
    }

    /**
     * @param farSource 窓の外の推定の出どころ（{@link Far#source}）。どの推定で組んだ窓かを見るためのもの
     * @param partial   最初の組み立てで先に出す、目的地へ寄せた小さい窓（{@link #AHEAD_RADIUS_SEVENTHS}）か、
     *                  チャンクが届き切っていないので縮めた窓（{@link ShrunkWindow}）
     */
    private record Built(Key key, BlockPos center, WindowField field, @Nullable Object farSource, boolean partial) {
    }

    /**
     * 窓の外の推定の出どころ。{@code source}が同じ間は作り直さない（層1の逆Dijkstraは地図全体を回すので、組み直しのたびには払わない）。
     *
     * @param name ログに出す名前
     * @param make 段取りの1本で呼ぶ
     * @param forwardOnly 組み直すたびに、窓の中心より推定の上で目的地から遠い縁を種から外す（{@link FarField#forwardOf}）
     * @param learning 組んだ窓の値を覚えて、後の窓の外の推定を底上げする（{@link LearnedFar}）。推定が過小なネザーの3D粗層だけ。
     *                 覚え方が変わったら覚えた値を捨て、外の推定も作り直す（{@code make}の倍率も覚え方と一緒に変わる）
     * @param provisional 地図の読み込みがまだ終わっていない。まもなく差し替わるので、最初の線はそれを待ってから作る
     *                    （{@link #FAR_WAIT_MILLIS}）
     */
    record Far(String name, Object source, Supplier<FarField> make, boolean forwardOnly, LearnedFar.Mode learning,
               boolean provisional) {

        boolean learns() {
            return learning != LearnedFar.Mode.NONE;
        }
    }

    /**
     * 3D粗層を窓の外の推定に使うときに掛ける倍率。
     *
     * <p>床のつながり（{@code VoxelTerrain#connectFloors}）を入れる前の3D粗層は壁や崖を疾走で抜ける値段で、真の残りの0.77倍前後に
     * 縮んでいたので1.3倍していた。つながりを入れると縮みが減り、1.3倍のままでは推定が真値を超える所が出る（溶岩の海で窓の端の登りを
     * 払って入り、最適の1.29倍）。実測（ネザー長距離12本・既存の地形10本）で1.15倍でも同じ悪化が出て、1.0倍で消えた。
     */
    static final double VOXEL_FAR_SCALE = 1.0;

    /**
     * 先読み生成中のネザーで3D粗層に掛ける倍率。差分を覚える（{@link LearnedFar.Mode#RESIDUAL}）ときだけ使う。
     * 覚えた差が付くのは窓が通った所だけなので、まだ通っていない側の出口は素の推定のまま安く見える。1.1倍でその偏りを埋める。
     * bench（4種48本、先読み50/秒・100/秒）で1.15倍は1本が1.1倍を超え、差分を覚えずに倍率だけ上げても出口は変わらなかった
     */
    static final double PREFETCH_VOXEL_FAR_SCALE = 1.1;

    /**
     * チャンクが届き切っていないときに組む窓の、いちばん小さい半径。これも届いていなければ組まずに待つ。
     */
    private static final int MIN_LOADED_WINDOW = 64;

    /** 縮めて組んだ窓は、届いた範囲がこれだけ広がったら組み直す。 */
    private static final int LOADED_WINDOW_GROWTH = 48;

    /** チャンクが届き切っていないので縮めて組んだ窓。{@code radius}が0なら、まだ組めるほど届いていない。 */
    private record ShrunkWindow(Key key, BlockPos center, int radius) {
    }

    /**
     * 最初の線のガイドを作る前に、読み込み中の地図が推定へ入るのを待つ上限。区画を組んでいる間に届くことが多いので、
     * 待つのは組み終えても届いていないときだけ。
     */
    private static final long FAR_WAIT_MILLIS = 2_000L;

    /** {@link #forGoal}へ最後に渡された窓の外の推定。組んでいる間に差し替わったら、ガイドはこちらで作る。 */
    private record Latest(Key key, @Nullable Far far) {
    }

    private volatile @Nullable Latest latestFar;

    private volatile @Nullable Built built;
    private volatile boolean building;
    // 高さの寄せ直しの後。経路は出たままなので、ガイドが無くても全力で組む理由が無い
    private volatile boolean retargeted;
    // 縮めて組んだ窓。チャンクが届いたら動いていなくても組み直す。メインスレッドだけが触る
    private @Nullable ShrunkWindow shrunk;
    // 推定を待つ間に組み始めた目的地（prepareFor）。メインスレッドだけが触る
    private @Nullable BlockPos preparedFor;
    // 直近の探索が前進できなかった。ワーカースレッド（whenComplete）が立て、forGoalが落とす
    private volatile boolean stalled;
    private long nextStallRebuildMillis;
    // 継ぎ足しが窓の縁で止まったまま、プレイヤーが経路の末端に迫っている。Extendが立て、startが落とす
    private volatile boolean edgeStarved;
    // 組み立ての失敗から立ち直るまでの時刻と、続けて失敗した回数。完了を受けるスレッドが書き、forGoalが読む
    private volatile long retryAfterMillis;
    private volatile int failures;

    /** 段取りの1本だけが触る。 */
    private final Load load = new Load();

    NavGraphGuide() {
        if (RoutingMode.AUTO.resolved() != RoutingMode.QUALITY) {
            LOGGER.info("XaeroNav: this PC has {} threads, so the routing mode Auto uses {} (the nav graph is rebuilt "
                            + "less often while you walk). Choose Quality in the settings to always use it",
                    Runtime.getRuntime().availableProcessors(), RoutingMode.AUTO.resolved());
        }
        if (NavGraphWindow.narrowed()) {
            LOGGER.info("XaeroNav: max heap {}MB is below {}MB, so the nav graph window is narrowed to {} blocks "
                            + "(routes get slightly worse). Allocate 3GB or more to Minecraft to use {} blocks",
                    Runtime.getRuntime().maxMemory() >> 20, NavGraphWindow.WIDE_MIN_HEAP_BYTES >> 20,
                    NavGraphWindow.BLOCKS, NavGraphWindow.WIDE_BLOCKS);
        }
    }

    /** 学ぶのは段取りの1本だけ。倍率はどこから読んでもよい。 */
    private final FarScaleCalibration farScale = new FarScaleCalibration();

    /** 段取りの1本だけが触る。 */
    private @Nullable NavGraph graph;
    private @Nullable Key graphKey;
    private @Nullable Object farSource;
    private volatile boolean rebuildRequested;
    private FarField far = FarField.UNKNOWN;
    /** 段取りの1本だけが触る。目的地とグラフの条件と覚え方が同じ間だけ覚える。 */
    private LearnedFar learned = new LearnedFar(LearnedFar.Mode.ABSOLUTE);

    /**
     * 今の目的地のガイド。無ければ組み始めて{@code null}を返す。<b>メインスレッドから呼ぶこと。</b>
     *
     * @param far 窓の外の推定。{@code null}なら目的地までの直線距離（目的地が窓の外のときだけ置く）
     * @return 組み直し中でも、同じ条件の古いガイドがあればそれ
     */
    @Nullable WindowField forGoal(Level level, Player player, BlockPos goal, int renderRadius, MovementOptions options,
                                  @Nullable Far far, WindowRides rides) {
        BlockPos at = player.blockPosition();
        Key key = key(level, player, at, goal, renderRadius, options, rides,
                far == null ? LearnedFar.Mode.NONE : far.learning());
        latestFar = new Latest(key, far);
        RoutingMode mode = XaeroNavConfig.INSTANCE.routingMode().resolved();
        Built current = built;
        boolean usable = current != null && current.key().equals(key);
        boolean moved = !usable || Math.max(Math.abs(at.getX() - current.center().getX()),
                Math.abs(at.getZ() - current.center().getZ())) >= rebuildMoveBlocks(mode);
        boolean stallRebuild = stalled && MonotonicTime.millis() >= nextStallRebuildMillis;
        boolean edgeRebuild = edgeStarved && usable && Math.max(Math.abs(at.getX() - current.center().getX()),
                Math.abs(at.getZ() - current.center().getZ())) >= rebuildMoveBlocks(RoutingMode.QUALITY);
        if (edgeRebuild && !moved && !building) {
            LOGGER.debug("XaeroNav: rebuilding the nav graph early because the path end is at the window edge "
                    + "(moved {} of {} blocks, player={})", Math.max(Math.abs(at.getX() - current.center().getX()),
                    Math.abs(at.getZ() - current.center().getZ())), rebuildMoveBlocks(mode), at.toShortString());
        }
        if (shrunk != null && shrunk.key().equals(key) && shrunk.radius() == 0) {
            // まだ組めていない窓を、届くまで毎tick試さない
            moved = Math.max(Math.abs(at.getX() - shrunk.center().getX()), Math.abs(at.getZ() - shrunk.center().getZ()))
                    >= rebuildMoveBlocks(mode);
        }
        if ((moved || stallRebuild || edgeRebuild || rebuildRequested || windowCanGrow(level))
                && !building && !failedRecently()) {
            rebuildRequested = false;
            start(level, player, key, at, far, mode);
        }
        return usable ? current.field() : null;
    }

    /**
     * 縮めて組んだ窓を広げられるだけのチャンクが届いたか。{@link #forGoal}は探索を投げるときにしか呼ばれず、線が窓の縁で止まって
     * 立ち止まっていると次が来ないので、毎tick見て真なら呼ぶこと。
     */
    boolean windowCanGrow(Level level) {
        ShrunkWindow current = shrunk;
        if (current == null || building || failedRecently()) {
            return false;
        }
        int window = current.key().window();
        int wanted = current.radius() == 0 ? Math.min(MIN_LOADED_WINDOW, window)
                : Math.min(window, current.radius() + LOADED_WINDOW_GROWTH);
        return loadedRadius(current.center(), window, chunkLoaded(level)) >= wanted;
    }

    private static LoadedArea.ChunkLoaded chunkLoaded(Level level) {
        return (x, z) -> level.getChunkSource().getChunkNow(x, z) != null;
    }

    private static Key key(Level level, Player player, BlockPos at, BlockPos goal, int renderRadius,
                           MovementOptions options, WindowRides rides, LearnedFar.Mode learning) {
        int window = window(renderRadius);
        int minY = GameCompat.minBuildHeight(level);
        int maxY = GameCompat.maxBuildHeight(level) - 1;
        int logicalTop = minY + level.dimensionType().logicalHeight() - 1;
        if (level.dimensionType().hasCeiling() && at.getY() <= logicalTop && goal.getY() <= logicalTop) {
            // ネザーの岩盤の天井より上は、下から掘って入れない（岩盤は掘れない）。そこを組むと窓のセクションが倍になり、
            // 天井の上の平らな岩盤一面がノードになる（実機: 7,056セクション・初回構築7.2秒）
            maxY = logicalTop;
        }
        // ネザーは通路が縦に積まれていて下の層を通る経路が普通にある。エンドはもともと島だけでノードが少ない
        boolean floored = !level.dimensionType().hasCeiling() && level.dimension() != Level.END;
        return new Key(System.identityHashCode(level), level.dimension(), goal, options,
                canPlaceBlocks(player, options), window, minY, maxY, floored, rides, learning);
    }

    /**
     * 次の{@link #forGoal}で、動いていなくても組み直す。窓の外の推定（3D粗層）を差し替えたのに、立ち止まって
     * 待っている間は移動の引き金が立たないため（{@link NetherPrefetch#holdFirstPlan}）。
     */
    void requestRebuild() {
        rebuildRequested = true;
    }

    /** 組み立てに失敗して、組み直しを見合わせている間か。この間は組み上がりを待たずに従来の探索で進めること。 */
    boolean failedRecently() {
        return MonotonicTime.millis() < retryAfterMillis;
    }

    /**
     * いま出来上がっている、この目的地のガイド。組み直しは始めない。{@link #forGoal}と違って条件（持ち物・設定）は照合しないので、
     * 引いてある経路を見直すことにだけ使う。
     */
    @Nullable WindowField latest(BlockPos goal) {
        Built current = built;
        return current != null && current.key().goal().equals(goal) ? current.field() : null;
    }

    /** いま出来上がっている、この目的地のプレイヤー中心の窓（先に出す小さい窓でも、縮めた窓でもないもの）。無ければ{@code null}。 */
    @Nullable WindowField latestFull(BlockPos goal) {
        Built current = built;
        return current != null && !current.partial() && current.key().goal().equals(goal) ? current.field() : null;
    }

    /** いま出来上がっている、この目的地の{@link #latestFull}が、目的地から遠ざかる奈落の橋も見込んで組まれたか。 */
    boolean latestBridgesBackwards(BlockPos goal) {
        Built current = built;
        return current != null && !current.partial() && current.key().goal().equals(goal)
                && current.key().options().backwardVoidBridges();
    }

    /** いま出来上がっている、この目的地のガイドが、窓の外を何で見積もって組まれたか（{@link Far#source}）。無ければ{@code null}。 */
    @Nullable Object latestFarSource(BlockPos goal) {
        Built current = built;
        return current != null && current.key().goal().equals(goal) ? current.farSource() : null;
    }

    /**
     * 到着時間の表示で、ガイドの窓の外の推定に掛ける倍率（{@link FarScaleCalibration}）。探索には使わないこと。
     */
    double farScaleForDisplay() {
        return farScale.scale();
    }

    /**
     * {@code from}のガイドの値がどこから来たか（{@link WindowField#descend}）を1語で。経路の向きを決めたのが
     * 窓の中の実費か、窓の縁で読んだ外の推定かを、実機のログで見分けるためのもの。
     */
    static String origin(CostToGo guide, BlockPos from) {
        if (!(guide instanceof WindowField field)) {
            return "not a nav graph";
        }
        WindowField.Descent descent = field.descend(from.getX(), from.getY(), from.getZ());
        if (descent == null) {
            return "not a node";
        }
        if (descent.reachedGoal()) {
            return "goal (inside window %d)".formatted(Math.round(descent.inside()));
        }
        BlockPos exit = descent.exit();
        BlockPos goal = field.goal();
        return "edge %s (inside window %d + outside estimate %d, straight line from edge to goal %d)".formatted(
                exit.toShortString(),
                Math.round(descent.inside()), Math.round(descent.outside()),
                Math.round(Math.hypot(exit.getX() - goal.getX(), exit.getZ() - goal.getZ())));
    }

    /** 持ち物は毎回見る。置けるブロックを拾った・使い切ったで橋の辺が生えたり消えたりする。 */
    private static boolean canPlaceBlocks(Player player, MovementOptions options) {
        return options.bridgingEnabled()
                && (GameCompat.abilities(player).instabuild || ChunkView.countPlaceableBlocks(player) > 0);
    }

    /**
     * 直近の探索が前進できなかったことを伝える。足元のチャンクを捨てて組み直す——ブロック更新を拾っていないので、
     * 掘った・置いた場所の辺は古いまま残る（自分が歩いた跡の掘削・設置は、歩き通しの模型でも古いまま測って質は落ちていない）。
     *
     * <p><b>ワーカースレッドから呼ばれる</b>（探索の{@code whenComplete}）。
     */
    /**
     * まだ目的地が無いうちに、プレイヤーの周りの小さな窓を1回組んで捨て、JITを温める。<b>メインスレッドから呼ぶこと。</b>
     * 結果は使わないので、目的地は仮の点でよい。目的地が決まって本番の組み立てが始まったら打ち切られる（世代が進む）。
     */
    void warmUp(Level level, Player player, MovementOptions options) {
        if (WARMED_UP.getAndSet(true)) {
            return;
        }
        BlockPos at = player.blockPosition();
        int minY = GameCompat.minBuildHeight(level);
        int maxY = GameCompat.maxBuildHeight(level) - 1;
        if (level.dimensionType().hasCeiling()) {
            maxY = Math.min(maxY, minY + level.dimensionType().logicalHeight() - 1);
        }
        SearchBounds bounds = new SearchBounds(at.getX() - WARM_UP_WINDOW, minY, at.getZ() - WARM_UP_WINDOW,
                at.getX() + WARM_UP_WINDOW, maxY, at.getZ() + WARM_UP_WINDOW);
        ChunkView view = ChunkView.capture(level, player, bounds, options);
        BlockPos goal = at.offset(WARM_UP_WINDOW, 0, WARM_UP_WINDOW);
        int graphMinY = minY;
        int graphMaxY = maxY;
        long myGeneration = generation.get();
        CompletableFuture.runAsync(() -> {
                    long began = MonotonicTime.millis();
                    LoadedArea loaded = LoadedArea.chunks(at.getX(), at.getZ(), WARM_UP_WINDOW, view::chunkLoaded);
                    BooleanSupplier cancelled = () -> generation.get() != myGeneration;
                    NavGraph small = new NavGraph(goal, graphMinY, graphMaxY);
                    NavGraph.Refreshed warmed = small.refresh(view::forGraphBuild, at.getX(), at.getZ(), WARM_UP_WINDOW,
                            loaded, FarField.straightLineTo(goal), pool, WARM_UP_WORKERS, cancelled);
                    for (int i = 0; warmed != null && i < WARM_UP_AHEAD_GUIDES; i++) {
                        BlockPos far = at.offset((i & 1) == 0 ? WARM_UP_GOAL_BLOCKS : -WARM_UP_GOAL_BLOCKS, 0,
                                (i & 2) == 0 ? WARM_UP_GOAL_BLOCKS : -WARM_UP_GOAL_BLOCKS);
                        if (small.refreshAhead(view::forGraphBuild, at.getX(), at.getZ(), WARM_UP_WINDOW, loaded,
                                FarField.straightLineTo(far), WindowRides.NONE, at, pool, WARM_UP_WORKERS,
                                cancelled) == null) {
                            warmed = null;
                        }
                    }
                    LOGGER.info("XaeroNav: nav graph warm-up ({}ms, {})", MonotonicTime.millis() - began,
                            warmed == null ? "stopped because a goal was set" : "sections=" + warmed.sectionsBuilt());
                }, coordinator)
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        LOGGER.warn("XaeroNav: nav graph warm-up failed (navigation is unaffected)", error);
                    }
                });
    }

    /** 案内の間にプレイヤーが居たチャンク。メインスレッドだけが触る。 */
    private final LongOpenHashSet walkedChunks = new LongOpenHashSet();

    /** 案内の間、毎tick呼ぶ。掘る・置くはたいてい自分の足元で起きるので、居たチャンクを次の目的地で読み直す。 */
    void noteStanding(BlockPos at) {
        walkedChunks.add(PackedXZ.pack(at.getX() >> 4, at.getZ() >> 4));
    }

    private long[] takeWalkedChunks() {
        long[] walked = walkedChunks.toLongArray();
        walkedChunks.clear();
        return walked;
    }

    /**
     * 前の案内で掘った・架けた所を、使い回すグラフに反映する。反映しないと、来た道を引き返すときに自分の掘った穴や
     * 架けた橋がまだ無いものとして選ばれる。
     *
     * <p>歩いている途中の組み直しではやらない。架けかけの橋が岸として数えられ、上限の内側では渡れない先まで繋がって見えて、
     * 上限を厳守する設定で「道が無い」と確かめる探索が予算切れまで続いた（実機のエンドで0.3秒が約4秒）。
     */
    private static void rereadWalked(NavGraph graph, ChunkView view, long[] walked) {
        for (long chunk : walked) {
            int chunkX = PackedXZ.x(chunk);
            int chunkZ = PackedXZ.z(chunk);
            if (view.chunkLoaded(chunkX, chunkZ)) {
                graph.invalidateIfChanged(view.forGraphBuild(), chunkX, chunkZ);
            }
        }
    }

    void noteStalled() {
        stalled = true;
    }

    /**
     * 経路の先端が窓の縁で止まり、プレイヤーがその末端に迫っている。歩いた距離が組み直しの間隔に届いていなくても組み直す。
     * 窓が描画距離で小さいと、軽量モードの96ブロックを歩く前に末端へ追いつき、そこから引き直しを繰り返していた
     * （実機の描画距離8・窓128: 6分で引き直し23回、品質重視は0回）。
     */
    void noteEdgeStarved() {
        edgeStarved = true;
    }

    private void start(Level level, Player player, Key key, BlockPos at, @Nullable Far farMap, RoutingMode mode) {
        boolean invalidateAround = stalled && MonotonicTime.millis() >= nextStallRebuildMillis;
        if (invalidateAround) {
            nextStallRebuildMillis = MonotonicTime.millis() + STALL_REBUILD_INTERVAL_MILLIS;
        }
        stalled = false;
        edgeStarved = false;
        int window = loadedWindow(level, key, at);
        // 縁が1、2チャンク遅れているだけの窓は、歩いている間のふつうの窓として扱う
        boolean partial = window + LOADED_WINDOW_GROWTH <= key.window();
        shrunk = partial ? new ShrunkWindow(key, at, window) : null;
        if (window == 0) {
            LOGGER.debug("XaeroNav: too few chunks have arrived to build the nav graph, waiting (center={})",
                    at.toShortString());
            return;
        }
        SearchBounds bounds = new SearchBounds(at.getX() - window, key.minY(), at.getZ() - window,
                at.getX() + window, key.maxY(), at.getZ() + window);
        long captureBegan = MonotonicTime.millis();
        ChunkView view = ChunkView.capture(level, player, bounds, key.options());
        long captureMillis = MonotonicTime.millis() - captureBegan;
        int minY = key.minY();
        int maxY = key.maxY();
        // この目的地のガイドがまだ無い＝案内を待たせている間だけ全力で組む
        boolean waiting = !(retargeted || built != null && built.key().equals(key));
        int workers = waiting ? WORKERS : rebuildWorkers(mode);
        long[] walked = waiting ? takeWalkedChunks() : new long[0];
        building = true;
        long myGeneration = generation.incrementAndGet();
        // 段取りの1本が、実際に使った推定の出どころを書く
        AtomicReference<@Nullable Object> usedFar = new AtomicReference<>();
        CompletableFuture.supplyAsync(() -> {
                    long began = MonotonicTime.millis();
                    NavGraph.Refreshed refreshed = refresh(key, view, at, window, minY, maxY, farMap, invalidateAround,
                            walked, workers, usedFar, () -> generation.get() != myGeneration, !waiting ? null : ahead -> {
                                Object source = usedFar.get();
                                Minecraft.getInstance().execute(() -> {
                                    if (generation.get() == myGeneration && building) {
                                        built = new Built(key, at, ahead, source, true);
                                    }
                                });
                            });
                    load.record(began, MonotonicTime.millis(), captureMillis, refreshed);
                    if (refreshed != null) {
                        farScale.observe(refreshed.field(), at);
                        if (farMap != null && farMap.learns()) {
                            learned.record(refreshed.field(), far);
                        }
                        if (generation.get() == myGeneration && LOGGER.isDebugEnabled()
                                && logGate.changed(true, MonotonicTime.millis(), LOG_INTERVAL_MILLIS)) {
                            logBuild(refreshed, key, at, farMap, workers);
                        }
                    }
                    return refreshed;
                }, coordinator)
                .whenComplete((refreshed, error) -> Minecraft.getInstance().execute(() -> {
                    if (generation.get() != myGeneration) {
                        if (error != null) {
                            LOGGER.warn("XaeroNav: an obsolete nav graph build failed", error);
                        }
                        return;
                    }
                    building = false;
                    if (error != null) {
                        fail(error);
                        return;
                    }
                    if (refreshed == null) {
                        return;
                    }
                    failures = 0;
                    built = new Built(key, at, refreshed.field(), usedFar.get(), partial);
                    retargeted = false;
                }));
    }

    /**
     * 組む窓の半径。チャンクが届き切っていなければ、四方とも届いている所まで縮める。まだ組めるほど届いていなければ0。
     *
     * <p>目的地が窓の外のとき、値は窓の縁の床からしか入らない（{@link WindowField#seeded}）。届いていない所を含めて組むと、
     * 縁が全部欠けていれば窓のどこにも値が無く、一部だけ欠けていれば先に届いた側の出口へ偏る。目的地が窓の中なら
     * 値は目的地から入るので縮めない。
     */
    private static int loadedWindow(Level level, Key key, BlockPos at) {
        int window = key.window();
        if (Math.max(Math.abs(key.goal().getX() - at.getX()), Math.abs(key.goal().getZ() - at.getZ())) <= window) {
            return window;
        }
        int radius = loadedRadius(at, window, chunkLoaded(level));
        return radius >= Math.min(MIN_LOADED_WINDOW, window) ? radius : 0;
    }

    /** {@code at}の周りに、最初の窓を組めるだけのチャンクが届いているか。 */
    static boolean surroundingsLoaded(Level level, BlockPos at) {
        return loadedRadius(at, MIN_LOADED_WINDOW, chunkLoaded(level)) >= MIN_LOADED_WINDOW;
    }

    /**
     * 中心から四方へ、チャンクが途切れず届いている距離（16ブロック刻み、{@code window}まで）。サーバーは円に近い範囲しか
     * 送らないので、窓の角は見ない。
     */
    static int loadedRadius(BlockPos center, int window, LoadedArea.ChunkLoaded loaded) {
        int x = center.getX();
        int z = center.getZ();
        int radius = 0;
        while (radius < window) {
            int next = Math.min(window, radius + 16);
            if (!loaded.test((x - next) >> 4, z >> 4) || !loaded.test((x + next) >> 4, z >> 4)
                    || !loaded.test(x >> 4, (z - next) >> 4) || !loaded.test(x >> 4, (z + next) >> 4)) {
                break;
            }
            radius = next;
        }
        return radius;
    }

    private void logBuild(NavGraph.Refreshed refreshed, Key key, BlockPos at, @Nullable Far farMap, int workers) {
        NavGraph current = graph;
        LOGGER.debug("XaeroNav: nav graph (sections built={}, build {}ms, guide {}ms, edges={}, nodes={}, "
                        + "graph {}MB, guide {}MB, window {} (max heap {}MB), workers {}, outside window={}, "
                        + "outside-window scale by arrival time={}, learned points={}, value origin at center {}={})",
                refreshed.sectionsBuilt(), refreshed.buildMillis(), refreshed.field().buildMillis(),
                refreshed.field().edges(), refreshed.field().nodes(),
                current == null ? 0 : current.bytes() >> 20, refreshed.field().bytes() >> 20,
                refreshed.field().radius(), Runtime.getRuntime().maxMemory() >> 20, workers,
                farMap == null ? "straight line" : farMap.name(), "%.2f".formatted(farScale.scale()),
                learned.size(), at.toShortString(), origin(refreshed.field(), at));
    }

    /**
     * 組み立てが失敗した。しばらく組み直さず、出来上がっていたガイドとグラフも手放す——メモリ不足の後に数百MBを
     * 抱えたままにしないためと、途中で落ちた回の組み立て用の配列を次の回に使い回さないため。
     */
    private void fail(Throwable error) {
        failures++;
        built = null;
        retryAfterMillis = MonotonicTime.millis() + FAILURE_BACKOFF_MILLIS;
        LOGGER.error("XaeroNav: failed to build the nav graph ({} times in a row). Navigating without it for {}s",
                failures, FAILURE_BACKOFF_MILLIS / 1000, error);
        // グラフを組んでいる段取りのスレッドと所有権を揃える
        coordinator.execute(this::forgetGraph);
    }

    /** 段取りの1本で呼ぶ。 */
    private void forgetGraph() {
        graph = null;
        graphKey = null;
        farSource = null;
        far = FarField.UNKNOWN;
        learned.clear();
    }

    /** 段取りの1本で走る。 */
    private NavGraph.@Nullable Refreshed refresh(Key key, ChunkView view, BlockPos at, int window, int minY, int maxY,
                                                 @Nullable Far farMap, boolean invalidateAround, long[] walked, int workers,
                                                 AtomicReference<@Nullable Object> usedFar,
                                                 BooleanSupplier cancelled, @Nullable Consumer<WindowField> early) {
        NavGraph current = graph;
        boolean reusable = current != null && key.sameEdges(graphKey, current);
        // この目的地で最初の組み立てか。別の目的地や目的地が決まる前に組んだグラフ（prepare）を引き継いだ回も含む
        boolean fresh = !reusable || !key.sameColumn(graphKey);
        if (!reusable) {
            // 条件が変わったグラフを残して差分で組み直すことはできない（辺そのものが条件に依存する）
            current = new NavGraph(key.goal(), minY, maxY);
            graph = current;
            graphKey = key;
            farScale.reset();
            // 外の推定も覚えた値も目的地に対するもの
            far = FarField.UNKNOWN;
            farSource = null;
            learned.clear();
        } else if (!key.equals(graphKey)) {
            current.retarget(key.goal());
            if (fresh) {
                farScale.reset();
            }
            graphKey = key;
            far = FarField.UNKNOWN;
            farSource = null;
            learned.clear();
        }
        if (reusable) {
            rereadWalked(current, view, walked);
        }
        if (invalidateAround) {
            int chunkX = at.getX() >> 4;
            int chunkZ = at.getZ() >> 4;
            for (int dx = -STALL_INVALIDATE_CHUNKS; dx <= STALL_INVALIDATE_CHUNKS; dx++) {
                for (int dz = -STALL_INVALIDATE_CHUNKS; dz <= STALL_INVALIDATE_CHUNKS; dz++) {
                    current.invalidateChunk(chunkX + dx, chunkZ + dz);
                }
            }
        }
        if (farMap != null && farMap.learns() && farMap.learning() != learned.mode()) {
            learned = new LearnedFar(farMap.learning());
            far = FarField.UNKNOWN;
            farSource = null;
            farScale.reset();
        }
        if (key.floored()) {
            current.floorBelow(at.getY());
        }
        Seeds seeds = new Seeds(key, farMap, at, early != null, usedFar, cancelled);
        current.keepCrossEdges(keepCrossEdges(XaeroNavConfig.INSTANCE.guideEdgeCache()));
        LoadedArea loaded = LoadedArea.chunks(at.getX(), at.getZ(), window, view::chunkLoaded);
        int aheadRadius = window * AHEAD_RADIUS_SEVENTHS / 7;
        if (early != null && fresh) {
            // 縮めた窓は縁の外が届いていない。さらに狭めても寄せてもよい出口が減るだけなので、同じ窓の中で道に関わる所だけを先に組む
            if (window < key.window()) {
                aheadRadius = window;
            }
            int[] center = NavGraph.aheadCenter(at.getX(), at.getZ(), key.goal().getX(), key.goal().getZ(), window,
                    aheadRadius);
            NavGraph.Refreshed ahead = current.refreshAhead(view::forGraphBuild, center[0], center[1], aheadRadius,
                    loaded, seeds, key.rides(), at, pool, workers, cancelled);
            if (ahead == null) {
                return null;
            }
            LOGGER.debug("XaeroNav: nav graph ahead of the player first (sections built={}, build {}ms, guide {}ms, "
                            + "radius {} around {},{})", ahead.sectionsBuilt(), ahead.buildMillis(),
                    ahead.field().buildMillis(), aheadRadius, center[0], center[1]);
            // 絞ったせいで目的地の側へ繋がらなかった回は出さず、続けて組む窓全体を待つ
            if (Double.isFinite(ahead.field().searchEstimate(at.getX(), at.getY(), at.getZ()))) {
                early.accept(ahead.field());
            }
        }
        return current.refresh(view::forGraphBuild, at.getX(), at.getZ(), window, loaded, seeds, key.rides(), at,
                pool, workers, cancelled);
    }

    /**
     * 窓の縁へ置く推定。{@link NavGraph}がセクションを組み終えるたびに引くので、組んでいる間に差し替わった推定が使われる。
     * 段取りの1本だけが触る。例外は{@link #replaced}で、組んでいるワーカーからも呼ばれる（段取りの1本はその間待っているので、
     * 書き込みと重ならない）。
     */
    private final class Seeds implements NavGraph.OutsideSource {
        private final Key key;
        private final @Nullable Far first;
        private final BlockPos at;
        private final boolean firstLine;
        private final AtomicReference<@Nullable Object> used;
        private final BooleanSupplier cancelled;
        private @Nullable FarField current;
        private long waitedSince;

        Seeds(Key key, @Nullable Far first, BlockPos at, boolean firstLine, AtomicReference<@Nullable Object> used,
              BooleanSupplier cancelled) {
            this.key = key;
            this.first = first;
            this.at = at;
            this.firstLine = firstLine;
            this.used = used;
            this.cancelled = cancelled;
        }

        @Override
        public FarField get() {
            return use(current == null ? latest() : settled());
        }

        @Override
        public FarField now() {
            return use(latest());
        }

        @Override
        public boolean replaced() {
            Far farMap = latest();
            return (farMap == null ? null : farMap.source()) != farSource;
        }

        @Override
        public double slackTicks() {
            return key.floored() ? SURFACE_SLACK_TICKS : NavGraph.AHEAD_SLACK_TICKS;
        }

        private FarField use(@Nullable Far farMap) {
            Object source = farMap == null ? null : farMap.source();
            FarField shown = current;
            if (shown != null && source == farSource) {
                return shown;
            }
            if (source != farSource || far == FarField.UNKNOWN) {
                far = farMap == null ? FarField.straightLineTo(key.goal()) : farMap.make().get();
                farSource = source;
            }
            FarField seeds = farMap != null && farMap.forwardOnly()
                    ? FarField.forwardOf(far, at.getX(), at.getY(), at.getZ()) : far;
            if (farMap != null && farMap.learns()) {
                seeds = learned.over(seeds);
            }
            used.set(source);
            current = seeds;
            return seeds;
        }

        private @Nullable Far latest() {
            Latest latest = latestFar;
            return latest != null && latest.key().equals(key) ? latest.far() : first;
        }

        /** 最初の線だけ、読み込み中の地図が推定へ入るのを待つ。 */
        private @Nullable Far settled() {
            Far farMap = latest();
            if (!firstLine || farMap == null || !farMap.provisional()) {
                return farMap;
            }
            if (waitedSince == 0L) {
                waitedSince = MonotonicTime.millis();
            }
            while (farMap != null && farMap.provisional() && !cancelled.getAsBoolean()
                    && MonotonicTime.millis() - waitedSince < FAR_WAIT_MILLIS) {
                LockSupport.parkNanos(20_000_000L);
                farMap = latest();
            }
            LOGGER.debug("XaeroNav: waited {}ms for the map before the first nav graph guide (map complete={})",
                    MonotonicTime.millis() - waitedSince, farMap == null || !farMap.provisional());
            return farMap;
        }
    }

    /**
     * 目的地の高さだけが変わった。組みかけのガイドは古い高さへのものなので打ち切るが、組んだセクションは次の{@link #forGoal}で
     * 使い回す——作り直すと窓全体（約9,000セクション）を組むことになる。
     */
    void retarget() {
        generation.incrementAndGet();
        built = null;
        building = false;
        shrunk = null;
        retargeted = true;
        logGate.reset();
    }

    /**
     * 目的地が変わった・案内を止めた。組みかけは打ち切る。グラフは次の目的地で使い回せるよう{@link #KEEP_IDLE_MILLIS}だけ残す
     * （{@link #releaseWhenIdle}）。
     */
    void clear() {
        releaseAtMillis = MonotonicTime.millis() + KEEP_IDLE_MILLIS;
        generation.incrementAndGet();
        built = null;
        latestFar = null;
        building = false;
        shrunk = null;
        preparedFor = null;
        rebuildRequested = false;
        stalled = false;
        retargeted = false;
        nextStallRebuildMillis = 0L;
        retryAfterMillis = 0L;
        failures = 0;
        logGate.reset();
        coordinator.execute(() -> {
            load.flush(MonotonicTime.millis());
            farScale.reset();
        });
    }

    /**
     * 目的地が決まる前に、プレイヤーの周りのセクションを組んでおく。地図を開いたら目的地を決めることが多いので、決まってから
     * 組み始めるより最初の線が早く出る。すぐ決める人にも間に合うよう全力で組む（実機: 開いて2秒で決めると最初の線が約90ms縮む。
     * 地図のフレーム時間は、4スレッドに縛っても歩きながらの並列度と変わらなかった）。目的地が決まれば
     * 打ち切られ、組み終えた分は{@link #refresh}が引き継ぐ。
     * <b>メインスレッドから呼ぶこと。</b>
     */
    void prepare(Level level, Player player, int renderRadius, MovementOptions options) {
        prepare(level, player, null, renderRadius, options);
    }

    /**
     * 目的地{@code goal}は決まったが、窓の外の推定がまだ出来ていない間に組んでおく。推定が無いと、どこが道に関わるかは
     * 選べないので、目的地への直線に近い列から組む。推定が出来れば打ち切られ、残りは{@link #forGoal}が選んで組む。
     * 毎tick呼んでよい。<b>メインスレッドから呼ぶこと。</b>
     */
    void prepareFor(Level level, Player player, BlockPos goal, int renderRadius, MovementOptions options) {
        if (!goal.equals(preparedFor)) {
            preparedFor = goal;
            prepare(level, player, goal, renderRadius, options);
        }
    }

    private void prepare(Level level, Player player, @Nullable BlockPos goal, int renderRadius,
                         MovementOptions options) {
        // エンドの辺は目的地の向きに依存するので、先に組んでも使えない
        if (building || level.dimension() == Level.END || failedRecently()) {
            return;
        }
        BlockPos at = player.blockPosition();
        Key key = key(level, player, at, at, renderRadius, options, WindowRides.NONE, LearnedFar.Mode.NONE);
        int window = key.window();
        ChunkView view = ChunkView.capture(level, player, new SearchBounds(at.getX() - window, key.minY(),
                at.getZ() - window, at.getX() + window, key.maxY(), at.getZ() + window), options);
        LoadedArea loaded = LoadedArea.chunks(at.getX(), at.getZ(), window, view::chunkLoaded);
        releaseAtMillis = MonotonicTime.millis() + KEEP_IDLE_MILLIS;
        WARMED_UP.set(true);
        long myGeneration = generation.incrementAndGet();
        long[] walked = takeWalkedChunks();
        CompletableFuture.runAsync(() -> {
                    NavGraph current = graph;
                    if (current == null || !key.sameEdges(graphKey, current)) {
                        current = new NavGraph(at, key.minY(), key.maxY());
                        graph = current;
                        graphKey = key;
                    } else {
                        rereadWalked(current, view, walked);
                    }
                    if (key.floored()) {
                        current.floorBelow(at.getY());
                    }
                    long began = MonotonicTime.millis();
                    int built = current.prepare(view::forGraphBuild, at.getX(), at.getZ(), window, loaded, goal, pool, WORKERS,
                            () -> generation.get() != myGeneration);
                    LOGGER.debug("XaeroNav: nav graph prepared before the guide ({}ms, {})",
                            MonotonicTime.millis() - began, built < 0 ? "stopped" : "sections=" + built);
                }, coordinator)
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        LOGGER.warn("XaeroNav: preparing the nav graph failed (navigation is unaffected)", error);
                        coordinator.execute(this::forgetGraph);
                    }
                });
    }

    /** 目的地が無い間、毎tick呼ぶ。残しておいたグラフが使われないまま時間が経ったら手放す。 */
    void releaseWhenIdle() {
        if (releaseAtMillis != 0L && MonotonicTime.millis() >= releaseAtMillis) {
            releaseAtMillis = 0L;
            generation.incrementAndGet();
            coordinator.execute(this::forgetGraph);
        }
    }

    /**
     * 歩いている間に組み直しがどれだけ回っているか。{@link #LOAD_LOG_INTERVAL_MILLIS}ごとにまとめて出す。
     * 利用者のログにも残すのは、ヒープの小さい環境で重い・メモリが足りないという報告をこの1行で切り分けるため。
     * <b>段取りの1本だけが触る。</b>
     */
    private static final class Load {

        private long since;
        private long busyMillis;
        private long buildMillis;
        private long guideMillis;
        private final long[] phaseMillis = new long[WindowField.PHASES.length];
        private long maxMillis;
        private long maxCaptureMillis;
        private int runs;
        private int cancelled;
        private long gcSince;

        void record(long began, long ended, long captureMillis, NavGraph.@Nullable Refreshed refreshed) {
            if (runs == 0) {
                since = began;
                gcSince = TickLaps.gcPauseMillis();
            }
            runs++;
            busyMillis += ended - began;
            maxMillis = Math.max(maxMillis, ended - began);
            maxCaptureMillis = Math.max(maxCaptureMillis, captureMillis);
            if (refreshed == null) {
                cancelled++;
            } else {
                buildMillis += refreshed.buildMillis();
                guideMillis += refreshed.field().buildMillis();
                long[] phases = refreshed.field().phaseMillis();
                for (int i = 0; i < phases.length; i++) {
                    phaseMillis[i] += phases[i];
                }
            }
            if (ended - since >= LOAD_LOG_INTERVAL_MILLIS) {
                flush(ended);
            }
        }

        void flush(long now) {
            if (runs == 0) {
                return;
            }
            long span = Math.max(1L, now - since);
            Runtime runtime = Runtime.getRuntime();
            LOGGER.info("XaeroNav: nav graph load (last {}s, rebuilds {} (cancelled {}), coordinator busy {}%, build total {}ms, "
                            + "guide total {}ms (index {} / count {} / fill {} / settle {}), max per run {}ms, max chunk capture {}ms (main thread), GC {}ms, heap {}/{}MB)",
                    span / 1000, runs, cancelled, 100 * busyMillis / span, buildMillis, guideMillis,
                    phaseMillis[0], phaseMillis[1], phaseMillis[2], phaseMillis[3], maxMillis, maxCaptureMillis, TickLaps.gcPauseMillis() - gcSince, (runtime.totalMemory() - runtime.freeMemory()) >> 20,
                    runtime.maxMemory() >> 20);
            runs = 0;
            cancelled = 0;
            busyMillis = 0;
            buildMillis = 0;
            guideMillis = 0;
            Arrays.fill(phaseMillis, 0L);
            maxMillis = 0;
            maxCaptureMillis = 0;
        }
    }
}
