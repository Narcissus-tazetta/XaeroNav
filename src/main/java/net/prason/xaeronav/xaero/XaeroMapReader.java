package net.prason.xaeronav.xaero;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

import net.minecraft.client.Minecraft;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.prason.xaeronav.pathfinding.coarse.CoarseMap;
import net.prason.xaeronav.pathfinding.coarse.CoarseMapBuilder;
import net.prason.xaeronav.pathfinding.corridor.SurfaceGrid;
import net.prason.xaeronav.pathfinding.corridor.SurfaceGridBuilder;
import net.prason.xaeronav.util.PackedXZ;
import xaero.map.MapProcessor;
import xaero.map.WorldMapSession;
import xaero.map.region.MapBlock;
import xaero.map.region.MapLayer;
import xaero.map.region.MapRegion;
import xaero.map.region.MapTile;
import xaero.map.region.MapTileChunk;
import xaero.map.region.Overlay;

/**
 * Xaeroの世界地図が保存している地形から{@link CoarseMap}を作る。
 *
 * <p>これが読むのは「Xaeroの地図に描かれたことのある範囲」であって、いま読み込まれているチャンクではない。
 * だから読み込み済みチャンクの遥か外側——数千ブロック先の海や山——の地形が分かる。逆に、一度も
 * 訪れていない場所のデータは存在しない。
 *
 * <p><b>スレッド契約:</b> メインスレッドから呼ぶこと。{@code getLeafMapRegion}は生成を伴う場合に
 * メインスレッドであることを自分で検査し、違反すると{@link IllegalAccessError}を投げる。ここでは
 * 生成を要求しない（{@code create=false}）が、Xaeroの書き込みスレッドと同じ構造を触るため、
 * 呼び出し自体をメインスレッドに寄せておく。
 *
 * <p>呼ぶ前に{@link XaeroPresence#mapPresent()}を確認すること。Xaero未導入の環境では
 * このクラスのロード自体が失敗する。
 */
public final class XaeroMapReader {

    /**
     * 地表のレイヤー番号。洞窟レイヤーは「頭上の天井のY」を16で割った値が番号になるのに対し、
     * 地表だけはこの番兵で表される（Xaeroはこの値のときだけ{@code caves/}以下を使わない）。
     */
    private static final int SURFACE_LAYER = Integer.MAX_VALUE;

    /** 1リージョン＝32×32チャンク（512ブロック四方）。 */
    private static final int CHUNKS_PER_REGION_SHIFT = 5;

    /** 1タイル束＝4×4タイル。リージョンは8×8のタイル束を持つ。 */
    private static final int TILE_CHUNKS_PER_REGION = 8;
    private static final int TILES_PER_TILE_CHUNK = 4;

    /**
     * 1チャンク（＝1タイル、16×16ブロック）から何点を見るか。256点すべてを見ると、
     * 数百チャンク四方を集めるだけでメインスレッドが数百ミリ秒止まる。海か陸かの判定に
     * 必要なのは「そのチャンクの大まかな性格」なので、格子状に間引いて足りる。
     */
    private static final int SAMPLE_STEP = 4;

    /**
     * このセルを{@link CoarseMap#LAVA_MIXED}（通れるが高コスト）とみなすサンプル比率。
     * これを下回る量の溶岩は、層2・層3が1マス単位で避けられる前提で無視する。
     */
    private static final int LAVA_MIXED_NUMERATOR = 4;

    /**
     * 一度に投げる読み込み要求の上限。要求はXaeroの読み込みスレッドの単一キューに積まれるので、
     * 広い範囲を一気に頼むと地図表示そのものが待たされる。近い側から順に埋まれば
     * 長距離ルートは引けるので、足りなければ次の呼び出しで続きを頼む。
     */
    private static final int MAX_LOAD_REQUESTS = 64;

    /**
     * 1回の読み取りで見る洞窟レイヤーの数の上限。参照Yに近い順に絞る。
     *
     * <p><b>ネザーの高さ({@code 0..127})を{@link #CAVE_MODE_DEPTH}のスライスで刻むと8枚になる。
     * ここを4枚にしていたせいで、歩ける階のレイヤーが丸ごと落ちていた。</b>実機（2026-09-07）:
     * 始点y33・目的地y64で参照Yが48になり、選ばれたのはレイヤー4・3・5・2——歩けるクリムゾンの森
     * (y65〜97)を持つレイヤー6が枠から外れた。落としたレイヤーは{@link #surveyRegions}・
     * {@link #requestLoad}の対象にもならないので、<b>読み込み要求すら出ない</b>（未読み込み
     * リージョンが0になっても「全部見えた」ことにならない）。結果、層1にはそのセルに溶岩の床しか
     * 無いと「見えて」しまい、溶岩を避ける道が地図の上に存在しなくなる
     * （{@code NetherCaveLayerSlabReproTest}）。
     *
     * <p>読む枚数はメインスレッドの地図読みに直接効くが、読むのは<b>メモリに載っているタイルだけ</b>で、
     * データの無いレイヤーはほぼ0コストで終わる。
     *
     * <p><b>{@link CoarseMap#MAX_FLOORS}を超えてはいけない</b>（{@link #layersFor}の「合計を
     * MAX_FLOORS以内に収めること」）。天井の無い次元では地表レイヤーが1枚を占めるので、
     * ここは洞窟レイヤーの枠として{@code MAX_FLOORS}ちょうどに置く——地表を足す側は
     * {@link #layersFor}が1枚ぶん枠を空ける。ネザーの高さを刻んだ8枚のうち2枚は落ちるが、
     * 落ちるのは参照Yから最も遠い2枚で、実機の症例（参照Y=48でレイヤー6が落ちる）は入る。
     */
    private static final int MAX_CAVE_LAYERS = CoarseMap.MAX_FLOORS;

