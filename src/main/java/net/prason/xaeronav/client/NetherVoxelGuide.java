package net.prason.xaeronav.client;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
//? if >=1.17 {
import net.minecraft.world.level.LevelHeightAccessor;
//?}
import net.prason.xaeronav.util.PackedXZ;
import net.prason.xaeronav.pathfinding.astar.CostToGo;
import net.prason.xaeronav.pathfinding.astar.Heuristic;
import net.prason.xaeronav.pathfinding.coarse.VoxelCostToGo;
import net.prason.xaeronav.pathfinding.coarse.VoxelTerrain;
import net.prason.xaeronav.pathfinding.world.SearchBounds;
import net.prason.xaeronav.util.MonotonicTime;
import net.prason.xaeronav.xaero.XaeroMapReader;
import net.prason.xaeronav.xaero.XaeroPresence;
import net.prason.xaeronav.util.DaemonThreads;
import net.prason.xaeronav.util.BlockDistance;

/**
 * 天井のある次元で使う3D粗層の作りかけ・出来上がりを持つ。
 *
 * <p>役割は<b>2つのスレッドの境目を1か所に閉じ込めること</b>。Xaeroの地図はメインスレッドから
 * しか読めず（{@link XaeroMapReader}のスレッド契約）、逆に逆向きDijkstraは数百ミリ秒かかるので
 * メインスレッドで回すとゲームが固まる。そこで<b>地図読み＝メインスレッド、Dijkstra＝ワーカー</b>で
 * 割る。組み上がるまでの数百ミリ秒は従来どおりガイド無しで探索する（線が出ないよりはよい）。
 *
 * <p>組み直すのは目的地・次元が変わったとき、プレイヤーが箱から出かかったとき、
 * {@link #REBUILD_MOVE_BLOCKS}歩いたとき、そして<b>探索が前進できなかったとき</b>。
 * <b>探索のたびに組むのは論外</b>——面積に比例した確保とDijkstraを毎回払うことになるので、
 * どの引き金も{@link #MIN_REBUILD_INTERVAL_MILLIS}で間引く。
 */
final class NetherVoxelGuide {

    private static final Logger LOGGER = LogManager.getLogger();

    private static final int SAMPLE_STEP = VoxelTerrain.FLOOR_SAMPLE_BLOCKS;

    /** 箱の縁からこれだけ内側にいる限りは組み直さない（{@code FLIGHT_COARSE_RECALC}と同じ考え方）。 */
    private static final int REBUILD_INSET_BLOCKS = 32;

    /**
     * 組んだ場所からこれだけ歩いたら組み直す。<b>時間ではなく距離で計る</b>のが要点——
     * 地図が育つのは歩いたぶんだけで、その場に立っている間に組み直しても同じ表しかできない。
     *
     * <p><b>これだけでは詰まったときに組み直せない</b>（{@link #noteStalled}）。詰まっている
     * ときこそ「箱を出た」も「歩いた」も立たないので、前進できなかったことを別の引き金にする。
     */
    private static final double REBUILD_MOVE_BLOCKS = 128.0;

    /**
     * 組み直しの下限間隔。地図読みはメインスレッドなので、条件が何度も立っても
     * これより短い間隔では払わない。
     */
    private static final long MIN_REBUILD_INTERVAL_MILLIS = 15_000L;
    /**
     * 生成が届いたぶんで組み直す数と、その間隔の下限。benchでは256枚ごと（50チャンク/秒で約5秒）に組み直して
     * 最悪の真値比が1.1未満になった。{@link #MIN_REBUILD_INTERVAL_MILLIS}は地図を読み直す負担の歯止めなので、
     * 生成の引き金には短い方を使う
     */
    private static final int REBUILD_GENERATED_CHUNKS = 256;
    private static final long MIN_GENERATED_REBUILD_INTERVAL_MILLIS = 3_000L;

    /** Dijkstra専用の1本。探索用のワーカーを塞がないよう分ける。 */
    private final ExecutorService worker = DaemonThreads.singleThread("xaeronav-nether-voxel");

