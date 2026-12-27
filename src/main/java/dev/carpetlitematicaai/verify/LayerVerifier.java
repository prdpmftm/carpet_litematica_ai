package dev.carpetlitematicaai.verify;

import dev.carpetlitematicaai.PrinterSettings;
import dev.carpetlitematicaai.litematic.BlockEntityDataSupport;
import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.FluidTargets;
import dev.carpetlitematicaai.litematic.ItemResolver;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import dev.carpetlitematicaai.litematic.RailSupport;
import dev.carpetlitematicaai.litematic.SignSupport;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.CeilingHangingSignBlock;
import net.minecraft.world.level.block.WallHangingSignBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.FluidState;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 逐层原理图校验：逐方块比较方块 ID 与全部 BlockState 属性。
 *
 * <p>对于墙/栅栏/楼梯/红石线这类会被邻居更新自动改写的属性，本层暂时不一致会被归为
 * SOFT（跨层依赖），允许进入下一层继续；最终验收仍会把它们当作错误并尝试修复。
 * 这正对应需求中的“仅剩跨层关联项时才放行 Y+1”。</p>
 */
public final class LayerVerifier {
    /** 可以由邻居、流体、红石更新自动推导，或暂态地受尚未建好的层影响的属性。 */
    public static final Set<String> SOFT_PROPERTIES = Set.of(
            "waterlogged", "powered", "lit", "open", "extended", "triggered", "in_wall",
            "shape", "north", "east", "south", "west", "up", "down", "low", "type",
            "signal_fire", "bottom", "distance", "power", "attached", "instrument", "level",
            // 作物生长、耕地湿润、树苗生长阶段、草方块积雪：由随机 tick/上方方块自动变化
            "moisture", "age", "stage", "snowy"
    );

    private LayerVerifier() {}

    public static List<Mismatch> verifyLayer(ServerLevel level, LitematicSchematic schematic, BlockPos anchor,
                                             int layer, Set<BlockPos> deferredFluids,
                                             Set<BlockPos> deferredRedstone) {
        return verifyLayer(level, schematic, anchor, layer, deferredFluids, deferredRedstone, target -> true);
    }

    /** 带目标过滤的逐层校验，用于子区域打印只检查选区内目标。 */
    public static List<Mismatch> verifyLayer(ServerLevel level, LitematicSchematic schematic, BlockPos anchor,
                                             int layer, Set<BlockPos> deferredFluids,
                                             Set<BlockPos> deferredRedstone,
                                             Predicate<BlockTarget> included) {
        List<Mismatch> result = new ArrayList<>();
        for (BlockTarget target : schematic.targetsInLayer(layer)) {
            BlockPos rel = target.relativePos();
            if (!included.test(target)) continue;
            if (deferredFluids.contains(rel) || deferredRedstone.contains(rel)) continue;
            Mismatch mismatch = check(level, schematic, anchor, target);
            if (mismatch != null) result.add(mismatch);
        }
        return result;
    }

    public static List<Mismatch> verifyAll(ServerLevel level, LitematicSchematic schematic, BlockPos anchor,
                                           Set<BlockPos> deferredFluids, Set<BlockPos> deferredRedstone) {
        return verifyAll(level, schematic, anchor, deferredFluids, deferredRedstone, target -> true);
    }

    /** 带目标过滤的全量校验。 */
    public static List<Mismatch> verifyAll(ServerLevel level, LitematicSchematic schematic, BlockPos anchor,
                                           Set<BlockPos> deferredFluids, Set<BlockPos> deferredRedstone,
                                           Predicate<BlockTarget> included) {
        List<Mismatch> result = new ArrayList<>();
        for (BlockTarget target : schematic.targets().values()) {
            BlockPos rel = target.relativePos();
            if (!included.test(target)) continue;
            if (deferredFluids.contains(rel) || deferredRedstone.contains(rel)) continue;
            Mismatch mismatch = check(level, schematic, anchor, target);
            if (mismatch != null) result.add(mismatch);
        }
        return result;
    }

    public static Mismatch check(ServerLevel level, LitematicSchematic schematic, BlockPos anchor, BlockTarget target) {
        if (target.skipVerification()) return null;
        BlockPos world = schematic.toWorld(anchor, target);
        BlockPos rel = target.relativePos();
        if (!level.isLoaded(world)) {
            return new Mismatch(rel, Mismatch.Kind.HARD, "区块未加载");
        }
        BlockState actual = level.getBlockState(world);
        BlockState expected = target.state();

        if (expected == null) {
            if (actual.getBlock() == net.minecraft.world.level.block.Blocks.AIR
                    || !ItemResolver.blockId(actual.getBlock()).equals(target.blockId())) {
                return new Mismatch(rel, Mismatch.Kind.HARD,
                        "需要 " + target.blockId() + "（整合包未注册），当前为 " + describe(actual));
            }
            return null;
        }

        if (target.fluidSource()) {
            if (FluidTargets.isFluidSourceSatisfied(expected, actual)) return null;
            return new Mismatch(rel, Mismatch.Kind.HARD,
                    "需要流体源 " + describe(expected) + "，当前为 " + describe(actual));
        }

        if (target.fluidFlow()) {
            FluidState actualFluid = actual.getFluidState();
            if (actualFluid.isEmpty()
                    || !FluidTargets.sameFluid(actualFluid, expected.getFluidState())) {
                return new Mismatch(rel, Mismatch.Kind.SOFT,
                        "等待源流体扩散：需要 " + target.blockId() + "，当前为 " + describe(actual));
            }
            // 流动流体的 level 会随更新变化，只要流体种类一致就认为可接受
            return null;
        }

        // 伸出活塞预处理：底座按正确朝向放置为未伸出状态；红石随后伸出或保持收回都不算错误。
        if (target.preprocessedPistonExtended() && actual.getBlock() == expected.getBlock()
                && matchesPistonBaseExceptExtended(expected, actual)) {
            return null;
        }

        if (actual == expected) {
            return signDataCheck(level, world, rel, target);
        }
        if (actual.getBlock() == expected.getBlock() && onlySoftPropertiesDiffer(expected, actual)) {
            return new Mismatch(rel, Mismatch.Kind.SOFT,
                    "仅剩跨层/动态属性差异：" + propertyDiff(expected, actual));
        }
        return new Mismatch(rel, Mismatch.Kind.HARD,
                "需要 " + describe(expected) + "，当前为 " + describe(actual));
    }

