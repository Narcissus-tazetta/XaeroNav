package net.prason.xaeronav.pathfinding.world;

import java.util.ArrayList;
import java.util.List;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import net.minecraft.core.BlockPos;
import net.prason.xaeronav.pathfinding.cost.ActionCosts;
import net.prason.xaeronav.rail.CartRide;
import net.prason.xaeronav.rail.RailCell;
import net.prason.xaeronav.rail.RailKind;
import net.prason.xaeronav.rail.TrackShape;

/**
 * テスト用の{@link CellSource}。地形を文字で書けるようにする。
 *
 * <p>本番の{@link ChunkView}は{@code Level}と{@code Player}が無いと作れず、
 * {@link CellData#flagsOf}は{@code BlockState}を要求する（＝Minecraftのレジストリ起動が要る）。
 * ここではフラグを直接組み立てることで、レジストリ抜きで探索コアを動かせるようにしている。
 *
 * <p>地形は上の行が高いYになるよう書く。実際の見た目と同じ向きで読めた方が、
 * 「この経路が出てほしい」をテストに書き写すときに間違えにくい。
 *
 * <pre>{@code
 * FakeCells.of(0, 60, 0, """
 *     ...
 *     ...
 *     ###""");   // y=60 が床、y=61/62 が空気
 * }</pre>
 */
public final class FakeCells implements CellSource {

    /** 空気。掘削不要で通れる。 */
    public static final char AIR = '.';
    /** 石。掘れば通れる（掘削コストは{@link #STONE_DIG_TICKS}）。 */
    public static final char STONE = '#';
    /**
     * 土・草をシャベルで掘る速さの固体（{@link #SOFT_DIG_TICKS}）。<b>地上を歩いている普段の
     * プレイで実際に掘る相手</b>はこちらで、掘るか迂回するかの釣り合いはこれで測る。
     */
    public static final char SOFT = 'D';
    /** 掘れない岩盤。 */
    public static final char BEDROCK = 'B';
    /** 水。足場なしで通れる。 */
    public static final char WATER = '~';
    /** 溶岩。 */
    public static final char LAVA = 'L';
    /** ソウルサンド。石と同じ足場だが、上を通ると{@link #SOUL_SAND_SPEED_FACTOR}まで減速する。 */
    public static final char SOUL_SAND = 'S';
    /** マグマブロック。足場だが、上を通るにはスニークが要る（走って踏むと燃える）。 */
    public static final char MAGMA = 'M';
    /** 蜂蜜ブロック。ソウルサンドと同じく減速し、上から跳ぶと跳躍が半分になる。 */
    public static final char HONEY = 'Y';
    /** 普通のツタ。掴まって登れて、replaceableなのでブロックを置ける。 */
    public static final char VINE = 'V';
    /** ネザーのしだれツタ・ねじれツタ。掴まって登れるが<b>replaceableではない</b>ので置けない。 */
    public static final char NETHER_VINE = 'N';
    /** 梯子。掴んで上下できる。 */
    public static final char LADDER = 'H';
    /** 蜘蛛の巣。当たり判定が無く歩いて通れるが、通過中は大きく減速する。 */
    public static final char COBWEB = 'W';
    /** 範囲外・未ロード扱い（{@link CellData#ABSENT}）。 */
    public static final char ABSENT = '?';

    public static final double STONE_DIG_TICKS = 40.0;

    /**
     * 土・草を鉄のシャベルで掘り切るまで（tick）。硬度0.6・速度6・適正道具なので
     * {@code 0.6 × 30/6 + }{@link ActionCosts#DIG_OVERHEAD_TICKS}＝25.0。
     *
     * <p>{@link #STONE_DIG_TICKS}(40)は硬度1.5を木・石のツルハシで掘るくらいの重さで、
     * <b>地面や土手を掘る場面の値ではない</b>。掘る／迂回するの分岐を40で測ると釣り合いが
     * 倍近く迂回寄りに出るので、その分岐を見るテストは必ずこちらを使うこと。
     */
    public static final double SOFT_DIG_TICKS = 0.6 * 30.0 / 6.0 + ActionCosts.DIG_OVERHEAD_TICKS;

    /** バニラの{@code Blocks.SOUL_SAND}の{@code speedFactor(0.4F)}そのもの。 */
    public static final float SOUL_SAND_SPEED_FACTOR = 0.4f;

    /** スニーク中の移動速度（{@code CellData}のマグマブロックの扱いに合わせる）。 */
    public static final float MAGMA_SPEED_FACTOR = 0.3f;