    /** 世代。組み上がった結果が今も求められているものかを見る。 */
    private final AtomicLong generation = new AtomicLong();

    private volatile Built built;
    private volatile boolean building;
    // 直近の探索が前進できなかった。ワーカースレッド（whenComplete）が立て、forGoalが落とす
    private volatile boolean stalled;
    /** 直前に組もうとした条件。同じ条件で失敗し続けても、地図読みを毎回払わないため。 */
    private Key attempted;
    private long nextAttemptMillis;
    private long lastStartMillis;

    /**
     * この目的地について<b>これまでに地図から見えた</b>床のYの範囲。箱の高さはここから決める
     * （{@link FloorRange}の1回ぶんではなく、積み上げたもの）。
     *
     * <p><b>1回の読みで決めてはいけない。</b>{@code forEachCaveFloor}が見るのは
     * 「そのときXaeroがメモリに載せているレイヤー」で、その集合は歩いている間に入れ替わる——
     * 実機（2026-09-18 15:07〜15:10、プレイヤーは60ブロックしか動いていない）では
     * 床の報告数が3.4万→13.3万→3.4万→8.9万と4倍で往復し、深いレイヤーが載った回では
     * 箱が{@code Y=19..98}から{@code Y=0..89}へ<b>ずり下がって</b>、y90台の歩ける回廊が
     * まるごと箱の外へ出た（格子の歩けるセルが8801→4310）。ガイドはそのたびに丸ごと
     * 差し替わるので、東西どちらの回廊を選ぶかが約20秒ごとに振り直される＝実機の「ぐるぐる」。
     *
     * <p>地図から分かることは歩くほど増えるだけなので、<b>範囲は広がる一方にする</b>。
     * 落下・崖登りでプレイヤーのYが跳んでも{@link VoxelTerrain#boxFor}が広げる側にしか
     * 効かないため、箱は縮まない。
     */
    private Key floorRangeKey;
    private int floorLowest = Integer.MAX_VALUE;
    private int floorHighest = Integer.MIN_VALUE;

    /**
     * これまでに地図から読めた床そのもの（{@link #packFloor}で1本のlongに詰めたもの）。
     * 格子へ流すのはこれで、その回の読みだけではない。
     *
     * <p><b>箱を固定しただけでは足りない。</b>読むレイヤーが振れるのは変わらないので、箱の中身が
     * 入れ替わる——実機（2026-09-18 22:38〜22:39）では溶岩が6,464→602→477、歩けるセルが
     * 6,054→11,614、膨らみが2.22→3.16→1.4で振れ、その直後に経路が64ステップ（目的地まで229）から
     * 259ステップ（目的地まで252）へ<b>遠回りに切り替わっている</b>。
     *
     * <p>模型で測った差（レイヤーの集合を歩きながら振らせた3本）:
     * そのつど組むと最適の1.700/1.286/1.331倍、覚えておくと<b>1.060/1.127/1.205倍</b>で、
     * 地図が完全なときの歩き通しとほぼ一致する＝<b>揺れで失っていた質はほぼ全部戻る</b>。
     *
     * <p>箱の外へ出たものは捨てる（{@link #forgetOutside}）。箱は目的地へ近づくほど縮むので、
     * 覚えている量は歩いても際限なく増えない。
     */
    private final LongOpenHashSet rememberedFloors = new LongOpenHashSet();