    /**
     * 1つの洞窟レイヤーが持つスライスの厚さ（ブロック）。Xaeroの{@code CAVE_MODE_DEPTH}既定値で、
     * {@code caveStart}からこのぶん下までしか記録されない。これより近い参照Yの差は
     * ほぼ同じ地形しか見えないので、再挑戦の候補として意味がない。
     */
    private static final int CAVE_MODE_DEPTH = 30;

    /**
     * 天井の無い次元で洞窟レイヤーを読む範囲（参照Yからの距離、ブロック）。
     *
     * <p>1枚のレイヤーが持つのは{@code caveStart}から{@link #CAVE_MODE_DEPTH}下までのスライス
     * だけなので、中心が丸ごと1スライスぶん離れたレイヤーは「今いる高さ帯とは別の地形」を
     * 記述している。地上を移動しているときに深い洞窟のレイヤーまで読むのは、メインスレッドの
     * 地図読み（ここが層1でいちばん重い）を増やすだけで案内は変わらない。
     *
     * <p>天井のある次元には掛けない——ネザーはデータが洞窟レイヤーにしか無く、参照Yから
     * 離れたレイヤーを落とすと読めるものが無くなる場面がある。
     */
    private static final int CAVE_LAYER_RELEVANCE_BLOCKS = CAVE_MODE_DEPTH;

    private XaeroMapReader() {
    }

    /**
     * この範囲を読むときに見るべきレイヤー。参照Yに近い順に最大{@value #MAX_CAVE_LAYERS}枚。
     *
     * <p>Xaeroの{@code CaveStartCalculator}は「頭上3×3の全列に不透明ブロックがあるか」で
     * 洞窟レイヤーへ書くかを決める。<b>これは次元の性質ではなくその場の地形の性質</b>なので、
     * 現世の洞窟にいるときも洞窟レイヤーに書かれている——ネザーだけの話ではない。
     *
     * <p>ネザーは頭上が必ず岩盤天井で塞がっているため常に洞窟側へ倒れ、地表レイヤーには何も
     * 入らない。現世は<b>両方</b>に入る（地上を歩けば地表レイヤー、洞窟に潜れば洞窟レイヤー）ので、
     * 地表レイヤーを必ず含めたうえで洞窟レイヤーを足す。
     *
     * <p>ジ・エンドは頭上が開けているので{@code CaveStartCalculator}が地表側を返し、洞窟
     * レイヤーには何も書かれない——{@code caveLayers}が空になって自然に地表だけへ落ちる。
     * （{@code hasSkyLight()}で分けるとエンドを誤って洞窟側に倒すが、そもそも次元で分けない）
     *
     * <p><b>合計を{@link CoarseMap#MAX_FLOORS}以内に収めること。</b>{@code CoarseMapBuilder.putFloor}は
     * 上限を超えたとき<b>最も高い床</b>を捨てる（呼び出し側が絞る前提の実装）。現世では地表の床が
     * まさに最も高いので、地表＋洞窟レイヤーで上限を超えると地表が捨てられ、地上のナビが壊れる。
     * {@link #MAX_CAVE_LAYERS}がその上限に等しいので、地表を足す側では洞窟の枠を1つ減らす。
     *
     * <p>レイヤー番号を{@code caveStart}の計算式から予測しないのは、{@code caveStart}が
     * プレイヤーの頭上の地形次第で決まるため。実際にメモリに載っているものだけを見る。
     */
    private static int[] layersFor(MapProcessor processor, int referenceY) {
        Level level = Minecraft.getInstance().level;
        boolean hasCeiling = level != null && level.dimensionType().hasCeiling();
        List<Integer> caveLayers = new ArrayList<>(loadedLayers(processor));
        caveLayers.removeIf(layer -> layer == SURFACE_LAYER);
        if (caveLayers.isEmpty()) {
            return new int[] {SURFACE_LAYER};
        }
        if (!hasCeiling) {
            caveLayers.removeIf(
                    layer -> Math.abs(layerCenterY(layer) - referenceY) > CAVE_LAYER_RELEVANCE_BLOCKS);
            if (caveLayers.isEmpty()) {
                return new int[] {SURFACE_LAYER};
            }
        }
        caveLayers.sort(Comparator.comparingInt(layer -> Math.abs(layerCenterY(layer) - referenceY)));
        // 天井のある次元は地表レイヤーに何も入らないので枠を空けない。それ以外は地表を必ず残す
        int caveSlots = hasCeiling ? MAX_CAVE_LAYERS : MAX_CAVE_LAYERS - 1;
        int count = Math.min(caveLayers.size(), caveSlots);
        int[] layers = new int[hasCeiling ? count : count + 1];
        int at = 0;
        if (!hasCeiling) {
            layers[at++] = SURFACE_LAYER;
        }
        for (int i = 0; i < count; i++) {
            layers[at++] = caveLayers.get(i);
        }
        return layers;
    }

    /**
     * レイヤー番号が代表するY。{@code caveLayer == caveStart >> 4}の逆算だが、{@code caveStart}は
     * スライスの<b>上端</b>であって中心ではない（実際に記録されるのは
     * {@code [caveStart - CAVE_MODE_DEPTH, caveStart]}）。{@code caveLayer << 4}をそのまま使うと
     * 実際の中心よりCAVE_MODE_DEPTH/2ぶん高く見積もることになり、参照Yに近いレイヤーの選定が
     * 系統的に上へ偏る。
     */
    private static int layerCenterY(int caveLayer) {
        return caveLayer == SURFACE_LAYER || caveLayer == Integer.MIN_VALUE
                ? 0 : (caveLayer << 4) - CAVE_MODE_DEPTH / 2;
    }

