package net.prason.xaeronav.dev;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.prason.xaeronav.XaeroNav;
import net.prason.xaeronav.client.PathfindingState;
import net.prason.xaeronav.pathfinding.astar.MovementType;
import net.prason.xaeronav.pathfinding.astar.PathResult;
import net.prason.xaeronav.pathfinding.astar.PathStep;

/**
 * 開発クライアントで、表示中の経路をなぞってプレイヤーを動かす計測用の自動操縦。配布jarには入らない（devmodのソースセットは
 * runClientにだけ載る）。{@code -Pxaeronav.autopilot=dx,dz}で、入った場所から(dx, dz)ずらした列を目的地にする。
 *
 * <p>掘る・開ける・置く手と移動はすべて内蔵サーバー側で同一タスク内にまとめて行い、ブロック更新パケットを送った直後に
 * {@link ServerPlayer#teleportTo}でクライアントへ位置を同期する（クライアント側だけで{@code setPos}すると、
 * ブロック反映前のめり込み・落下やサーバー側の移動検証による押し戻しが起きる）。ワールドを実際に書き換えるので
 * 複製して使うこと。チャンク更新による組み直しも本番どおり起きる。
 */
@Mod(value = "xaeronavdev", dist = Dist.CLIENT)
public final class Autopilot {

    /**
     * 1手進む間隔（tick）。1手は1〜1.4ブロックなので疾走（約0.28ブロック/tick）と同じくらい。中心から中心へ移すのは、
     * 間を少しずつ動かすと角を横切る所で体がブロックに掛かり、クライアントの物理が毎tick押し戻して進まないため。
     */
    private static final int STEP_TICKS = 4;
    /** 1歩のテレポート反映・サーバー検証を待つ上限（tick）。 */
    private static final int MAX_STEP_WAIT_TICKS = 20;
    /** 入ってから目的地を置くまで。周りのチャンクが読み込まれるのを待つ。 */
    private static final int SETTLE_TICKS = 100;
    private static final int STALL_DUMP_TICKS = 600;
    /** 1tick分の自然重力相当の落下速度（{@code -0.08 * 0.98}）。床との下方衝突で{@code onGround}を立てるために使う。 */
    private static final double GROUND_PROBE_VY = -0.0784;
    private static final double DRIFT_THRESHOLD = 0.05;
    private static final int FULL_ANOMALY_LOG_LIMIT = 80;
    private static final int SAMPLE_STEP_LOG_LIMIT = 5;

    private final int dx;
    private final int dz;
    private final long limitTicks;
    private int ticks;
    private BlockPos goal;
    private boolean finished;
    private BlockPos stillAt;
    private int stillTicks;
    /** 辿っている経路と、次に進むべき歩の番号。同じ経路の間は1歩ずつ順番に進む。 */
    private List<PathStep> followed;
    private int nextIndex;
    private PendingStep pending;
    private boolean lastExpectsGround = true;

    private int totalSteps;
    private int groundSteps;
    private int nonGroundSteps;
    private int bridgeSteps;
    private int digSteps;
    private int floatingSteps;
    private int emptyBelowSteps;
    private int driftedSteps;
    private int blockMismatchSteps;
    private int timeoutSteps;
    private double maxClientHorizErr;
    private double maxClientYErr;
    private double maxServerHorizErr;
    private double maxServerYErr;
    private double maxDesync;
    private int anomalyLogs;
    private int bridgeSampleLogs;
    private int digSampleLogs;

