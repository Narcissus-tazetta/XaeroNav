package net.prason.xaeronav.mixin;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

//? if forge && <1.17 {
/*import com.llamalad7.mixinextras.MixinExtrasBootstrap;
*///?}

/**
 * {@code xaeronav-xaero.mixins.json}のplugin。
 *
 * <p>Dioramaへの注入は{@code require = 0}なので、注入点が合わなくてもmixin自体は当たったことになる。
 * そのため目印（{@code XaeroHookMarker}）はmixinに実装させず、注入先に呼び出しが実際に入ったのを確かめてから
 * ここで付ける。付かなければ、ワールドに入ったときに欠けた機能として利用者へ知らせる。
 *
 * <p>Forge 1.16.5はMixinExtrasを同梱せず、jar-in-jarも無いので、配布jarへ移し替えて同梱したMixinExtrasもここで起動する。
 * mixinの@Local・@WrapOperationが解決されるのは起動した後なので、mixin configの読み込み時（onLoad）でなければ間に合わない。
 */
public final class XaeroNavMixinPlugin implements IMixinConfigPlugin {

    /** 呼び出しが入ったのを確かめるmixinと、その注入の全ハンドラ名。 */
    private static final Map<String, List<String>> VERIFIED_HANDLERS = new HashMap<>();

    static {
        String diorama = "net.prason.xaeronav.mixin.xaero.diorama.";
        VERIFIED_HANDLERS.put(diorama + "DioramaMapScreenMenuMixin",
                Arrays.asList("xaeronav$addSpotItems", "xaeronav$addWaypointItems"));
        VERIFIED_HANDLERS.put(diorama + "DioramaWaypointOverlayMixin", Collections.singletonList("xaeronav$drawRoute"));
        VERIFIED_HANDLERS.put(diorama + "DioramaMinimapHudMixin", Collections.singletonList("xaeronav$drawRoute"));
    }

    /** 目印のクラスはゲーム側の読み込みに任せるので、参照せず名前で指す。 */
    private static final String MARKER = "net/prason/xaeronav/xaero/XaeroHookMarker";

    @Override
    public void onLoad(String mixinPackage) {
        //? if forge && <1.17 {
        /*MixinExtrasBootstrap.init();
        *///?}
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        List<String> handlers = VERIFIED_HANDLERS.get(mixinClassName);
        if (handlers == null) {
            return;
        }
        for (String handler : handlers) {
            if (!calls(targetClass, handler)) {
                return;
            }
        }
        targetClass.interfaces.add(MARKER);
    }

    /** 注入先のメソッドのどこかがハンドラを呼んでいるか。Mixinは名前の前後に接頭辞・接尾辞を足すので部分一致で見る。 */
    private static boolean calls(ClassNode target, String handler) {
        for (MethodNode method : target.methods) {
            if (method.name.contains("xaeronav$")) {
                continue;
            }
            for (AbstractInsnNode instruction : method.instructions.toArray()) {
                if (instruction instanceof MethodInsnNode && ((MethodInsnNode) instruction).name.contains(handler)) {
                    return true;
                }
            }
        }
        return false;
    }
}