    /**
     * 地図がタイルを持っていたチャンク（{@link PackedXZ#pack}したチャンク座標）と、そのタイルたちが記録している高さ
     * （{@code [top0, bottom0, top1, bottom1, ...]}、レイヤーごとに1組）。床と同じく覚えておく——
     * 読むレイヤーが振れて今回たまたまタイルが無かったチャンクを「地図に無い」と見ると、そこだけ安くなる。
     * 地図に無いチャンクと、ある柱でも記録していない高さは格子で安めに見る
     * （{@link VoxelTerrain#markUnknown}・{@link VoxelTerrain#markUncovered}）。
     *
     * <p>高さまで見るのは、Xaeroが<b>歩いた高さ帯のスライスしか書かない</b>ため。チャンク単位で「既知」にすると、
     * 歩いていない高さ帯が「床の無い既知＝橋が要る」に見えて、ガイドが今いる高さ帯に縛られる
     * （実地形の模型で測った差は12本×2種で値段の合計-6.2%、{@code RandomSweepBenchTest}の{@code sliceUnknown}）。
     *
     * <p>値の配列は書き換えずに差し替える——組み立てのスレッドへは表を浅く写して渡すため。
     */
    private final Long2ObjectOpenHashMap<int[]> rememberedSlices = new Long2ObjectOpenHashMap<>();

    /**
     * 統合サーバーに生成させたチャンク（{@link NetherPrefetch}）の床（{@link #packFloor}）。地形そのものを全高で読んだので、
     * 格子では全高を既知にする。地図の床（{@link #rememberedFloors}）と分けて持つのは、捨て方が違うため:
     * 地図は読み直せば戻るが、生成した床は頼み直さないと戻らない。なのでチャンク単位で持ち、走査範囲の外へ出たチャンクだけ
     * 丸ごと捨てる（{@link #keeps}が偽になったチャンクを{@link NetherPrefetch}は頼まない）。移動の設定（{@link Key}）が
     * 変わっても地形は同じなので捨てない。
     */
    private final Long2ObjectOpenHashMap<long[]> generatedFloors = new Long2ObjectOpenHashMap<>();
    /** 前回の走査範囲（チャンク座標、両端を含む）。まだ組んでいなければ{@code null}。 */
    private int @Nullable [] scanChunks;
    /** 前回組んでから届いた生成チャンクの数。{@link #REBUILD_GENERATED_CHUNKS}で組み直しの引き金になる。 */
    private int generatedSinceBuild;
    private long generatedTotal;
    /** 次の{@link #forGoal}で、間隔を待たずに組み直す（{@link #requestRebuild}）。 */
    private boolean rebuildRequested;
    /** 直近の組み立てが、始点と目的地を含む最小の箱でさえ格子の上限を超えて諦めた。 */
    private boolean tooLarge;

    /**
     * 1回の読みで見えた床を全部覚えつつ、Yの範囲も測る。範囲は{@link #rememberFloors}で
     * 積み上げてから箱に使い、床そのものは{@link #rememberedFloors}へ入れて格子へ流す。
     */
    private static final class FloorRange implements XaeroMapReader.FloorVisitor {
        private final LongOpenHashSet into;
        private int lowest = Integer.MAX_VALUE;
        private int highest = Integer.MIN_VALUE;

        FloorRange(LongOpenHashSet into) {
            this.into = into;
        }

        @Override
        public void floor(int x, int z, int floorTopY, boolean lava) {
            lowest = Math.min(lowest, floorTopY);
            highest = Math.max(highest, floorTopY);
            into.add(packFloor(x, z, floorTopY, lava));
        }
    }

    /**
     * 床1つを1本のlongに詰める。X・Zは26ビット（ネザーの座標上限±3.75Mに足りる）、Yは10ビット
     * （{@code -64..959}）、最後の1ビットが溶岩。
     */
    static long packFloor(int x, int z, int floorTopY, boolean lava) {
        return ((long) (x & 0x3FF_FFFF) << 37) | ((long) (z & 0x3FF_FFFF) << 11)
                | ((long) ((floorTopY + 64) & 0x3FF) << 1) | (lava ? 1L : 0L);
    }

    static int unpackX(long floor) {
        return (int) (floor << 1 >> 38);
    }

    static int unpackZ(long floor) {
        return (int) (floor << 27 >> 38);
    }

    static int unpackY(long floor) {
        return (int) ((floor >>> 1) & 0x3FF) - 64;
    }

    static boolean unpackLava(long floor) {
        return (floor & 1L) != 0L;
    }