    public Autopilot() {
        ConfigShot.armIfRequested();
        HopCheck.armIfRequested();
        ChatCheck.armIfRequested();
        NetherHintCheck.armIfRequested();
        EscalatorCheck.armIfRequested();
        if (System.getProperty("xaeronav.dioramaCheck") != null) {
            // Dioramaのクラスを参照するので、Dioramaを載せた実行でだけ読み込む
            DioramaCheck.armIfRequested();
        }
        if (System.getProperty("xaeronav.mtrDirectionsCheck") != null) {
            // MTRのクラスを参照するので、MTRを載せた実行でだけ読み込む
            MtrDirectionsCheck.armIfRequested();
        }
        if (System.getProperty("xaeronav.crnDirectionsCheck") != null) {
            // Createのクラスを参照するので、Createを載せた実行でだけ読み込む
            CrnDirectionsCheck.armIfRequested();
        }
        if (System.getProperty("xaeronav.aeronauticsCheck") != null) {
            // Create・Sable Companionのクラスを参照するので、Aeronauticsを載せた実行でだけ読み込む
            AeronauticsCheck.armIfRequested();
        }
        String spec = System.getProperty("xaeronav.autopilot");
        if (spec == null) {
            this.dx = 0;
            this.dz = 0;
            this.limitTicks = 0;
            return;
        }
        String[] parts = spec.split(",");
        this.dx = Integer.parseInt(parts[0].trim());
        this.dz = Integer.parseInt(parts[1].trim());
        this.limitTicks = 20L * 60 * Long.getLong("xaeronav.autopilotMinutes", 10L);
        NeoForge.EVENT_BUS.addListener(this::onTickPre);
        NeoForge.EVENT_BUS.addListener(this::onTickPost);
        XaeroNav.LOGGER.info("XaeroNav autopilot: armed (offset {},{}, limit {} ticks)", dx, dz, limitTicks);
    }

    private void onTickPre(ClientTickEvent.Pre event) {
        Minecraft mc = Minecraft.getInstance();
        if (finished || mc.level == null || mc.player == null || goal == null || mc.isPaused()) {
            return;
        }
        if (pending != null && pending.serverTeleportDone && !pending.teleportedOnClient) {
            Vec3 pos = mc.player.position();
            double ddx = pos.x - pending.targetX;
            double ddz = pos.z - pending.targetZ;
            double ddy = Math.abs(pos.y - pending.expectedY);
            if (ddx * ddx + ddz * ddz <= 0.25 * 0.25 && ddy <= 0.5) {
                pending.teleportedOnClient = true;
            }
        }
        boolean groundExpected = pending != null ? pending.expectsGround : lastExpectsGround;
        if (groundExpected) {
            // 毎tick速度をZEROにするとEntity#moveでp.y < 0が偽になり、地面上でもonGroundが常にfalseへ上書きされる。
            // 水平速度だけ止め、下向き速度は自然重力（テレポート直後等の0以上は1tick分の重力相当）を保って地面と接地させる。
            double vy = mc.player.getDeltaMovement().y;
            double nextVy = vy < -1.0E-4 ? vy : GROUND_PROBE_VY;
            mc.player.setDeltaMovement(0.0, nextVy, 0.0);
        } else {
            mc.player.setDeltaMovement(Vec3.ZERO);
        }
    }

