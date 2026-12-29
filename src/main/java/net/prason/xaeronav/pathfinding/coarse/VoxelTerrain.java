package net.prason.xaeronav.pathfinding.coarse;

import java.util.Arrays;
import java.util.function.LongPredicate;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
//? if >=1.17 {
import net.minecraft.world.level.LevelHeightAccessor;
//?} else {
/*import net.minecraft.world.level.Level;
*///?}
import net.prason.xaeronav.pathfinding.world.SearchBounds;
import net.prason.xaeronav.util.PackedXZ;
import net.prason.xaeronav.util.GameCompat;

/**
 * 経路全体を覆う<b>3次元</b>の粗い地形。{@link VoxelCostToGo}のためだけに存在する。
 *
 * <p>層1（{@link CoarseMap}）と役割は同じ「遠くの地形をざっくり知る」だが、あちらは1セルが
 * チャンク1本＝2.5次元で、天井のある次元では<b>何の情報も与えない</b>。実測（ユーザーの停止ルート
 * {@code (-328,64,696)→(-259,64,379)}）では、層1のcost-to-goを掛けた探索は始点から1歩も動けず、
 * ガイド無しで全世界が見えていても300万ノードで未到達だった。同じルートを、ここが作る3次元の
 * 格子から作ったガイドで解くと到達する。ネザーの縦に積まれたトンネルは、柱ごとに床を数枚持つ
 * 表現では表せない。
 *
 * <p><b>正確である必要はない。</b>床の位置だけを知り、それ以外を一律「空洞」と見なすモデルでも
 * 到達した。Xaeroの洞窟レイヤーが提供できるのはまさに「柱ごと・スライスごとの床Y」なので、
 * この粒度で足りることが設計の前提になっている。
 *
 * <p>セルの種別は3つで、<b>既定は{@link #OPEN}＝「床は知らない」</b>。{@link #OPEN}を壁にすると、
 * 地図の無い領域にある迂回路ごと消えて、ガイドが「行けない」としか言わなくなる。値段の付け方は
 * {@link VoxelCostToGo}側で、実費のまま使う（縮める・比を落とすは測って外してある）。
 * 例外は地図がチャンクごと持っていない柱（{@link #markUnknown}）で、こちらは橋と疾走の間の値段にする。
 *
 * <p><b>この層の急所は{@link #boxFor}のY</b>。次元の全高で取ると、次元が中身より高い環境で
 * 岩盤天井より上の空きが格子の半分を占め、ガイドが「天井の上を橋で走る」道を描く。
 *
 * <p>データ源は<b>Xaeroの洞窟レイヤーだけ</b>。読み込み済みチャンクの実データを重ねても
 * <b>実測では経路が1手も変わらなかった</b>（ユーザーの停止ルートで4.3万セルを壁に塗っても
 * 結果が同一）。そのために探索用の{@code CellSource}を数百万回読む価値は無い。
 *
 * <p>生成後は{@link #markFloor}で埋め、{@link VoxelCostToGo#build}へ渡したら以後変更しないこと
 * （ガイドはこの配列を読み続ける）。
 */
public final class VoxelTerrain {

    // 値の大小がそのまま上書きの優先順位。1つのセルには複数の柱・複数のレイヤーが入るので、
    // 書いた順で結果が変わってはいけない
    /** 立てる床が無い（空洞・未知）。渡るには橋を架ける。 */
    public static final byte OPEN = 0;

    /** 溶岩の面。立てないうえ、橋を架けられる長さも空中より短い。 */
    public static final byte LAVA = 1;

    /** 立てる床がある。走って通れる。 */
    public static final byte STANDABLE = 2;

    /** 格子の一辺の既定（ブロック）。実測でこの粒度なら経路全体を覆っても1秒台で組める。 */
    public static final int DEFAULT_CELL_BLOCKS = 4;

    /**
     * 地図から床を拾う間隔（ブロック）。格子のセル辺の半分——1セルにつき数点入る粒度で見ないと、
     * 幅の狭い通路が抜け落ちる。{@link #connectFloors}は隣の標本をこの間隔で探すので、
     * 読む側（{@code NetherVoxelGuide}）と必ず同じ値を使うこと。
     */
    public static final int FLOOR_SAMPLE_BLOCKS = DEFAULT_CELL_BLOCKS / 2;