    /** どの条件に対する表か。ここが変われば、間隔を待たずに組み直す。 */
    private record Key(ResourceKey<Level> dimension, BlockPos goal, boolean lavaPassable) {
    }

    /** 組み上がった表と、それを組んだときの箱・立っていた場所。 */
    /** {@code generatedTotal}は組み始めた時点の{@link #generatedTotal}。生成のどこまでを含む表かを見るためのもの。 */
    private record Built(Key key, SearchBounds box, BlockPos from, CostToGo costToGo, long generatedTotal,
                         @Nullable AwaitedRegions awaited) {
    }

    /**
     * 表を組んだとき、プレイヤーの周りの地図がまだ読み込み中だった範囲（チャンク座標）。欠けた所の出口は表に現れず、
     * 最初の線が反対の出口へ引かれる（実機のネザー: 1分で近づいた距離が約180→50ブロック）。
     */
    private record AwaitedRegions(int minChunkX, int minChunkZ, int chunksX, int chunksZ, int referenceY) {

        boolean arrived() {
            XaeroMapReader.RegionStats now = XaeroMapReader.surveyRegions(minChunkX, minChunkZ, chunksX, chunksZ,
                    referenceY);
            return now.loading() == 0;
        }
    }

    /**
     * 今の目的地のガイド。無ければ組み始めて{@code null}を返す（呼び出し側は従来どおり進む）。
     * <b>メインスレッドから呼ぶこと。</b>
     *
     * @param goal <b>最終目的地</b>。中間目標を渡してはいけない——ガイドの起点が動くと、
     *             区間ごとに別方向を指す表になる
     */
    CostToGo forGoal(
            //? if >=1.17 {
            LevelHeightAccessor level,
            //?} else {
            /*Level level,
            *///?}
            ResourceKey<Level> dimension, BlockPos player,
                      BlockPos goal, boolean lavaPassable) {
        Key key = new Key(dimension, goal, lavaPassable);
        Built current = built;
        boolean usable = current != null && current.key().equals(key);
        boolean generatedEnough = generatedSinceBuild >= REBUILD_GENERATED_CHUNKS;
        boolean mapArrived = usable && !building && current.awaited() != null && current.awaited().arrived();
        boolean stale = !usable || stalled || rebuildRequested || generatedEnough || mapArrived || !insideBox(current.box(), player)
                || BlockDistance.horizontal(current.from(), player) >= REBUILD_MOVE_BLOCKS;
        // 条件が変わったときだけ間隔を飛ばす。同じ条件のまま失敗し続けるとき、間隔が無いと
        // 探索のたびにメインスレッドで地図を読み直すことになる
        long now = MonotonicTime.millis();
        boolean mayAttempt = !key.equals(attempted) || now >= nextAttemptMillis || rebuildRequested || mapArrived
                || (generatedEnough && now >= lastStartMillis + MIN_GENERATED_REBUILD_INTERVAL_MILLIS);
        if (stale && !building && mayAttempt) {
            start(level, key, player);
        }
        // 組み直し中でも、同じ目的地の古い表は使い続ける（無ガイドへ落とすより良い）
        return usable ? current.costToGo() : null;
    }

    /**
     * 直近の探索が前進できなかったことを伝える。次の{@link #forGoal}で組み直しの引き金になる
     * （{@link #MIN_REBUILD_INTERVAL_MILLIS}の間引きは掛かったまま）。
     *
     * <p><b>詰まっているときこそ組み直したい。</b>{@link #start}が撃つ{@code requestLoad}は
     * 非同期でその回には効かないので、薄い地図で組んだ表は「読み込みが済んだ」だけでは
     * 更新されない。実機（2026-09-09）では未読み込みリージョン33本が3秒後に届いていたのに、
     * その場で詰まっているせいで距離の引き金が立たず、43秒後まで薄い表を使い続けていた。
     *
     * <p><b>ワーカースレッドから呼ばれる</b>（探索の{@code whenComplete}）。
     */
    void noteStalled() {
        stalled = true;
    }

