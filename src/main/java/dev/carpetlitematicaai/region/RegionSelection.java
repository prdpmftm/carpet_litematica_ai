package dev.carpetlitematicaai.region;

import dev.carpetlitematicaai.litematic.LitematicSchematic;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/**
 * 服务器当前的框选范围。服务器级全局选区，供 /fakeplayerprint pos1、pos2 使用。
 * 选区可以按世界坐标限定；{@link #setOrigin} 用于子区域模式下指定投影原点。
 */
public final class RegionSelection {
    public enum Mode { ALIGN, SUBSET }

    private ResourceKey<Level> dimension;
    private BlockPos pos1;
    private BlockPos pos2;
    private BlockPos origin;
    private Mode mode = Mode.ALIGN;

    public ResourceKey<Level> dimension() { return dimension; }
    public BlockPos pos1() { return pos1; }
    public BlockPos pos2() { return pos2; }
    public BlockPos origin() { return origin; }
    public Mode mode() { return mode; }

    public boolean complete() {
        return dimension != null && pos1 != null && pos2 != null;
    }

    public void setPoint(ResourceKey<Level> dim, boolean first, BlockPos pos) {
        if (dimension != null && !dimension.equals(dim)) {
            pos1 = null;
            pos2 = null;
            origin = null;
        }
        dimension = dim;
        if (first) pos1 = pos.immutable();
        else pos2 = pos.immutable();
    }

    public void setMode(Mode mode) {
        this.mode = mode;
    }

    public void setOrigin(ResourceKey<Level> dim, BlockPos pos) {
        if (dimension != null && !dimension.equals(dim)) {
            pos1 = null;
            pos2 = null;
        }
        dimension = dim;
        origin = pos.immutable();
    }

    public void clear() {
        dimension = null;
        pos1 = null;
        pos2 = null;
        origin = null;
        mode = Mode.ALIGN;
    }

    public BlockPos min() {
        if (!complete()) return null;
        return new BlockPos(
                Math.min(pos1.getX(), pos2.getX()),
                Math.min(pos1.getY(), pos2.getY()),
                Math.min(pos1.getZ(), pos2.getZ()));
    }

    public BlockPos max() {
        if (!complete()) return null;
        return new BlockPos(
                Math.max(pos1.getX(), pos2.getX()),
                Math.max(pos1.getY(), pos2.getY()),
                Math.max(pos1.getZ(), pos2.getZ()));
    }

    public int sizeX() {
        BlockPos min = min();
        BlockPos max = max();
        return min == null ? 0 : max.getX() - min.getX() + 1;
    }

    public int sizeY() {
        BlockPos min = min();
        BlockPos max = max();
        return min == null ? 0 : max.getY() - min.getY() + 1;
    }

    public int sizeZ() {
        BlockPos min = min();
        BlockPos max = max();
        return min == null ? 0 : max.getZ() - min.getZ() + 1;
    }

    public long volume() {
        return (long) sizeX() * sizeY() * sizeZ();
    }

    public boolean contains(BlockPos pos) {
        BlockPos min = min();
        BlockPos max = max();
        return min != null
                && pos.getX() >= min.getX() && pos.getX() <= max.getX()
                && pos.getY() >= min.getY() && pos.getY() <= max.getY()
                && pos.getZ() >= min.getZ() && pos.getZ() <= max.getZ();
    }

    public boolean matchesDimension(Level level) {
        return dimension != null && dimension.equals(level.dimension());
    }

    /** 把选区换算成投影局部坐标，并裁剪到投影包围盒内；没有交集时返回 null。 */
    public RegionClip clipFor(LitematicSchematic schematic, BlockPos anchor) {
        if (!complete()) return null;
        BlockPos min = min();
        BlockPos max = max();
        int minX = Math.max(0, min.getX() - anchor.getX());
        int minY = Math.max(0, min.getY() - anchor.getY());
        int minZ = Math.max(0, min.getZ() - anchor.getZ());
        int maxX = Math.min(schematic.sizeX() - 1, max.getX() - anchor.getX());
        int maxY = Math.min(schematic.sizeY() - 1, max.getY() - anchor.getY());
        int maxZ = Math.min(schematic.sizeZ() - 1, max.getZ() - anchor.getZ());
        if (minX > maxX || minY > maxY || minZ > maxZ) return null;
        return new RegionClip(new BlockPos(minX, minY, minZ), new BlockPos(maxX, maxY, maxZ));
    }
}