    private static List<Integer> loadedLayers(MapProcessor processor) {
        List<Integer> layers = new ArrayList<>();
        processor.getMapWorld().getCurrentDimension().getLayeredMapRegions()
                .applyToEachLoadedLayer((layer, regions) -> layers.add(layer));
        return layers;
    }

    /**
     * 複数レイヤーを重ねて読むときに、セルごとにどのレイヤーの値を採用するかを決める。
     * 参照Yに最も近い高さが勝つ——ネザーでは同じ(x,z)が複数のY帯で記録されうるため。
     *
     * <p>採用元が隣り合うセルで食い違うと、そこは段差として現れる。粗い地図はもともと崖を
     * 起伏として扱うので破綻はしないが、レイヤーをまたぐ垂直移動を層1/2で表現はできない。
     */
    private static final class LayerMerge {

        private final int minX;
        private final int minZ;
        private final int sizeX;
        private final int sizeZ;
        private final int referenceY;
        private final int[] bestDistance;

        LayerMerge(int minX, int minZ, int sizeX, int sizeZ, int referenceY) {
            this.minX = minX;
            this.minZ = minZ;
            this.sizeX = sizeX;
            this.sizeZ = sizeZ;
            this.referenceY = referenceY;
            this.bestDistance = new int[sizeX * sizeZ];
            Arrays.fill(this.bestDistance, Integer.MAX_VALUE);
        }

        /** このセルに{@code height}を書くべきなら{@code true}を返し、勝った距離を記録する。 */
        boolean accept(int x, int z, int height) {
            int localX = x - minX;
            int localZ = z - minZ;
            if (localX < 0 || localX >= sizeX || localZ < 0 || localZ >= sizeZ) {
                return false;
            }
            int index = localZ * sizeX + localX;
            int distance = Math.abs(height - referenceY);
            if (distance >= bestDistance[index]) {
                return false;
            }
            bestDistance[index] = distance;
            return true;
        }
    }

    /**
     * 指定範囲の地表を読む。読めたセルが1つも無ければ{@link CoarseMap#knownCells()}が0になる
     * （その範囲が未訪問か、Xaeroがまだリージョンを読み込んでいない）。
     *
     * <p>{@link #layersFor}が選んだレイヤーはそれぞれ独立した床として{@link CoarseMap}へ積む
     * （1つに潰さない）。天井のある次元では、これで初めて上下に重なる複数の通路を層1が
     * 同時に見られる——潰していた頃は参照Yを変えて読み直す再挑戦（梯子）が必要だったが、
     * 1回の読み取りで全レイヤーぶんの床が揃うので不要になった。
     */
    public static CoarseMap readSurface(int minChunkX, int minChunkZ, int chunksX, int chunksZ, int referenceY) {
        return readSurfaceReporting(minChunkX, minChunkZ, chunksX, chunksZ, referenceY).map();
    }

    /**
     * {@link #readSurface}に<b>レイヤーごとの取り分</b>を添えた版。
     *
     * <p>「地図が見えていない」の内訳は、どのレイヤーからセルが取れたかを出さないと分からない——
     * 歩ける階のレイヤーが空なのか、そもそも読む対象から外れていたのかで打つ手が違う
     * （{@link #MAX_CAVE_LAYERS}参照）。
     */
    public static SurfaceRead readSurfaceReporting(int minChunkX, int minChunkZ, int chunksX, int chunksZ,
                                                    int referenceY) {
        CoarseMapBuilder builder = new CoarseMapBuilder(minChunkX, minChunkZ, chunksX, chunksZ);
        MapProcessor processor = processor();
        if (processor == null) {
            return new SurfaceRead(builder.build(), "no layers");
        }
        LongSet voidCandidates = new LongOpenHashSet();
        StringBuilder perLayer = new StringBuilder();
        for (int caveLayer : layersFor(processor, referenceY)) {
            int before = builder.knownCells();
            readLayer(processor, caveLayer, minChunkX, minChunkZ, chunksX, chunksZ, builder, voidCandidates);
            if (!perLayer.isEmpty()) {
                perLayer.append(' ');
            }
            perLayer.append(caveLayer == SURFACE_LAYER ? "surface" : "L" + caveLayer)
                    .append('=').append(builder.knownCells() - before);
        }
        markVoidCells(builder, voidCandidates);
        return new SurfaceRead(builder.build(), perLayer.toString());
    }

    /**
     * 読んだ地図と、レイヤーごとに<b>新しく床が付いたセルの数</b>。既に別のレイヤーで床が
     * 付いているセルは数えないので、合計は{@link CoarseMap#knownCells()}に一致する。
     */
    public record SurfaceRead(CoarseMap map, String layerBreakdown) {
    }

    /**
     * どのレイヤーからも床が得られなかったセルのうち、空気の列を実際に読めていたものを
     * {@link CoarseMap#VOID}にする。
     *
     * <p><b>レイヤーごとに書かずに最後へ回すのが要点。</b>ネザーのように同じXZが複数のY帯で
     * 記録される次元では、あるレイヤーで床が無くても別のレイヤーには床がある。レイヤー単位で
     * 奈落を書くと、実在する床を持つセルに到達不能な床が1枚余計に積まれる。
     */
    private static void markVoidCells(CoarseMapBuilder builder, LongSet voidCandidates) {
        LongIterator iterator = voidCandidates.iterator();
        while (iterator.hasNext()) {
            long key = iterator.nextLong();
            int chunkX = PackedXZ.x(key);
            int chunkZ = PackedXZ.z(key);
            if (builder.floorCount(chunkX, chunkZ) > 0) {
                continue;
            }
            builder.putFloor(chunkX, chunkZ, CoarseMap.VOID, CoarseMap.UNKNOWN_HEIGHT,
                    CoarseMap.UNKNOWN_HEIGHT, CoarseMap.UNKNOWN_HEIGHT);
        }
    }