    /** いまの表が、読み込み待ちの地図を欠いたまま組まれているか。届けば次の{@link #forGoal}で組み直す。 */
    boolean awaitingMap() {
        Built current = built;
        return current != null && current.awaited() != null;
    }

    /** 次の{@link #forGoal}で、間隔を待たずに組み直す（最初の計画を生成まで待たせたとき）。 */
    void requestRebuild() {
        rebuildRequested = true;
    }

    /** 組み上がっている表。航法グラフがどの表で組まれたか（{@link NavGraphGuide#latestFarSource}）と比べるためのもの。 */
    @Nullable CostToGo current() {
        Built current = built;
        return current == null ? null : current.costToGo();
    }

    /** これまでに受け取った生成チャンクの数（目的地を変えるまで減らない）。 */
    long generatedTotal() {
        return generatedTotal;
    }

    /** 組み上がっている表が、受け取った生成チャンクのうち何枚目までを含むか。表が無ければ-1。 */
    long generatedInBuilt() {
        Built current = built;
        return current == null ? -1L : current.generatedTotal();
    }

    /**
     * 統合サーバーに生成させたチャンクの床（{@link #packFloor}）を受け取る。次の組み直しから格子に入る。
     * <b>メインスレッドから呼ぶこと。</b>
     */
    void addGenerated(long chunk, long[] floors) {
        generatedFloors.put(chunk, floors);
        generatedSinceBuild++;
        generatedTotal++;
    }

    /** 生成した床をいま持っているチャンクか。 */
    boolean hasGenerated(long chunk) {
        return generatedFloors.containsKey(chunk);
    }

    /** 届けても捨てずに持つチャンクか（前回の走査範囲の中。まだ組んでいなければ全部）。 */
    /**
     * 目的地が遠すぎて3D粗層を組めない（{@link VoxelTerrain#cellBlocksFor}が0）。生成した床の受け手が無く、走査範囲も
     * 決まらないので{@link #keeps}が全部を残してしまう——先読みはこの間は頼まないこと。
     */
    boolean tooLarge() {
        return tooLarge;
    }

    boolean keeps(long chunk) {
        int[] range = scanChunks;
        if (range == null) {
            return true;
        }
        int x = PackedXZ.x(chunk);
        int z = PackedXZ.z(chunk);
        return x >= range[0] && x <= range[2] && z >= range[1] && z <= range[3];
    }

    private static boolean insideBox(SearchBounds box, BlockPos player) {
        return player.getX() >= box.minX() + REBUILD_INSET_BLOCKS
                && player.getX() <= box.maxX() - REBUILD_INSET_BLOCKS
                && player.getZ() >= box.minZ() + REBUILD_INSET_BLOCKS
                && player.getZ() <= box.maxZ() - REBUILD_INSET_BLOCKS;
    }