    private void onTickPost(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        IntegratedServer server = mc.getSingleplayerServer();
        if (finished || mc.level == null || mc.player == null || server == null) {
            return;
        }
        if (goal != null && mc.isPaused()) {
            return;
        }
        ticks++;
        if (goal == null) {
            if (ticks < SETTLE_TICKS) {
                return;
            }
            // 窓のフォーカスが外れると一時停止メニューが開き、XaeroNavは画面が開いている間は探索しない。自動操縦は
            // フォーカスが外れても進むので、一時停止で探索だけ止まると「継ぎ足しが止まった」ように見える
            mc.options.pauseOnLostFocus = false;
            UUID playerId = mc.player.getUUID();
            server.execute(() -> {
                ServerPlayer sp = server.getPlayerList().getPlayer(playerId);
                if (sp == null) {
                    return;
                }
                // テスト用ワールドのプレイヤーにNoGravityやクリエイティブ飛行が残っていると、
                // サーバー側のdoTick()で重力による下方衝突が起きずonGroundがfalseへ上書きされる
                if (sp.isNoGravity()) {
                    sp.setNoGravity(false);
                }
                if (sp.getAbilities().flying) {
                    sp.getAbilities().flying = false;
                    sp.onUpdateAbilities();
                }
            });
            BlockPos at = mc.player.blockPosition();
            goal = PathfindingState.INSTANCE.setGoal(at.offset(dx, 0, dz));
            XaeroNav.LOGGER.info("XaeroNav autopilot: start {} -> goal {}", at.toShortString(),
                    goal == null ? "none" : goal.toShortString());
            if (goal == null) {
                finish(mc, "could not set the goal");
            }
            return;
        }

        boolean stepJustFinished = advancePending(mc, server);

        PathfindingState.NavigationView view = PathfindingState.INSTANCE.navigationView();
        if (view.arrived()) {
            // 最後の1歩のサーバー検証が残っている間は数tickだけ完了を待ってから集計する
            if (pending == null || ticks - pending.dispatchedTick >= MAX_STEP_WAIT_TICKS) {
                finish(mc, "arrived");
            }
            return;
        }
        if (view.goal() == null) {
            finish(mc, "goal cleared");
            return;
        }
        if (ticks >= limitTicks) {
            finish(mc, "time limit");
            return;
        }
        watchStall(mc);

        PathResult result = view.currentResult();
        boolean report = ticks % 200 == 0;
        if (result == null || result.steps().isEmpty()) {
            if (report) {
                XaeroNav.LOGGER.info("XaeroNav autopilot: no path (result={}, flying={}, computing={}) at {}, {}",
                        result == null ? "null" : "empty", view.flying(), view.computing(),
                        mc.player.blockPosition().toShortString(), formatTotals());
            }
            return;
        }
        if (report) {
            List<PathStep> steps = result.steps();
            int shownIdx = Math.min(Math.max(nextIndex, 0), steps.size() - 1);
            XaeroNav.LOGGER.info(String.format(Locale.ROOT,
                    "XaeroNav autopilot: progress step %d/%d target=%s client=(%.3f,%.3f,%.3f) onGround=%s %s",
                    shownIdx, steps.size(), steps.get(shownIdx).pos().toShortString(),
                    mc.player.getX(), mc.player.getY(), mc.player.getZ(), mc.player.onGround(), formatTotals()));
        }

        if (pending != null) {
            return;
        }

        List<PathStep> steps = result.steps();
        if (steps != followed) {
            followed = steps;
            nextIndex = chooseStartIndex(steps, mc.level, mc.player.position());
        }
        if (nextIndex >= steps.size()) {
            return;
        }
        if (!stepJustFinished && ticks % STEP_TICKS != 0) {
            return;
        }
        dispatchStep(mc, server, steps, nextIndex);
    }

    /**
     * 実行中の1歩の反映・着地・サーバー検証を進める。歩が完了して集計し終えたら{@code true}を返す。
     */
    private boolean advancePending(Minecraft mc, IntegratedServer server) {
        if (pending == null) {
            return false;
        }
        PendingStep p = pending;
        if (p.serverTeleportDone && !p.teleportedOnClient) {
            Vec3 pos = mc.player.position();
            double ddx = pos.x - p.targetX;
            double ddz = pos.z - p.targetZ;
            double ddy = Math.abs(pos.y - p.expectedY);
            if (ddx * ddx + ddz * ddz <= 0.25 * 0.25 && ddy <= 0.5) {
                p.teleportedOnClient = true;
            }
        }
        if (p.teleportedOnClient) {
            p.postTicksAfterTeleport++;
            if (!mc.player.onGround()) {
                p.clientAirTicks++;
            }
            // クライアント着地tickのsendPosition(onGround=true)がサーバーに処理された後を読むため2tick目に要求する
            if (p.postTicksAfterTeleport == 2 && !p.verifyRequested) {
                p.verifyRequested = true;
                UUID playerId = mc.player.getUUID();
                BlockPos belowPos = p.step.pos().below();
                server.execute(() -> {
                    ServerPlayer sp = server.getPlayerList().getPlayer(playerId);
                    if (sp == null) {
                        return;
                    }
                    ServerLevel level = sp.serverLevel();
                    BlockState belowState = level.getBlockState(belowPos);
                    p.serverPos = sp.position();
                    p.serverOnGround = sp.onGround();
                    p.serverBelowBlock = blockId(belowState);
                    p.serverBelowEmpty = belowState.getCollisionShape(level, belowPos).isEmpty();
                    p.serverDiag = String.format(Locale.ROOT,
                            "sDm=(%.4f,%.4f,%.4f),sVColB=%s,sCtrl=%s,sFly=%s,sNoGrav=%s,sTick=%d",
                            sp.getDeltaMovement().x, sp.getDeltaMovement().y, sp.getDeltaMovement().z,
                            sp.verticalCollisionBelow, sp.isControlledByLocalInstance(),
                            sp.getAbilities().flying, sp.isNoGravity(), sp.tickCount);
                    p.serverVerifyDone = true;
                });
            }
        }

        int waited = ticks - p.dispatchedTick;
        boolean ready = p.teleportedOnClient && p.serverVerifyDone && waited >= STEP_TICKS;
        boolean timedOut = waited >= MAX_STEP_WAIT_TICKS;
        if (!ready && !timedOut) {
            return false;
        }

        recordStepOutcome(mc, p, timedOut && !ready);
        lastExpectsGround = p.expectsGround;
        if (followed != null && p.routeIndex == nextIndex) {
            nextIndex++;
        }
        pending = null;
        return true;
    }