    private static final int NO_OVERRIDE = Integer.MIN_VALUE;

    private final Long2LongOpenHashMap cells = new Long2LongOpenHashMap();
    /**
     * 列ごとの区間（{@code [下, 上, 記号]}を並べたもの、下から昇順）。{@link #setColumn}で書いた列だけが持つ。
     * 1000ブロック四方を超える書き出しを1セルずつ{@link #cells}に持つと数十GBになるので、広い地形はこちらで持つ。
     */
    private final Long2ObjectOpenHashMap<short[]> columns = new Long2ObjectOpenHashMap<>();
    private SearchBounds bounds;
    private boolean airSections;
    private boolean canPlaceBlocks;
    /** 設定の既定値に合わせてtrue。跳躍を禁じたいテストだけが明示的に切る。 */
    private boolean jumpGapEnabled = true;
    /** 設定の既定値に合わせてtrue。溶岩の橋を禁じたいテストだけが明示的に切る。 */
    private boolean lavaBridgingEnabled = true;
    private int maxBridgeRunBlocks;
    private int maxLavaBridgeRunBlocks;
    private int maxVoidBridgeRunBlocks;
    /** 既定は0（無制限）。潜水の上限を問うテストだけが明示的に設定する。 */
    private int maxSubmergedTicks;
    private double minDescentTicksPerBlock = ActionCosts.FALL_ASYMPTOTIC_MIN_PER_BLOCK;
    /** 既定0＝無制限。持ち物のブロック数を効かせたいテストだけが明示的に設定する。 */
    private int placedBlockBudget;
    /** nullなら{@code canPlaceBlocks}に従う。「設定は許すが持っていない」を作るときだけ設定する。 */
    private Boolean bridgingAllowedBySettings;
    /** 設定の既定値に合わせて0（＝痛い落下は提示しない）。 */
    private int maxFallDamagePoints;
    /** 設定の既定値に合わせてtrue（＝奈落・致死落差の上は跳ばない）。 */
    private boolean avoidRiskyJumps = true;
    private boolean strictLimits;
    private boolean backwardVoidBridges;
    private BridgeRuns bridgeRuns = BridgeRuns.NONE;
    /** 体力満タン(20)相当。実機で最も普通の状態に合わせる。 */
    private int fatalFallBlocks = ActionCosts.SAFE_FALL_BLOCKS + 20;
    private boolean canMlgWaterBucket;
    /** 既定はfalse。ボートを持たせたいテストだけが明示的に立てる。 */
    private boolean boatAvailable;
    /** 既定はfalse。乗っている状態から始めたいテストだけが明示的に立てる。 */
    private boolean ridingBoat;
    private final Long2IntOpenHashMap tracks = new Long2IntOpenHashMap();
    private MinecartState minecart = MinecartState.UNAVAILABLE;
    private MountState mount = MountState.NONE;
    /** 設定の既定値に合わせて200。 */
    private int mountLeaveBehindTicks = 200;
    /** 書かれていない座標の既定。空虚（passableEmpty）にしておくと、床を書いた行だけが地形になる。 */
    private long fill = air();
    /**
     * {@link #openSkyY}が返す固定値。天井のある次元（ネザー）では実装の{@code ChunkView}が
     * ハイトマップ由来の天井を返し、探索範囲より上になりうる——それを再現するため。
     */
    private int openSkyYOverride = NO_OVERRIDE;

    private FakeCells() {
        cells.defaultReturnValue(Long.MIN_VALUE);
        tracks.defaultReturnValue(CartRide.NONE);
    }

    public static FakeCells empty(SearchBounds bounds) {
        FakeCells fake = new FakeCells();
        fake.bounds = bounds;
        return fake;
    }

    /**
     * 文字で書いた縦断面から地形を組む。{@code originX}/{@code originZ}の列に、
     * 最下行が{@code baseY}になるよう積む（X方向に1文字＝1ブロック）。
     */
    public static FakeCells of(int originX, int baseY, int originZ, String diagram) {
        List<String> rows = new ArrayList<>(List.of(diagram.stripTrailing().split("\n")));
        int height = rows.size();
        int width = rows.stream().mapToInt(String::length).max().orElse(1);

        FakeCells fake = new FakeCells();
        fake.bounds = new SearchBounds(originX - 32, baseY - 32, originZ - 32,
                originX + width + 32, baseY + height + 32, originZ + 32);
        for (int row = 0; row < height; row++) {
            // 最上行がいちばん高いYになるよう、行を上下反転して読む
            int y = baseY + (height - 1 - row);
            String line = rows.get(row);
            for (int col = 0; col < line.length(); col++) {
                fake.set(originX + col, y, originZ, line.charAt(col));
            }
        }
        return fake;
    }

