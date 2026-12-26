package dev.carpetlitematicaai.print;

import carpet.fakes.ServerPlayerInterface;
import carpet.patches.EntityPlayerMPFake;
import dev.carpetlitematicaai.CarpetLitematicaAiMod;
import dev.carpetlitematicaai.analysis.FluidSimulator;
import dev.carpetlitematicaai.analysis.RedstoneAnalysis;
import dev.carpetlitematicaai.analysis.RedstoneAnalyzer;
import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.LitematicParser;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import dev.carpetlitematicaai.region.RegionClip;
import dev.carpetlitematicaai.region.RegionManager;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 服务器级任务管理器：保存当前加载的投影、每个假人的任务、暂存的补给坐标。
 * 所有方法都应在服务器主线程调用。
 */
public final class PrinterManager {
    private static final Map<String, PrinterJob> JOBS = new LinkedHashMap<>();
    private static MinecraftServer server;
    private static Path schematicsDir;
    private static LitematicSchematic loadedSchematic;
    private static RedstoneAnalysis loadedAnalysis;
    private static String loadedFileName = "";
    private static String previewNote = "";

    private PrinterManager() {}

    public static void startServer(MinecraftServer s) {
        server = s;
        JOBS.clear();
        SupplyPointManager.reset();
        loadedSchematic = null;
        loadedAnalysis = null;
        loadedFileName = "";
        previewNote = "";
        RegionManager.reset();
        schematicsDir = s.getServerDirectory().resolve("config").resolve(CarpetLitematicaAiMod.MOD_ID).resolve("schematics");
        try {
            Files.createDirectories(schematicsDir);
        } catch (IOException e) {
            CarpetLitematicaAiMod.LOGGER.error("无法创建投影目录 {}", schematicsDir, e);
        }
        CarpetLitematicaAiMod.LOGGER.info("投影目录：{}", schematicsDir);
    }

    public static void shutdown() {
        for (PrinterJob job : JOBS.values()) {
            try {
                job.shutdown();
            } catch (Exception e) {
                CarpetLitematicaAiMod.LOGGER.error("关闭打印任务时出错", e);
            }
        }
        JOBS.clear();
        RegionManager.reset();
    }

