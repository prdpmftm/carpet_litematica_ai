package dev.carpetlitematicaai.litematic;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 读取 Litematica .litematic(版本 6/7, Minecraft 1.21.11) 的纯服务端解析器。
 *
 * <p>不依赖 Litematica 客户端类，因此服务端/假人线程可以安全使用。
 * 主要约定（与 Litematica 源码一致）：</p>
 * <ul>
 *     <li>{@code Position} 是区域原点，{@code Size} 是“从原点指向另一端”的尺寸，允许为负。
 *     区域最小角 = min(Position, Position + sign(Size)*(|Size|-1))，容器尺寸 = |Size|。</li>
 *     <li>线性索引 = x + z * sizeX + y * sizeX * sizeZ。</li>
 *     <li>{@code BlockStates} 是 Litematica 自己的交叉位打包 long 数组，
 *     每项位宽 = max(2, ceil(log2(palette 大小)))，且条目允许跨越 long 边界。</li>
 * </ul>
 */
public final class LitematicParser {
    private static final long MAX_VOLUME = 16_000_000L;

    private LitematicParser() {}

    public static LitematicSchematic load(Path file) throws IOException {
        Path fileName = file.getFileName();
        return load(file, fileName == null ? "schematic" : fileName.toString());
    }

    public static LitematicSchematic load(Path file, String displayFileName) throws IOException {
        CompoundTag root = NbtIo.readCompressed(file, NbtAccounter.create(128L * 1024L * 1024L));
        return parse(root, displayFileName);
    }

    public static LitematicSchematic parse(CompoundTag root, String displayFileName) throws IOException {
        CompoundTag regions = root.getCompound("Regions")
                .orElseThrow(() -> new IOException("不是有效的 .litematic：缺少 Regions"));
        if (regions.size() == 0) throw new IOException("投影中没有区域（Regions 为空）");

        CompoundTag metadata = root.getCompound("Metadata").orElse(new CompoundTag());
        String name = metadata.getString("Name").filter(s -> !s.isBlank()).orElse(stripExtension(displayFileName));
        String author = metadata.getString("Author").orElse("");
        String description = metadata.getString("Description").orElse("");

        List<String> warnings = new ArrayList<>();
        Map<BlockPos, BlockTarget> rawTargets = new LinkedHashMap<>();
        int[] globalMin = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE};
        int[] globalMax = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        int regionCount = 0;
        int tileEntityCount = 0;
        int entityCount = 0;
        int unattachedTileEntities = 0;

