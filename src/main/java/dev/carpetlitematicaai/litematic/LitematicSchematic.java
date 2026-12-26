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

    public LitematicSchematic(String name, String author, String description, String fileName,
                              int sizeX, int sizeY, int sizeZ,
                              Map<BlockPos, BlockTarget> targets, List<String> warnings,
                              int regionCount, int tileEntityCount, int entityCount) {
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
}
