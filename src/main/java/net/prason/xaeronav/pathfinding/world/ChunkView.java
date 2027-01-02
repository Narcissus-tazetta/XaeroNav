package net.prason.xaeronav.pathfinding.world;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;

import net.minecraft.core.BlockPos;
//? if >=1.20.5 && <1.21 {
/*import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.enchantment.ItemEnchantments;
*///?}
//? if >=1.21 {
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
//?}
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attributes;
//? if >=1.21.11 {
/*import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.entity.animal.nautilus.AbstractNautilus;
*///?} else {
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.minecraft.world.entity.animal.horse.Llama;
//?}
//? if >=1.21.6 && <1.21.11 {
/*import net.minecraft.world.entity.animal.HappyGhast;
*///?}
//? if >=1.20 {
import net.minecraft.world.entity.animal.camel.Camel;
//?}
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.entity.vehicle.Minecart;
//? if >=1.21.2 {
/*import net.minecraft.world.flag.FeatureFlags;
*///?}
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.prason.xaeronav.config.XaeroNavConfig;
import net.prason.xaeronav.rail.CartRide;
import net.prason.xaeronav.sable.SableRide;
import net.prason.xaeronav.sable.SableVehicles;
import net.prason.xaeronav.rail.RailBlocks;
import net.prason.xaeronav.util.GameCompat;
import net.prason.xaeronav.pathfinding.cost.ActionCosts;
import net.prason.xaeronav.pathfinding.cost.DigCost;

import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;

/**
 * 探索範囲のブロックを読むためのビュー。
 *
 * <p>ブロックデータ自体は<b>コピーしない</b>。{@link #capture}がメインスレッドで集めるのは
 * 「読み込み済みチャンクへの参照」だけで、実際の{@link BlockState}はワーカースレッドが
 * チャンクから直接読む。
 *
 * <p>形状・硬度の問い合わせ（{@code getCollisionShape}/{@code isFaceSturdy}/{@code getDestroySpeed}）は
 * {@code BlockState}側のキャッシュを読むだけでlevelを参照しないため、これもワーカースレッドから呼べる。
 * 唯一の例外が{@code Block#hasDynamicShape()}がtrueのブロックで、これらは形状の解決に実際のlevelを
 * 要求するため、安全側に倒して「進入も設置もできない障害物」として扱う。
 *
 * <p><b>メインスレッドの書き込みとの競合について（裏取り済み、2026-09-13）:</b>
 * ワーカーはメインスレッドが同時に更新しうる{@code LevelChunk}を無同期で読む。実ソース
 * （{@code LevelChunk}/{@code LevelChunkSection}/{@code PalettedContainer}/{@code SimpleBitStorage}）を
 * 確認した結果は次の通り。
 * <ul>
 *   <li>参照の安定性は保証されている——{@code ChunkAccess.sections}は{@code final}配列、
 *       {@code LevelChunkSection.states}も{@code final}な{@code PalettedContainer}。チャンクの
 *       生存中にこれらの参照が別のチャンク/セクションへ化けることは無い。</li>
 *   <li>{@code PalettedContainer.data}は{@code volatile}で、読み取りは1回のvolatile読みで
 *       {@code palette}と{@code storage}を同じ世代へ固定してから読む。パレット拡張（bit幅が
 *       足りず配列を丸ごと差し替える）と同時に起きても、palette/storageが別世代で混ざることは無い。</li>
 *   <li><b>本当の競合点は{@code SimpleBitStorage}が持つ非{@code volatile}な{@code long[]}</b>。
 *       ブロック更新はここへ同期無しでread-modify-writeする。1つの{@code long}に複数ブロック分の
 *       状態が詰まっているため、メインスレッドの書き換えと同じ{@code long}内の別座標への
 *       ワーカーの読み取りは、可視性保証の無いデータ競合になる。{@code PalettedContainer}自身が
 *       持つ{@code ThreadingDetector}（{@code acquire}/{@code release}）も書き込み同士の多重アクセスしか
 *       検知せず、読み取りはそもそも素通りする——Mojang側も単一スレッド前提で設計している。</li>
 *   <li>ただし現代のJVM/ハードウェア（HotSpot、x86-64/ARM64）では整列された{@code long}配列要素の
 *       書き込みはアトミックなので、値が壊れて範囲外のパレットindexになりクラッシュする、という
 *       事態は実運用上ほぼ起きない。実際に起こりうるのは「メインスレッドの書き換え直前・直後の
 *       ごく短い間、ワーカーが更新前のブロックを読む」という軽微なstale readどまり。</li>
 *   <li>この残存リスクは{@code PathValidator.firstFailureFrom}が毎tickメインスレッドで最新の
 *       {@code level.getBlockState}を読み直して経路を検証する既存の仕組みで自己修復される。
 *       恒久的な破綻や見えたままの不整合にはならない。</li>
 * </ul>
 * 上記の判断により、section単位のコピーやrevision照合といった構造変更は見送っている
 * （実害の乏しさに対してホットパスの性能コストが見合わない）。実機で本節の想定を超える
 * 症状（stale readでは説明が付かない恒久的な経路破綻等）が確認された場合のみ再検討する。
 *
 * <p><b>スレッド契約:</b> {@link #capture}はメインスレッドから呼ぶこと。生成後のインスタンスは
 * 単一のワーカースレッドが占有する（直前チャンクとセルのキャッシュを可変フィールドに持つため、
 * 複数スレッドで共有してはならない）。<b>探索を並列に走らせるときは{@link #forParallelSearch}で
 * ビューを分ける</b>——共有すると壊れ方が例外とは限らず、別のチャンクのブロックを読んだまま
 * 経路が出る。
 */