        for (String regionName : regions.keySet()) {
            CompoundTag region = regions.getCompound(regionName).orElse(null);
            if (region == null) continue;
            regionCount++;
            int[] pos = readVector(region.getCompound("Position").orElse(null), "Position", regionName);
            int[] size = readVector(region.getCompound("Size").orElse(null), "Size", regionName);
            long volumeLong = (long) Math.abs(size[0]) * Math.abs(size[1]) * Math.abs(size[2]);
            if (volumeLong > MAX_VOLUME) {
                throw new IOException("区域 '" + regionName + "' 体积 " + volumeLong + " 超过上限 " + MAX_VOLUME);
            }
            int width = Math.abs(size[0]);
            int height = Math.abs(size[1]);
            int length = Math.abs(size[2]);
            if (width == 0 || height == 0 || length == 0) continue;

            int[] end = {
                    pos[0] + (size[0] >= 0 ? size[0] - 1 : size[0] + 1),
                    pos[1] + (size[1] >= 0 ? size[1] - 1 : size[1] + 1),
                    pos[2] + (size[2] >= 0 ? size[2] - 1 : size[2] + 1)
            };
            int[] min = {Math.min(pos[0], end[0]), Math.min(pos[1], end[1]), Math.min(pos[2], end[2])};
            int[] max = {Math.max(pos[0], end[0]), Math.max(pos[1], end[1]), Math.max(pos[2], end[2])};
            for (int axis = 0; axis < 3; axis++) {
                globalMin[axis] = Math.min(globalMin[axis], min[axis]);
                globalMax[axis] = Math.max(globalMax[axis], max[axis]);
            }

            entityCount += region.getList("Entities").map(ListTag::size).orElse(0);

            // 1.21.11 的 Litematica 文件通常用 TileEntities；部分版本/转换工具写 BlockEntities。
            Map<BlockPos, CompoundTag> regionBlockEntities = new LinkedHashMap<>();
            for (String listName : List.of("TileEntities", "BlockEntities")) {
                ListTag blockEntityList = region.getList(listName).orElse(null);
                if (blockEntityList == null) continue;
                tileEntityCount += blockEntityList.size();
                for (int i = 0; i < blockEntityList.size(); i++) {
                    CompoundTag blockEntity = blockEntityList.getCompound(i).orElse(null);
                    if (blockEntity == null) continue;
                    int[] local = readBlockEntityPos(blockEntity);
                    if (local == null) {
                        warnings.add("区域 " + regionName + " 的 " + listName + " 第 " + (i + 1)
                                + " 项缺少有效坐标，已跳过");
                        continue;
                    }
                    BlockPos rawPos = new BlockPos(min[0] + local[0], min[1] + local[1], min[2] + local[2]);
                    regionBlockEntities.put(rawPos, blockEntity);
                }
            }

            ListTag paletteTag = region.getList("BlockStatePalette").orElse(null);
            long[] packed = region.getLongArray("BlockStates").orElse(null);
            if (paletteTag == null || paletteTag.size() == 0) {
                warnings.add("区域 " + regionName + " 没有 BlockStatePalette，已跳过");
                continue;
            }
            if (packed == null) {
                warnings.add("区域 " + regionName + " 没有 BlockStates，已跳过");
                continue;
            }

            int paletteSize = paletteTag.size();
            int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
            long volume = (long) width * height * length;
            long neededLongs = (volume * bits + 63L) / 64L;
            if (packed.length < neededLongs) {
                warnings.add("区域 " + regionName + " 的 BlockStates 长度不足（" + packed.length + " < " + neededLongs + "），已跳过");
                continue;
            }

            Palette palette = parsePalette(paletteTag, regionName, warnings);
            int outOfRangeIndices = 0;
            for (int y = 0; y < height; y++) {
                for (int z = 0; z < length; z++) {
                    for (int x = 0; x < width; x++) {
                        long index = (long) x + (long) z * width + (long) y * width * length;
                        int paletteIndex = getPacked(packed, index, bits);
                        if (paletteIndex < 0 || paletteIndex >= palette.states.length) {
                            outOfRangeIndices++;
                            continue;
                        }
                        BlockState state = palette.states[paletteIndex];
                        if (state == null) {
                            String id = palette.ids[paletteIndex];
                            if (id == null || id.equals("minecraft:air")) continue;
                            BlockPos raw = new BlockPos(min[0] + x, min[1] + y, min[2] + z);
                            rawTargets.put(raw, new BlockTarget(0, 0, 0, null, id, null, null,
                                    false, false, "整合包缺少该方块，无法还原", null, PlacementRole.NORMAL));
                            continue;
                        }
                        if (state.isAir()) continue;
                        BlockPos raw = new BlockPos(min[0] + x, min[1] + y, min[2] + z);
                        BlockTarget previous = rawTargets.get(raw);
                        if (previous != null) {
                            warnings.add("多个区域在 " + raw.toShortString() + " 重叠，采用后写入的区域");
                        }
                        rawTargets.put(raw, createTarget(state, regionBlockEntities.get(raw)));
                    }
                }
            }
            if (outOfRangeIndices > 0) {
                warnings.add("区域 " + regionName + " 有 " + outOfRangeIndices
                        + " 个调色板索引越界（与 Litematica 一致按空气处理）");
            }
            for (BlockPos blockEntityPos : regionBlockEntities.keySet()) {
                if (!rawTargets.containsKey(blockEntityPos)) unattachedTileEntities++;
            }
        }

