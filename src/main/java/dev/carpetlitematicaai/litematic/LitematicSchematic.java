package dev.carpetlitematicaai.litematic;

import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 解析后的投影。所有坐标均归一化到“包围盒最小角为 (0,0,0)”。
 */
public final class LitematicSchematic {
    private final String name;
    private final String author;
    private final String description;
    private final String fileName;
    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;
    private final Map<BlockPos, BlockTarget> targets;
    private final List<List<BlockTarget>> layers;
    private final List<String> warnings;
    private final int regionCount;
    private final int tileEntityCount;
    private final int entityCount;
    private final int sourceFluidCount;
    private final int flowFluidCount;
    private final int unplaceableCount;
    private final int unresolvedCount;
    private final int blockEntityDataCount;
    private final int pairedMainCount;
    private final int preprocessedPistonCount;
    private final int skippedTargetCount;
    private final net.minecraft.world.level.block.Rotation rotation;
    private final net.minecraft.world.level.block.Mirror mirror;

    public LitematicSchematic(String name, String author, String description, String fileName,
                              int sizeX, int sizeY, int sizeZ,
                              Map<BlockPos, BlockTarget> targets, List<String> warnings,
                              int regionCount, int tileEntityCount, int entityCount) {
        this(name, author, description, fileName, sizeX, sizeY, sizeZ, targets, warnings,
                regionCount, tileEntityCount, entityCount,
                net.minecraft.world.level.block.Rotation.NONE,
                net.minecraft.world.level.block.Mirror.NONE);
    }

    public LitematicSchematic(String name, String author, String description, String fileName,
                              int sizeX, int sizeY, int sizeZ,
                              Map<BlockPos, BlockTarget> targets, List<String> warnings,
                              int regionCount, int tileEntityCount, int entityCount,
                              net.minecraft.world.level.block.Rotation rotation,
                              net.minecraft.world.level.block.Mirror mirror) {
        this.name = name;
        this.author = author;
        this.description = description;
        this.fileName = fileName;
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.targets = Collections.unmodifiableMap(new LinkedHashMap<>(targets));
        this.layers = new ArrayList<>(sizeY);
        for (int y = 0; y < sizeY; y++) {
            this.layers.add(new ArrayList<>());
        }
        int sources = 0, flows = 0, unplaceable = 0, unresolved = 0;
        int blockEntities = 0, paired = 0, pistons = 0, skipped = 0;
        for (BlockTarget target : this.targets.values()) {
            this.layers.get(target.y()).add(target);
            if (target.fluidSource()) sources++;
            if (target.fluidFlow()) flows++;
            if (target.unresolved()) unresolved++;
            else if (!target.skipPlacement() && target.unplaceableReason() != null) unplaceable++;
            if (target.hasBlockEntityData()) blockEntities++;
            if (target.role().isPairedMain()) paired++;
            if (target.role() == PlacementRole.PISTON_EXTENDED_BASE) pistons++;
            if (target.skipPlacement()) skipped++;
        }
        this.sourceFluidCount = sources;
        this.flowFluidCount = flows;
        this.unplaceableCount = unplaceable;
        this.unresolvedCount = unresolved;
        this.blockEntityDataCount = blockEntities;
        this.pairedMainCount = paired;
        this.preprocessedPistonCount = pistons;
        this.skippedTargetCount = skipped;
        this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
        this.regionCount = regionCount;
        this.tileEntityCount = tileEntityCount;
        this.entityCount = entityCount;
        this.rotation = rotation == null ? net.minecraft.world.level.block.Rotation.NONE : rotation;
        this.mirror = mirror == null ? net.minecraft.world.level.block.Mirror.NONE : mirror;
    }

    public String name() { return name; }
    public String author() { return author; }
    public String description() { return description; }
    public String fileName() { return fileName; }
    public int sizeX() { return sizeX; }
    public int sizeY() { return sizeY; }
    public int sizeZ() { return sizeZ; }
    public Map<BlockPos, BlockTarget> targets() { return targets; }
    public List<String> warnings() { return warnings; }
    public int regionCount() { return regionCount; }
    public int tileEntityCount() { return tileEntityCount; }
    public int entityCount() { return entityCount; }
    public int sourceFluidCount() { return sourceFluidCount; }
    public int flowFluidCount() { return flowFluidCount; }
    public int unplaceableCount() { return unplaceableCount; }
    public int unresolvedCount() { return unresolvedCount; }
    public int blockEntityDataCount() { return blockEntityDataCount; }
    public int pairedMainCount() { return pairedMainCount; }
    public int preprocessedPistonCount() { return preprocessedPistonCount; }
    public int skippedTargetCount() { return skippedTargetCount; }
    public net.minecraft.world.level.block.Rotation rotation() { return rotation; }
    public net.minecraft.world.level.block.Mirror mirror() { return mirror; }
    public int totalBlocks() { return targets.size(); }