    private void dispatchStep(Minecraft mc, IntegratedServer server, List<PathStep> steps, int index) {
        PathStep work = steps.get(index);
        double tx = work.pos().getX() + 0.5;
        double tz = work.pos().getZ() + 0.5;
        float yaw = (float) Math.toDegrees(Math.atan2(-(tx - mc.player.getX()), tz - mc.player.getZ()));
        boolean groundExpected = expectsGround(work, mc.level);
        PendingStep p = new PendingStep(work, totalSteps + 1, index, steps.size(), groundExpected, tx, tz, ticks);
        pending = p;

        UUID playerId = mc.player.getUUID();
        server.execute(() -> {
            ServerPlayer sp = server.getPlayerList().getPlayer(playerId);
            if (sp == null) {
                return;
            }
            ServerLevel level = sp.serverLevel();
            if (sp.isNoGravity()) {
                sp.setNoGravity(false);
            }
            if (sp.getAbilities().flying) {
                sp.getAbilities().flying = false;
                sp.onUpdateAbilities();
            }
            List<BlockPos> digs = new ArrayList<>(work.digCells());
            // 頭上の砂・砂利が落ちてくる前に消すため上から壊す
            digs.sort(Comparator.comparingInt((BlockPos pos) -> pos.getY()).reversed());
            for (BlockPos cell : digs) {
                if (!level.getBlockState(cell).isAir()) {
                    level.destroyBlock(cell, false);
                }
                sp.connection.send(new ClientboundBlockUpdatePacket(level, cell));
            }
            for (BlockPos cell : work.bodyCells()) {
                if (openIfClosed(level, cell)) {
                    sp.connection.send(new ClientboundBlockUpdatePacket(level, cell));
                }
            }
            BlockPos placed = work.placedBlockPos();
            if (placed != null) {
                if (level.getBlockState(placed).canBeReplaced()) {
                    level.setBlockAndUpdate(placed, Blocks.COBBLESTONE.defaultBlockState());
                }
                sp.connection.send(new ClientboundBlockUpdatePacket(level, placed));
            }

            double ty = standingY(level, work.pos());
            BlockPos belowPos = work.pos().below();
            BlockState belowState = level.getBlockState(belowPos);
            p.expectedY = ty;
            p.serverBelowAtTp = blockId(belowState);
            p.serverBelowEmptyAtTp = belowState.getCollisionShape(level, belowPos).isEmpty();

            sp.setInvulnerable(true);
            sp.clearFire();
            sp.resetFallDistance();
            // 同じ接続へブロック更新パケットを送った直後にテレポートを送ることで、クライアントでは
            // 必ずブロック反映の後に位置移動が適用される。すでに同座標なら不要なテレポートで
            // サーバー側のonGroundをfalseにリセットしない
            if (sp.position().distanceToSqr(tx, ty, tz) >= 1.0E-4) {
                sp.teleportTo(level, tx, ty, tz, yaw, sp.getXRot());
            } else {
                sp.setYRot(yaw);
            }
            if (groundExpected && sp.getDeltaMovement().y >= -1.0E-4) {
                sp.setDeltaMovement(0.0, GROUND_PROBE_VY, 0.0);
            }
            p.serverTeleportDone = true;
        });
    }

