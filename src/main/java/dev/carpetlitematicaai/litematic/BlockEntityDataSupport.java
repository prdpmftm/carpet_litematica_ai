package dev.carpetlitematicaai.litematic;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;

import java.util.ArrayList;
import java.util.List;

/**
 * 把投影中的方块实体数据写入已放置的 BlockEntity。
 *
 * <p>1.21+ 使用 {@code ValueInput}/components 加载，避免再直接操作已移除的旧版裸 NBT API；
 * 坐标与 id 字段始终剥离。非 OP 假人写入命令方块指令或刷怪笼实体配置时，会跳过对应高危字段。</p>
 */
public final class BlockEntityDataSupport {
    private BlockEntityDataSupport() {}

    public record ApplyResult(boolean applied, boolean skippedByRule, List<String> warnings, String error) {
        public static ApplyResult applied(List<String> warnings) {
            return new ApplyResult(true, false, warnings, null);
        }

        public static ApplyResult skippedRule() {
            return new ApplyResult(false, true, List.of(), null);
        }

        public static ApplyResult noData() {
            return new ApplyResult(false, false, List.of(), null);
        }

        public static ApplyResult failed(String error) {
            return new ApplyResult(false, false, List.of(), error);
        }
    }

    public record SanitizeResult(CompoundTag tag, List<String> warnings) {}

    public static ApplyResult apply(ServerLevel level, BlockPos world, BlockTarget target,
                                    ServerPlayer player, boolean allowed) {
        CompoundTag raw = target.blockEntityData();
        if (raw == null || raw.isEmpty()) return ApplyResult.noData();
        if (!allowed) return ApplyResult.skippedRule();

        SanitizeResult sanitized = sanitize(raw, target, player);
        CompoundTag tag = sanitized.tag();
        if (tag.isEmpty()) {
            return ApplyResult.applied(sanitized.warnings());
        }

        BlockState state = level.getBlockState(world);
        BlockEntity blockEntity = level.getBlockEntity(world);
        if (blockEntity == null) {
            // 极少数情况下 setBlock 不会立即创建方块实体；用清洗后的标签补建一次。
            CompoundTag createTag = tag.copy();
            String id = raw.getString("id").orElse(null);
            if (id != null) createTag.putString("id", id);
            blockEntity = BlockEntity.loadStatic(world, state, createTag, level.registryAccess());
            if (blockEntity != null) level.setBlockEntity(blockEntity);
        }
        if (blockEntity == null) {
            return ApplyResult.failed("找不到对应的方块实体，无法写入投影数据");
        }

        try {
            blockEntity.loadWithComponents(TagValueInput.create(
                    ProblemReporter.DISCARDING, level.registryAccess(), tag));
            blockEntity.setChanged();
            level.sendBlockUpdated(world, state, state, Block.UPDATE_ALL);
            return ApplyResult.applied(sanitized.warnings());
        } catch (RuntimeException e) {
            return ApplyResult.failed("写入方块实体数据失败：" + e.getMessage());
        }
    }

    public static SanitizeResult sanitize(CompoundTag source, BlockTarget target, ServerPlayer player) {
        CompoundTag tag = source.copy();
        // 坐标和 id 由世界中的实际放置位置决定，投影里的值不能带进世界。
        tag.remove("x");
        tag.remove("y");
        tag.remove("z");
        tag.remove("id");

        List<String> warnings = new ArrayList<>();
        boolean privileged = player != null
                && player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
        boolean stripped = false;
        if (!privileged && target.blockId().endsWith("command_block")) {
            stripped |= removeAny(tag, "Command", "LastOutput", "LastExecution", "UpdateLastExecution");
            if (stripped) warnings.add("命令方块指令字段已跳过（假人缺少管理员权限）");
        } else if (!privileged && target.blockId().equals("minecraft:spawner")) {
            stripped |= removeAny(tag, "SpawnData", "SpawnPotentials", "SpawnCount", "Entity",
                    "Delay", "MinSpawnDelay", "MaxSpawnDelay", "SpawnRange",
                    "RequiredPlayerRange", "MaxNearbyEntities");
            if (stripped) warnings.add("刷怪笼实体配置已跳过（假人缺少管理员权限）");
        }
        return new SanitizeResult(tag, warnings);
    }

    private static boolean removeAny(CompoundTag tag, String... keys) {
        boolean removed = false;
        for (String key : keys) {
            if (tag.contains(key)) {
                tag.remove(key);
                removed = true;
            }
        }
        return removed;
    }
}