    /** {@code x,z}の列を区間で書く（{@code runs}は{@code [下, 上, 記号]}の繰り返し、下から昇順）。{@link #set}が優先する。 */
    public FakeCells setColumn(int x, int z, short[] runs) {
        columns.put(BlockPos.asLong(x, 0, z), runs);
        return this;
    }

    public FakeCells set(int x, int y, int z, char symbol) {
        cells.put(BlockPos.asLong(x, y, z), flagsFor(symbol));
        return this;
    }

    /** {@code z}方向へ同じ断面を厚く広げる。斜め移動や跳躍を試すときに要る。 */
    public FakeCells extrudeZ(int fromZ, int toZ) {
        Long2LongOpenHashMap copy = new Long2LongOpenHashMap(cells);
        copy.long2LongEntrySet().forEach(entry -> {
            BlockPos pos = BlockPos.of(entry.getLongKey());
            for (int z = fromZ; z <= toZ; z++) {
                cells.put(BlockPos.asLong(pos.getX(), pos.getY(), z), entry.getLongValue());
            }
        });
        return this;
    }

    /** 書かれていない座標を{@code symbol}で埋める（既定は空気）。 */
    public FakeCells fillWith(char symbol) {
        this.fill = flagsFor(symbol);
        return this;
    }

    public FakeCells canPlaceBlocks(boolean value) {
        this.canPlaceBlocks = value;
        return this;
    }

    public FakeCells jumpGapEnabled(boolean value) {
        this.jumpGapEnabled = value;
        return this;
    }

    /** {@code openSkyY}を固定する。岩盤天井が探索範囲の外にある状況を作るため。 */
    public FakeCells openSkyYOverride(int value) {
        this.openSkyYOverride = value;
        return this;
    }

    /** 連続して架けてよい橋の長さ（ブロック）。既定の0は無制限。 */
    public FakeCells maxBridgeRunBlocks(int value) {
        this.maxBridgeRunBlocks = value;
        return this;
    }

    /** 溶岩の上に架けてよい橋の長さ（ブロック）。既定の0は{@code maxBridgeRunBlocks}だけが効く。 */
    public FakeCells maxLavaBridgeRunBlocks(int value) {
        this.maxLavaBridgeRunBlocks = value;
        return this;
    }

    /** 底の無い空虚の上に架けてよい橋の長さ（ブロック）。既定の0は{@code maxBridgeRunBlocks}だけが効く。 */
    public FakeCells maxVoidBridgeRunBlocks(int value) {
        this.maxVoidBridgeRunBlocks = value;
        return this;
    }

    /** 頭を水に浸けたまま続けてよい時間（tick）。既定の0は無制限。 */
    public FakeCells maxSubmergedTicks(int value) {
        this.maxSubmergedTicks = value;
        return this;
    }

    public FakeCells lavaBridgingEnabled(boolean value) {
        this.lavaBridgingEnabled = value;
        return this;
    }

    public FakeCells avoidRiskyJumps(boolean value) {
        this.avoidRiskyJumps = value;
        return this;
    }

    public FakeCells backwardVoidBridges(boolean value) {
        this.backwardVoidBridges = value;
        return this;
    }

    public FakeCells strictLimits(boolean value) {
        this.strictLimits = value;
        return this;
    }

    public FakeCells bridgeRuns(BridgeRuns value) {
        this.bridgeRuns = value;
        return this;
    }

    public FakeCells fatalFallBlocks(int value) {
        this.fatalFallBlocks = value;
        return this;
    }

    public FakeCells maxFallDamagePoints(int value) {
        this.maxFallDamagePoints = value;
        return this;
    }

    public FakeCells canMlgWaterBucket(boolean value) {
        this.canMlgWaterBucket = value;
        return this;
    }

    public FakeCells boatAvailable(boolean value) {
        this.boatAvailable = value;
        return this;
    }

    /** 乗っている状態から探索を始める。{@link #boatAvailable}も併せて立てること。 */
    public FakeCells ridingBoat(boolean value) {
        this.ridingBoat = value;
        return this;
    }

    /** レールを置く。セル自体は書き換えないので、空気のセルに置くこと（レールは当たり判定が無い）。 */
    public FakeCells rail(int x, int y, int z, TrackShape shape, RailKind kind, boolean powered) {
        tracks.put(BlockPos.asLong(x, y, z), RailCell.pack(x & 15, y, z & 15, shape, kind, powered));
        return this;
    }

