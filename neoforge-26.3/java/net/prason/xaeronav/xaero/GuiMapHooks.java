package net.prason.xaeronav.xaero;

import java.util.ArrayList;
import java.util.Set;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import org.joml.Matrix4f;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.prason.xaeronav.client.MapPathOverlay;
import net.prason.xaeronav.client.PathfindingState;
import net.prason.xaeronav.client.TextCompat;
import net.prason.xaeronav.client.XaeroNavKeys;
import net.prason.xaeronav.mixin.xaero.RightClickOptionAccessor;
import net.prason.xaeronav.util.GameCompat;
import xaero.lib.client.graphics.XaeroBufferProvider;
import xaero.map.graphics.CustomRenderTypes;
import xaero.map.graphics.MapRenderHelper;
import xaero.map.gui.GuiMap;
import xaero.map.gui.dropdown.rightclick.RightClickOption;

/**
 * {@code GuiMap}はmixinを当てるとFMLがクラス全体をフレーム再計算で書き直し、ASMの演算上限を超える。
 * そのため呼び出しはclass processorがバイトコードへ直接差し込み、本体はここに置く。
 */
public final class GuiMapHooks {

    private static final float DOT_ALPHA = 0.9f;

    private static final Set<String> FIRST_ACTION_KEYS = Set.of(
            "gui.xaero_right_click_map_create_waypoint",
            "gui.xaero_right_click_map_create_temporary_waypoint",
            "gui.xaero_right_click_map_teleport",
            "gui.xaero_wm_right_click_map_teleport_not_allowed",
            "gui.xaero_right_click_map_cant_teleport",
            "gui.xaero_right_click_map_cant_teleport_world",
            "gui.xaero_right_click_map_share_location",
            "gui.xaero_right_click_map_waypoints_menu",
            "gui.xaero_right_click_box_map_export",
            "gui.xaero_right_click_box_map_settings");

    private GuiMapHooks() {
    }

    public static void drawPath(XaeroBufferProvider renderTypeBuffers, PoseStack matrixStack,
                                int flooredCameraX, int flooredCameraZ, GuiMap map) {
        XaeroHookProbe.record(XaeroHookProbe.Point.WORLD_MAP_RENDER);
        if (!XaeroMapCoords.isViewingPlayerDimension(map.getMapProcessor(), Minecraft.getInstance().level)) {
            return;
        }
        MapPathOverlay.Snapshot snapshot = MapPathOverlay.snapshot();
        if (snapshot.isEmpty()) {
            return;
        }
        VertexConsumer overlayBuffer = renderTypeBuffers.getBuffer(CustomRenderTypes.MAP_COLOR_OVERLAY);
        Matrix4f pose = matrixStack.last().pose();
        MapPathOverlay.draw(snapshot, (blockX1, blockZ1, blockX2, blockZ2, red, green, blue) ->
                MapRenderHelper.fillIntoExistingBuffer(pose, overlayBuffer,
                        blockX1 - flooredCameraX, blockZ1 - flooredCameraZ,
                        blockX2 - flooredCameraX, blockZ2 - flooredCameraZ,
                        red, green, blue, DOT_ALPHA),
                MapPathOverlay.pixelsPerBlock(pose));
    }

    public static ArrayList<RightClickOption> addRightClickOptions(ArrayList<RightClickOption> original, GuiMap map,
                                                                   int rightClickX, int rightClickY, int rightClickZ,
                                                                   ResourceKey<Level> rightClickDim) {
        XaeroHookProbe.record(XaeroHookProbe.Point.WORLD_MAP_MENU);
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return original;
        }
        if (!XaeroMapCoords.isSameDimensionAsPlayer(rightClickDim, mc.level)) {
            return original;
        }

        int goalY = XaeroMapCoords.resolveGoalY(rightClickY, mc.player);
        int insertIndex = firstActionIndex(original);
        original.add(insertIndex, new RightClickOption("gui.xaeronav_goto_here", insertIndex, map) {
            @Override
            public void onAction(Screen screen) {
                PathfindingState.INSTANCE.setGoal(new BlockPos(rightClickX, goalY, rightClickZ));
            }
        });
        BlockPos clicked = new BlockPos(rightClickX, goalY, rightClickZ);
        boolean guiding = PathfindingState.INSTANCE.goal() != null;
        int addStopIndex = insertIndex + 1;
        if (guiding) {
            original.add(addStopIndex, new RightClickOption("gui.xaeronav_add_stop", addStopIndex, map) {
                @Override
                public boolean isActive() {
                    return PathfindingState.INSTANCE.goal() != null;
                }

                @Override
                public void onAction(Screen screen) {
                    PathfindingState.INSTANCE.addStop(clicked);
                }
            });
            int appendIndex = insertIndex + 2;
            original.add(appendIndex, new RightClickOption("gui.xaeronav_append_stop", appendIndex, map) {
                @Override
                public boolean isActive() {
                    return PathfindingState.INSTANCE.goal() != null;
                }

                @Override
                public void onAction(Screen screen) {
                    PathfindingState.INSTANCE.appendStop(clicked);
                }
            });
        }
        int clearIndex = insertIndex + (guiding ? 3 : 1);
        original.add(clearIndex, new RightClickOption("gui.xaeronav_clear_route", clearIndex, map) {
            @Override
            public boolean isActive() {
                return PathfindingState.INSTANCE.goal() != null;
            }

            @Override
            public void onAction(Screen screen) {
                PathfindingState.INSTANCE.clear();
            }
        });
        return original;
    }

    private static int firstActionIndex(ArrayList<RightClickOption> options) {
        for (int i = 0; i < options.size(); i++) {
            if (FIRST_ACTION_KEYS.contains(((RightClickOptionAccessor) options.get(i)).xaeronav$translationKey())) {
                return i;
            }
        }
        return options.size();
    }

    /** trueを返すとGuiMap#keyPressedはそのキーを消費してtrueを返す。 */
    public static boolean onKeyPressed(KeyEvent event, boolean usingTextField,
                                       int mouseBlockPosX, int mouseBlockPosY, int mouseBlockPosZ,
                                       ResourceKey<Level> mouseBlockDim) {
        XaeroHookProbe.record(XaeroHookProbe.Point.WORLD_MAP_KEY);
        if (usingTextField || !XaeroNavKeys.GOTO_MAP_CURSOR.matches(event)) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return false;
        }
        if (!XaeroMapCoords.isSameDimensionAsPlayer(mouseBlockDim, mc.level)) {
            return false;
        }

        int goalY = XaeroMapCoords.resolveGoalY(mouseBlockPosY, mc.player);
        BlockPos goal = new BlockPos(mouseBlockPosX, goalY, mouseBlockPosZ);
        BlockPos resolved = PathfindingState.INSTANCE.setGoal(goal);
        if (resolved != null) {
            GameCompat.tell(mc.player, TextCompat.translatable("commands.xaeronav.goal_walk",
                    resolved.toShortString()), true);
        }
        return true;
    }
}