    private void recordStepOutcome(Minecraft mc, PendingStep p, boolean timedOut) {
        totalSteps++;
        if (p.expectsGround) {
            groundSteps++;
        } else {
            nonGroundSteps++;
        }
        if (p.step.bridging()) {
            bridgeSteps++;
        }
        if (p.step.digging()) {
            digSteps++;
        }

        Vec3 cPos = mc.player.position();
        boolean cOnGround = mc.player.onGround();
        BlockPos belowPos = p.step.pos().below();
        BlockState cBelowState = mc.level.getBlockState(belowPos);
        String cBelow = blockId(cBelowState);
        boolean cBelowEmpty = cBelowState.getCollisionShape(mc.level, belowPos).isEmpty();

        double expectedY = p.serverTeleportDone ? p.expectedY : p.step.pos().getY();
        double cHorizErr = Math.hypot(cPos.x - p.targetX, cPos.z - p.targetZ);
        double cYErr = cPos.y - expectedY;
        maxClientHorizErr = Math.max(maxClientHorizErr, cHorizErr);
        maxClientYErr = Math.max(maxClientYErr, Math.abs(cYErr));

        Vec3 sPos = p.serverPos;
        boolean sOnGround = p.serverVerifyDone && p.serverOnGround;
        String sBelow = p.serverVerifyDone ? p.serverBelowBlock : (p.serverBelowAtTp != null ? p.serverBelowAtTp : "unknown");
        boolean sBelowEmpty = p.serverVerifyDone ? p.serverBelowEmpty : p.serverBelowEmptyAtTp;
        double sHorizErr = sPos != null ? Math.hypot(sPos.x - p.targetX, sPos.z - p.targetZ) : Double.NaN;
        double sYErr = sPos != null ? sPos.y - expectedY : Double.NaN;
        double desync = sPos != null ? cPos.distanceTo(sPos) : Double.NaN;
        if (sPos != null) {
            maxServerHorizErr = Math.max(maxServerHorizErr, sHorizErr);
            maxServerYErr = Math.max(maxServerYErr, Math.abs(sYErr));
            maxDesync = Math.max(maxDesync, desync);
        }

        List<String> reasons = new ArrayList<>(4);
        if (timedOut) {
            timeoutSteps++;
            reasons.add("timeout(tpSent=" + p.serverTeleportDone + ",tpClient=" + p.teleportedOnClient
                    + ",verify=" + p.serverVerifyDone + ")");
        }
        if (p.expectsGround && (!cOnGround || p.clientAirTicks > 0 || (p.serverVerifyDone && !sOnGround))) {
            floatingSteps++;
            reasons.add("floating(cGround=" + cOnGround + ",airTicks=" + p.clientAirTicks
                    + ",sGround=" + (p.serverVerifyDone ? sOnGround : "?") + ")");
        }
        if (p.expectsGround && (cBelowEmpty || sBelowEmpty)) {
            emptyBelowSteps++;
            reasons.add("emptyBelow(c=" + cBelow + ",s=" + sBelow + ")");
        }
        boolean drifted = cHorizErr > DRIFT_THRESHOLD || Math.abs(cYErr) > DRIFT_THRESHOLD
                || (sPos != null && (sHorizErr > DRIFT_THRESHOLD || Math.abs(sYErr) > DRIFT_THRESHOLD
                        || desync > DRIFT_THRESHOLD));
        if (drifted) {
            driftedSteps++;
            reasons.add(String.format(Locale.ROOT, "drift(cH=%.3f,cY=%.3f,sH=%.3f,sY=%.3f,cs=%.3f)",
                    cHorizErr, cYErr, sHorizErr, sYErr, desync));
        }
        if (!cBelow.equals(sBelow) && !"unknown".equals(sBelow)) {
            blockMismatchSteps++;
            reasons.add("blockMismatch(c=" + cBelow + ",s=" + sBelow + ")");
        }

        if (!reasons.isEmpty()) {
            anomalyLogs++;
            if (anomalyLogs <= FULL_ANOMALY_LOG_LIMIT || anomalyLogs % 20 == 0) {
                XaeroNav.LOGGER.info(String.format(Locale.ROOT,
                        "XaeroNav autopilot: ANOMALY #%d step=%d (%d/%d) move=%s dig=%d bridge=%s target=%s(y=%.3f) "
                                + "client=(%.3f,%.3f,%.3f) cGround=%s airTicks=%d cBelow=%s "
                                + "server=%s sGround=%s sBelow=%s diag=[%s] reasons=%s",
                        anomalyLogs, p.stepNumber, p.routeIndex, p.routeSize, p.step.movement(),
                        p.step.digCells().size(), p.step.bridging(), p.step.pos().toShortString(), expectedY,
                        cPos.x, cPos.y, cPos.z, cOnGround, p.clientAirTicks, cBelow,
                        formatVec(sPos), p.serverVerifyDone ? String.valueOf(sOnGround) : "?", sBelow,
                        p.serverDiag, reasons));
            }
            return;
        }

        boolean sampleBridge = p.step.bridging() && bridgeSampleLogs < SAMPLE_STEP_LOG_LIMIT;
        boolean sampleDig = p.step.digging() && digSampleLogs < SAMPLE_STEP_LOG_LIMIT;
        if (sampleBridge || sampleDig) {
            if (sampleBridge) {
                bridgeSampleLogs++;
            }
            if (sampleDig) {
                digSampleLogs++;
            }
            XaeroNav.LOGGER.info(String.format(Locale.ROOT,
                    "XaeroNav autopilot: sample step=%d (%d/%d) move=%s dig=%d bridge=%s target=%s(y=%.3f) "
                            + "client=(%.3f,%.3f,%.3f) cGround=%s cBelow=%s server=%s sGround=%s sBelow=%s "
                            + "err(cH=%.4f,cY=%.4f,cs=%.4f)",
                    p.stepNumber, p.routeIndex, p.routeSize, p.step.movement(),
                    p.step.digCells().size(), p.step.bridging(), p.step.pos().toShortString(), expectedY,
                    cPos.x, cPos.y, cPos.z, cOnGround, cBelow,
                    formatVec(sPos), sOnGround, sBelow, cHorizErr, cYErr, desync));
        }
    }

