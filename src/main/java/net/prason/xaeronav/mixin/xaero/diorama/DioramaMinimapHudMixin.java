package net.prason.xaeronav.mixin.xaero.diorama;

//? if diorama {
import com.llamalad7.mixinextras.sugar.Local;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.diorama.MinimapHud;
import dev.diorama.render.MapViewport;
import net.minecraft.client.gui.GuiGraphics;
import net.prason.xaeronav.diorama.DioramaRouteCanvas;

/**
 * Dioramaのミニマップへ経路を描く。プレイヤーの印を描く直前に差し込む（ピンを描く呼び出しは
 * ウェイポイント表示を切ると通らないので、目印にできない）。
 *
 * <p>{@code draw}の引数はDioramaの版で変わる（0.10.0）ので、並びごと受け取らず{@code @Local}で型を指して取る。
 * 注入できなくても起動は止めない（{@code require = 0}）。当たったかは
 * {@link net.prason.xaeronav.mixin.XaeroNavMixinPlugin}が見る。
 */
@Mixin(MinimapHud.class)
public abstract class DioramaMinimapHudMixin {

    @Inject(method = "draw",
            at = @At(value = "INVOKE", target = "Ldev/diorama/render/Markers;player", remap = false),
            remap = false, require = 0)
    private void xaeronav$drawRoute(CallbackInfoReturnable<int[]> cir, @Local(argsOnly = true) GuiGraphics graphics,
                                    @Local(ordinal = 0) MapViewport.View view) {
        // 回転するミニマップのある版では、この地点にViewが2つある（画面上のものと、地面を描く範囲）。先頭が前者
        DioramaRouteCanvas.drawOnMinimap(graphics, view);
    }
}
//?}
