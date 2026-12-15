package net.prason.xaeronav.guimap;

import java.util.HashMap;
import java.util.Map;

import net.neoforged.neoforgespi.transformation.ClassProcessor;
import net.neoforged.neoforgespi.transformation.ProcessorName;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

// 26.3のASM 9.11はGuiMap全体のフレーム再計算で演算上限を超える。元のフレームを保ち、最大スタックだけ再計算する。
final class GuiMapProcessor implements ClassProcessor {
    private static final String TARGET = "xaero/map/gui/GuiMap";
    private static final String HOOKS = "net/prason/xaeronav/xaero/GuiMapHooks";
    private static final String MARKER = "net/prason/xaeronav/xaero/XaeroHookMarker";
    private static final String KEY = "net/minecraft/resources/ResourceKey";
    private static final String KEY_EVENT = "net/minecraft/client/input/KeyEvent";

    @Override
    public ProcessorName name() { return new ProcessorName("xaeronav", "guimap"); }

    @Override
    public boolean handlesClass(SelectionContext ctx) {
        return ctx.type().getInternalName().equals(TARGET);
    }

    @Override
    public ComputeFlags processClass(TransformationContext ctx) {
        ClassNode cn = ctx.node();
        // 注入点を全て確認してから書き換える。非対応の地図では目印を付けず、XaeroHooksの警告を出す。
        MethodNode render = method(cn, "extractRenderState", "(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIF)V");
        MethodNode menu = method(cn, "getRightClickOptions", "()Ljava/util/ArrayList;");
        MethodNode key = method(cn, "keyPressed", "(L" + KEY_EVENT + ";)Z");
        if (render == null || menu == null || key == null
                || method(cn, "isUsingTextField", "()Z") == null
                || method(cn, "getMapProcessor", "()Lxaero/map/MapProcessor;") == null
                || !hasCoordinates(cn, "rightClick", "rightClickDim")
                || !hasCoordinates(cn, "mouseBlockPos", "mouseBlockDim")
                || !canPatchKey(key) || !patchRender(render)) {
            System.getLogger("XaeroNav").log(System.Logger.Level.WARNING, "Unsupported Xaero GuiMap, skipping world map hooks");
            return ComputeFlags.NO_REWRITE;
        }
        patchMenu(menu);
        patchKey(key);
        cn.interfaces.add(MARKER);
        return ComputeFlags.COMPUTE_MAXS;
    }

    private static boolean hasCoordinates(ClassNode cn, String prefix, String dimension) {
        for (String axis : new String[] {"X", "Y", "Z"}) {
            if (cn.fields.stream().noneMatch(f -> f.name.equals(prefix + axis) && f.desc.equals("I"))) {
                return false;
            }
        }
        return cn.fields.stream().anyMatch(f -> f.name.equals(dimension) && f.desc.equals("L" + KEY + ";"));
    }