        if (rawTargets.isEmpty()) throw new IOException("投影不包含任何可打印的非空气方块");
        int sizeX = globalMax[0] - globalMin[0] + 1;
        int sizeY = globalMax[1] - globalMin[1] + 1;
        int sizeZ = globalMax[2] - globalMin[2] + 1;

        Map<BlockPos, BlockTarget> normalized = new LinkedHashMap<>();
        for (Map.Entry<BlockPos, BlockTarget> entry : rawTargets.entrySet()) {
            BlockPos raw = entry.getKey();
            BlockTarget t = entry.getValue();
            int nx = raw.getX() - globalMin[0];
            int ny = raw.getY() - globalMin[1];
            int nz = raw.getZ() - globalMin[2];
            normalized.put(new BlockPos(nx, ny, nz), new BlockTarget(nx, ny, nz, t.state(), t.blockId(),
                    t.primaryItem(), t.extraItem(), t.fluidSource(), t.fluidFlow(), t.unplaceableReason(),
                    t.blockEntityData(), t.role()));
        }

        normalized = SchematicPreprocessor.preprocess(normalized, warnings);
        if (unattachedTileEntities > 0) {
            warnings.add("有 " + unattachedTileEntities + " 个方块实体数据没有对应的可打印方块，已忽略");
        }

