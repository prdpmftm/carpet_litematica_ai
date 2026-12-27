package dev.carpetlitematicaai.client;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 零编译依赖的 Litematica 客户端桥接器（纯反射读取运行时已放置的投影）：
 * 当玩家使用 Litematica 放置好投影并站进投影范围内时，自动读取该投影的
 * 文件路径、精确世界包围盒最小角、旋转与镜像，无需手动 pos1/pos2 或输入坐标。
 */
public final class LitematicaBridge {
    public record PlacementInfo(
            String placementName,
            String schematicRelativePath,
            BlockPos minPos,
            BlockPos maxPos,
            Rotation rotation,
            Mirror mirror,
            boolean selected,
            boolean exactInside
    ) {
        public long volume() {
            return (long) (maxPos.getX() - minPos.getX() + 1)
                    * (maxPos.getY() - minPos.getY() + 1)
                    * (maxPos.getZ() - minPos.getZ() + 1);
        }
    }

    private LitematicaBridge() {}

    /**
     * 查找包含 {@code playerPos}（或 2 格边缘容差内）的 Litematica 已启用投影放置。
     * 若未安装 Litematica 或玩家不在任何投影范围内，返回 null。
     */
    public static PlacementInfo findPlacementAt(Minecraft client, BlockPos playerPos) {
        if (client == null || playerPos == null) return null;
        List<PlacementInfo> all = readAllPlacements(client, playerPos);
        if (all.isEmpty()) return null;

        PlacementInfo bestExact = null;
        PlacementInfo bestNear = null;
        for (PlacementInfo info : all) {
            if (info.exactInside()) {
                if (isBetterMatch(info, bestExact)) bestExact = info;
            } else if (withinMargin(playerPos, info.minPos(), info.maxPos(), 2)) {
                if (isBetterMatch(info, bestNear)) bestNear = info;
            }
        }
        return bestExact != null ? bestExact : bestNear;
    }

    /** 列出当前客户端中所有处于启用状态的 Litematica 投影放置。 */
    public static List<PlacementInfo> readAllPlacements(Minecraft client, BlockPos refPos) {
        List<PlacementInfo> result = new ArrayList<>();
        try {
            Class<?> dataManagerCls = Class.forName("fi.dy.masa.litematica.data.DataManager");
            Method getMgr = dataManagerCls.getMethod("getSchematicPlacementManager");
            Object mgr = getMgr.invoke(null);
            if (mgr == null) return result;

            Method getAll = mgr.getClass().getMethod("getAllSchematicsPlacements");
            Object listObj = getAll.invoke(mgr);
            if (!(listObj instanceof Iterable<?> iterable)) return result;

            Object selectedPlacement = null;
            try {
                Method getSelected = mgr.getClass().getMethod("getSelectedSchematicPlacement");
                selectedPlacement = getSelected.invoke(mgr);
            } catch (Throwable ignored) {
            }

            Path gameDir = client != null && client.gameDirectory != null ? client.gameDirectory.toPath() : null;

            for (Object placement : iterable) {
                if (placement == null) continue;
                PlacementInfo info = extractPlacement(placement, placement == selectedPlacement, gameDir, refPos);
                if (info != null) result.add(info);
            }
        } catch (ClassNotFoundException ignored) {
            // 未安装 Litematica，安全返回空列表
        } catch (Throwable ignored) {
        }
        return result;
    }