    private static MethodNode method(ClassNode cn, String name, String desc) {
        return cn.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)).findFirst().orElse(null);
    }

    private static boolean patchRender(MethodNode m) {
        MethodInsnNode target = null;
        for (AbstractInsnNode n : m.instructions) {
            if (n instanceof MethodInsnNode mi && mi.owner.equals("xaero/lib/client/graphics/XaeroBufferProvider")
                    && mi.name.equals("endBatch") && mi.desc.equals("()V")) {
                target = mi;
                break;
            }
        }
        if (target == null || m.localVariables == null) return false;
        int idx = m.instructions.indexOf(target);
        Map<String, Integer> slot = new HashMap<>();
        for (LocalVariableNode lv : m.localVariables) {
            if (m.instructions.indexOf(lv.start) <= idx && idx < m.instructions.indexOf(lv.end)) {
                String desc = lv.name.equals("matrixStack") ? "Lcom/mojang/blaze3d/vertex/PoseStack;" : "I";
                if (lv.desc.equals(desc)) slot.put(lv.name, lv.index);
            }
        }
        if (!slot.containsKey("matrixStack") || !slot.containsKey("flooredCameraX") || !slot.containsKey("flooredCameraZ")) {
            return false;
        }
        InsnList add = new InsnList();
        add.add(new InsnNode(Opcodes.DUP));
        add.add(new VarInsnNode(Opcodes.ALOAD, slot.get("matrixStack")));
        add.add(new VarInsnNode(Opcodes.ILOAD, slot.get("flooredCameraX")));
        add.add(new VarInsnNode(Opcodes.ILOAD, slot.get("flooredCameraZ")));
        add.add(new VarInsnNode(Opcodes.ALOAD, 0));
        add.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "drawPath",
                "(Lxaero/lib/client/graphics/XaeroBufferProvider;Lcom/mojang/blaze3d/vertex/PoseStack;IILxaero/map/gui/GuiMap;)V", false));
        m.instructions.insertBefore(target, add);
        return true;
    }

    private static void patchMenu(MethodNode m) {
        for (AbstractInsnNode n : m.instructions.toArray()) {
            if (n.getOpcode() != Opcodes.ARETURN) continue;
            InsnList add = new InsnList();
            add.add(new VarInsnNode(Opcodes.ALOAD, 0));
            for (String f : new String[] {"rightClickX", "rightClickY", "rightClickZ"}) {
                add.add(new VarInsnNode(Opcodes.ALOAD, 0));
                add.add(new FieldInsnNode(Opcodes.GETFIELD, TARGET, f, "I"));
            }
            add.add(new VarInsnNode(Opcodes.ALOAD, 0));
            add.add(new FieldInsnNode(Opcodes.GETFIELD, TARGET, "rightClickDim", "L" + KEY + ";"));
            add.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "addRightClickOptions",
                    "(Ljava/util/ArrayList;Lxaero/map/gui/GuiMap;IIIL" + KEY + ";)Ljava/util/ArrayList;", false));
            m.instructions.insertBefore(n, add);
        }
    }

    private static boolean canPatchKey(MethodNode m) {
        for (AbstractInsnNode n = m.instructions.getFirst(); n != null; n = n.getNext()) {
            if (n instanceof FrameNode) return false;
            if (n.getOpcode() >= 0) break;
        }
        return true;
    }

    private static void patchKey(MethodNode m) {
        LabelNode cont = new LabelNode();
        InsnList add = new InsnList();
        add.add(new VarInsnNode(Opcodes.ALOAD, 1));
        add.add(new VarInsnNode(Opcodes.ALOAD, 0));
        add.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, TARGET, "isUsingTextField", "()Z", false));
        for (String f : new String[] {"mouseBlockPosX", "mouseBlockPosY", "mouseBlockPosZ"}) {
            add.add(new VarInsnNode(Opcodes.ALOAD, 0));
            add.add(new FieldInsnNode(Opcodes.GETFIELD, TARGET, f, "I"));
        }
        add.add(new VarInsnNode(Opcodes.ALOAD, 0));
        add.add(new FieldInsnNode(Opcodes.GETFIELD, TARGET, "mouseBlockDim", "L" + KEY + ";"));
        add.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOKS, "onKeyPressed",
                "(L" + KEY_EVENT + ";ZIIIL" + KEY + ";)Z", false));
        add.add(new JumpInsnNode(Opcodes.IFEQ, cont));
        add.add(new InsnNode(Opcodes.ICONST_1));
        add.add(new InsnNode(Opcodes.IRETURN));
        add.add(cont);
        // 分岐先のフレームは自分で書く。メソッド先頭の状態（this・引数だけ）と同じなので、元のフレーム表の解釈も変わらない
        add.add(new FrameNode(Opcodes.F_NEW, 2, new Object[] {TARGET, KEY_EVENT}, 0, new Object[0]));
        m.instructions.insert(add);
    }
}
