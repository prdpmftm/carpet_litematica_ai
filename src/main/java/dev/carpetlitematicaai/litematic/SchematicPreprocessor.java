package dev.carpetlitematicaai.litematic;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 投影预处理：识别床、双格方块/门和伸出活塞，把成对任务绑定到主目标上。
 * 这里只修改目标角色，不改变原 BlockState，方便校验阶段识别“已预处理”的活塞底座。
 */
public final class SchematicPreprocessor {
    private SchematicPreprocessor() {}

    public static Map<BlockPos, BlockTarget> preprocess(Map<BlockPos, BlockTarget> raw, List<String> warnings) {
        Map<BlockPos, BlockTarget> targets = new LinkedHashMap<>(raw);
        List<BlockPos> positions = new ArrayList<>(targets.keySet());
        int missingBedCompanions = 0;
        int missingDoubleCompanions = 0;

        // 1) 活塞：伸出底座保存正确朝向但按未伸出状态放置；头与 moving_piston 跳过。
        for (BlockPos rel : positions) {
            BlockTarget target = targets.get(rel);
            if (target == null || target.state() == null) continue;
            BlockState state = target.state();
            Block block = state.getBlock();
            PlacementRole role = PlacementRole.NORMAL;
            if (block instanceof PistonBaseBlock && state.hasProperty(PistonBaseBlock.EXTENDED)
                    && state.getValue(PistonBaseBlock.EXTENDED)) {
                role = PlacementRole.PISTON_EXTENDED_BASE;
            } else if (block instanceof PistonHeadBlock) {
                role = PlacementRole.PISTON_HEAD_SKIPPED;
            } else if (block instanceof MovingPistonBlock) {
                role = PlacementRole.MOVING_PISTON_SKIPPED;
            }
            if (role != PlacementRole.NORMAL) targets.put(rel, target.withRole(role));
        }

        // 2) 床：只从 FOOT 触发一次放置，HEAD 由配对逻辑补全。
        for (BlockPos rel : positions) {
            BlockTarget target = targets.get(rel);
            if (target == null || target.state() == null) continue;
            BlockState state = target.state();
            if (!(state.getBlock() instanceof BedBlock) || !state.hasProperty(BedBlock.PART)) continue;
            if (state.getValue(BedBlock.PART) != BedPart.FOOT) continue;
            targets.put(rel, target.withRole(PlacementRole.BED_FOOT));
            BlockPos headPos = rel.relative(state.getValue(BedBlock.FACING));
            BlockTarget head = targets.get(headPos);
            if (head != null && head.state() != null && head.state().getBlock() instanceof BedBlock
                    && head.state().hasProperty(BedBlock.PART)
                    && head.state().getValue(BedBlock.PART) == BedPart.HEAD) {
                targets.put(headPos, head.withRole(PlacementRole.BED_HEAD));
            } else {
                missingBedCompanions++;
            }
        }

        // 3) 门/高花/高草等 DoubleBlockHalf：强制先放 LOWER，UPPER 由配对逻辑补全。
        for (BlockPos rel : positions) {
            BlockTarget target = targets.get(rel);
            if (target == null || target.state() == null) continue;
            BlockState state = target.state();
            if (doubleHalf(state) != DoubleBlockHalf.LOWER) continue;
            targets.put(rel, target.withRole(PlacementRole.DOUBLE_LOWER));
            BlockPos upperPos = rel.above();
            BlockTarget upper = targets.get(upperPos);
            if (upper != null && upper.state() != null
                    && doubleHalf(upper.state()) == DoubleBlockHalf.UPPER) {
                targets.put(upperPos, upper.withRole(PlacementRole.DOUBLE_UPPER));
            } else {
                missingDoubleCompanions++;
            }
        }
        if (missingBedCompanions + missingDoubleCompanions > 0) {
            warnings.add("有 " + (missingBedCompanions + missingDoubleCompanions)
                    + " 个床/双格主目标缺少对应的副半格，将在放置时自动补全");
        }
        return targets;
    }

    public static DoubleBlockHalf doubleHalf(BlockState state) {
        if (state.hasProperty(DoorBlock.HALF)) return state.getValue(DoorBlock.HALF);
        if (state.hasProperty(DoublePlantBlock.HALF)) return state.getValue(DoublePlantBlock.HALF);
        return null;
    }

    public static BlockState withDoubleHalf(BlockState state, DoubleBlockHalf half) {
        if (state.hasProperty(DoorBlock.HALF)) return state.setValue(DoorBlock.HALF, half);
        if (state.hasProperty(DoublePlantBlock.HALF)) return state.setValue(DoublePlantBlock.HALF, half);
        return state;
    }
}