    /**
     * 隣の標本（{@link #FLOOR_SAMPLE_BLOCKS}先）の床へ歩いて移れる段差の上限。上りは1ブロックごとに1段ずつなので
     * 標本の間隔と同じ2、下りは落下ダメージを許さない既定の設定で1手に降りられる3。
     * 実測（2026-09-27、{@code VoxelEstimateErrorBenchTest}）では上り1〜3・下り2〜5のどれでも同じ程度に効き、
     * 下り2だけが目に見えて悪い。
     */
    static final int MAX_SAMPLE_CLIMB_BLOCKS = 2;
    static final int MAX_SAMPLE_DROP_BLOCKS = 3;

    /**
     * 格子の総数の上限。超えるぶんはセルを粗くして吸収する（{@link #cellBlocksFor}）。
     *
     * <p>目的地が遠いほど箱が広がるので、ここが無いと確保量も構築時間も距離の2乗で伸びる。
     * 実測では50万セル（543ブロック四方・ネザー全高）で約1.2秒・約5MB。
     */
    private static final int MAX_CELLS = 500_000;

    /** 粗くしていく順。ここを使い切ってもなお超えるなら、その箱はそもそも扱わない。 */
    private static final int[] CELL_LADDER = {DEFAULT_CELL_BLOCKS, 6, 8, 12, 16, 24, 32};

    /**
     * 始点・目的地の周りへ広げる幅（ブロック）。
     *
     * <p>両端を結ぶ帯だけでは足りない——ネザーの正しい道は横へ大きく膨らむ。
     *
     * <p><b>ここが狭いと、箱の外を通る道は粗層にとって存在しない。</b>実機セーブの溶岩の海（約300ブロックのルート）では、
     * 最適な道が<b>186ステップぶん箱の外</b>を通り、そのぶん見積もりが真値の1.41倍へ膨らんでいた。溶岩を渡る道の方は
     * 箱に収まって0.73〜0.91倍に見えるので、<b>窓の外の推定がいちばん楽観的な回廊</b>＝溶岩側が選ばれ、
     * 歩き通しが最適の1.26〜1.28倍になる（ふだんのネザーは1.00〜1.02倍）。
     *
     * <p><b>一様な倍率では直せない</b>（{@code NavGraphGuide.VOXEL_FAR_SCALE}）。誤差の向きが回廊ごとに逆なので、
     * 掛け算は両方を同じだけ動かすだけで順序を変えられない。ここを広げると較正が0.79〜0.81へ<b>揃い</b>、
     * そこで初めて一様な倍率が本来の意味（縮みの補正）を持つ。
     *
     * <p>値は実測。192・256・320はどれもネザー7本で同じ質（平均1.006・最悪1.024）になり、128だけが1.082/1.279。
     * <b>最小の192ではなく256を採る</b>のは、測ったのが1つの溶岩の海の3本だけで、ぎりぎりの値は別の地形で
     * 足りなくなるため。広げるほど地図の走査面積が増える（256で約2.6倍、{@code NetherVoxelGuide}はこれを
     * メインスレッドで読む）ので、際限なく広げてもいけない。
     *
     * <p>{@link #MAX_CELLS}の梯子が受けるので、広げてもセル数は増えない——代わりにセル辺が4から6へ粗くなる。
     */
    public static final int MARGIN_BLOCKS = 256;

    private final SearchBounds box;
    private final int cellBlocks;
    private final boolean lavaPassable;
    private final int nx;
    private final int ny;
    private final int nz;
    private final byte[] kind;
    private final boolean[] unknownColumn;
    private boolean[] unknownCell;
    private final LongArrayList floors = new LongArrayList();
    private int[] links;
    private int floorMarks;

    private VoxelTerrain(SearchBounds box, int cellBlocks, boolean lavaPassable, int nx, int ny, int nz) {
        this.box = box;
        this.cellBlocks = cellBlocks;
        this.lavaPassable = lavaPassable;
        this.nx = nx;
        this.ny = ny;
        this.nz = nz;
        this.kind = new byte[nx * ny * nz];
        this.unknownColumn = new boolean[nx * nz];
    }