    private static void readLayer(MapProcessor processor, int caveLayer,
                                   int minChunkX, int minChunkZ, int chunksX, int chunksZ,
                                   CoarseMapBuilder builder, LongSet voidCandidates) {
        int minRegionX = minChunkX >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionX = (minChunkX + chunksX - 1) >> CHUNKS_PER_REGION_SHIFT;
        int minRegionZ = minChunkZ >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionZ = (minChunkZ + chunksZ - 1) >> CHUNKS_PER_REGION_SHIFT;

        for (int regionX = minRegionX; regionX <= maxRegionX; regionX++) {
            for (int regionZ = minRegionZ; regionZ <= maxRegionZ; regionZ++) {
                forEachLoadedTile(processor, caveLayer, regionX, regionZ,
                        tile -> readTile(tile, builder, voidCandidates));
            }
        }
    }

    /**
     * 廊下（層1のwaypoint間の線分±マージン）をブロック解像度で読む。{@link #readSurface}と違い
     * 間引きをしない（256点/チャンク全部）ので、狭い範囲（廊下1本96×96ブロック程度）専用。
     */
    public static SurfaceGrid readSurfaceDetailed(int minBlockX, int minBlockZ, int sizeX, int sizeZ,
                                                   int referenceY) {
        MapProcessor processor = processor();
        if (processor == null) {
            return new SurfaceGridBuilder(minBlockX, minBlockZ, sizeX, sizeZ).build();
        }
        return readDetailed(processor, layersFor(processor, referenceY), minBlockX, minBlockZ, sizeX, sizeZ, referenceY);
    }

    /**
     * 地表レイヤーだけをブロック解像度で読む（現世の窓の外の推定、{@code SurfaceCostToGo}）。洞窟レイヤーは混ぜない——
     * プレイヤーが地下にいても、窓の外で知りたいのは地表をどう歩くかなので。
     */
    public static SurfaceGrid readSurfaceLayerDetailed(int minBlockX, int minBlockZ, int sizeX, int sizeZ) {
        MapProcessor processor = processor();
        if (processor == null) {
            return new SurfaceGridBuilder(minBlockX, minBlockZ, sizeX, sizeZ).build();
        }
        return readDetailed(processor, new int[] {SURFACE_LAYER}, minBlockX, minBlockZ, sizeX, sizeZ, 0);
    }

    private static SurfaceGrid readDetailed(MapProcessor processor, int[] layers, int minBlockX, int minBlockZ,
                                            int sizeX, int sizeZ, int referenceY) {
        SurfaceGridBuilder builder = new SurfaceGridBuilder(minBlockX, minBlockZ, sizeX, sizeZ);

        int minChunkX = minBlockX >> 4;
        int maxChunkX = (minBlockX + sizeX - 1) >> 4;
        int minChunkZ = minBlockZ >> 4;
        int maxChunkZ = (minBlockZ + sizeZ - 1) >> 4;
        int minRegionX = minChunkX >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionX = maxChunkX >> CHUNKS_PER_REGION_SHIFT;
        int minRegionZ = minChunkZ >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionZ = maxChunkZ >> CHUNKS_PER_REGION_SHIFT;

        LayerMerge merge = new LayerMerge(minBlockX, minBlockZ, sizeX, sizeZ, referenceY);
        for (int caveLayer : layers) {
            for (int regionX = minRegionX; regionX <= maxRegionX; regionX++) {
                for (int regionZ = minRegionZ; regionZ <= maxRegionZ; regionZ++) {
                    forEachLoadedTile(processor, caveLayer, regionX, regionZ,
                            tile -> readTileDetailed(tile, builder, merge));
                }
            }
        }
        return builder.build();
    }

    /**
     * 1枚のタイルが記録している高さ。洞窟レイヤーのタイルは{@code caveStart}から{@code CAVE_MODE_DEPTH}ぶん下までの
     * スライスしか見ていないので、その外の高さについて地図は何も知らない。
     */
    @FunctionalInterface
    public interface SliceVisitor {

        /**
         * @param chunk  {@link PackedXZ#pack}したチャンク座標
         * @param top    記録している最も高いY。柱を全部見たタイルなら{@link Integer#MAX_VALUE}
         * @param bottom 記録している最も低いY。柱を全部見たタイルなら{@link Integer#MIN_VALUE}
         */
        void slice(long chunk, int top, int bottom);
    }

    /** {@link #forEachCaveFloor}が1本の柱について報告する床。 */
    @FunctionalInterface
    public interface FloorVisitor {

        /**
         * @param floorTopY このレイヤーで見つかった、いちばん上の固体ブロックのY。立つのは1つ上
         * @param lava      その面が溶岩か
         */
        void floor(int x, int z, int floorTopY, boolean lava);
    }