    /**
     * 地図をメインスレッドで格子へ写し、Dijkstraだけワーカーへ投げる。
     *
     * <p>地図は<b>2回読む</b>。1回目は床のあるYの範囲を測るだけで、箱の高さをそこから決める
     * （{@link VoxelTerrain#boxFor}）。実機の地図読みは13msなので、2回でも安い。
     *
     * <p>目的地は{@code StanceFinder}へ通していない生の座標。ガイドの起点は上下24・左右16まで
     * 探して決める（{@code VoxelCostToGo}）ので、数ブロックのずれは吸収される。
     */
    private void start(
            //? if >=1.17 {
            LevelHeightAccessor level,
            //?} else {
            /*Level level,
            *///?}
            Key key, BlockPos player) {
        stalled = false;
        rebuildRequested = false;
        generatedSinceBuild = 0;
        attempted = key;
        lastStartMillis = MonotonicTime.millis();
        nextAttemptMillis = lastStartMillis + MIN_REBUILD_INTERVAL_MILLIS;
        if (!XaeroPresence.mapPresent()) {
            return;
        }
        BlockPos goal = key.goal();
        long began = MonotonicTime.millis();
        int minX = Math.min(player.getX(), goal.getX()) - VoxelTerrain.MARGIN_BLOCKS;
        int minZ = Math.min(player.getZ(), goal.getZ()) - VoxelTerrain.MARGIN_BLOCKS;
        int sizeX = Math.max(player.getX(), goal.getX()) + VoxelTerrain.MARGIN_BLOCKS - minX + 1;
        int sizeZ = Math.max(player.getZ(), goal.getZ()) + VoxelTerrain.MARGIN_BLOCKS - minZ + 1;
        int referenceY = (player.getY() + goal.getY()) / 2;
        // 実際の床範囲で作る箱は、少なくとも始点・目的地とその余白を含む。この最小の箱でさえ
        // 上限へ収まらないなら、地図を何百万セル走査しても最後に必ず捨てることになる。
        SearchBounds minimumBox = VoxelTerrain.boxFor(level, player, goal,
                Math.min(player.getY(), goal.getY()), Math.max(player.getY(), goal.getY()));
        tooLarge = VoxelTerrain.cellBlocksFor(minimumBox) == 0;
        if (tooLarge) {
            LOGGER.debug("XaeroNav: 3D coarse layer area too large, skipping the map read ({})", minimumBox);
            return;
        }
        // 要求しないと、Xaeroが既にメモリへ載せているリージョンしか読めない。要求は非同期なので
        // この回には間に合わないが、次の組み直しで効く
        // 読み込み待ちの数をログに残す。待ちが多いまま組んだ表は、歩いた所の地図が欠けて遠回りを指す
        int chunksX = ((minX + sizeX - 1) >> 4) - (minX >> 4) + 1;
        int chunksZ = ((minZ + sizeZ - 1) >> 4) - (minZ >> 4) + 1;
        XaeroMapReader.RegionStats regions = XaeroMapReader.surveyRegions(minX >> 4, minZ >> 4, chunksX, chunksZ,
                referenceY);
        AwaitedRegions awaited = regions.loading() == 0 ? null
                : new AwaitedRegions(minX >> 4, minZ >> 4, chunksX, chunksZ, referenceY);
        int requested = XaeroMapReader.requestLoad(minX >> 4, minZ >> 4, chunksX, chunksZ, referenceY);

        // 地図は<b>1回だけ</b>読む。見えた床はそのまま覚えておき、箱が決まってから覚えている
        // ぶんを格子へ流す。箱のYを次元の全高に取ると、天井より上の空きが格子の半分を占めて
        // 「天井の上を橋で走る」ガイドになる（VoxelTerrain#boxFor）ので、高さは床から決める
        forgetOutside(key, minX, minZ, sizeX, sizeZ);
        FloorRange range = new FloorRange(rememberedFloors);
        int floors = XaeroMapReader.forEachCaveFloor(minX, minZ, sizeX, sizeZ, referenceY,
                SAMPLE_STEP, range, this::rememberSlice);
        if (floors == 0 && rememberedFloors.isEmpty() && generatedFloors.isEmpty()) {
            // この範囲の地図をXaeroがまだ持っていない。床が1枚も無い格子から作る表は
            // 直線距離を一定倍しただけのもので、幾何ヒューリスティックと同じことしか言わない
            LOGGER.debug("XaeroNav: no map data for the 3D coarse layer ({}, {})", minX, minZ);
            return;
        }
        rememberFloors(key, range);
        int lowest = floorLowest;
        int highest = floorHighest;
        for (long[] chunkFloors : generatedFloors.values()) {
            for (long floor : chunkFloors) {
                int y = unpackY(floor);
                lowest = Math.min(lowest, y);
                highest = Math.max(highest, y);
            }
        }
        SearchBounds box = VoxelTerrain.boxFor(level, player, goal, lowest, highest);
        VoxelTerrain terrain = VoxelTerrain.of(box, key.lavaPassable());
        if (terrain == null) {
            // 目的地が遠すぎて、いちばん粗い格子でも収まらない
            LOGGER.debug("XaeroNav: 3D coarse layer box too large ({})", box);
            return;
        }
        LongIterator remembered = rememberedFloors.iterator();
        while (remembered.hasNext()) {
            long floor = remembered.nextLong();
            terrain.markFloor(unpackX(floor), unpackZ(floor), unpackY(floor), unpackLava(floor));
        }
        for (long[] chunkFloors : generatedFloors.values()) {
            for (long floor : chunkFloors) {
                terrain.markFloor(unpackX(floor), unpackZ(floor), unpackY(floor), unpackLava(floor));
            }
        }
        long read = MonotonicTime.millis() - began;
        int rememberedCount = rememberedFloors.size();
        // 組み立ては別スレッドなので、次の読みで書き換わる集合を渡さない
        Long2ObjectOpenHashMap<int[]> mappedSlices = new Long2ObjectOpenHashMap<>(rememberedSlices);
        LongOpenHashSet generated = new LongOpenHashSet(generatedFloors.keySet());
        long generatedSnapshot = generatedTotal;

        building = true;
        long myGeneration = generation.incrementAndGet();
        CompletableFuture.supplyAsync(() -> {
                    terrain.markUnknown(chunk -> mappedSlices.containsKey(chunk) || generated.contains(chunk));
                    terrain.markUncovered((x, y, z) -> {
                        long chunk = PackedXZ.pack(x >> 4, z >> 4);
                        return generated.contains(chunk) || covers(mappedSlices.get(chunk), y);
                    });
                    return VoxelCostToGo.build(terrain, goal, () -> generation.get() != myGeneration);
                }, worker)
                .whenComplete((guide, error) -> Minecraft.getInstance().execute(() -> {
                    if (generation.get() != myGeneration) {
                        return;
                    }
                    building = false;
                    if (error != null) {
                        LOGGER.error("XaeroNav: failed to build the 3D coarse layer", error);
                        return;
                    }
                    if (guide == null) {
                        // 黙ってガイド無しへ落とさない。遠距離ネザーで線が出ないのはまさにこれ
                        LOGGER.debug("XaeroNav: could not pick a start for the 3D coarse layer (goal={}, box={})",
                                goal.toShortString(), box);
                        return;
                    }
                    built = new Built(key, box, player, guide, generatedSnapshot, awaited);
                    // 膨らみ＝始点の見積もり÷直線距離。<b>この層が効いているかはここだけで分かる</b>
                    // ——1倍付近なら幾何ヒューリスティックと同じことしか言っていない。
                    // 箱も出す: Yの範囲が歩ける高さより広いと、格子の大半が天井の上の空きになる
                    LOGGER.debug("XaeroNav: 3D coarse layer (floors={}, {}, cells={}, cell size={}, inflation x{}, box={}, "
                                    + "floor Y this time={}, remembered floors={}, regions loaded {}/{} (awaiting load {}, "
                                    + "loading {}, requested {}), map {}ms, Dijkstra {}ms)",
                            floors, terrain.breakdown(), terrain.cellCount(), terrain.cellBlocks(),
                            round(inflation(guide, player, goal)), box,
                            floors == 0 ? "unreadable" : range.lowest + ".." + range.highest, rememberedCount,
                            regions.loaded(), regions.inRange(), regions.pendingLoad(), regions.loading(), requested,
                            read, MonotonicTime.millis() - began - read);
                }));
    }

