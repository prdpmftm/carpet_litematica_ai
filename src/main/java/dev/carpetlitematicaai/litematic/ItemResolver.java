package dev.carpetlitematicaai.litematic;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import java.util.HashMap;
import java.util.Map;

/**
 * 把“目标方块状态”映射为生存模式下真实的消耗品。
 *
 * <p>原版有些方块没有对应的方块物品（红石线、墙火把、作物、流动水等），
 * 直接按 BlockItem 映射会失败。这里列出 1.21.11 中常见生电元件的对应关系，
 * 避免打印器因为拿不到“墙上的红石火把”这种不存在的物品而停摆。</p>
 */
public final class ItemResolver {
    /** 特殊标记：该方块在投影中存在，但打印器不支持还原。 */
    public static final String UNSET = "__carpet_litematica_ai_unsupported__";

    private static final Map<String, String> BLOCK_TO_ITEM = new HashMap<>();

    static {
        // 墙上的元件：物品形态去掉了墙/悬挂前缀
        BLOCK_TO_ITEM.put("minecraft:redstone_wire", "minecraft:redstone");
        BLOCK_TO_ITEM.put("minecraft:tripwire", "minecraft:string");
        BLOCK_TO_ITEM.put("minecraft:wall_torch", "minecraft:torch");
        BLOCK_TO_ITEM.put("minecraft:redstone_wall_torch", "minecraft:redstone_torch");
        BLOCK_TO_ITEM.put("minecraft:soul_wall_torch", "minecraft:soul_torch");
        BLOCK_TO_ITEM.put("minecraft:cocoa", "minecraft:cocoa_beans");
        BLOCK_TO_ITEM.put("minecraft:nether_wart", "minecraft:nether_wart");
        BLOCK_TO_ITEM.put("minecraft:sweet_berry_bush", "minecraft:sweet_berries");
        BLOCK_TO_ITEM.put("minecraft:carrots", "minecraft:carrot");
        BLOCK_TO_ITEM.put("minecraft:potatoes", "minecraft:potato");
        BLOCK_TO_ITEM.put("minecraft:beetroots", "minecraft:beetroot_seeds");
        BLOCK_TO_ITEM.put("minecraft:wheat", "minecraft:wheat_seeds");
        BLOCK_TO_ITEM.put("minecraft:torchflower_crop", "minecraft:torchflower_seeds");
        BLOCK_TO_ITEM.put("minecraft:pitcher_crop", "minecraft:pitcher_pod");
        BLOCK_TO_ITEM.put("minecraft:pumpkin_stem", "minecraft:pumpkin_seeds");
        BLOCK_TO_ITEM.put("minecraft:attached_pumpkin_stem", "minecraft:pumpkin_seeds");
        BLOCK_TO_ITEM.put("minecraft:melon_stem", "minecraft:melon_seeds");
        BLOCK_TO_ITEM.put("minecraft:attached_melon_stem", "minecraft:melon_seeds");
        BLOCK_TO_ITEM.put("minecraft:cave_vines", "minecraft:glow_berries");
        BLOCK_TO_ITEM.put("minecraft:cave_vines_plant", "minecraft:glow_berries");
        BLOCK_TO_ITEM.put("minecraft:kelp_plant", "minecraft:kelp");
        BLOCK_TO_ITEM.put("minecraft:weeping_vines_plant", "minecraft:weeping_vines");
        BLOCK_TO_ITEM.put("minecraft:twisting_vines_plant", "minecraft:twisting_vines");
        BLOCK_TO_ITEM.put("minecraft:big_dripleaf_stem", "minecraft:big_dripleaf");
        BLOCK_TO_ITEM.put("minecraft:bamboo_sapling", "minecraft:bamboo");

        // 没有物品的“状态方块”：打印器无法用一桶水/一把火重建这些瞬间状态
        BLOCK_TO_ITEM.put("minecraft:piston_head", UNSET);
        BLOCK_TO_ITEM.put("minecraft:moving_piston", UNSET);
        BLOCK_TO_ITEM.put("minecraft:bubble_column", UNSET);
        BLOCK_TO_ITEM.put("minecraft:fire", UNSET);
        BLOCK_TO_ITEM.put("minecraft:soul_fire", UNSET);
        BLOCK_TO_ITEM.put("minecraft:nether_portal", UNSET);
        BLOCK_TO_ITEM.put("minecraft:end_portal", UNSET);
        BLOCK_TO_ITEM.put("minecraft:end_gateway", UNSET);
        BLOCK_TO_ITEM.put("minecraft:tall_seagrass", UNSET);
    }

    private ItemResolver() {}

