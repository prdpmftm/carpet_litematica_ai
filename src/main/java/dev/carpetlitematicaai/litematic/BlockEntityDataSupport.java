package dev.carpetlitematicaai.litematic;

import com.mojang.serialization.DataResult;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;

import java.util.ArrayList;
import java.util.Arrays;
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
        boolean sign = target.state() != null && target.state().getBlock() instanceof SignBlock;
        boolean signWaxed = sign && tag.getBooleanOr("is_waxed", false);
        if (sign) tag.remove("is_waxed");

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
            if (blockEntity instanceof SignBlockEntity signBlock) {
                // 先写正反面文本、颜色和发光状态，最后再锁定上蜡状态。
                signBlock.setWaxed(signWaxed);
            }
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
        normalizeLegacySign(tag, target, warnings);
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

    /**
     * 兼容 1.19/1.20 早期投影里的 Text1..Text4 / Color / GlowingText 告示牌字段，
     * 转换成 1.21+ SignBlockEntity 的 front_text / back_text / is_waxed 结构。
     */
    private static void normalizeLegacySign(CompoundTag tag, BlockTarget target, List<String> warnings) {
        if (target.state() == null || !(target.state().getBlock() instanceof SignBlock)) return;
        if (tag.contains("front_text")) return;
        if (!tag.contains("Text1") && !tag.contains("Text2")
                && !tag.contains("Text3") && !tag.contains("Text4")) {
            return;
        }
        CompoundTag front = new CompoundTag();
        ListTag messages = new ListTag();
        for (int line = 1; line <= 4; line++) {
            messages.add(StringTag.valueOf(tag.getString("Text" + line).orElse("")));
        }
        front.put("messages", messages);
        String color = legacyColor(tag);
        if (color != null) front.putString("color", color);
        front.putBoolean("has_glowing_text", tag.getBooleanOr("GlowingText", false));
        tag.put("front_text", front);
        if (!tag.contains("is_waxed") && tag.contains("IsWaxed")) {
            tag.putBoolean("is_waxed", tag.getBooleanOr("IsWaxed", false));
        }
        removeAny(tag, "Text1", "Text2", "Text3", "Text4",
                "FilteredText1", "FilteredText2", "FilteredText3", "FilteredText4",
                "Color", "GlowingText", "IsWaxed");
        warnings.add("旧版告示牌文本字段已转换到 1.21+ front_text/back_text 格式");
    }

    private static String legacyColor(CompoundTag tag) {
        String stringColor = tag.getString("Color").orElse(null);
        if (stringColor != null && !stringColor.isBlank()) return stringColor;
        int id = tag.getInt("Color").orElse(-1);
        if (id < 0 || id > 15) return null;
        try {
            DyeColor color = DyeColor.byId(id);
            return color == null ? null : color.getName();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** 仅检查告示牌的正反面文本、颜色、发光与上蜡状态；块状态由 LayerVerifier 单独检查。 */
    public static String signDataMismatch(ServerLevel level, BlockPos pos, BlockTarget target) {
        if (target.state() == null || !(target.state().getBlock() instanceof SignBlock)
                || target.blockEntityData() == null) {
            return null;
        }
        if (!(level.getBlockEntity(pos) instanceof SignBlockEntity sign)) {
            return "找不到告示牌方块实体";
        }
        CompoundTag tag = target.blockEntityData().copy();
        List<String> ignored = new ArrayList<>();
        normalizeLegacySign(tag, target, ignored);
        List<String> differences = new ArrayList<>();
        if (sign.isWaxed() != tag.getBooleanOr("is_waxed", false)) differences.add("is_waxed");
        compareSignSide("front_text", tag.getCompound("front_text").orElse(null),
                sign.getFrontText(), differences);
        compareSignSide("back_text", tag.getCompound("back_text").orElse(null),
                sign.getBackText(), differences);
        return differences.isEmpty() ? null : String.join(", ", differences);
    }

    private static void compareSignSide(String name, CompoundTag expectedTag, SignText actual,
                                        List<String> differences) {
        if (expectedTag == null) return;
        try {
            DataResult<SignText> parsed = SignText.DIRECT_CODEC.parse(NbtOps.INSTANCE, expectedTag);
            SignText expected = parsed.result().orElse(null);
            if (expected == null) return;
            if (!Arrays.equals(expected.getMessages(false), actual.getMessages(false))) {
                differences.add(name + " messages");
            }
            if (expected.getColor() != actual.getColor()) differences.add(name + " color");
            if (expected.hasGlowingText() != actual.hasGlowingText()) {
                differences.add(name + " glowing");
            }
        } catch (RuntimeException ignored) {
            // 序列化差异不应当被当成必须挖掉重放的方块状态错误。
        }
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