    private String formatTotals() {
        return String.format(Locale.ROOT,
                "steps=%d(ground=%d,nonGround=%d,bridge=%d,dig=%d) "
                        + "anomalies(floating=%d,emptyBelow=%d,drifted=%d,blockMismatch=%d,timeout=%d) "
                        + "maxErr(cH=%.4f,cY=%.4f,sH=%.4f,sY=%.4f,cs=%.4f)",
                totalSteps, groundSteps, nonGroundSteps, bridgeSteps, digSteps,
                floatingSteps, emptyBelowSteps, driftedSteps, blockMismatchSteps, timeoutSteps,
                maxClientHorizErr, maxClientYErr, maxServerHorizErr, maxServerYErr, maxDesync);
    }

    private static String formatVec(Vec3 v) {
        if (v == null) {
            return "none";
        }
        return String.format(Locale.ROOT, "(%.3f,%.3f,%.3f)", v.x, v.y, v.z);
    }

    private static String blockId(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    }

    private static boolean expectsGround(PathStep step, Level level) {
        MovementType move = step.movement();
        if (move == MovementType.SWIM || move == MovementType.BOAT
                || move == MovementType.MOUNT_SWIM || move == MovementType.CLIMB) {
            return false;
        }
        if (move == MovementType.DISMOUNT && !step.bridging()) {
            BlockState feet = level.getBlockState(step.pos());
            if (feet.getFluidState().is(FluidTags.WATER) || feet.is(BlockTags.CLIMBABLE)) {
                return false;
            }
        }
        return true;
    }