    /** 同じレイヤー（{@code top >> 4}）のスライスは最後に読んだもので置き換える。Xaeroもタイルを書き直す。 */
    private void rememberSlice(long chunk, int top, int bottom) {
        int[] slices = rememberedSlices.get(chunk);
        if (slices == null) {
            rememberedSlices.put(chunk, new int[] {top, bottom});
            return;
        }
        for (int i = 0; i < slices.length; i += 2) {
            if (slices[i] >> 4 == top >> 4) {
                if (slices[i] != top || slices[i + 1] != bottom) {
                    int[] replaced = slices.clone();
                    replaced[i] = top;
                    replaced[i + 1] = bottom;
                    rememberedSlices.put(chunk, replaced);
                }
                return;
            }
        }
        int[] grown = java.util.Arrays.copyOf(slices, slices.length + 2);
        grown[slices.length] = top;
        grown[slices.length + 1] = bottom;
        rememberedSlices.put(chunk, grown);
    }

    private static boolean covers(int[] slices, int y) {
        for (int i = 0; i < slices.length; i += 2) {
            if (y <= slices[i] && y >= slices[i + 1]) {
                return true;
            }
        }
        return false;
    }

    /**
     * 目的地が変わったら覚えている床を捨て、そうでなければ今度の走査範囲の外にあるものを捨てる。
     *
     * <p>走査範囲は目的地へ近づくほど縮むので、これだけで覚えている量は頭打ちになる。
     */
    private void forgetOutside(Key key, int minX, int minZ, int sizeX, int sizeZ) {
        scanChunks = new int[] {minX >> 4, minZ >> 4, (minX + sizeX - 1) >> 4, (minZ + sizeZ - 1) >> 4};
        LongIterator generated = generatedFloors.keySet().iterator();
        while (generated.hasNext()) {
            if (!keeps(generated.nextLong())) {
                generated.remove();
            }
        }
        if (!key.equals(floorRangeKey)) {
            rememberedFloors.clear();
            rememberedSlices.clear();
            return;
        }
        LongIterator chunks = rememberedSlices.keySet().iterator();
        while (chunks.hasNext()) {
            long chunk = chunks.nextLong();
            int x = PackedXZ.x(chunk);
            int z = PackedXZ.z(chunk);
            if (x < minX >> 4 || x > (minX + sizeX - 1) >> 4 || z < minZ >> 4 || z > (minZ + sizeZ - 1) >> 4) {
                chunks.remove();
            }
        }
        LongIterator floors = rememberedFloors.iterator();
        while (floors.hasNext()) {
            long floor = floors.nextLong();
            int x = unpackX(floor);
            int z = unpackZ(floor);
            if (x < minX || x >= minX + sizeX || z < minZ || z >= minZ + sizeZ) {
                floors.remove();
            }
        }
    }