public final class ChunkView implements CellSource {

    // セルキャッシュの「未計算」を表す番兵。上位32bitは掘削tick数のfloatビット列で、
    // 全ビットが立つ＝NaNになる値は生成されないため、この値と衝突しない。
    private static final long NOT_CACHED = -1L;

    /** 探索1回でセルは数万〜数十万件になる。伸ばしながら作るとその途中で毎回全件の詰め直しが起きる。 */
    private static final int CELL_CACHE_CAPACITY = 1 << 15;

    /**
     * 落下ダメージを許容する場合に受け入れる上限（ダメージ点＝0.5ハート単位）を体力から求める割合。
     * 満タン(20)なら6点＝3ハート＝9マスの落下まで許すことになる。
     */
    private static final float FALL_DAMAGE_HEALTH_FRACTION = 3.0f;

    private final Long2ObjectMap<LevelChunk> chunks;
    private final int totalChunksInBounds;
    private final SearchBounds bounds;
    /** メインスレッドで複製したホットバー。掘削コスト計算をワーカースレッドで行うために必要。 */
    private final ItemStack[] hotbar;
    /** ホットバー各スロットの効率強化レベル。エンチャントの解決にはレジストリが要るのでメインスレッドで取る。 */
    private final int[] hotbarEfficiency;
    private final MovementOptions options;
    private final boolean canPlaceBlocks;
    private final int placedBlockBudget;
    private final int maxFallDamagePoints;
    private final int fatalFallBlocks;
    private final boolean canMlgWaterBucket;
    private final boolean boatAvailable;
    private final boolean ridingBoat;
    private final MinecartState minecart;
    private final MountState mount;
    private final double minDescentTicksPerBlock;

    /**
     * 落差に上限が無い落下がありうるか（水へ落ちる、または水バケツMLG）。落下ダメージの許容量を
     * 変えたときに下降の下限を引き直すのに要る（{@link #minDescentTicksPerBlock(int)}）。
     */
    private final boolean deepFallPossible;
    private final int minBuildHeight;
    private final int maxBuildHeight;
    private final BridgeRuns bridgeRuns;
    private final int minSection;

    /** {@code null}ならセルを覚えない（{@link #forGraphBuild}）。 */
    private final Long2LongOpenHashMap cells;

    /**
     * ブロック状態ごとの判定結果。{@link BlockState}は不変のグローバルシングルトンなので、
     * 同じ状態のセルは座標が違っても結果が同じになる。洞窟1つに実際に現れる状態は数十種類しかないのに、
     * 当たり判定の解決とホットバー全スロットの採掘速度比較はセルごとに走っていた。
     */
    private final Reference2LongOpenHashMap<BlockState> states = new Reference2LongOpenHashMap<>();

    // 経路探索のブロック参照は同一チャンク内に強く局在するので、直前のチャンクを覚えておくだけで
    // 大半のアクセスでハッシュ表引きを省略できる。null（未ロード）もそのまま覚えて再引きを防ぐ。
    private LevelChunk cachedChunk;
    private long cachedChunkKey = ChunkPos.INVALID_CHUNK_POS;

    private ChunkView(Long2ObjectMap<LevelChunk> chunks, int totalChunksInBounds, SearchBounds bounds,
                      ItemStack[] hotbar, int[] hotbarEfficiency, MovementOptions options, boolean canPlaceBlocks,
                      int placedBlockBudget, int maxFallDamagePoints, int fatalFallBlocks,
                      boolean canMlgWaterBucket, boolean boatAvailable, boolean ridingBoat,
                      MinecartState minecart, MountState mount, boolean deepFallPossible, double minDescentTicksPerBlock, int minBuildHeight,
                      int maxBuildHeight, int minSection, boolean cacheCells, BridgeRuns bridgeRuns) {
        this.deepFallPossible = deepFallPossible;
        this.bridgeRuns = bridgeRuns;
        this.chunks = chunks;
        this.totalChunksInBounds = totalChunksInBounds;
        this.bounds = bounds;
        this.hotbar = hotbar;
        this.hotbarEfficiency = hotbarEfficiency;
        this.options = options;
        this.canPlaceBlocks = canPlaceBlocks;
        this.placedBlockBudget = placedBlockBudget;
        this.maxFallDamagePoints = maxFallDamagePoints;
        this.fatalFallBlocks = fatalFallBlocks;
        this.canMlgWaterBucket = canMlgWaterBucket;
        this.boatAvailable = boatAvailable;
        this.ridingBoat = ridingBoat;
        this.minecart = minecart;
        this.mount = mount;
        this.minDescentTicksPerBlock = minDescentTicksPerBlock;
        this.minBuildHeight = minBuildHeight;
        this.maxBuildHeight = maxBuildHeight;
        this.minSection = minSection;
        this.cells = cacheCells ? new Long2LongOpenHashMap(CELL_CACHE_CAPACITY, 0.75f) : null;
        if (cacheCells) {
            this.cells.defaultReturnValue(NOT_CACHED);
        }
        // 実在するブロック状態はPRESENTが必ず立つので、0（＝ABSENT）を未計算の番兵に使える
        this.states.defaultReturnValue(CellData.ABSENT);
    }