    /**
     * プレイヤー幅0.6の当たり判定を足元セルの上方から下ろして、実際に立つ正確な上面のYを返す。
     * ソウルサンド（14/16）や下ハーフブロック（8/16）で{@code pos.getY()}に置くと浮くのを防ぐ。
     */
    private static double standingY(Level level, BlockPos feetPos) {
        double cx = feetPos.getX() + 0.5;
        double cz = feetPos.getZ() + 0.5;
        List<VoxelShape> shapes = new ArrayList<>(2);
        double maxTop = feetPos.getY();

        VoxelShape inShape = level.getBlockState(feetPos).getCollisionShape(level, feetPos);
        if (!inShape.isEmpty() && inShape.max(Direction.Axis.Y) <= 0.5) {
            shapes.add(inShape.move(feetPos.getX(), feetPos.getY(), feetPos.getZ()));
            maxTop = Math.max(maxTop, feetPos.getY() + inShape.max(Direction.Axis.Y));
        }
        BlockPos below = feetPos.below();
        VoxelShape belowShape = level.getBlockState(below).getCollisionShape(level, below);
        if (!belowShape.isEmpty()) {
            shapes.add(belowShape.move(below.getX(), below.getY(), below.getZ()));
            maxTop = Math.max(maxTop, below.getY() + belowShape.max(Direction.Axis.Y));
        }
        if (shapes.isEmpty()) {
            return feetPos.getY();
        }
        double probeStartY = maxTop <= feetPos.getY() + 0.5 ? feetPos.getY() + 1.0 : Math.ceil(maxTop) + 1.0;
        AABB box = new AABB(cx - 0.3, probeStartY, cz - 0.3, cx + 0.3, probeStartY + 1.8, cz + 0.3);
        double drop = -(probeStartY - below.getY());
        double dy = Shapes.collide(Direction.Axis.Y, box, shapes, drop);
        double y = probeStartY + dy;
        return y < below.getY() + 1.0E-4 ? feetPos.getY() : y;
    }