    public FakeCells minecart(MinecartState value) {
        this.minecart = value;
        return this;
    }

    public FakeCells mount(MountState value) {
        this.mount = value;
        return this;
    }

    public FakeCells mountLeaveBehindTicks(int value) {
        this.mountLeaveBehindTicks = value;
        return this;
    }

    public FakeCells bounds(SearchBounds value) {
        this.bounds = value;
        return this;
    }

    private static final long[] FLAGS = new long[128];

    static {
        for (char c : new char[] {AIR, STONE, SOFT, BEDROCK, WATER, LAVA, SOUL_SAND, MAGMA, HONEY, VINE, NETHER_VINE, LADDER,
                COBWEB, ABSENT}) {
            FLAGS[c] = flagsFor(c);
        }
    }

    private static long flagsFor(char symbol) {
        return switch (symbol) {
            case AIR -> air();
            // 掘れば通れる普通の固体。掘る前は足場でもある
            case STONE -> CellData.withDigTicks(CellData.PRESENT | CellData.STANDABLE, STONE_DIG_TICKS);
            case SOFT -> CellData.withDigTicks(CellData.PRESENT | CellData.STANDABLE, SOFT_DIG_TICKS);
            case BEDROCK -> CellData.withDigTicks(CellData.PRESENT | CellData.STANDABLE, Double.POSITIVE_INFINITY);
            // 水は当たり判定を持たないので足場にはならないが、掘らずに体を置ける
            case WATER -> CellData.withDigTicks(CellData.PRESENT | CellData.WATER, 0.0);
            case LAVA -> CellData.withDigTicks(CellData.PRESENT | CellData.LAVA, Double.POSITIVE_INFINITY);
            case SOUL_SAND -> CellData.withSpeedFactor(
                    CellData.withDigTicks(CellData.PRESENT | CellData.STANDABLE, STONE_DIG_TICKS),
                    SOUL_SAND_SPEED_FACTOR);
            case HONEY -> CellData.withSpeedFactor(
                    CellData.withDigTicks(CellData.PRESENT | CellData.STANDABLE | CellData.LOW_JUMP, SOFT_DIG_TICKS),
                    SOUL_SAND_SPEED_FACTOR);
            case MAGMA -> CellData.withSpeedFactor(
                    CellData.withDigTicks(
                            CellData.PRESENT | CellData.STANDABLE | CellData.SNEAK_REQUIRED, STONE_DIG_TICKS),
                    MAGMA_SPEED_FACTOR);
            case LADDER -> CellData.withDigTicks(CellData.PRESENT | CellData.CLIMBABLE, 0.0);
            case COBWEB -> CellData.withDigTicks(
                    CellData.PRESENT | CellData.PASSABLE_EMPTY | CellData.COBWEB, STONE_DIG_TICKS);
            case VINE -> CellData.withDigTicks(CellData.PRESENT | CellData.PASSABLE_EMPTY
                    | CellData.CLIMBABLE | CellData.REPLACEABLE, 0.0);
            case NETHER_VINE -> CellData.withDigTicks(
                    CellData.PRESENT | CellData.PASSABLE_EMPTY | CellData.CLIMBABLE, 0.0);
            case ABSENT -> CellData.ABSENT;
            default -> throw new IllegalArgumentException("未知の地形記号: " + symbol);
        };
    }

    private static long air() {
        return CellData.withDigTicks(
                CellData.PRESENT | CellData.PASSABLE_EMPTY | CellData.REPLACEABLE, 0.0);
    }

    @Override
    public long cell(int x, int y, int z) {
        if (!bounds.contains(x, y, z)) {
            return CellData.ABSENT;
        }
        long value = cells.get(BlockPos.asLong(x, y, z));
        if (value != Long.MIN_VALUE) {
            return value;
        }
        short[] runs = columns.get(BlockPos.asLong(x, 0, z));
        if (runs != null) {
            for (int i = 0; i < runs.length && runs[i] <= y; i += 3) {
                if (y <= runs[i + 1]) {
                    return FLAGS[runs[i + 2]];
                }
            }
        }
        return fill;
    }