    /**
     * ボートで水面を渡る移動を提示してよいか。持ち物にあるか、<b>いま乗っているか</b>のどちらか。
     *
     * <p>乗っている間はボートがアイテムではなくエンティティになるので、持ち物だけを見ると
     * 「岸でボートを出せ」と案内した直後、その通りにした瞬間に前提が消えて経路が組み替わる。
     */
    public static boolean boatAvailable(Player player) {
        return ridingBoat(player)
                || hasItem(GameCompat.inventory(player), stack -> stack.getItem() instanceof BoatItem);
    }

    /** いまボートに乗っているか。 */
    public static boolean ridingBoat(Player player) {
        return player.getVehicle() instanceof Boat;
    }

    /** いまトロッコに乗っているか。 */
    public static boolean ridingMinecart(Player player) {
        return player.getVehicle() instanceof AbstractMinecart;
    }

    /** いま乗っている操れる乗り物（{@link MountState}参照）。メインスレッド専用。 */
    public static MountState mount(Player player) {
        SableRide ride = SableVehicles.ride(player);
        if (ride != null) {
            return SableVehicles.mount(ride, XaeroNavConfig.INSTANCE.vehicleWidthBlocks());
        }
        Entity vehicle = player.getVehicle();
        //? if >=1.21.6 {
        /*if (vehicle instanceof HappyGhast ghast) {
            return ghast.isWearingBodyArmor()
                    ? new MountState(MountState.Kind.HAPPY_GHAST, ghast.getAttributeBaseValue(Attributes.FLYING_SPEED), 0.0)
                    : MountState.NONE;
        }
        *///?}
        //? if >=1.21.11 {
        /*if (vehicle instanceof AbstractNautilus nautilus) {
            return nautilus.isSaddled()
                    ? new MountState(MountState.Kind.NAUTILUS, nautilus.getAttributeBaseValue(Attributes.MOVEMENT_SPEED), 0.0)
                    : MountState.NONE;
        }
        *///?}
        // ラマは鞍を付けられず操れない。ラクダも馬の仲間の子クラスなので先に分ける
        if (!(vehicle instanceof AbstractHorse horse) || vehicle instanceof Llama || !horse.isSaddled()) {
            return MountState.NONE;
        }
        MountState.Kind kind = MountState.Kind.HORSE;
        //? if >=1.20 {
        if (vehicle instanceof Camel) {
            kind = MountState.Kind.CAMEL;
        }
        //?}
        return new MountState(kind, horse.getAttributeBaseValue(Attributes.MOVEMENT_SPEED),
                horse.getAttributeBaseValue(Attributes.JUMP_STRENGTH));
    }

    /** 持ち物にトロッコがあるか。 */
    public static boolean carryingMinecart(Player player) {
        return hasItem(GameCompat.inventory(player), stack -> stack.getItem() == Items.MINECART);
    }

    /**
     * 探索から見たトロッコの状態。メインスレッド専用。
     *
     * <p>乗っているトロッコは降りたら壊して拾う前提なので、乗っていれば持っている扱いにする
     * （{@link #boatAvailable}と同じ理由）。{@code bounds}の中の線路上にある空のトロッコも拾う。
     */
    public static MinecartState minecart(Level level, Player player, SearchBounds bounds) {
        if (experimentalMinecarts(level)) {
            return MinecartState.UNAVAILABLE;
        }
        LongSet parked = parkedMinecarts(level, bounds);
        boolean riding = ridingMinecart(player);
        boolean carrying = riding || carryingMinecart(player);
        if (!carrying && parked.isEmpty()) {
            return MinecartState.UNAVAILABLE;
        }
        boolean railsInView = !parked.isEmpty() || anyRail(level, bounds);
        if (riding) {
            AbstractMinecart cart = (AbstractMinecart) player.getVehicle();
            BlockPos rail = railUnder(level, cart);
            if (rail != null) {
                Vec3 motion = cart.getDeltaMovement();
                double speed = Math.sqrt(motion.x * motion.x + motion.z * motion.z);
                return new MinecartState(true, true, rail.getX(), rail.getY(), rail.getZ(), speed,
                        speed > 0.0 ? motion.x / speed : 0.0, speed > 0.0 ? motion.z / speed : 0.0, parked, true);
            }
        }
        return new MinecartState(carrying, false, 0, 0, 0, 0.0, 0.0, 0.0, parked, railsInView);
    }