    public List<BlockTarget> targetsInLayer(int layer) {
        if (layer < 0 || layer >= layers.size()) return List.of();
        return Collections.unmodifiableList(layers.get(layer));
    }

    public BlockTarget targetAt(int x, int y, int z) {
        return targets.get(new BlockPos(x, y, z));
    }

    public BlockPos toWorld(BlockPos anchor, BlockTarget target) {
        return anchor.offset(target.x(), target.y(), target.z());
    }

    public BlockPos toWorld(BlockPos anchor, int x, int y, int z) {
        return anchor.offset(x, y, z);
    }

    /** 检查某个世界坐标是否在投影包围盒内，并返回其局部坐标；不在包围盒或 y 越界时返回 null。 */
    public BlockPos toRelative(BlockPos anchor, BlockPos world) {
        int x = world.getX() - anchor.getX();
        int y = world.getY() - anchor.getY();
        int z = world.getZ() - anchor.getZ();
        if (x < 0 || x >= sizeX || y < 0 || y >= sizeY || z < 0 || z >= sizeZ) return null;
        return new BlockPos(x, y, z);
    }

    public int columns() { return sizeX * sizeZ; }

    /**
     * 按 Litematica 的先镜像（Mirror）后旋转（Rotation）顺序变换全部目标坐标与方块状态，
     * 并重新归一化到最小角 (0, 0, 0)，以便与 Litematica 世界放置包围盒精确重合。
     */
    public LitematicSchematic transformed(net.minecraft.world.level.block.Rotation rotation,
                                          net.minecraft.world.level.block.Mirror mirror) {
        if ((rotation == null || rotation == net.minecraft.world.level.block.Rotation.NONE)
                && (mirror == null || mirror == net.minecraft.world.level.block.Mirror.NONE)) {
            return this;
        }
        net.minecraft.world.level.block.Rotation rot = rotation == null
                ? net.minecraft.world.level.block.Rotation.NONE : rotation;
        net.minecraft.world.level.block.Mirror mir = mirror == null
                ? net.minecraft.world.level.block.Mirror.NONE : mirror;

        int maxX = Math.max(0, sizeX - 1);
        int maxZ = Math.max(0, sizeZ - 1);
        int[][] corners = {{0, 0}, {maxX, 0}, {0, maxZ}, {maxX, maxZ}};
        int minTX = Integer.MAX_VALUE, maxTX = Integer.MIN_VALUE;
        int minTZ = Integer.MAX_VALUE, maxTZ = Integer.MIN_VALUE;
        for (int[] c : corners) {
            BlockPos p = transformCoord(c[0], 0, c[1], mir, rot);
            minTX = Math.min(minTX, p.getX());
            maxTX = Math.max(maxTX, p.getX());
            minTZ = Math.min(minTZ, p.getZ());
            maxTZ = Math.max(maxTZ, p.getZ());
        }
        int newSizeX = maxTX - minTX + 1;
        int newSizeZ = maxTZ - minTZ + 1;

        Map<BlockPos, BlockTarget> newTargets = new LinkedHashMap<>(targets.size());
        for (BlockTarget t : targets.values()) {
            BlockPos tp = transformCoord(t.x(), t.y(), t.z(), mir, rot);
            int nx = tp.getX() - minTX;
            int ny = tp.getY();
            int nz = tp.getZ() - minTZ;
            net.minecraft.world.level.block.state.BlockState newState = t.state() == null
                    ? null : t.state().mirror(mir).rotate(rot);
            BlockPos key = new BlockPos(nx, ny, nz);
            newTargets.put(key, new BlockTarget(nx, ny, nz, newState, t.blockId(),
                    t.primaryItem(), t.extraItem(), t.fluidSource(), t.fluidFlow(),
                    t.unplaceableReason(), t.blockEntityData(), t.role()));
        }
        return new LitematicSchematic(name, author, description, fileName,
                newSizeX, sizeY, newSizeZ, newTargets, warnings,
                regionCount, tileEntityCount, entityCount, rot, mir);
    }

    private static BlockPos transformCoord(int x, int y, int z,
                                           net.minecraft.world.level.block.Mirror mirror,
                                           net.minecraft.world.level.block.Rotation rotation) {
        int mx = x;
        int mz = z;
        switch (mirror) {
            case LEFT_RIGHT -> mz = -mz;
            case FRONT_BACK -> mx = -mx;
            case NONE -> {}
        }
        return switch (rotation) {
            case CLOCKWISE_90 -> new BlockPos(-mz, y, mx);
            case CLOCKWISE_180 -> new BlockPos(-mx, y, -mz);
            case COUNTERCLOCKWISE_90 -> new BlockPos(mz, y, -mx);
            case NONE -> new BlockPos(mx, y, mz);
        };
    }
}