    public static void tick(MinecraftServer s) {
        if (JOBS.isEmpty()) return;
        List<PrinterJob> snapshot = new ArrayList<>(JOBS.values());
        for (PrinterJob job : snapshot) {
            try {
                job.tick(s);
            } catch (Exception e) {
                // 绝不让一个坏任务拖垮服务器 tick；直接把异常原因留在任务状态里
                CarpetLitematicaAiMod.LOGGER.error("打印任务 {} 发生异常，已停止", job.playerName(), e);
                job.fail("任务异常：" + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------
    // 投影加载
    // ------------------------------------------------------------------

    public record LoadReport(LitematicSchematic schematic, RedstoneAnalysis analysis,
                             int previewSources, int previewSafe, int previewUnsafe, String previewNote) {}

    public static Path schematicsDir() {
        return schematicsDir;
    }

    public static Path resolveSchematic(String fileName) throws IOException {
        if (schematicsDir == null) throw new IOException("服务器尚未启动");
        String name = fileName == null ? "" : fileName.trim();
        if (name.isEmpty()) throw new IOException("文件名不能为空");
        if (name.length() >= 2) {
            char first = name.charAt(0);
            char last = name.charAt(name.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                name = name.substring(1, name.length() - 1).trim();
            }
        }
        name = name.replace('\\', '/');
        if (name.isEmpty()) throw new IOException("文件名不能为空");
        if (name.startsWith("/") || name.contains(":")) {
            throw new IOException("文件名不能是绝对路径或包含盘符；请把投影放到 " + schematicsDir);
        }
        if (!name.toLowerCase(Locale.ROOT).endsWith(".litematic")) {
            name += ".litematic";
        }
        Path base = schematicsDir.toAbsolutePath().normalize();
        Path absoluteCandidate = base.resolve(name).normalize();
        if (!absoluteCandidate.startsWith(base)) {
            throw new IOException("不允许访问投影目录之外的路径");
        }
        return schematicsDir.resolve(name).normalize();
    }

    public static List<String> listSchematics() {
        if (schematicsDir == null || !Files.isDirectory(schematicsDir)) return List.of();
        try (Stream<Path> stream = Files.walk(schematicsDir, 3)) {
            return stream.filter(Files::isRegularFile)
                    .map(p -> schematicsDir.relativize(p).toString().replace('\\', '/'))
                    .filter(name -> name.endsWith(".litematic"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    public static LoadReport loadSchematic(MinecraftServer s, String fileName, ServerLevel previewLevel, BlockPos previewAnchor) throws IOException {
        if (schematicsDir == null) startServer(s);
        Path path = resolveSchematic(fileName);
        if (!Files.isRegularFile(path)) {
            String attempted = path.toString().replace('\\', '/');
            throw new IOException("找不到投影文件：'" + attempted + "'（已按规范化文件名查找；请把 .litematic 放到 "
                    + schematicsDir + "）");
        }
        LitematicSchematic schematic = LitematicParser.load(path);
        RedstoneAnalysis analysis = RedstoneAnalyzer.analyze(schematic);

        int sources = 0, safe = 0, unsafe = 0;
        if (previewLevel != null && previewAnchor != null) {
            for (BlockTarget target : schematic.targets().values()) {
                if (!target.fluidSource()) continue;
                if (++sources > 200) break;
                BlockPos world = schematic.toWorld(previewAnchor, target);
                if (!previewLevel.isLoaded(world)) {
                    unsafe++;
                    continue;
                }
                FluidSimulator.Result result = FluidSimulator.simulate(previewLevel, target.state(), world, schematic, previewAnchor);
                if (result.safe()) safe++;
                else unsafe++;
            }
        }
        String note;
        if (previewAnchor == null) {
            note = "流体模拟需要世界环境，将在 start 时按实际锚点执行";
        } else {
            note = "以指令执行者位置 " + previewAnchor.toShortString() + " 为临时锚点预演流体；start 时会按最终锚点重算";
        }

        loadedSchematic = schematic;
        loadedAnalysis = analysis;
        loadedFileName = path.getFileName().toString();
        previewNote = note;
        return new LoadReport(schematic, analysis, sources, safe, unsafe, note);
    }

    public static LitematicSchematic loadedSchematic() { return loadedSchematic; }
    public static RedstoneAnalysis loadedAnalysis() { return loadedAnalysis; }
    public static String loadedFileName() { return loadedFileName; }
    public static String previewNote() { return previewNote; }

    // ------------------------------------------------------------------
    // 任务管理
    // ------------------------------------------------------------------

    public static PrinterJob getJob(String playerName) {
        return JOBS.get(playerName);
    }

    public static Collection<PrinterJob> jobs() {
        return JOBS.values();
    }

    public static boolean hasActiveJob(String playerName) {
        PrinterJob job = JOBS.get(playerName);
        return job != null && (job.state() == PrinterJob.State.RUNNING || job.state() == PrinterJob.State.PAUSED);
    }

    public static PrinterJob startJob(String playerName, BlockPos anchor) throws IOException {
        return startJob(playerName, anchor, null);
    }

    public static PrinterJob startJob(String playerName, BlockPos anchor, RegionClip clip) throws IOException {
        if (server == null) throw new IOException("服务器尚未启动");
        if (loadedSchematic == null) throw new IOException("请先使用 /fakeplayerprint load <file> 加载投影");
        ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
        if (player == null) {
            throw new IOException("找不到玩家 " + playerName + "；请先用 Carpet 的 /player " + playerName + " spawn 生成假人");
        }
        if (!(player instanceof EntityPlayerMPFake fake)) {
            throw new IOException(playerName + " 不是 Carpet 假人（EntityPlayerMPFake）");
        }
        PrinterJob existing = JOBS.get(playerName);
        if (existing != null) {
            if (existing.state() == PrinterJob.State.RUNNING || existing.state() == PrinterJob.State.PAUSED) {
                throw new IOException("假人 " + playerName + " 已有进行中的打印任务，请先 pause/stop 或使用 status 查看");
            }
            JOBS.remove(playerName);
        }
        ServerLevel level = (ServerLevel) fake.level();
        if (anchor.getY() < level.getMinY() || anchor.getY() + loadedSchematic.sizeY() - 1 > level.getMaxY()) {
            throw new IOException("打印范围 Y=[" + anchor.getY() + ", " + (anchor.getY() + loadedSchematic.sizeY() - 1)
                    + "] 超出世界高度 [" + level.getMinY() + ", " + level.getMaxY() + "]");
        }
        if (anchor.getX() + loadedSchematic.sizeX() - 1 > 30_000_000 || anchor.getZ() + loadedSchematic.sizeZ() - 1 > 30_000_000) {
            throw new IOException("打印范围超出世界边界");
        }
        if (clip != null && clip.targets(loadedSchematic).isEmpty()) {
            throw new IOException("选区内没有可打印的投影目标方块");
        }

        PrinterJob job = new PrinterJob(playerName, loadedSchematic, loadedAnalysis, level, anchor, clip);
        // 清理该假人正在进行的其它 Carpet ActionPack 动作，避免两套控制器抢同一个 forward/jump 输入
        try {
            ((ServerPlayerInterface) fake).getActionPack().stopAll();
        } catch (Throwable ignored) {
            // Carpet 混入缺失时 fabric.mod.json 的依赖检查已经会阻止启动；这里只是防御
        }
        JOBS.put(playerName, job);
        return job;
    }

    public static boolean pauseJob(String playerName) {
        PrinterJob job = JOBS.get(playerName);
        return job != null && job.pause();
    }

    public static boolean resumeJob(String playerName) {
        PrinterJob job = JOBS.get(playerName);
        return job != null && job.resume();
    }

    public static boolean stopJob(String playerName) {
        PrinterJob job = JOBS.remove(playerName);
        if (job == null) return false;
        job.forceStop();
        return true;
    }

    public static boolean setSupply(String playerName, BlockPos pos) {
        SupplyPointManager.setLegacy(playerName, pos);
        PrinterJob job = JOBS.get(playerName);
        if (job != null) {
            job.onSupplyChanged();
            return true;
        }
        return false;
    }

    public static SupplyPointManager.SupplyPoint addSupply(String playerName, BlockPos pos, String label) {
        return SupplyPointManager.add(playerName, pos, label);
    }

    public static List<SupplyPointManager.SupplyPoint> supplyPoints(String playerName) {
        return SupplyPointManager.points(playerName);
    }

    public static boolean removeSupply(String playerName, String indexOrLabel) {
        return SupplyPointManager.remove(playerName, indexOrLabel);
    }

}