    private static boolean openIfClosed(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof DoorBlock door && !state.getValue(DoorBlock.OPEN)) {
            door.setOpen(null, level, state, pos, true);
            return true;
        }
        if (state.getBlock() instanceof FenceGateBlock && !state.getValue(FenceGateBlock.OPEN)) {
            level.setBlockAndUpdate(pos, state.setValue(FenceGateBlock.OPEN, true));
            return true;
        }
        if (state.getBlock() instanceof TrapDoorBlock && !state.getValue(TrapDoorBlock.OPEN)) {
            level.setBlockAndUpdate(pos, state.setValue(TrapDoorBlock.OPEN, true));
            return true;
        }
        return false;
    }

    /**
     * 新しい経路へ切り替わったときの最初の目標インデックス。
     * {@link PathResult#steps()}は始点を含まないため、最寄り歩が現在位置から離れている（新規経路の1歩目）なら
     * その歩自体を踏み、すでにその歩の上に立っている（継ぎ足しで過去区間を含む経路）なら次の歩へ進む。
     */
    private static int chooseStartIndex(List<PathStep> steps, Level level, Vec3 at) {
        int nearest = nearestStep(steps, at, 0);
        BlockPos pos = steps.get(nearest).pos();
        double horiz = Math.hypot(at.x - (pos.getX() + 0.5), at.z - (pos.getZ() + 0.5));
        double dy = Math.abs(at.y - standingY(level, pos));
        if (horiz <= 0.4 && dy <= 0.3) {
            return nearest + 1;
        }
        return nearest;
    }

    /** 同じ場所に30秒留まったら、探索の状態を丸ごと出す。tickがどこで黙って戻っているかを実機で見分けるため。 */
    private void watchStall(Minecraft mc) {
        BlockPos at = mc.player.blockPosition();
        if (!at.equals(stillAt)) {
            stillAt = at;
            stillTicks = 0;
            return;
        }
        if (++stillTicks % STALL_DUMP_TICKS == 0) {
            XaeroNav.LOGGER.info("XaeroNav autopilot: stalled {}s at {}: {}", stillTicks / 20, at.toShortString(),
                    dumpState(mc));
        }
    }

    private static String dumpState(Minecraft mc) {
        PathfindingState state = PathfindingState.INSTANCE;
        StringBuilder out = new StringBuilder();
        for (Field field : PathfindingState.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            try {
                field.setAccessible(true);
                Object value = field.get(state);
                if (value == null || value instanceof Number || value instanceof Boolean || value instanceof Enum<?>
                        || value instanceof CharSequence || value instanceof BlockPos) {
                    out.append(field.getName()).append('=').append(value).append(", ");
                }
            } catch (ReflectiveOperationException e) {
                out.append(field.getName()).append("=<").append(e).append(">, ");
            }
        }
        try {
            Object stuck = field(state, "stuckTracker");
            Method reason = stuck.getClass().getDeclaredMethod("reason");
            reason.setAccessible(true);
            out.append("stuckReason=").append(reason.invoke(stuck)).append(", ");
            Object shown = field(state, "displayed");
            if (shown != null) {
                Object extend = field(state, "extend");
                Method refusal = null;
                for (Method m : extend.getClass().getDeclaredMethods()) {
                    if (m.getName().equals("extendRefusal")) {
                        refusal = m;
                    }
                }
                refusal.setAccessible(true);
                int renderRadius = mc.options.getEffectiveRenderDistance() * 16;
                out.append("extendRefusal=").append(refusal.invoke(extend, mc.player, shown, renderRadius)).append(", ");
                for (String name : new String[] {"mode", "result"}) {
                    Method m = shown.getClass().getDeclaredMethod(name);
                    m.setAccessible(true);
                    Object v = m.invoke(shown);
                    out.append("shown.").append(name).append('=');
                    out.append(v instanceof PathResult r ? r.steps().size() + " steps, complete=" + r.complete()
                            + ", termination=" + r.termination() : v).append(", ");
                }
            }
        } catch (ReflectiveOperationException e) {
            out.append("<").append(e).append(">");
        }
        out.append("screen=").append(mc.screen);
        return out.toString();
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    /**
     * {@code from}以降で今いる所に最も近い歩。同着は後ろの歩。
     *
     * <p>継ぎ足した経路は同じ地点を2度通ることがある（掘り下がって探索の上限で止まり、次の継ぎ足しが登り返す）。
     * 先頭から最寄りを取ると、2度目の地点に着くたびに1度目の地点と見なしてその次（掘り下がる歩）へ戻り、
     * 2歩の間を往復して止まった（実機のネザー: 3分半）。
     */
    private static int nearestStep(List<PathStep> steps, Vec3 at, int from) {
        int nearest = from;
        double best = Double.MAX_VALUE;
        for (int i = from; i < steps.size(); i++) {
            double d = center(steps.get(i).pos()).distanceToSqr(at);
            if (d <= best) {
                best = d;
                nearest = i;
            }
        }
        return nearest;
    }

    private static Vec3 center(BlockPos pos) {
        return new Vec3(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
    }

    private void finish(Minecraft mc, String reason) {
        finished = true;
        if (pending != null && pending.teleportedOnClient) {
            recordStepOutcome(mc, pending, !pending.serverVerifyDone);
            pending = null;
        }
        XaeroNav.LOGGER.info(String.format(Locale.ROOT,
                "XaeroNav autopilot: finished (%s) after %.1fs at %s | summary %s",
                reason, ticks / 20.0, mc.player.blockPosition().toShortString(), formatTotals()));
        mc.stop();
    }

    private static final class PendingStep {
        final PathStep step;
        final int stepNumber;
        final int routeIndex;
        final int routeSize;
        final boolean expectsGround;
        final double targetX;
        final double targetZ;
        final int dispatchedTick;

        volatile boolean serverTeleportDone;
        volatile double expectedY;
        volatile String serverBelowAtTp;
        volatile boolean serverBelowEmptyAtTp;

        boolean teleportedOnClient;
        int postTicksAfterTeleport;
        int clientAirTicks;
        boolean verifyRequested;

        volatile boolean serverVerifyDone;
        volatile Vec3 serverPos;
        volatile boolean serverOnGround;
        volatile String serverBelowBlock;
        volatile boolean serverBelowEmpty;
        volatile String serverDiag;

        PendingStep(PathStep step, int stepNumber, int routeIndex, int routeSize,
                    boolean expectsGround, double targetX, double targetZ, int dispatchedTick) {
            this.step = step;
            this.stepNumber = stepNumber;
            this.routeIndex = routeIndex;
            this.routeSize = routeSize;
            this.expectsGround = expectsGround;
            this.targetX = targetX;
            this.targetZ = targetZ;
            this.dispatchedTick = dispatchedTick;
        }
    }
}