    /**
     * 範囲の読み込み済みチャンクにレールが1本でもあるか。区画のパレットを見るだけなので、レールの無い区画は中を読まない
     * （{@code RailMemory}と同じ読み方）。
     */
    private static boolean anyRail(Level level, SearchBounds bounds) {
        for (int chunkX = bounds.minX() >> 4; chunkX <= bounds.maxX() >> 4; chunkX++) {
            for (int chunkZ = bounds.minZ() >> 4; chunkZ <= bounds.maxZ() >> 4; chunkZ++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                if (chunk == null) {
                    continue;
                }
                for (LevelChunkSection section : chunk.getSections()) {
                    // 1.17以前は空のセクションをnullで持つ
                    if (section != null && section.maybeHas(RailBlocks::isRail)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * 線路上で誰も乗っていない、人が乗れるトロッコのレール。チェスト付き・かまど付き等は乗れないので数えない。
     */
    private static LongSet parkedMinecarts(Level level, SearchBounds bounds) {
        AABB box = new AABB(bounds.minX(), bounds.minY(), bounds.minZ(),
                bounds.maxX() + 1, bounds.maxY() + 1, bounds.maxZ() + 1);
        LongSet parked = new LongOpenHashSet();
        for (Minecart cart : level.getEntitiesOfClass(Minecart.class, box, cart -> !cart.isVehicle())) {
            BlockPos rail = railUnder(level, cart);
            if (rail != null) {
                parked.add(rail.asLong());
            }
        }
        return parked;
    }

    /** トロッコの高さはレールより僅かに上で、坂の上ではレールのセルの1つ上になる。 */
    private static @Nullable BlockPos railUnder(Level level, AbstractMinecart cart) {
        BlockPos at = cart.blockPosition();
        return RailBlocks.isRail(level.getBlockState(at)) ? at
                : RailBlocks.isRail(level.getBlockState(at.below())) ? at.below() : null;
    }

    /**
     * 実験的トロッコ（1.21.2以降の{@code minecart_improvements}）のワールドか。走り方がまったく違い、
     * 最高速もゲームルールで変わるので、トロッコの移動は出さない。
     */
    public static boolean experimentalMinecarts(Level level) {
        //? if >=1.21.2 {
        /*return level.enabledFeatures().contains(FeatureFlags.MINECART_IMPROVEMENTS);
        *///?} else {
        return false;
        //?}
    }

    /**
     * 持ち物に条件を満たすスタックがあるか。{@code Inventory#contains(Predicate)}は1.21.1にしか
     * 無いオーバーロードなので、1.20.1でも同じ結果になる手書きの探索で代える
     * （バージョンゲートを避けて済むJDK/vanilla API差はゲートしない方針）。
     */
    public static boolean hasItem(Inventory inventory, Predicate<ItemStack> predicate) {
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            if (predicate.test(inventory.getItem(slot))) {
                return true;
            }
        }
        return false;
    }

    /** メインスレッド専用。読み込み済みチャンクへの参照とホットバーの複製だけを集める。 */
    public static ChunkView capture(Level level, Player player, SearchBounds bounds, MovementOptions options) {
        int minChunkX = bounds.minX() >> 4;
        int maxChunkX = bounds.maxX() >> 4;
        int minChunkZ = bounds.minZ() >> 4;
        int maxChunkZ = bounds.maxZ() >> 4;

        Long2ObjectOpenHashMap<LevelChunk> chunks = loadedChunks(level, minChunkX, maxChunkX, minChunkZ, maxChunkZ);

        Hotbar hotbar = hotbar(level, player);
        // 置ける枚数は持ち物<b>全体</b>で数える。ホットバーだけを見ていた頃は、インベントリに
        // 1スタック持っていても橋の案内が出ず、逆にホットバーの1個だけで64マスの橋が出ていた。
        // 採掘の道具（hotbar）をホットバーに限るのとは要求が違う——道具は持ち替えないと使えないが、
        // 足場は置く前にホットバーへ移せる
        int placeableBlocks = countPlaceableBlocks(player);

        int maxFallDamagePoints = options.fallDamageToleranceEnabled()
                ? (int) (player.getHealth() / FALL_DAMAGE_HEALTH_FRACTION) : 0;
        // バニラの落下ダメージは ceil(落下距離 - SAFE_FALL_BLOCKS) 点（0.5ハート単位）で、
        // それが体力以上なら死ぬ。落差は整数マスなので ceil は体力側に掛ければ足りる。
        // 落下ダメージの許容設定とは無関係に求める——あちらは「意図して降りてよい高さ」、
        // こちらは「跳んで外したときに死ぬか」で、跳躍は設定に関わらず生成されるため
        int fatalFallBlocks = ActionCosts.SAFE_FALL_BLOCKS + (int) Math.ceil(player.getHealth());
        // ultraWarmな次元（ネザー）は水を置いても即座に蒸発するので、着地寸前に水バケツを置く
        // MLGは物理的に実行できない。次元を見ずに許可すると、実行不可能な落下を経路に載せてしまう
        boolean waterEvaporates = GameCompat.waterEvaporates(level, player.blockPosition());
        boolean canMlgWaterBucket = options.fallDamageToleranceEnabled() && !waterEvaporates
                && hasItem(GameCompat.inventory(player), stack -> stack.getItem() == Items.WATER_BUCKET);
        boolean boatAvailable = boatAvailable(player);
        boolean ridingBoat = ridingBoat(player);

        // 下降のヒューリスティックの下限は、実際に生成されうる最大の落差で決まる。
        // FALL_TO_WATERは着水先に水があるときだけ生成され、ultraWarmな次元（ネザー）には水が
        // 存在しない（置いても蒸発する——BucketItemがそう書いてある）。水も水バケツMLGも無く、
        // 落下ダメージも許容しないなら、落ちられるのは安全高さまでで打ち止めになる
        boolean deepFallPossible = !waterEvaporates || canMlgWaterBucket;
        double minDescentTicksPerBlock = descentBound(deepFallPossible, maxFallDamagePoints);

        boolean creative = GameCompat.abilities(player).instabuild;
        int placedBlockBudget = placedBlockBudget(placeableBlocks, creative, options);
        // クリエイティブは持ち物が空でも置ける（インベントリから好きなブロックを取れる）。
        // 手持ちだけを見ていた頃は、ブロックを持たずにジ・エンドへ来ると橋が1本も生成されず、
        // 島渡りの経路が原理的に出なかった——しかも案内には何も出ないので、
        // 「島渡りだけできない」としか見えない
        boolean canPlaceBlocks = options.bridgingEnabled() && (placeableBlocks > 0 || creative);

        int totalChunksInBounds = (maxChunkX - minChunkX + 1) * (maxChunkZ - minChunkZ + 1);
        return new ChunkView(chunks, totalChunksInBounds, bounds, hotbar.stacks(), hotbar.efficiency(), options,
                canPlaceBlocks, placedBlockBudget,
                maxFallDamagePoints, fatalFallBlocks, canMlgWaterBucket, boatAvailable, ridingBoat,
                minecart(level, player, bounds), mount(player), deepFallPossible, minDescentTicksPerBlock, GameCompat.minBuildHeight(level),
                GameCompat.maxBuildHeight(level), GameCompat.minSection(level), true, BridgeRuns.NONE);
    }

    /** 箱にかかるチャンクのうち、読み込み済みのもの。 */
    private static Long2ObjectOpenHashMap<LevelChunk> loadedChunks(Level level, int minChunkX, int maxChunkX,
                                                                  int minChunkZ, int maxChunkZ) {
        Long2ObjectOpenHashMap<LevelChunk> chunks =
                new Long2ObjectOpenHashMap<>((maxChunkX - minChunkX + 1) * (maxChunkZ - minChunkZ + 1));
        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                // 未ロードのチャンクはそもそも読めない。ここで拾わないことで、経路は自然に
                // 読み込み済み範囲の縁で打ち切られる（進入不可のセルとして扱われるため）。
                LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                if (chunk != null) {
                    chunks.put(GameCompat.chunkKey(chunkX, chunkZ), chunk);
                }
            }
        }
        return chunks;
    }

    /**
     * ホットバーの写しと、各スロットの効率強化のレベル。
     *
     * @param stacks     各スロットのアイテムの写し（探索中に持ち物が変わっても読み取りが揺れない）
     * @param efficiency 各スロットの効率強化のレベル
     */
    private record Hotbar(ItemStack[] stacks, int[] efficiency) {
    }

    /** ホットバーを写し取る（メインスレッド）。採掘の速さは持ち替えられる道具で決まる。 */
    private static Hotbar hotbar(Level level, Player player) {
        // 1.21より前はエンチャントがレジストリ経由のHolderではなく、Enchantments直下の静的フィールドを
        // そのままEnchantmentHelperへ渡す旧モデル（フィールド名は1.20.5でBLOCK_EFFICIENCYからEFFICIENCYへ変わった）。
        // vanilla APIの形そのものが違うので、ここだけはpathfinding/にゲートを置く例外にする
        //? if >=1.21.2 {
        /*Holder<Enchantment> efficiency = level.registryAccess()
                .lookupOrThrow(Registries.ENCHANTMENT)
                .getOrThrow(Enchantments.EFFICIENCY);
        *///?} else if >=1.21 {
        Holder<Enchantment> efficiency = level.registryAccess()
                .registryOrThrow(Registries.ENCHANTMENT)
                .getHolderOrThrow(Enchantments.EFFICIENCY);
        //?} else if >=1.20.5 {
        /*Enchantment efficiency = Enchantments.EFFICIENCY;
        *///?} else {
        /*Enchantment efficiency = Enchantments.BLOCK_EFFICIENCY;
        *///?}
        ItemStack[] hotbar = new ItemStack[Inventory.getSelectionSize()];
        int[] hotbarEfficiency = new int[hotbar.length];
        for (int slot = 0; slot < hotbar.length; slot++) {
            ItemStack stack = GameCompat.inventory(player).getItem(slot);
            hotbar[slot] = stack.copy();
            // NeoForge/Forgeが足す ItemStack#getEnchantmentLevel は使わない。この階層はローダーに
            // 依存しない決まりで、他のMODがエンチャント値を動的に書き換える場合まで拾う必要も無い。
            // 1.20.1-forge/1.21.1-neoforgeはgetItemEnchantmentLevelをその動的な値へ差し替えた
            // (deprecated)ので、NBTの値をそのまま返すgetTagEnchantmentLevelを使う。Fabricは無改造の
            // vanilla APIでgetItemEnchantmentLevelが最初からNBTの値を返し、1.21.1-forgeはそもそも
            // getTagEnchantmentLevelを持たない（Forge/NeoForgeが1.21で別々にpatchしたため）ので、
            // その2つはgetItemEnchantmentLevelのままでよい。1.20.5〜1.20.6はNBTがデータコンポーネントに
            // 置き換わった直後でgetTagEnchantmentLevelがどのローダーにも無く、NeoForgeはgetItemEnchantmentLevelを
            // 非推奨にしているので、保存された値をデータコンポーネントから直接読む
            //? if >=1.20.5 && <1.21 {
            /*hotbarEfficiency[slot] = stack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY)
                    .getLevel(efficiency);
            *///?} else if (forge && <1.21) || neoforge {
            //? if >=1.19 {
            hotbarEfficiency[slot] = EnchantmentHelper.getTagEnchantmentLevel(efficiency, stack);
            //?} else {
            /*hotbarEfficiency[slot] = EnchantmentHelper.getItemEnchantmentLevel(efficiency, stack);
            *///?}
            //?} else {
            /*hotbarEfficiency[slot] = EnchantmentHelper.getItemEnchantmentLevel(efficiency, stack);
            *///?}
        }
        return new Hotbar(hotbar, hotbarEfficiency);
    }

    /**
     * 持ち物にある足場に使えるブロックの総数。ホットバーに限らず<b>全スロット</b>を見る——
     * 置く前にホットバーへ移せるので、あるのに数えないと予算が実態より厳しくなる。
     *
     * <p>HUDが不足を知らせるのにも使う。<b>探索時の値を覚えておくのではなく、その場で数え直す</b>
     * ——経路は目的地をキーにキャッシュされるので、途中でブロックを使っても拾っても引き直されない
     * （ボート・ロケットと同じ既知の罠）。
     */
    public static int countPlaceableBlocks(Player player) {
        Inventory inventory = GameCompat.inventory(player);
        int total = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (isBuildingBlock(stack)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    /** いまの持ち物で、経路全体に置いてよい足場の総数。0なら無制限。 */
    public static int placedBlockBudget(Player player, MovementOptions options) {
        return placedBlockBudget(countPlaceableBlocks(player), GameCompat.abilities(player).instabuild, options);
    }

    private static int placedBlockBudget(int placeableBlocks, boolean creative, MovementOptions options) {
        // クリエイティブは置いても減らないので予算を掛けない（0＝無制限）。設定でも切れる。
        //
        // 下限が1なのは0が「無制限」を意味するから——予備の設定が手持ちを上回っても、そこで0にすると
        // 制限が丸ごと外れて逆に緩くなる。1個だけ使える状態に倒しておけば、足りない経路は緩和の
        // 梯子（予算を外す段）が受ける。canPlaceBlocksの方に予備を織り込まないのも同じ理由で、
        // 詰むくらいなら予備を使ってよい
        return options.blockBudgetEnabled() && !creative
                ? Math.max(1, placeableBlocks - options.blockBudgetReserve())
                : 0;
    }

    /** このビューがチャンクを掴んでいるか（読み込み済みで、範囲の中）。 */
    public boolean chunkLoaded(int chunkX, int chunkZ) {
        return chunks.containsKey(GameCompat.chunkKey(chunkX, chunkZ));
    }

    public int loadedChunksInBounds() {
        return chunks.size();
    }

    public int totalChunksInBounds() {
        return totalChunksInBounds;
    }

    /**
     * 同じチャンク参照を使い、キャッシュだけを持ち直した独立のビュー。<b>2つの探索を同時に走らせる
     * ときは、必ず片方にこれを渡すこと</b>（{@code PathfindingExecutor#submitWithDeepFallback}）。
     *
     * <p>共有してよいのは{@code chunks}だけ——{@link #capture}が組み終えた後は読むだけなので、
     * 複数スレッドから引いても壊れない。逆に{@code cells}・{@code states}・チャンクのメモは
     * どれも探索中に書き換わるので、共有すると{@code Long2LongOpenHashMap}が内部で壊れて
     * {@code ArrayIndexOutOfBoundsException}になるか、キーと値がねじれて<b>別のチャンクの
     * ブロックを読む</b>（メモは{@code cachedChunkKey}と{@code cachedChunk}を別々に書くため）。
     *
     * <p>ホットバーを複製するのは、{@link ItemStack}が採掘速度の解決で内部に遅延キャッシュを
     * 持ちうるため。9スロットぶんなので実質ただ。
     */
    public ChunkView forParallelSearch() {
        ItemStack[] copiedHotbar = new ItemStack[hotbar.length];
        for (int slot = 0; slot < hotbar.length; slot++) {
            copiedHotbar[slot] = hotbar[slot].copy();
        }
        return new ChunkView(chunks, totalChunksInBounds, bounds, copiedHotbar, hotbarEfficiency.clone(),
                options, canPlaceBlocks, placedBlockBudget, maxFallDamagePoints, fatalFallBlocks,
                canMlgWaterBucket, boatAvailable, ridingBoat, minecart, mount, deepFallPossible, minDescentTicksPerBlock,
                minBuildHeight, maxBuildHeight, minSection, true, bridgeRuns);
    }

    /**
     * 航法グラフを組むスレッドが占有するビュー。{@link #forParallelSearch}と違って<b>セルを覚えない</b>。
     *
     * <p>グラフは窓全体（数千セクション）を舐めるので、覚えると1本のビューが数十万〜数百万件の表を抱え、
     * 並列の手の数だけ膨らむ。移動生成の側（{@code SectionMoves.Reads}）がセクションの列ごとにセルを覚えるので、ここで覚えても速くならない。
     */
    public ChunkView forGraphBuild() {
        ItemStack[] copiedHotbar = new ItemStack[hotbar.length];
        for (int slot = 0; slot < hotbar.length; slot++) {
            copiedHotbar[slot] = hotbar[slot].copy();
        }
        // 航法グラフは乗車を持たない（1手が{@code MoveTable}の相対座標の幅を超えるうえ、乗る点ごとの模擬が窓全体に掛かる）。
        // 乗り物も持たない——グラフは徒歩で組み、乗り物の分まで持つとメモリが倍になる
        return new ChunkView(chunks, totalChunksInBounds, bounds, copiedHotbar, hotbarEfficiency.clone(),
                options, canPlaceBlocks, placedBlockBudget, maxFallDamagePoints, fatalFallBlocks,
                canMlgWaterBucket, boatAvailable, ridingBoat, MinecartState.UNAVAILABLE, MountState.NONE, deepFallPossible,
                minDescentTicksPerBlock, minBuildHeight, maxBuildHeight, minSection, false, BridgeRuns.NONE);
    }

    /**
     * 案内の橋の連続長を引き継ぐビュー。上限を厳守する設定でだけ効かせる——緩めてよい設定で数え続けると、架けた橋の
     * 途中から引き直すたびに上限内の探索が空振りし、緩めた探索を待つ分だけ線が遅れる。
     */
    public ChunkView withBridgeRuns(BridgeRuns runs) {
        if (!strictLimits()) {
            return this;
        }
        return new ChunkView(chunks, totalChunksInBounds, bounds, hotbar, hotbarEfficiency,
                options, canPlaceBlocks, placedBlockBudget, maxFallDamagePoints, fatalFallBlocks,
                canMlgWaterBucket, boatAvailable, ridingBoat, minecart, mount, deepFallPossible, minDescentTicksPerBlock,
                minBuildHeight, maxBuildHeight, minSection, true, runs.copy());
    }

    /**
     * 同じチャンク参照を使い、掘削だけを禁じたビュー。{@link #capture}をもう一度呼ばずに済ませるための派生。
     *
     * <p>セルの判定結果は掘削の可否で変わるので、キャッシュは共有せず作り直す。チャンク参照とホットバーは
     * 読むだけなので共有してよい。派生元と派生先を別スレッドで同時に使ってはならない（{@link CellSource}の
     * スレッド契約は据え置き）。
     */
    public ChunkView withoutDigging() {
        return new ChunkView(chunks, totalChunksInBounds, bounds, hotbar, hotbarEfficiency,
                options.withoutDigging(), canPlaceBlocks, placedBlockBudget, maxFallDamagePoints, fatalFallBlocks,
                canMlgWaterBucket, boatAvailable, ridingBoat, minecart, mount, deepFallPossible, minDescentTicksPerBlock,
                minBuildHeight, maxBuildHeight, minSection, true, bridgeRuns);
    }

    /**
     * 落下ダメージの許容量から下降1ブロックあたりの下限を出す。落差に上限が無いなら終端速度の
     * 下限まで緩める以外にない。
     */
    private static double descentBound(boolean deepFallPossible, int maxFallDamagePoints) {
        return deepFallPossible ? ActionCosts.FALL_ASYMPTOTIC_MIN_PER_BLOCK
                : ActionCosts.descentBoundForMaxDrop(ActionCosts.SAFE_FALL_BLOCKS + maxFallDamagePoints);
    }

    @Override
    public double minDescentTicksPerBlock(int maxFallDamagePoints) {
        return descentBound(deepFallPossible, maxFallDamagePoints);
    }

    /**
     * 空洞を渡る足場として置けるか。上に立てる（{@code standable}）ことに加えて、置いた先が空中でも
     * 留まることを求める — 砂・砂利は置いた瞬間に落ちるので足場にならない。
     */
    private static boolean isBuildingBlock(ItemStack stack) {
        if (!(stack.getItem() instanceof BlockItem blockItem)) {
            return false;
        }
        long flags = CellData.flagsOf(blockItem.getBlock().defaultBlockState());
        return CellData.standable(flags) && !CellData.fallingBlock(flags) && !CellData.unresolvedShape(flags);
    }

    @Override
    public boolean canPlaceBlocks() {
        return canPlaceBlocks;
    }

    @Override
    public boolean bridgingAllowedBySettings() {
        return options.bridgingEnabled();
    }

    @Override
    public int placedBlockBudget() {
        return placedBlockBudget;
    }

    @Override
    public boolean lavaBridgingEnabled() {
        return options.lavaBridgingEnabled();
    }

    @Override
    public int maxBridgeRunBlocks() {
        return options.maxBridgeRunBlocks();
    }

    @Override
    public int maxLavaBridgeRunBlocks() {
        return options.maxLavaBridgeRunBlocks();
    }

    @Override
    public int maxVoidBridgeRunBlocks() {
        return options.maxVoidBridgeRunBlocks();
    }

    @Override
    public int maxSubmergedTicks() {
        return options.maxSubmergedTicks();
    }

    @Override
    public boolean jumpGapEnabled() {
        return options.jumpGapEnabled();
    }

    @Override
    public int maxFallDamagePoints() {
        return maxFallDamagePoints;
    }

    @Override
    public int fatalFallBlocks() {
        return fatalFallBlocks;
    }

    @Override
    public boolean avoidRiskyJumps() {
        return options.avoidRiskyJumps();
    }

    @Override
    public boolean backwardVoidBridges() {
        return options.backwardVoidBridges();
    }

    @Override
    public boolean strictLimits() {
        return options.strictLimits();
    }

    @Override
    public BridgeRuns bridgeRuns() {
        return bridgeRuns;
    }

    @Override
    public double minDescentTicksPerBlock() {
        return minDescentTicksPerBlock;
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
    public MountState mount() {
        return mount;
    }

    @Override
    public int mountLeaveBehindTicks() {
        return options.mountLeaveBehindTicks();
    }

    @Override
    public boolean airSection(int x, int y, int z) {
        int fromX = x & ~15;
        int fromY = y & ~15;
        int fromZ = z & ~15;
        if (!bounds.contains(fromX, fromY, fromZ) || !bounds.contains(fromX + 15, fromY + 15, fromZ + 15)
                || fromY < minBuildHeight || fromY + 15 >= maxBuildHeight) {
            return false;
        }
        LevelChunk chunk = chunkAt(x >> 4, z >> 4);
        if (chunk == null) {
            return false;
        }
        LevelChunkSection section = chunk.getSections()[(y >> 4) - minSection];
        //? if >=1.18 {
        return section == null || section.hasOnlyAir();
        //?} else {
        /*return section == null || section.isEmpty();
        *///?}
    }

    @Override
    public MinecartState minecart() {
        return minecart;
    }

    @Override
    public int track(int x, int y, int z) {
        BlockState state = bounds.contains(x, y, z) ? blockStateAt(x, y, z) : null;
        return state != null && RailBlocks.isRail(state) ? RailBlocks.encode(state, x & 15, y, z & 15) : CartRide.NONE;
    }

    /** 初回アクセス時に計算してキャッシュする。 */
    @Override
    public long cell(int x, int y, int z) {
        if (cells == null) {
            return computeCell(x, y, z);
        }
        long key = BlockPos.asLong(x, y, z);
        long cached = cells.get(key);
        if (cached != NOT_CACHED) {
            return cached;
        }
        long computed = computeCell(x, y, z);
        cells.put(key, computed);
        return computed;
    }

    @Override
    public boolean isInBounds(int x, int y, int z) {
        return bounds.contains(x, y, z);
    }

    /**
     * {@code MOTION_BLOCKING}ハイトマップの1つ上。{@code canSeeSky}（スカイライト15）は
     * ライトエンジンを引くのでワーカースレッドからは触れないが、ハイトマップはチャンクが持つ
     * ビット列を読むだけなので、ブロック状態と同じ条件でここから読める。
     *
     * <p>{@code MOTION_BLOCKING}はクライアントへ配信されるハイトマップなので、
     * 読み込み済みチャンクなら必ず埋まっている（未生成なら{@code getHeight}側が組み直してしまうが、
     * そこへ至るのはサーバー側のチャンクだけ）。
     */
    @Override
    public int openSkyY(int x, int z) {
        LevelChunk chunk = chunkAt(x >> 4, z >> 4);
        if (chunk == null) {
            return Integer.MAX_VALUE;
        }
        return chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) + 1;
    }

    /**
     * {@link #openSkyY}と同じ値を、{@link ChunkView}を組む<b>前に</b>1列だけ知りたいときに。
     * 読み込まれていない列は{@link Integer#MAX_VALUE}（空の下だと言い切れないなら地上として扱わない）。
     *
     * <p>探索範囲を決める前に地表の高さが要る場面がある——どこを地上とみなすかで探索の箱そのものが
     * 決まるので、箱から組み立てる{@link ChunkView}では間に合わない。メインスレッド専用。
     */
    public static int openSkyY(Level level, int x, int z) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) {
            return Integer.MAX_VALUE;
        }
        return chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) + 1;
    }

    @Override
    public SearchBounds bounds() {
        return bounds;
    }

    private long computeCell(int x, int y, int z) {
        if (!bounds.contains(x, y, z)) {
            return CellData.ABSENT;
        }
        BlockState state = blockStateAt(x, y, z);
        if (state == null) {
            return CellData.ABSENT;
        }
        long cached = states.getLong(state);
        if (cached != CellData.ABSENT) {
            return cached;
        }
        long computed = computeState(state);
        states.put(state, computed);
        return computed;
    }

    private long computeState(BlockState state) {
        long flags = CellData.flagsOf(state);
        double digTicks;
        if (CellData.occupiableWithoutDigging(flags)) {
            digTicks = 0.0;
        } else if (CellData.lava(flags) || CellData.hazard(flags) || CellData.unresolvedShape(flags)
                || !options.diggingEnabled()) {
            // 液体は掘削対象ではないので、進入不可を素手のdigTicksとして表現する。
            // 危険セル（炎・パウダースノー・ポータル等）も掘って通す対象にはしない。
            // diggingEnabled=falseの場合も同様に「掘って進入」という選択肢自体を消す。
            digTicks = ActionCosts.INFEASIBLE;
        } else {
            // 落下ブロック連鎖のコストはここでは足さない(AStarPathfinder側が必須セル群の最上部から
            // 一度だけスキャンする。ここで各セル個別に連鎖加算すると隣接する必須セル同士で二重計上になる)。
            digTicks = DigCost.compute(hotbar, hotbarEfficiency, state);
        }
        return CellData.withDigTicks(flags, digTicks);
    }

    private BlockState blockStateAt(int x, int y, int z) {
        if (y < minBuildHeight || y >= maxBuildHeight) {
            return null;
        }
        LevelChunk chunk = chunkAt(x >> 4, z >> 4);
        if (chunk == null) {
            return null;
        }
        LevelChunkSection section = chunk.getSections()[(y >> 4) - minSection];
        // 1.17以前は空のセクションをnullで持つ（1.18からは空でも必ずセクションが入る）
        return section == null ? Blocks.AIR.defaultBlockState() : section.getBlockState(x & 15, y & 15, z & 15);
    }

    private LevelChunk chunkAt(int chunkX, int chunkZ) {
        long key = GameCompat.chunkKey(chunkX, chunkZ);
        if (key == cachedChunkKey) {
            return cachedChunk;
        }
        LevelChunk chunk = chunks.get(key);
        cachedChunkKey = key;
        cachedChunk = chunk;
        return chunk;
    }
}
