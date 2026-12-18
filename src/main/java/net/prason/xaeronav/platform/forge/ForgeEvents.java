package net.prason.xaeronav.platform.forge;

// 1.21.6以降（Forge 56以降）はForgeMod・ForgeClientSetupが受け持つ
//? if forge && <1.21.6 {
/*import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.commands.CommandSourceStack;
//? if >=1.20 {
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
//?} else {
/^import net.minecraft.commands.arguments.coordinates.Coordinates;
^///?}
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
//? if <1.19 {
/^import net.minecraftforge.client.event.RenderGameOverlayEvent;
^///?}
//? if >=1.17 {
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
//? if <1.21.2 {
import net.minecraftforge.client.event.RenderLevelStageEvent;
//?}
//?} else {
/^import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraft.client.Minecraft;
^///?}
import net.minecraftforge.event.TickEvent;
//? if >=1.21 {
import net.minecraftforge.event.server.ServerStoppingEvent;
//?}
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.prason.xaeronav.client.ClientCompat;
import net.prason.xaeronav.client.NavCommandSink;
import net.prason.xaeronav.client.XaeroNavClient;
import net.prason.xaeronav.client.XaeroNavCommands;

/^* Forgeのゲームイベントを、ローダー非依存の処理へ繋ぐだけの層。 ^/
public final class ForgeEvents {

    // Forge 54 (1.21.4) and 55 (1.21.5) have no RenderLevelStageEvent while the frame-graph renderer
    // was in transition. ForgeLevelRendererMixin supplies the equivalent callback for those release lines.
    //? if <1.21.2 {
    @SubscribeEvent
    public void onRenderLevelStage(
            //? if >=1.17 {
            RenderLevelStageEvent event
            //?} else {
            /^RenderWorldLastEvent event
            ^///?}
    ) {
        //? if >=1.17 {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        //?}
        //? if >=1.20.5 {
        // Forge 1.20.6以降のRenderLevelStageEventはPoseStackではなくMatrix4fを持つ（Mojang側がGUI描画で
        // PoseStackの受け渡しをやめたため）。PathRendererはPoseStackのpush/pop APIに依存しているので、
        // 単体のPoseStackへ積み直して渡す（回転・並進が乗った行列を1回複製するだけ、毎フレームの負荷は軽い）。
        // event.getPoseStack()はforRemoval=trueで削除予定（Forge 1.21〜）。同じ値は
        // RenderSystem.getModelViewMatrix()からも読める（Mojangがレンダリングパイプラインの
        // 引数からPoseStackを外した際、Forge側は値をイベントへ残しつつ取得口だけ非推奨にした）
        PoseStack poseStack = new PoseStack();
        poseStack.last().pose().set(RenderSystem.getModelViewMatrix());
        //?} else {
        /^// 1.20.4以前のRenderLevelStageEventはPoseStackをそのまま持っている（1.20.5のMatrix4f化以前）
        //? if >=1.17 {
        PoseStack poseStack = event.getPoseStack();
        //?} else {
        /^¹PoseStack poseStack = event.getMatrixStack();
        ¹^///?}
        ^///?}
        XaeroNavClient.PATH_RENDERER.render(poseStack,
                //? if >=1.17 {
                event.getCamera()
                //?} else {
                /^ClientCompat.mainCamera(Minecraft.getInstance())
                ^///?}
        );
    }
    //?}

    // Forge 49.1.10（1.20.4）より前のTickEvent.ClientTickEventはPost/Preのネストクラスに分かれておらず、
    // phaseフィールド（START/END）で前後を区別する旧い形
    @SubscribeEvent
    public void onClientTick(
            //? if >=1.20.4 {
            TickEvent.ClientTickEvent.Post event
            //?} else {
            /^TickEvent.ClientTickEvent event
            ^///?}
    ) {
        //? if <1.20.4 {
        /^if (event.phase != TickEvent.Phase.END) {
            return;
        }
        ^///?}
        XaeroNavClient.TICK_HANDLER.onClientTick();
    }

    // ClientPlayerNetworkEvent.LoggingIn/LoggingOutはForge 41（1.19）から。それより前はLoggedInEvent/LoggedOutEvent
    @SubscribeEvent
    public void onLoggingIn(
            //? if >=1.19 {
            ClientPlayerNetworkEvent.LoggingIn event
            //?} else {
            /^ClientPlayerNetworkEvent.LoggedInEvent event
            ^///?}
    ) {
        XaeroNavClient.TICK_HANDLER.onLoggingIn(event.getPlayer());
    }

    @SubscribeEvent
    public void onLoggingOut(
            //? if >=1.19 {
            ClientPlayerNetworkEvent.LoggingOut event
            //?} else {
            /^ClientPlayerNetworkEvent.LoggedOutEvent event
            ^///?}
    ) {
        XaeroNavClient.TICK_HANDLER.onLoggingOut();
    }

    //? if >=1.21 {
    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        XaeroNavClient.TICK_HANDLER.onServerStopping(event.getServer());
    }
    //?}

    //? if >=1.17 {
    @SubscribeEvent
    public void onRegisterCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(XaeroNavCommands.<CommandSourceStack>tree(
                //? if >=1.20 {
                ctx -> sink(ctx.getSource()), BlockPosArgument::getBlockPos));
                //?} else {
                /^ctx -> sink(ctx.getSource()),
                // 1.20より前のBlockPosArgumentにはgetBlockPos(CommandContext, String)が無い（getLoadedBlockPosはサーバー用）
                (context, name) -> context.getArgument(name, Coordinates.class).getBlockPos(context.getSource())));
                ^///?}
    }
    //?}

    // Forgeのオーバーレイ登録イベント（RegisterGuiOverlaysEvent）は1.19から。1.18.2以前はここで描く
    //? if <1.19 {
    /^@SubscribeEvent
    public void onOverlay(RenderGameOverlayEvent.Post event) {
        if (event.getType() == RenderGameOverlayEvent.ElementType.ALL) {
            XaeroNavClient.HUD.render(event.getMatrixStack());
        }
    }
    ^///?}

    private static NavCommandSink sink(CommandSourceStack source) {
        return new NavCommandSink() {
            @Override
            public void success(net.minecraft.network.chat.Component message) {
                //? if >=1.20 {
                source.sendSuccess(() -> message, false);
                //?} else {
                /^source.sendSuccess(message, false);
                ^///?}
            }

            @Override
            public void failure(net.minecraft.network.chat.Component message) {
                source.sendFailure(message);
            }
        };
    }
}
*///?}