    private static PlacementInfo extractPlacement(Object placement, boolean selected, Path gameDir, BlockPos refPos) {
        try {
            Class<?> cls = placement.getClass();
            Method isEnabled = cls.getMethod("isEnabled");
            Object enabledObj = isEnabled.invoke(placement);
            if (enabledObj instanceof Boolean b && !b) return null;

            String name = "";
            try {
                Object n = cls.getMethod("getName").invoke(placement);
                if (n != null) name = n.toString();
            } catch (Throwable ignored) {
            }

            Object fileObj = cls.getMethod("getSchematicFile").invoke(placement);
            Path schematicPath = toPath(fileObj);
            if (schematicPath == null) {
                try {
                    Object schem = cls.getMethod("getSchematic").invoke(placement);
                    if (schem != null) {
                        schematicPath = toPath(schem.getClass().getMethod("getFile").invoke(schem));
                    }
                } catch (Throwable ignored) {
                }
            }
            if (schematicPath == null) return null;
            String relPath = resolveRelativeSchematicPath(schematicPath, gameDir);
            if (relPath == null || relPath.isBlank()) return null;

            Rotation rotation = Rotation.NONE;
            Mirror mirror = Mirror.NONE;
            try {
                Object r = cls.getMethod("getRotation").invoke(placement);
                if (r instanceof Rotation rot) rotation = rot;
            } catch (Throwable ignored) {
            }
            try {
                Object m = cls.getMethod("getMirror").invoke(placement);
                if (m instanceof Mirror mir) mirror = mir;
            } catch (Throwable ignored) {
            }

            BlockPos[] bounds = extractBounds(placement);
            if (bounds == null) return null;
            BlockPos minPos = bounds[0];
            BlockPos maxPos = bounds[1];
            boolean exact = refPos != null && withinMargin(refPos, minPos, maxPos, 0);
            return new PlacementInfo(name, relPath, minPos, maxPos, rotation, mirror, selected, exact);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static BlockPos[] extractBounds(Object placement) {
        int[] acc = {
                Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE
        };
        boolean found = false;

        // Litematica 1.21.x 主接口：getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.ANY)
        try {
            for (Method m : placement.getClass().getMethods()) {
                if (!"getSubRegionBoxes".equals(m.getName()) || m.getParameterCount() != 1) continue;
                Class<?> paramType = m.getParameterTypes()[0];
                if (!paramType.isEnum()) continue;
                Object arg = pickRequiredEnabled(paramType);
                if (arg == null) continue;
                Object mapObj = m.invoke(placement, arg);
                if (accumulateBoxMap(mapObj, acc)) {
                    found = true;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }

        // 兼容旧版 Litematica 的无参 getAllSubRegionBoxes()
        if (!found) {
            try {
                Method getSubBoxes = placement.getClass().getMethod("getAllSubRegionBoxes");
                Object mapObj = getSubBoxes.invoke(placement);
                if (accumulateBoxMap(mapObj, acc)) found = true;
            } catch (Throwable ignored) {
            }
        }

        // 兜底：若用户开启了外包围盒渲染，可读取 getEclosingBox / getEnclosingBox
        if (!found) {
            for (String methodName : List.of("getEclosingBox", "getEnclosingBox")) {
                try {
                    Method m = placement.getClass().getMethod(methodName);
                    Object box = m.invoke(placement);
                    if (accumulateBox(box, acc)) {
                        found = true;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        if (!found) return null;
        return new BlockPos[]{new BlockPos(acc[0], acc[1], acc[2]), new BlockPos(acc[3], acc[4], acc[5])};
    }

    private static Object pickRequiredEnabled(Class<?> enumType) {
        Object[] constants = enumType.getEnumConstants();
        if (constants == null || constants.length == 0) return null;
        for (Object c : constants) {
            if ("ANY".equals(((Enum<?>) c).name())) return c;
        }
        for (Object c : constants) {
            if ("PLACEMENT_ENABLED".equals(((Enum<?>) c).name())) return c;
        }
        return constants[0];
    }

    private static boolean accumulateBoxMap(Object mapObj, int[] acc) {
        if (!(mapObj instanceof Map<?, ?> map) || map.isEmpty()) return false;
        boolean found = false;
        for (Object box : map.values()) {
            if (accumulateBox(box, acc)) found = true;
        }
        return found;
    }

    private static boolean accumulateBox(Object box, int[] acc) {
        BlockPos[] pair = readBoxCorners(box);
        if (pair == null) return false;
        for (BlockPos p : pair) {
            acc[0] = Math.min(acc[0], p.getX());
            acc[1] = Math.min(acc[1], p.getY());
            acc[2] = Math.min(acc[2], p.getZ());
            acc[3] = Math.max(acc[3], p.getX());
            acc[4] = Math.max(acc[4], p.getY());
            acc[5] = Math.max(acc[5], p.getZ());
        }
        return true;
    }

    private static BlockPos[] readBoxCorners(Object box) {
        if (box == null) return null;
        try {
            Object p1 = box.getClass().getMethod("getPos1").invoke(box);
            Object p2 = box.getClass().getMethod("getPos2").invoke(box);
            if (p1 instanceof BlockPos pos1 && p2 instanceof BlockPos pos2) {
                return new BlockPos[]{pos1, pos2};
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Path toPath(Object obj) {
        if (obj instanceof Path p) return p;
        if (obj instanceof File f) return f.toPath();
        return null;
    }

    private static String resolveRelativeSchematicPath(Path file, Path gameDir) {
        Path normalized = file.toAbsolutePath().normalize();
        if (gameDir != null) {
            List<Path> roots = List.of(
                    gameDir.resolve("schematics").toAbsolutePath().normalize(),
                    gameDir.resolve("config").resolve("carpet_litematica_ai").resolve("schematics").toAbsolutePath().normalize()
            );
            for (Path root : roots) {
                if (normalized.startsWith(root)) {
                    return root.relativize(normalized).toString().replace('\\', '/');
                }
            }
        }
        Path fileName = normalized.getFileName();
        return fileName == null ? null : fileName.toString();
    }

    private static boolean withinMargin(BlockPos pos, BlockPos min, BlockPos max, int margin) {
        return pos.getX() >= min.getX() - margin && pos.getX() <= max.getX() + margin
                && pos.getY() >= min.getY() - margin && pos.getY() <= max.getY() + margin
                && pos.getZ() >= min.getZ() - margin && pos.getZ() <= max.getZ() + margin;
    }

    private static boolean isBetterMatch(PlacementInfo candidate, PlacementInfo current) {
        if (current == null) return true;
        if (candidate.selected() != current.selected()) return candidate.selected();
        return candidate.volume() < current.volume();
    }
}