    /**
     * 地図がチャンクごと持っていない柱に印を付ける（{@code knownChunk}のキーは{@link PackedXZ#pack}したチャンク座標）。
     * 床を拾うのと同じ間隔で見るので、既知と未知のチャンクにまたがるセルは未知になる。
     *
     * <p>{@link #OPEN}は「床を知らない」で、地図が見た上で床が無い（空洞・溶岩の海の上）場所と、
     * 地図がそもそも見ていない場所の両方を含む。後者まで橋の値段で見ると、初めて行くネザーでは
     * 歩いた帯の外が全部「橋が要る」になり、ガイドが歩いた帯へ戻れと言い続ける（{@link VoxelCostToGo#UNKNOWN_PENALTY}）。
     */
    public void markUnknown(LongPredicate knownChunk) {
        for (int x = box.minX(); x <= box.maxX(); x += FLOOR_SAMPLE_BLOCKS) {
            for (int z = box.minZ(); z <= box.maxZ(); z += FLOOR_SAMPLE_BLOCKS) {
                if (!knownChunk.test(PackedXZ.pack(x >> 4, z >> 4))) {
                    unknownColumn[cellIndex(z, box.minZ()) * nx + cellIndex(x, box.minX())] = true;
                }
            }
        }
    }

    /** 柱{@code (x, z)}の高さ{@code y}を地図が記録しているか。 */
    @FunctionalInterface
    public interface Coverage {
        boolean covers(int x, int y, int z);
    }

    /**
     * 地図がある柱でも、記録している高さの外を未知にする（Xaeroの洞窟レイヤー1枚が持つのは30ブロックのスライスだけで、
     * 歩いていない高さ帯は柱ごとに抜けている）。セルの中心の高さを床と同じ間隔の柱で見て、1本でも外れたら未知。
     */
    public void markUncovered(Coverage coverage) {
        unknownCell = new boolean[kind.length];
        for (int x = box.minX(); x <= box.maxX(); x += FLOOR_SAMPLE_BLOCKS) {
            for (int z = box.minZ(); z <= box.maxZ(); z += FLOOR_SAMPLE_BLOCKS) {
                int column = cellIndex(z, box.minZ()) * nx + cellIndex(x, box.minX());
                if (unknownColumn[column]) {
                    continue;
                }
                for (int j = 0; j < ny; j++) {
                    if (!coverage.covers(x, box.minY() + j * cellBlocks + cellBlocks / 2, z)) {
                        unknownCell[j * nx * nz + column] = true;
                    }
                }
            }
        }
    }

    /** 地図がチャンクごと持っていない柱のセルか（{@link #markUnknown}）、記録している高さの外か（{@link #markUncovered}）。 */
    boolean unknownAt(int index) {
        return unknownColumn[index % (nx * nz)] || unknownCell != null && unknownCell[index];
    }

    /**
     * 床の上下に残す余白（ブロック）。床そのものだけでは足りない——経路は床の上を通るし、
     * 地図に無い床が少し上下にあることもある。
     */
    public static final int VERTICAL_MARGIN_BLOCKS = 24;