    @Override
    public boolean airSection(int x, int y, int z) {
        if (!airSections) {
            return false;
        }
        for (int cx = x & ~15; cx <= (x | 15); cx++) {
            for (int cy = y & ~15; cy <= (y | 15); cy++) {
                for (int cz = z & ~15; cz <= (z | 15); cz++) {
                    if (cell(cx, cy, cz) != air()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** 空気だけの区画を申告するか（{@link CellSource#airSection}）。既定は申告しない。 */
    public FakeCells airSections(boolean value) {
        this.airSections = value;
        return this;
    }

    @Override
    public boolean isInBounds(int x, int y, int z) {
        return bounds.contains(x, y, z);
    }

    @Override
    public SearchBounds bounds() {
        return bounds;
    }

    @Override
    public boolean canPlaceBlocks() {
        return canPlaceBlocks;
    }

    @Override
    public boolean bridgingAllowedBySettings() {
        return bridgingAllowedBySettings == null ? canPlaceBlocks : bridgingAllowedBySettings;
    }

    /**
     * 「設定では許しているが、置けるブロックを持っていない」を表すためのもの。
     * {@code canPlaceBlocks(false)}と組み合わせて使う（既定は{@code canPlaceBlocks}に従う）。
     */
    public FakeCells bridgingAllowedBySettings(boolean value) {
        this.bridgingAllowedBySettings = value;
        return this;
    }

    @Override
    public int placedBlockBudget() {
        return placedBlockBudget;
    }

    /** 経路全体で置ける足場の枚数。既定0＝無制限（持ち物を見ない従来の挙動）。 */
    public FakeCells placedBlockBudget(int value) {
        this.placedBlockBudget = value;
        return this;
    }

    @Override
    public boolean lavaBridgingEnabled() {
        return lavaBridgingEnabled;
    }

    @Override
    public int maxBridgeRunBlocks() {
        return maxBridgeRunBlocks;
    }

    @Override
    public int maxLavaBridgeRunBlocks() {
        return maxLavaBridgeRunBlocks;
    }

    @Override
    public int maxVoidBridgeRunBlocks() {
        return maxVoidBridgeRunBlocks;
    }

    @Override
    public int maxSubmergedTicks() {
        return maxSubmergedTicks;
    }

    /** 既定は「どこでも安全な下限」。締めた版を試すテストだけが上書きする。 */
    @Override
    public double minDescentTicksPerBlock() {
        return minDescentTicksPerBlock;
    }

    public FakeCells minDescentTicksPerBlock(double value) {
        this.minDescentTicksPerBlock = value;
        return this;
    }

    @Override
    public boolean jumpGapEnabled() {
        return jumpGapEnabled;
    }

    @Override
    public int maxFallDamagePoints() {
        return maxFallDamagePoints;
    }

    @Override
    public boolean avoidRiskyJumps() {
        return avoidRiskyJumps;
    }

    @Override
    public boolean backwardVoidBridges() {
        return backwardVoidBridges;
    }

    @Override
    public boolean strictLimits() {
        return strictLimits;
    }

    @Override
    public BridgeRuns bridgeRuns() {
        return bridgeRuns;
    }

    @Override
    public int fatalFallBlocks() {
        return fatalFallBlocks;
    }

    @Override
    public boolean canMlgWaterBucket() {
        return canMlgWaterBucket;
    }

    @Override
    public boolean boatAvailable() {
        return boatAvailable;
    }

    @Override
    public boolean ridingBoat() {
        return ridingBoat;
    }

    @Override
    public int track(int x, int y, int z) {
        // ChunkViewと同じく、範囲の外のレールは読めない
        return bounds.contains(x, y, z) ? tracks.get(BlockPos.asLong(x, y, z)) : CartRide.NONE;
    }

    @Override
    public MinecartState minecart() {
        return minecart;
    }

    @Override
    public MountState mount() {
        return mount;
    }

    @Override
    public int mountLeaveBehindTicks() {
        return mountLeaveBehindTicks;
    }

    /**
     * 本番の{@link ChunkView}はハイトマップを引くが、ここには地形しか無いので列を上から舐めて求める。
     * 頭上を塞ぐのは空気ではないセル——<b>水も含む</b>。本番が使う{@code MOTION_BLOCKING}の述語が
     * {@code blocksMotion() || !getFluidState().isEmpty()}で流体を数えるのに合わせてある
     * （海では「水面の1つ上」が返る）。
     */
    @Override
    public int openSkyY(int x, int z) {
        if (openSkyYOverride != NO_OVERRIDE) {
            return openSkyYOverride;
        }
        for (int y = bounds.maxY(); y >= bounds.minY(); y--) {
            long flags = cell(x, y, z);
            if (CellData.present(flags) && !CellData.passableEmpty(flags)) {
                return y + 1;
            }
        }
        return bounds.minY();
    }
}