    /**
     * 今回見えた床のYを、この目的地についての範囲へ足す。目的地が変われば数え直す。
     *
     * <p>広げる側にしか動かさないのが要点（{@link #floorRangeKey}）。
     */
    private void rememberFloors(Key key, FloorRange range) {
        if (!key.equals(floorRangeKey)) {
            floorRangeKey = key;
            floorLowest = Integer.MAX_VALUE;
            floorHighest = Integer.MIN_VALUE;
        }
        floorLowest = Math.min(floorLowest, range.lowest);
        floorHighest = Math.max(floorHighest, range.highest);
    }

    /** 始点での見積もりが直線距離の何倍か。1倍付近なら、この層は何も足していない。 */
    private static double inflation(VoxelCostToGo guide, BlockPos player, BlockPos goal) {
        double straight = Heuristic.estimate(player.getX(), player.getY(), player.getZ(),
                goal.getX(), goal.getY(), goal.getZ());
        return straight <= 0.0 ? 0.0
                : guide.estimate(player.getX(), player.getY(), player.getZ()) / straight;
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    /** 目的地が変わった・案内を止めた。次に要求されたら組み直す。 */
    void clear() {
        generation.incrementAndGet();
        built = null;
        building = false;
        stalled = false;
        attempted = null;
        nextAttemptMillis = 0L;
        floorRangeKey = null;
        floorLowest = Integer.MAX_VALUE;
        floorHighest = Integer.MIN_VALUE;
        rememberedFloors.clear();
        rememberedSlices.clear();
        forgetGenerated();
        generatedTotal = 0L;
        rebuildRequested = false;
        tooLarge = false;
    }

    private void forgetGenerated() {
        generatedFloors.clear();
        scanChunks = null;
        generatedSinceBuild = 0;
    }
}