    /**
     * 始点と目的地を覆う箱を作る。Yは<b>地図に床が実在する範囲</b>に余白を足したもので、
     * <b>次元の全高ではない</b>。
     *
     * <p><b>次元の全高を使ってはいけない。</b>天井のある次元で縦に積まれた通路を表すのが
     * この層の目的なので「Yを絞ってはいけない」と考えたくなるが、絞る基準を<b>次元</b>に取るか
     * <b>地図</b>に取るかは別の話。ネザーの高さが128より高い環境（実機ログから逆算した箱は
     * <b>Y幅256</b>だった）では、岩盤天井より上の空きが格子の<b>半分</b>を占める。害は2つ:
     *
     * <ul>
     *   <li>その空きは全部「床の無いセル」なので、ガイドが<b>天井の上を橋で走る道</b>を
     *       描く。実測（0..255の箱）では歩き通せなくなり、探索がy=95・経路から100ブロック
     *       西へ引きずられた——実機ログの「繋ぎ目の大回り(x=-416)」と同じ形</li>
     *   <li>{@link #MAX_CELLS}の枠を空きが食うので格子が粗くなる。実機は辺6まで粗くなっていた
     *       （床のある範囲に絞れば同じ経路で辺4に収まる）</li>
     * </ul>
     *
     * @param lowestFloorY  地図から読めたいちばん低い床のY
     * @param highestFloorY 同じくいちばん高い床のY
     */
    public static SearchBounds boxFor(
            //? if >=1.17 {
            LevelHeightAccessor level,
            //?} else {
            /*Level level,
            *///?}
            BlockPos start, BlockPos goal,
            int lowestFloorY, int highestFloorY) {
        // 始点と目的地は必ず箱の中に入れる。目的地が外だとガイドの起点が決まらず表が空になり、
        // 始点が外だと見積もりが縁の値で頭打ちになる
        int low = Math.min(lowestFloorY, Math.min(start.getY(), goal.getY()));
        int high = Math.max(highestFloorY, Math.max(start.getY(), goal.getY()));
        return new SearchBounds(
                Math.min(start.getX(), goal.getX()) - MARGIN_BLOCKS,
                Math.max(GameCompat.minBuildHeight(level), low - VERTICAL_MARGIN_BLOCKS),
                Math.min(start.getZ(), goal.getZ()) - MARGIN_BLOCKS,
                Math.max(start.getX(), goal.getX()) + MARGIN_BLOCKS,
                Math.min(GameCompat.maxBuildHeight(level) - 1, high + VERTICAL_MARGIN_BLOCKS),
                Math.max(start.getZ(), goal.getZ()) + MARGIN_BLOCKS);
    }

    /** この箱を{@link #MAX_CELLS}に収める最小のセル辺。収まらなければ0。 */
    public static int cellBlocksFor(SearchBounds box) {
        for (int candidate : CELL_LADDER) {
            long cells = (long) axisCells(box.minX(), box.maxX(), candidate)
                    * axisCells(box.minY(), box.maxY(), candidate)
                    * axisCells(box.minZ(), box.maxZ(), candidate);
            if (cells <= MAX_CELLS) {
                return candidate;
            }
        }
        return 0;
    }

    /**
     * 箱に合わせてセル辺を決めた格子。箱が広すぎて扱えなければ{@code null}。
     *
     * @param lavaPassable 溶岩に足場を置いて渡ってよいか（{@code CellSource#lavaBridgingEnabled}）。
     *                     渡れない設定なら{@link #LAVA}の値段が跳ね上がる（{@link VoxelCostToGo}）
     */
    public static VoxelTerrain of(SearchBounds box, boolean lavaPassable) {
        int cellBlocks = cellBlocksFor(box);
        return cellBlocks == 0 ? null : of(box, cellBlocks, lavaPassable);
    }

    public static VoxelTerrain of(SearchBounds box, int cellBlocks, boolean lavaPassable) {
        return new VoxelTerrain(box, cellBlocks, lavaPassable,
                axisCells(box.minX(), box.maxX(), cellBlocks),
                axisCells(box.minY(), box.maxY(), cellBlocks),
                axisCells(box.minZ(), box.maxZ(), cellBlocks));
    }

    private static int axisCells(int min, int max, int cellBlocks) {
        return (max - min) / cellBlocks + 1;
    }