    /**
     * 洞窟レイヤーが持つ床を<b>ブロック解像度・レイヤーごと</b>に1つずつ報告する。
     * 3D粗層（{@code VoxelTerrain}）の唯一のデータ源。
     *
     * <p>{@link #readSurfaceDetailed}と違い<b>レイヤーを1枚に潰さない</b>。潰すとネザーで
     * 上下に重なる通路のうち1枚しか残らず、3次元にした意味が消える。{@link #readSurface}と違い
     * <b>チャンク平均にもしない</b>——実測で、チャンク平均の床では歩ける格子が全体の6%にしか
     * ならず、ガイドが「知らない場所をまっすぐ橋で渡る方が安い」と答えるようになる。
     *
     * <p>{@link #MAX_CAVE_LAYERS}の枠も掛けない。あれは{@link CoarseMap#MAX_FLOORS}に収める
     * ための制限で、こちらの格子には効かない（同じ柱に何枚の床があってもセルが別なら別に入る）。
     *
     * <p><b>メインスレッド専用。</b>Xaeroのリージョン構造を触る。
     *
     * @param step 何ブロックおきに見るか。格子のセル辺の半分にすると、1セルにつき数点が入る
     * @param mappedSlice タイルがあったチャンクと、そのタイルが記録している高さの範囲（タイルごとに1回）。
     *                    床が1枚も無くても呼ぶ——地図が見た上で床が無い場所と、見ていない場所を分けるため
     * @return 報告した床の数。0なら、この範囲の地図をXaeroがまだ持っていない
     */
    public static int forEachCaveFloor(int minBlockX, int minBlockZ, int sizeX, int sizeZ,
                                        int referenceY, int step, FloorVisitor visitor, SliceVisitor mappedSlice) {
        MapProcessor processor = processor();
        if (processor == null) {
            return 0;
        }
        int minRegionX = (minBlockX >> 4) >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionX = ((minBlockX + sizeX - 1) >> 4) >> CHUNKS_PER_REGION_SHIFT;
        int minRegionZ = (minBlockZ >> 4) >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionZ = ((minBlockZ + sizeZ - 1) >> 4) >> CHUNKS_PER_REGION_SHIFT;
        int[] reported = {0};
        for (int caveLayer : allLayers(processor, referenceY)) {
            for (int regionX = minRegionX; regionX <= maxRegionX; regionX++) {
                for (int regionZ = minRegionZ; regionZ <= maxRegionZ; regionZ++) {
                    forEachLoadedTile(processor, caveLayer, regionX, regionZ, tile -> {
                        int blockX = tile.getChunkX() * 16;
                        int blockZ = tile.getChunkZ() * 16;
                        long chunk = PackedXZ.pack(tile.getChunkX(), tile.getChunkZ());
                        int caveStart = tile.getWrittenCaveStart();
                        if (caveStart == Integer.MAX_VALUE || caveStart == Integer.MIN_VALUE) {
                            // 地表レイヤーと全高の洞窟モードは柱を下まで見ている
                            mappedSlice.slice(chunk, Integer.MAX_VALUE, Integer.MIN_VALUE);
                        } else {
                            // MapWriter#writeChunkの走査範囲（lowH = caveStart + 1 - caveDepth）
                            mappedSlice.slice(chunk, caveStart, caveStart + 1 - tile.getWrittenCaveDepth());
                        }
                        for (int x = 0; x < 16; x += step) {
                            for (int z = 0; z < 16; z += step) {
                                if (blockX + x < minBlockX || blockX + x >= minBlockX + sizeX
                                        || blockZ + z < minBlockZ || blockZ + z >= minBlockZ + sizeZ) {
                                    continue;
                                }
                                MapBlock block = tile.getBlock(x, z);
                                if (block == null || isEmpty(block)) {
                                    continue;
                                }
                                boolean lava = isLava(block);
                                // 水は水面が通れる高さ。水底の高さを渡すと立てない所を床にしてしまう
                                int height = !lava && isWater(block) ? block.getTopHeight() : block.getHeight();
                                visitor.floor(blockX + x, blockZ + z, height, lava);
                                reported[0]++;
                            }
                        }
                    });
                }
            }
        }
        return reported[0];
    }