    private static Mismatch signDataCheck(ServerLevel level, BlockPos world, BlockPos rel, BlockTarget target) {
        if (!PrinterSettings.allowBlockEntityNbt() || target.state() == null
                || !SignSupport.isSign(target.state())) {
            return null;
        }
        String detail = BlockEntityDataSupport.signDataMismatch(level, world, target);
        if (detail == null) return null;
        return new Mismatch(rel, Mismatch.Kind.SOFT, "告示牌文本/样式差异：" + detail);
    }

    public static boolean onlySoftPropertiesDiffer(BlockState expected, BlockState actual) {
        if (expected.getBlock() != actual.getBlock()) return false;
        // 铁轨的 shape 不能被当作“跨层动态属性”放行：错误连接会直接改变轨道走向。
        Map<Property<?>, Comparable<?>> ev = expected.getValues();
        Map<Property<?>, Comparable<?>> av = actual.getValues();
        for (Map.Entry<Property<?>, Comparable<?>> entry : ev.entrySet()) {
            Comparable<?> other = av.get(entry.getKey());
            if (other == null || !entry.getValue().equals(other)) {
                if (!isSoftProperty(expected, entry.getKey().getName())) return false;
            }
        }
        // 相同方块的状态属性集合一致；这里额外检查实际状态里是否有 expected 没有的属性
        for (Property<?> prop : av.keySet()) {
            if (!ev.containsKey(prop) && !isSoftProperty(expected, prop.getName())) return false;
        }
        return true;
    }

    private static boolean isSoftProperty(BlockState state, String name) {
        if (RailSupport.isRail(state) && "shape".equals(name)) return false;
        // 半砖的 type（bottom/top/double）决定了位置和用量，不是动态软属性
        if ("type".equals(name) && state.getBlock() instanceof net.minecraft.world.level.block.SlabBlock) return false;
        // 藤蔓、多面贴附方块（发光地衣/幽匿脉络等）和巨型蘑菇的朝向面由放置本身决定，不是邻居动态属性
        if ((state.getBlock() instanceof net.minecraft.world.level.block.VineBlock
                || state.getBlock() instanceof net.minecraft.world.level.block.MultifaceBlock
                || state.getBlock() instanceof net.minecraft.world.level.block.HugeMushroomBlock)
                && ("north".equals(name) || "south".equals(name) || "east".equals(name)
                || "west".equals(name) || "up".equals(name) || "down".equals(name))) {
            return false;
        }
        // 投影明确要求含水的方块：干放状态不是“动态 SOFT”，必须执行水化步骤。
        if ("waterlogged".equals(name) && FluidTargets.isWaterloggedTarget(state)) return false;
        if ("attached".equals(name)
                && (state.getBlock() instanceof CeilingHangingSignBlock
                || state.getBlock() instanceof WallHangingSignBlock)) {
            return false;
        }
        return SOFT_PROPERTIES.contains(name);
    }

    private static String propertyDiff(BlockState expected, BlockState actual) {
        StringBuilder sb = new StringBuilder();
        for (Property<?> prop : expected.getProperties()) {
            Object e = expected.getValue(prop);
            Object a = actual.getValue(prop);
            if (!e.equals(a)) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(prop.getName()).append('=').append(a).append(" (期望 ").append(e).append(')');
            }
        }
        return sb.toString();
    }

    private static boolean matchesPistonBaseExceptExtended(BlockState expected, BlockState actual) {
        if (!expected.hasProperty(PistonBaseBlock.EXTENDED)) return false;
        Map<Property<?>, Comparable<?>> ev = expected.getValues();
        Map<Property<?>, Comparable<?>> av = actual.getValues();
        if (ev.size() != av.size()) return false;
        for (Map.Entry<Property<?>, Comparable<?>> entry : ev.entrySet()) {
            Property<?> prop = entry.getKey();
            if (prop == PistonBaseBlock.EXTENDED) continue;
            Comparable<?> other = av.get(prop);
            if (other == null || !entry.getValue().equals(other)) return false;
        }
        return av.containsKey(PistonBaseBlock.EXTENDED);
    }

    public static String describe(BlockState state) {
        StringBuilder sb = new StringBuilder(ItemResolver.blockId(state.getBlock()));
        Collection<Property<?>> props = state.getProperties();
        if (!props.isEmpty()) {
            sb.append('[');
            boolean first = true;
            for (Property<?> prop : props) {
                if (!first) sb.append(',');
                first = false;
                sb.append(prop.getName()).append('=').append(state.getValue(prop));
            }
            sb.append(']');
        }
        return sb.toString();
    }
}