    /**
     * Xaeroの地図が1本の柱について記録している床を1つ写す。<b>ブロック解像度・レイヤーごとに
     * 呼ぶこと</b>——チャンク平均の床（層1の{@link CoarseMap}）に落として渡すと、ネザーでは
     * 通路がほとんど埋まらず、ガイドは「知らない場所をまっすぐ橋で渡る方が安い」と答える
     * （実測: チャンク平均だと歩ける床が全セルの6%にしかならず、探索が天井へ吸い寄せられた）。
     *
     * <p>床の<b>上</b>のセルに印を付ける。{@code floorTopY}はXaeroの{@code MapBlock#getHeight}
     * と同じ「いちばん上の固体ブロックのY」で、立つのはその1つ上。
     *
     * @param lava 溶岩の面。立てないので{@link #LAVA}。橋を架けて渡る設定でも印は付ける——
     *             溶岩の海と「地図が無いだけの場所」を同じ値段にすると、迂回すべき向きが消える
     */
    public void markFloor(int x, int z, int floorTopY, boolean lava) {
        int standY = floorTopY + 1;
        if (!box.contains(x, standY, z)) {
            return;
        }
        floorMarks++;
        int index = indexOfBlock(x, standY, z);
        byte mark = lava ? LAVA : STANDABLE;
        if (kind[index] < mark) {
            kind[index] = mark;
        }
        if (!lava) {
            floors.add(packFloor(x - box.minX(), standY - box.minY(), z - box.minZ()));
        }
    }

    private static long packFloor(int rx, int ry, int rz) {
        return ((long) rx << 40) | ((long) rz << 16) | ry;
    }

    /**
     * 床の標本同士を段差で結び、どの床セルからどの隣の床セルへ歩いて移れるかを求める。
     * {@link #markFloor}を全部終えてから1回だけ呼ぶこと。ワーカースレッドで呼んでよい。
     *
     * <p><b>隣り合う床セルが歩いてつながっているとは限らない。</b>セル辺は4〜6ブロックあるので、
     * 隣のセルの床が壁の向こうの別の通路や、落下0では降りられない崖の下であることが普通にある。
     * これを知らないと、表は壁や崖を疾走で抜ける値段になり、窓の外の推定が真値の0.34〜0.67倍まで下がる。
     * 下がり方が回廊ごとに違う（罠の回廊は壁が多い）ので、一様な倍率では直せず、分かれ道で実際より安く見える方へ出てしまう。
     * 地図が持っているのは床の高さだけだが、隣り合う標本の段差を見れば、壁と崖の大半は分かる。
     */
    void connectFloors() {
        long[] sorted = floors.toLongArray();
        Arrays.sort(sorted);
        links = new int[kind.length];
        // 床は列（rx, rzの昇順）ごとにまとまって並ぶ。隣の列も同じ順に出てくるので、向きごとに読む位置を覚えて前へ進めれば
        // 探さずに済む。床ごとに二分探索すると、床が数百万ある広い箱では表を組む時間の大半を占める
        int[] cursor = new int[9];
        int columnEnd;
        for (int at = 0; at < sorted.length; at = columnEnd) {
            long column = sorted[at] >>> 16;
            columnEnd = at + 1;
            while (columnEnd < sorted.length && sorted[columnEnd] >>> 16 == column) {
                columnEnd++;
            }
            int rx = (int) (column >>> 24);
            int rz = (int) (column & 0xFFFFFF);
            int direction = 0;
            for (int dx = -FLOOR_SAMPLE_BLOCKS; dx <= FLOOR_SAMPLE_BLOCKS; dx += FLOOR_SAMPLE_BLOCKS) {
                for (int dz = -FLOOR_SAMPLE_BLOCKS; dz <= FLOOR_SAMPLE_BLOCKS; dz += FLOOR_SAMPLE_BLOCKS) {
                    int slot = direction++;
                    int nx = rx + dx;
                    int nz = rz + dz;
                    if ((dx | dz) == 0 || nx < 0 || nz < 0) {
                        continue;
                    }
                    long neighbor = packFloor(nx, 0, nz) >>> 16;
                    int first = cursor[slot];
                    while (first < sorted.length && sorted[first] >>> 16 < neighbor) {
                        first++;
                    }
                    cursor[slot] = first;
                    for (int f = at; f < columnEnd; f++) {
                        int ry = (int) (sorted[f] & 0xFFFF);
                        int from = indexOfBlock(box.minX() + rx, box.minY() + ry, box.minZ() + rz);
                        for (int n = first; n < sorted.length && sorted[n] >>> 16 == neighbor; n++) {
                            int climb = (int) (sorted[n] & 0xFFFF) - ry;
                            if (climb > MAX_SAMPLE_CLIMB_BLOCKS || -climb > MAX_SAMPLE_DROP_BLOCKS) {
                                continue;
                            }
                            int to = indexOfBlock(box.minX() + nx, box.minY() + ry + climb, box.minZ() + nz);
                            if (to != from) {
                                links[from] |= directionBit(from, to);
                            }
                        }
                    }
                }
            }
        }
    }