    /**
     * @return 主消耗品；没有可映射物品时返回 null。液体用对应的桶。
     */
    public static Item resolvePrimary(BlockState state) {
        FluidState fluid = state.getFluidState();
        if (!fluid.isEmpty() && FluidTargets.isLiquidBlock(state)) {
            if (!fluid.isSource()) return null; // 流动流体由源流体自动扩散，不单独消耗
            Item bucket = fluid.getType().getBucket();
            return bucket == Items.AIR ? null : bucket;
        }

        String id = blockId(state.getBlock());

        // 装有液体的炼药锅：需要炼药锅 + 对应的桶，放置后归还空桶
        switch (id) {
            case "minecraft:water_cauldron" -> { return Items.CAULDRON; }
            case "minecraft:lava_cauldron" -> { return Items.CAULDRON; }
            case "minecraft:powder_snow_cauldron" -> { return Items.CAULDRON; }
            default -> { }
        }

        Item direct = state.getBlock().asItem();
        if (direct != Items.AIR) return direct;

        String mapped = BLOCK_TO_ITEM.get(id);
        if (UNSET.equals(mapped)) return null;
        if (mapped != null) return item(mapped);

        // 花盆植物：需要花盆（植物本身的物品由 extra 补充，若可求得）
        if (id.startsWith("minecraft:potted_")) {
            return Items.FLOWER_POT;
        }

        // 通用兜底：墙上的火把/告示牌/珊瑚扇/悬挂告示牌等去掉 wall_ 前缀再找物品
        if (id.startsWith("minecraft:")) {
            String path = id.substring("minecraft:".length());
            String noWall = path.replace("wall_", "");
            if (!noWall.equals(path)) {
                Item item = item("minecraft:" + noWall);
                if (item != null) return item;
            }
            if (path.endsWith("_wall_banner")) {
                Item item = item("minecraft:" + path.replace("_wall_banner", "_banner"));
                if (item != null) return item;
            }
        }

        return null;
    }

    /**
     * 附加消耗品（例如花盆里的植物、装水炼药锅需要的水桶）。没有则返回 null。
     */
    public static Item resolveExtra(BlockState state) {
        String id = blockId(state.getBlock());
        if (FluidTargets.isWaterloggedTarget(state)) {
            Item bucket = state.getFluidState().getType().getBucket();
            if (bucket != Items.AIR) return bucket;
        }
        if (state.getFluidState().isEmpty()) {
            switch (id) {
                case "minecraft:water_cauldron" -> { return Items.WATER_BUCKET; }
                case "minecraft:lava_cauldron" -> { return Items.LAVA_BUCKET; }
                case "minecraft:powder_snow_cauldron" -> { return Items.POWDER_SNOW_BUCKET; }
                default -> { }
            }
            if (id.startsWith("minecraft:potted_")) {
                String plant = id.substring("minecraft:potted_".length());
                if (plant.equals("azalea_bush")) plant = "azalea";
                if (plant.equals("flowering_azalea_bush")) plant = "flowering_azalea";
                return item("minecraft:" + plant);
            }
        }
        return null;
    }

    /** 该方块是否需要用桶在放置后归还空桶。 */
    public static boolean returnsEmptyBucket(BlockState state) {
        String id = blockId(state.getBlock());
        if (FluidTargets.isLiquidBlock(state)
                && !state.getFluidState().isEmpty() && state.getFluidState().isSource()) {
            return state.getFluidState().getType().getBucket() != Items.AIR;
        }
        if (FluidTargets.isWaterloggedTarget(state)) return true;
        return id.equals("minecraft:powder_snow")
                || id.equals("minecraft:water_cauldron") || id.equals("minecraft:lava_cauldron")
                || id.equals("minecraft:powder_snow_cauldron");
    }

    public static String unplaceableReason(BlockState state) {
        String id = blockId(state.getBlock());
        if (UNSET.equals(BLOCK_TO_ITEM.get(id))) return "该方块是瞬时/生成状态，生存物品无法直接还原";
        if (!FluidTargets.isLiquidBlock(state) && resolvePrimary(state) == null) return "找不到对应的生存物品";
        if (state.getFluidState().isEmpty() && state.getBlock() == Blocks.AIR) return "空气无需打印";
        return null;
    }

    public static String blockId(Block block) {
        Identifier key = BuiltInRegistries.BLOCK.getKey(block);
        return key == null ? "minecraft:air" : key.toString();
    }

    private static Item item(String id) {
        Identifier location = Identifier.tryParse(id);
        if (location == null) return null;
        Item item = BuiltInRegistries.ITEM.getValue(location);
        return item == Items.AIR ? null : item;
    }
}
