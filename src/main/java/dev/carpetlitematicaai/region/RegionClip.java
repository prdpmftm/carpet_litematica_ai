package dev.carpetlitematicaai.region;

import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import net.minecraft.core.BlockPos;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 子区域裁剪范围，坐标是相对投影原点的局部坐标。
 */
public record RegionClip(BlockPos minLocal, BlockPos maxLocal) {
    public RegionClip {
        minLocal = minLocal.immutable();
        maxLocal = maxLocal.immutable();
        if (minLocal.getX() > maxLocal.getX()
                || minLocal.getY() > maxLocal.getY()
                || minLocal.getZ() > maxLocal.getZ()) {
            throw new IllegalArgumentException("裁剪范围无效");
        }
    }

    public boolean contains(BlockPos relativePos) {
        return relativePos.getX() >= minLocal.getX() && relativePos.getX() <= maxLocal.getX()
                && relativePos.getY() >= minLocal.getY() && relativePos.getY() <= maxLocal.getY()
                && relativePos.getZ() >= minLocal.getZ() && relativePos.getZ() <= maxLocal.getZ();
    }

    public Set<BlockPos> targets(LitematicSchematic schematic) {
        Set<BlockPos> result = new LinkedHashSet<>();
        for (BlockTarget target : schematic.targets().values()) {
            BlockPos rel = target.relativePos();
            if (contains(rel)) result.add(rel);
        }
        return result;
    }

    public int sizeX() { return maxLocal.getX() - minLocal.getX() + 1; }
    public int sizeY() { return maxLocal.getY() - minLocal.getY() + 1; }
    public int sizeZ() { return maxLocal.getZ() - minLocal.getZ() + 1; }

    public String describeLocal() {
        return "[" + minLocal.getX() + ".." + maxLocal.getX() + ", "
                + minLocal.getY() + ".." + maxLocal.getY() + ", "
                + minLocal.getZ() + ".." + maxLocal.getZ() + "]";
    }
}