    int directionBit(int from, int to) {
        int di = cellX(to) - cellX(from);
        int dj = cellY(to) - cellY(from);
        int dk = cellZ(to) - cellZ(from);
        return directionBit(di, dj, dk);
    }

    /** 隣のセルへの向き（各軸-1〜1）を表すビット。{@link #walkable}へ渡す。 */
    static int directionBit(int di, int dj, int dk) {
        return 1 << ((di + 1) * 9 + (dj + 1) * 3 + (dk + 1));
    }

    /** 床セル{@code from}からその向き（{@link #directionBit(int, int, int)}）の隣の床セルへ、地図の床をつたって歩いて移れるか。 */
    boolean walkable(int from, int direction) {
        return (links[from] & direction) != 0;
    }

    /** {@link #markFloor}で箱の中へ写せた床の数（診断用）。0なら地図から何も取れていない。 */
    public int floorMarks() {
        return floorMarks;
    }

    public SearchBounds box() {
        return box;
    }

    public int cellBlocks() {
        return cellBlocks;
    }

    /** 溶岩に足場を置いて渡ってよいか（{@code CellSource#lavaBridgingEnabled}）。 */
    boolean lavaPassable() {
        return lavaPassable;
    }

    public int cellCount() {
        return kind.length;
    }

    int nx() {
        return nx;
    }

    int ny() {
        return ny;
    }

    int nz() {
        return nz;
    }

    byte kindAt(int index) {
        return kind[index];
    }

    /** 種別ごとのセル数（診断用）。床の割合がそのままこの層の効きを表す。 */
    public String breakdown() {
        int lava = 0;
        int standable = 0;
        for (byte value : kind) {
            if (value == LAVA) {
                lava++;
            } else if (value == STANDABLE) {
                standable++;
            }
        }
        int unknownColumns = 0;
        for (boolean unknown : unknownColumn) {
            if (unknown) {
                unknownColumns++;
            }
        }
        int uncovered = 0;
        if (unknownCell != null) {
            for (boolean unknown : unknownCell) {
                if (unknown) {
                    uncovered++;
                }
            }
        }
        return "floor=" + standable + ", lava=" + lava + ", air=" + (kind.length - lava - standable)
                + ", unmapped columns=" + unknownColumns + "/" + unknownColumn.length
                + ", unrecorded heights=" + uncovered + "/" + kind.length;
    }

    /** ブロック座標が箱の中にあるか。 */
    public boolean contains(int x, int y, int z) {
        return box.contains(x, y, z);
    }

    int indexOfBlock(int x, int y, int z) {
        return index(cellIndex(x, box.minX()), cellIndex(y, box.minY()), cellIndex(z, box.minZ()));
    }

    /** 箱の外の座標は、いちばん近い縁のセルへ丸める。 */
    int clampedIndexOfBlock(int x, int y, int z) {
        return index(clamp(cellIndex(clampBlock(x, box.minX(), box.maxX()), box.minX()), nx),
                clamp(cellIndex(clampBlock(y, box.minY(), box.maxY()), box.minY()), ny),
                clamp(cellIndex(clampBlock(z, box.minZ(), box.maxZ()), box.minZ()), nz));
    }

    static int clampBlock(int value, int min, int max) {
        return value < min ? min : Math.min(value, max);
    }

    private static int clamp(int value, int size) {
        return value < 0 ? 0 : Math.min(value, size - 1);
    }

    private int cellIndex(int block, int min) {
        return (block - min) / cellBlocks;
    }

    int index(int i, int j, int k) {
        return (j * nz + k) * nx + i;
    }

    int cellX(int index) {
        return index % nx;
    }

    int cellZ(int index) {
        return (index / nx) % nz;
    }

    int cellY(int index) {
        return index / (nx * nz);
    }
}