        if (warnings.size() > 64) {
            List<String> trimmed = new ArrayList<>(warnings.subList(0, 64));
            trimmed.add("……另外还有 " + (warnings.size() - 64) + " 条加载警告已省略");
            warnings = trimmed;
        }
        return new LitematicSchematic(name, author, description, displayFileName,
                sizeX, sizeY, sizeZ, normalized, warnings, regionCount, tileEntityCount, entityCount);
    }

    private static BlockTarget createTarget(BlockState state, CompoundTag blockEntityData) {
        String id = ItemResolver.blockId(state.getBlock());
        boolean liquid = FluidTargets.isLiquidBlock(state);
        boolean source = liquid && !state.getFluidState().isEmpty() && state.getFluidState().isSource();
        boolean flow = liquid && !state.getFluidState().isEmpty() && !state.getFluidState().isSource();
        Item primary = null;
        Item extra = null;
        String reason = null;
        if (flow) {
            reason = null; // 流动流体等待源流体扩散，不直接放置
        } else {
            primary = ItemResolver.resolvePrimary(state);
            extra = ItemResolver.resolveExtra(state);
            reason = ItemResolver.unplaceableReason(state);
        }
        return new BlockTarget(0, 0, 0, state, id, primary, extra, source, flow, reason,
                blockEntityData == null ? null : blockEntityData.copy(), PlacementRole.NORMAL);
    }

    /** 兼容 1.21+ 的 x/y/z 与旧版 pos 三元组两种方块实体坐标写法。 */
    private static int[] readBlockEntityPos(CompoundTag tag) {
        if (tag.contains("x") && tag.contains("y") && tag.contains("z")) {
            Optional<Integer> x = tag.getInt("x");
            Optional<Integer> y = tag.getInt("y");
            Optional<Integer> z = tag.getInt("z");
            if (x.isPresent() && y.isPresent() && z.isPresent()) {
                return new int[]{x.get(), y.get(), z.get()};
            }
        }
        ListTag posList = tag.getList("pos").orElse(null);
        if (posList != null && posList.size() >= 3) {
            Optional<Integer> x = posList.getInt(0);
            Optional<Integer> y = posList.getInt(1);
            Optional<Integer> z = posList.getInt(2);
            if (x.isPresent() && y.isPresent() && z.isPresent()) {
                return new int[]{x.get(), y.get(), z.get()};
            }
        }
        int[] posArray = tag.getIntArray("pos").orElse(null);
        if (posArray != null && posArray.length >= 3) {
            return new int[]{posArray[0], posArray[1], posArray[2]};
        }
        return null;
    }

    private static int[] readVector(CompoundTag tag, String what, String regionName) throws IOException {
        if (tag == null) throw new IOException("区域 '" + regionName + "' 缺少 " + what);
        int x = tag.getInt("x").orElseThrow(() -> new IOException("区域 " + regionName + " 的 " + what + " 缺少 x"));
        int y = tag.getInt("y").orElseThrow(() -> new IOException("区域 " + regionName + " 的 " + what + " 缺少 y"));
        int z = tag.getInt("z").orElseThrow(() -> new IOException("区域 " + regionName + " 的 " + what + " 缺少 z"));
        return new int[]{x, y, z};
    }

    private static Palette parsePalette(ListTag paletteTag, String regionName, List<String> warnings) {
        int n = paletteTag.size();
        BlockState[] states = new BlockState[n];
        String[] ids = new String[n];
        for (int i = 0; i < n; i++) {
            CompoundTag entry = paletteTag.getCompound(i).orElse(null);
            if (entry == null) {
                ids[i] = "minecraft:air";
                continue;
            }
            String name = entry.getString("Name").orElse("minecraft:air");
            ids[i] = name;
            if (name.equals("minecraft:air")) {
                states[i] = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
                continue;
            }
            Identifier location = Identifier.tryParse(name);
            if (location == null || !BuiltInRegistries.BLOCK.containsKey(location)) {
                warnings.add("区域 " + regionName + " 的调色板引用了未知方块 " + name);
                continue;
            }
            Block block = BuiltInRegistries.BLOCK.getOptional(location).orElse(null);
            if (block == null) continue;
            BlockState state = block.defaultBlockState();
            CompoundTag props = entry.getCompound("Properties").orElse(null);
            if (props != null) {
                for (Map.Entry<String, Tag> propEntry : props.entrySet()) {
                    Property<?> property = block.getStateDefinition().getProperty(propEntry.getKey());
                    if (property == null) {
                        warnings.add("方块 " + name + " 不存在属性 " + propEntry.getKey() + "，已忽略");
                        continue;
                    }
                    String value = props.getString(propEntry.getKey()).orElse(null);
                    Optional<?> parsed = property.getValue(value);
                    if (parsed.isEmpty()) {
                        warnings.add("方块 " + name + " 的属性 " + propEntry.getKey() + "=" + value + " 无效，已使用默认值");
                        continue;
                    }
                    state = applyProperty(state, property, parsed.get());
                }
            }
            states[i] = state;
        }
        return new Palette(states, ids);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T extends Comparable<T>> BlockState applyProperty(BlockState state, Property<T> property, Object value) {
        return state.setValue(property, (T) value);
    }

    /** 与 LitematicaBitArray#getAt 完全一致的交叉位打包读取。 */
    public static int getPacked(long[] longArray, long index, int bitsPerEntry) {
        long startOffset = index * bitsPerEntry;
        int startArrayIndex = (int) (startOffset >> 6);
        int endArrayIndex = (int) (((index + 1L) * bitsPerEntry - 1L) >> 6);
        int startBitOffset = (int) (startOffset & 63L);
        long mask = (1L << bitsPerEntry) - 1L;
        if (startArrayIndex == endArrayIndex) {
            return (int) ((longArray[startArrayIndex] >>> startBitOffset) & mask);
        }
        int endOffset = 64 - startBitOffset;
        return (int) (((longArray[startArrayIndex] >>> startBitOffset)
                | (longArray[endArrayIndex] << endOffset)) & mask);
    }

    private static String stripExtension(String fileName) {
        return fileName.endsWith(".litematic") ? fileName.substring(0, fileName.length() - ".litematic".length()) : fileName;
    }

    private record Palette(BlockState[] states, String[] ids) {}
}