    /**
     * メモリに載っている全レイヤー。{@link #layersFor}と違って枚数を絞らない
     * （{@link #forEachCaveFloor}専用）。参照Yに近い順に並べるのは、途中で打ち切られたときに
     * 手前の高さ帯が残るようにするため。
     */
    private static int[] allLayers(MapProcessor processor, int referenceY) {
        List<Integer> layers = new ArrayList<>(loadedLayers(processor));
        layers.sort(Comparator.comparingInt(layer -> Math.abs(layerCenterY(layer) - referenceY)));
        return layers.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * 範囲内のリージョンの状態。読めたセルが少ないとき、原因は2つに割れる。
     * 訪れてはいるがまだメモリに無い（{@code pendingLoad}）のか、そもそも訪れていない
     * （{@code loaded}にも{@code pendingLoad}にも数えられない）のか。前者なら
     * {@link #requestLoad}で埋まるが、後者には打つ手が無い。
     *
     * <p>{@code pendingLoad}が「ディスクにある数」ではないことに注意。Xaeroはリージョンの
     * 器を作った時点（読み込みを頼んだとき）で、その検出情報を捨てる（{@code MapLayer.removeRegionDetection}）。
     * つまりこれは「ディスクにあって、まだ読み込みを頼んでいないもの」の数で、<b>0でも読み終わったとは限らない</b>。
     */
    public record RegionStats(int inRange, int loaded, int pendingLoad, int loading) {
    }

    /** {@link #readSurface}と同じ範囲について、リージョンの読み込み状況だけを数える。 */
    public static RegionStats surveyRegions(int minChunkX, int minChunkZ, int chunksX, int chunksZ,
                                             int referenceY) {
        MapProcessor processor = processor();
        if (processor == null) {
            return new RegionStats(0, 0, 0, 0);
        }

        int inRange = 0;
        int loaded = 0;
        int pendingLoad = 0;
        int loading = 0;
        int minRegionX = minChunkX >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionX = (minChunkX + chunksX - 1) >> CHUNKS_PER_REGION_SHIFT;
        int minRegionZ = minChunkZ >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionZ = (minChunkZ + chunksZ - 1) >> CHUNKS_PER_REGION_SHIFT;
        for (int caveLayer : layersFor(processor, referenceY)) {
            MapLayer layer = processor.getMapWorld().getCurrentDimension()
                    .getLayeredMapRegions().getLayer(caveLayer);
            for (int regionX = minRegionX; regionX <= maxRegionX; regionX++) {
                for (int regionZ = minRegionZ; regionZ <= maxRegionZ; regionZ++) {
                    inRange++;
                    MapRegion region = processor.getLeafMapRegion(caveLayer, regionX, regionZ, false);
                    if (region != null && region.isLoaded()) {
                        loaded++;
                    } else if (region != null && region.isBeingWritten()
                            && (region.reloadHasBeenRequested() || region.getLoadState() == 1)) {
                        // Xaeroがプレイヤーの周りを書くために読んでいる領域だけ。ほかの領域は表示用のキャッシュが
                        // あれば画像だけ読まれて地形は空のまま終わるので、待っても地図は増えない
                        loading++;
                    }
                    if (layer != null && layer.getRegionDetection(regionX, regionZ) != null) {
                        pendingLoad++;
                    }
                }
            }
        }
        return new RegionStats(inRange, loaded, pendingLoad, loading);
    }

    /**
     * 範囲内の「ディスクにあるのにまだ読み込まれていない」リージョンに読み込みを要求する。
     * 実際に読み込まれるのは非同期なので、戻り値が0になるまで（あるいは諦めるまで）
     * 呼び出し側が待つ必要がある。要求できた数を返す。
     *
     * <p>Xaeroは地図を表示するために必要になった範囲しかメモリに載せない。起動直後や、
     * 世界地図を一度も開いていない状態では、訪問済みの土地でも1つも読み込まれていない。
     */
    public static int requestLoad(int minChunkX, int minChunkZ, int chunksX, int chunksZ, int referenceY) {
        MapProcessor processor = processor();
        if (processor == null) {
            return 0;
        }

        int requested = 0;
        int minRegionX = minChunkX >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionX = (minChunkX + chunksX - 1) >> CHUNKS_PER_REGION_SHIFT;
        int minRegionZ = minChunkZ >> CHUNKS_PER_REGION_SHIFT;
        int maxRegionZ = (minChunkZ + chunksZ - 1) >> CHUNKS_PER_REGION_SHIFT;
        // 上限はレイヤー横断で1つ。レイヤーごとに満額使うとXaeroの単一読み込みキューが溢れ、
        // 地図表示そのものが待たされる
        for (int caveLayer : layersFor(processor, referenceY)) {
            if (requested >= MAX_LOAD_REQUESTS) {
                break;
            }
            MapLayer layer = processor.getMapWorld().getCurrentDimension()
                    .getLayeredMapRegions().getLayer(caveLayer);
            if (layer == null) {
                continue;
            }
            for (int regionX = minRegionX; regionX <= maxRegionX && requested < MAX_LOAD_REQUESTS; regionX++) {
                for (int regionZ = minRegionZ; regionZ <= maxRegionZ && requested < MAX_LOAD_REQUESTS; regionZ++) {
                    // 検出情報が無い＝未訪問か、すでに読み込み済み。どちらも要求する意味が無い
                    // （要求すると空のリージョンをメモリに作るだけで終わる）
                    if (layer.getRegionDetection(regionX, regionZ) == null) {
                        continue;
                    }
                    // ここだけcreate=true。読み込みを頼むにはリージョンの器そのものが要る
                    MapRegion region = processor.getLeafMapRegion(caveLayer, regionX, regionZ, true);
                    if (region == null || region.isLoaded()) {
                        continue;
                    }
                    processor.getMapSaveLoad().requestLoad(region, "xaeronav");
                    requested++;
                }
            }
        }
        return requested;
    }

    /**
     * 1レイヤーが、ある範囲についてどれだけデータを持っているか。{@code caveLayer}が
     * {@link Integer#MAX_VALUE}なら地表レイヤー。
     */
    public record LayerProbe(int caveLayer, int knownCells, int minHeight, int maxHeight) {

        public boolean isSurface() {
            return caveLayer == Integer.MAX_VALUE;
        }
    }

    /**
     * メモリに載っている全レイヤーを、選定・マージを通さずそのまま個別に読んで比べる診断用。
     * ネザーで「地表レイヤーが空で洞窟レイヤーに散っている」ことを実データで確かめるためのもの。
     */
    public static List<LayerProbe> probeLayers(int minChunkX, int minChunkZ, int chunksX, int chunksZ) {
        MapProcessor processor = processor();
        if (processor == null) {
            return List.of();
        }
        List<LayerProbe> probes = new ArrayList<>();
        for (int caveLayer : loadedLayers(processor)) {
            CoarseMapBuilder builder = new CoarseMapBuilder(minChunkX, minChunkZ, chunksX, chunksZ);
            // 1レイヤーだけを読むので、1セルに複数の床が積まれることはない（floor 0だけを見ればよい）。
            // 奈落の印は付けない——この診断が答えるのは「このレイヤーが床をどれだけ持っているか」で、
            // 高さを持たないVOIDの床を混ぜるとknownCellsも高さの範囲も意味が変わる
            readLayer(processor, caveLayer, minChunkX, minChunkZ, chunksX, chunksZ, builder,
                    new LongOpenHashSet());
            CoarseMap map = builder.build();

            int minHeight = Integer.MAX_VALUE;
            int maxHeight = Integer.MIN_VALUE;
            for (int chunkX = minChunkX; chunkX < minChunkX + chunksX; chunkX++) {
                for (int chunkZ = minChunkZ; chunkZ < minChunkZ + chunksZ; chunkZ++) {
                    if (map.floorCount(chunkX, chunkZ) == 0) {
                        continue;
                    }
                    short height = map.heightAtFloor(chunkX, chunkZ, 0);
                    minHeight = Math.min(minHeight, height);
                    maxHeight = Math.max(maxHeight, height);
                }
            }
            probes.add(new LayerProbe(caveLayer, map.knownCells(),
                    minHeight == Integer.MAX_VALUE ? 0 : minHeight,
                    maxHeight == Integer.MIN_VALUE ? 0 : maxHeight));
        }
        probes.sort(Comparator.comparingInt(LayerProbe::caveLayer));
        return probes;
    }

    /** Xaeroの洞窟モード設定。0=無効（地表レイヤーへ）/ 1=Y帯ごとに分割 / 2=単一レイヤー。 */
    public static int caveModeType() {
        MapProcessor processor = processor();
        return processor == null ? -1 : processor.getMapWorld().getCurrentDimension().getCaveModeType();
    }

    private static MapProcessor processor() {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.isSameThread()) {
            throw new IllegalStateException("XaeroMapReader must be called from the main thread");
        }
        WorldMapSession session = WorldMapSession.getCurrentSession();
        if (session == null || !session.isUsable()) {
            return null;
        }
        MapProcessor processor = session.getMapProcessor();
        // Xaeroのリージョン取得は、プレイヤーの次元でなく開いている地図の次元を参照する
        return processor != null && XaeroMapCoords.isViewingPlayerDimension(processor, mc.level) ? processor : null;
    }

    /**
     * 1リージョンの中の読み込み済みタイルをすべて訪ねる。リージョン→タイルチャンク→タイルの
     * 3重の入れ子と「読めているか」の判定は、粗い読み方（{@link #readTile}）でも
     * ブロック解像度（{@link #readTileDetailed}）でも変わらないのでここに畳んである。
     */
    private static void forEachLoadedTile(MapProcessor processor, int caveLayer, int regionX, int regionZ,
                                           Consumer<MapTile> visitor) {
        // create=falseなので、Xaeroがまだ読み込んでいないリージョンはnullで返る。
        // ここでディスクから読ませないのは、読み込みが非同期で完了を待てないため
        MapRegion region = processor.getLeafMapRegion(caveLayer, regionX, regionZ, false);
        if (region == null || !region.isLoaded()) {
            return;
        }
        for (int tileChunkX = 0; tileChunkX < TILE_CHUNKS_PER_REGION; tileChunkX++) {
            for (int tileChunkZ = 0; tileChunkZ < TILE_CHUNKS_PER_REGION; tileChunkZ++) {
                MapTileChunk tileChunk = region.getChunk(tileChunkX, tileChunkZ);
                if (tileChunk == null) {
                    continue;
                }
                for (int tileX = 0; tileX < TILES_PER_TILE_CHUNK; tileX++) {
                    for (int tileZ = 0; tileZ < TILES_PER_TILE_CHUNK; tileZ++) {
                        MapTile tile = tileChunk.getTile(tileX, tileZ);
                        if (tile == null || !tile.isLoaded()) {
                            continue;
                        }
                        visitor.accept(tile);
                    }
                }
            }
        }
    }

    /**
     * 1タイル＝1チャンク。タイル自身がチャンク座標を持っているので、外側の添字から復元する必要はない。
     *
     * <p>{@link #readSurface}が複数レイヤーを読むとき、ここは呼ばれるたびに床を1つ
     * {@link CoarseMapBuilder#putFloor}で積む。レイヤーを1つの高さへ潰さない——潰すと
     * 天井のある次元で上下に重なる独立した通路が、片方だけ生き残ったり不当な段差として
     * 繋がって見えたりする。
     */
    private static void readTile(MapTile tile, CoarseMapBuilder builder, LongSet voidCandidates) {
        int waterSamples = 0;
        int lavaSamples = 0;
        int heightSum = 0;
        int heightSamples = 0;
        int minHeight = Integer.MAX_VALUE;
        int maxHeight = Integer.MIN_VALUE;
        // 溶岩面の高さの平均。samplesが全部溶岩だった稀なケース（下記）だけで使う
        int lavaHeightSum = 0;
        int samples = 0;
        // 「床が無いと分かっている」列の数。Xaeroは不透明ブロックが1つも無い列に空気を書くので、
        // タイルが存在するのに空気だけ＝奈落。タイルそのものが無い（未訪問）のとは別物
        int voidSamples = 0;

        for (int x = 0; x < 16; x += SAMPLE_STEP) {
            for (int z = 0; z < 16; z += SAMPLE_STEP) {
                MapBlock block = tile.getBlock(x, z);
                if (block == null) {
                    continue;
                }
                if (isEmpty(block)) {
                    voidSamples++;
                    continue;
                }
                samples++;
                boolean water = isWater(block);
                boolean lava = !water && isLava(block);
                // 水面の高さを使うのは、粗いルートが見るのが「そこを通れるか」だから。
                // 水底の高さで段差を測ると、深い海が巨大な崖として現れて経路が歪む
                int sampleHeight = water ? block.getTopHeight() : block.getHeight();
                if (water) {
                    waterSamples++;
                } else if (lava) {
                    lavaSamples++;
                    lavaHeightSum += sampleHeight;
                    // 溶岩面は代表高さ（＝waypointのY）から除く。溶岩は立てないので、
                    // その高さを混ぜるとwaypointが溶岩の海の水面に落ち、層2の
                    // resolveStandableが到達できなくなる
                    continue;
                }
                heightSum += sampleHeight;
                heightSamples++;
                minHeight = Math.min(minHeight, sampleHeight);
                maxHeight = Math.max(maxHeight, sampleHeight);
            }
        }

        if (samples == 0) {
            // 床のある列が1つも無い。空気の列を実際に読めていたなら、それは「まだ知らない」ではなく
            // 「床が無い」という情報なので、未訪問と同じ扱いにしてはいけない。ただし他のレイヤーが
            // このセルに床を持っているかもしれないので、ここでは覚えるだけにして判定は全レイヤーを
            // 読み終えてから行う（{@link #markVoidCells}）
            if (voidSamples > 0) {
                voidCandidates.add(PackedXZ.pack(tile.getChunkX(), tile.getChunkZ()));
            }
            return;
        }
        // 溶岩は水と同じく「過半数」で通行不能とし、それ未満は通れるが高いセルに落とす。
        // 以前はこの1/4の量で通行不能にしていたが、溶岩が地形の一部であるネザーでは
        // 既知セルの58%が壁になり、出発点すら通行不能になっていた
        byte kind;
        if (lavaSamples * 2 >= samples) {
            kind = CoarseMap.LAVA;
        } else if (lavaSamples * LAVA_MIXED_NUMERATOR >= samples) {
            kind = CoarseMap.LAVA_MIXED;
        } else if (waterSamples * 2 >= samples) {
            kind = CoarseMap.WATER;
        } else {
            kind = CoarseMap.LAND;
        }
        // heightSamples==0はサンプル全部が溶岩のときだけ（＝kindは必ずLAVA）。ここは溶岩面の高さで
        // 正しい——BridgePolicy.BRIDGEでこのセルを渡るとき、足場を置くのがまさにその高さになる
        int averageHeight = heightSamples > 0 ? heightSum / heightSamples : lavaHeightSum / lavaSamples;
        int representativeMin = heightSamples > 0 ? minHeight : averageHeight;
        int representativeMax = heightSamples > 0 ? maxHeight : averageHeight;
        builder.putFloor(tile.getChunkX(), tile.getChunkZ(), kind, averageHeight, representativeMin,
                representativeMax);
    }

    /**
     * 1タイル分をブロック解像度（256点）で読む。{@link #readTile}と違い間引かない — 廊下限定の
     * 狭い範囲でしか呼ばないので、ここで数百チャンク分を舐める心配は無い。
     */
    private static void readTileDetailed(MapTile tile, SurfaceGridBuilder builder, LayerMerge merge) {
        int blockX = tile.getChunkX() * 16;
        int blockZ = tile.getChunkZ() * 16;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                MapBlock block = tile.getBlock(x, z);
                if (block == null || isEmpty(block)) {
                    continue;
                }
                boolean lava = isLava(block);
                boolean water = !lava && isWater(block);
                // 採用の判定は通れる高さで行う。水は水面、それ以外は地表そのもの
                int mergeHeight = water ? block.getTopHeight() : block.getHeight();
                if (!merge.accept(blockX + x, blockZ + z, mergeHeight)) {
                    continue;
                }
                if (lava) {
                    builder.put(blockX + x, blockZ + z, CoarseMap.LAVA, block.getHeight());
                } else if (water) {
                    // 水底と水面の両方が読めるので、層1（水面のみ）には無い水深を持たせられる
                    builder.put(blockX + x, blockZ + z, CoarseMap.WATER, block.getHeight(), block.getTopHeight());
                } else {
                    builder.put(blockX + x, blockZ + z, CoarseMap.LAND, block.getHeight());
                }
            }
        }
    }

    /**
     * 水は地表のブロックとしてではなくオーバーレイとして記録される。海底の砂が{@code state}に入り、
     * その上に水のオーバーレイが乗る形なので、{@code state}だけを見ると海が砂浜に見える。
     */
    private static boolean isWater(MapBlock block) {
        ArrayList<Overlay> overlays = block.getOverlays();
        if (overlays != null) {
            for (Overlay overlay : overlays) {
                if (overlay.isWater()) {
                    return true;
                }
            }
        }
        BlockState state = block.getState();
        return state != null && state.getFluidState().is(FluidTags.WATER);
    }

    /**
     * この列にこのレイヤーのデータが無いか。
     *
     * <p>Xaeroは走査範囲に不透明ブロックを1つも見つけられなかった列を、空気かつ高さ
     * {@code worldBottomY}（ネザーなら0）として書く（{@code MapWriter#loadPixel}）。洞窟レイヤーは
     * {@code caveStart}から{@code CAVE_MODE_DEPTH}ブロック下までしか見ないので、これが普通に起きる。
     *
     * <p>そのまま読むと奈落の底に地面があることになり、waypointが{@code y=1}へ落ちる。地表レイヤーは
     * 常に下まで走査して必ず何かに当たるので、空気は「データが無い」の印として使える。
     */
    @SuppressWarnings("deprecation")
    private static boolean isEmpty(MapBlock block) {
        BlockState state = block.getState();
        return state == null || state.isAir();
    }

    private static boolean isLava(MapBlock block) {
        BlockState state = block.getState();
        return state != null && state.getFluidState().is(FluidTags.LAVA);
    }
}
