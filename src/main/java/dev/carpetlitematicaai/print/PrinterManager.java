package dev.carpetlitematicaai.print;

import carpet.fakes.ServerPlayerInterface;
import carpet.patches.EntityPlayerMPFake;
import dev.carpetlitematicaai.CarpetLitematicaAiMod;
import dev.carpetlitematicaai.PrinterSettings;
import dev.carpetlitematicaai.analysis.FluidSimulator;
import dev.carpetlitematicaai.analysis.RedstoneAnalysis;
import dev.carpetlitematicaai.analysis.RedstoneAnalyzer;
import dev.carpetlitematicaai.collab.CollabTaskContext;
import dev.carpetlitematicaai.debug.TempDebugLog;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * 服务器级任务管理器：保存当前加载的投影、每个假人的任务、暂存的补给坐标。
 * 所有方法都应在服务器主线程调用。
 */
public final class PrinterManager {
    private static final int MAX_SCHEMATIC_SCAN_DEPTH = 5;
    private static final Map<String, PrinterJob> JOBS = new LinkedHashMap<>();
    private static MinecraftServer server;
    private static Path litematicaSchematicsDir;
    private static Path schematicsDir;
    private static LitematicSchematic loadedSchematic;
    private static RedstoneAnalysis loadedAnalysis;
    private static String loadedFileName = "";
    private static String previewNote = "";
    private static long tickCounter;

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
        tickCounter = 0;
        litematicaSchematicsDir = s.getServerDirectory().resolve("schematics");
        schematicsDir = s.getServerDirectory().resolve("config").resolve(CarpetLitematicaAiMod.MOD_ID).resolve("schematics");
        try {
            Files.createDirectories(schematicsDir);
        } catch (IOException e) {
            CarpetLitematicaAiMod.LOGGER.error("无法创建投影目录 {}", schematicsDir, e);
        }
        TaskPersistence.init(s);
        TempDebugLog.init(s);
        CarpetLitematicaAiMod.LOGGER.info("投影目录（优先 Litematica 目录）：{} | 备用：{}", litematicaSchematicsDir, schematicsDir);
    }

    public static void shutdown() {
        TaskPersistence.saveJobs(JOBS.values());
        for (PrinterJob job : JOBS.values()) {
            try {
                job.shutdown();
            } catch (Exception e) {
                CarpetLitematicaAiMod.LOGGER.error("关闭打印任务时出错", e);
            }
        }
        JOBS.clear();
        SupplyPointManager.reset();
        RegionManager.reset();
        loadedSchematic = null;
        loadedAnalysis = null;
        loadedFileName = "";
        previewNote = "";
        server = null;
        TempDebugLog.shutdown();
    }

    public static void tick(MinecraftServer s) {
        if (JOBS.isEmpty()) return;
        tickCounter++;
        List<PrinterJob> snapshot = new ArrayList<>(JOBS.values());
        if (snapshot.stream().anyMatch(job -> job.collab() != null)) {
            // 同一 tick 中先处理高优先级假人，保证同时争抢目标/脚手架时裁决确定。
            snapshot.sort(Comparator.comparingLong(PrinterJob::collabPriority).reversed()
                    .thenComparing(PrinterJob::collabTieKey));
        }
        for (PrinterJob job : snapshot) {
            dev.carpetlitematicaai.movement.ServerPathfinder.beginBotTick();
            try {
                job.tick(s);
                job.tickHud();
                if (job.state() != PrinterJob.State.RUNNING && job.state() != PrinterJob.State.PAUSED) {
                    TaskPersistence.remove(job.playerName());
                }
            } catch (Exception e) {
                // 绝不让一个坏任务拖垮服务器 tick；直接把异常原因留在任务状态里
                CarpetLitematicaAiMod.LOGGER.error("打印任务 {} 发生异常，已停止", job.playerName(), e);
                TempDebugLog.error(job.playerName(), "EXCEPTION", "打印任务 tick 发生未捕获异常", e);
                job.fail("任务异常：" + e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                dev.carpetlitematicaai.movement.ServerPathfinder.endBotTick();
            }
        }
        if (tickCounter % 40 == 0) TaskPersistence.saveJobs(JOBS.values());
    }

    /** 供世界事件调用：只让任务内缓存把附近条目设为 dirty，不做全量重算。 */
    public static void notifyBlockChange(ServerLevel level, BlockPos pos) {
        for (PrinterJob job : JOBS.values()) {
            if (job.level() == level) job.notifyBlockChange(pos);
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

    public static Path litematicaSchematicsDir() {
        return litematicaSchematicsDir;
    }

    private static List<Path> schematicSearchDirs() {
        List<Path> dirs = new ArrayList<>(2);
        if (litematicaSchematicsDir != null) dirs.add(litematicaSchematicsDir);
        if (schematicsDir != null && !schematicsDir.equals(litematicaSchematicsDir)) dirs.add(schematicsDir);
        return dirs;
    }

    private static String normalizeSchematicName(String fileName) throws IOException {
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
            throw new IOException("文件名不能是绝对路径或包含盘符；请把投影放到 "
                    + litematicaSchematicsDir + " 或 " + schematicsDir);
        }
        if (!name.toLowerCase(Locale.ROOT).endsWith(".litematic")) {
            name += ".litematic";
        }
        return name;
    }

    public static Path resolveSchematic(String fileName) throws IOException {
        if (schematicsDir == null && litematicaSchematicsDir == null) throw new IOException("服务器尚未启动");
        String name = normalizeSchematicName(fileName);
        Path fallback = null;
        for (Path dir : schematicSearchDirs()) {
            Path base = dir.toAbsolutePath().normalize();
            Path absoluteCandidate = base.resolve(name).normalize();
            if (!absoluteCandidate.startsWith(base)) {
                throw new IOException("不允许访问投影目录之外的路径");
            }
            Path candidate = dir.resolve(name).normalize();
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            if (fallback == null) {
                fallback = candidate;
            }
        }
        return fallback;
    }

    public static List<String> listSchematics() {
        Set<String> found = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Path dir : schematicSearchDirs()) {
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> stream = Files.walk(dir, MAX_SCHEMATIC_SCAN_DEPTH)) {
                stream.filter(Files::isRegularFile)
                        .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                        .filter(name -> name.toLowerCase(Locale.ROOT).endsWith(".litematic"))
                        .forEach(found::add);
            } catch (IOException ignored) {
            }
        }
        return List.copyOf(found);
    }

    public static LoadReport loadSchematic(MinecraftServer s, String fileName, ServerLevel previewLevel, BlockPos previewAnchor) throws IOException {
        if (schematicsDir == null) startServer(s);
        String normalizedName = normalizeSchematicName(fileName);
        Path path = resolveSchematic(normalizedName);
        if (!Files.isRegularFile(path)) {
            throw new IOException("找不到投影文件：'" + normalizedName + "'（已自动查找 Litematica 目录 "
                    + litematicaSchematicsDir + " 及备用目录 " + schematicsDir + "）");
        }
        LitematicSchematic schematic = LitematicParser.load(path, normalizedName);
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
        loadedFileName = normalizedName;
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
        TaskPersistence.remove(playerName);
        TempDebugLog.event(playerName, "START", "打印启动 schematic=" + loadedSchematic.fileName()
                + " anchor=" + anchor.toShortString()
                + " size=" + loadedSchematic.sizeX() + "x" + loadedSchematic.sizeY() + "x" + loadedSchematic.sizeZ()
                + " rot=" + loadedSchematic.rotation().name() + " mir=" + loadedSchematic.mirror().name()
                + " order=" + job.buildOrder().name() + " preClear=" + job.preClearing()
                + " freshSite=" + job.freshSitePreClear()
                + " botPos=" + fake.blockPosition().toShortString());
        return job;
    }

    /** 启动仅清理模式的挖掘任务：自上而下挖空投影范围内需要腾空的空气区（支持多假人 join 协作）。 */
    public static PrinterJob startClearJob(String playerName, BlockPos anchor, RegionClip clip) throws IOException {
        if (server == null) throw new IOException("服务器尚未启动");
        if (loadedSchematic == null) throw new IOException("未加载投影；可先 load 投影，或用 pos1/pos2 框选区域后直接 clear");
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
                throw new IOException("假人 " + playerName + " 已有进行中的任务，请先 pause/stop");
            }
            JOBS.remove(playerName);
        }
        ServerLevel level = (ServerLevel) fake.level();
        if (anchor.getY() < level.getMinY() || anchor.getY() + loadedSchematic.sizeY() - 1 > level.getMaxY()) {
            throw new IOException("清理范围超出世界高度 [" + level.getMinY() + ", " + level.getMaxY() + "]");
        }
        PrinterJob job = new PrinterJob(playerName, loadedSchematic, loadedAnalysis, level, anchor, clip, null, true);
        try {
            ((ServerPlayerInterface) fake).getActionPack().stopAll();
        } catch (Throwable ignored) {
        }
        JOBS.put(playerName, job);
        TaskPersistence.remove(playerName);
        TempDebugLog.event(playerName, "START_CLEAR", "投影清场启动 schematic=" + loadedSchematic.fileName()
                + " anchor=" + anchor.toShortString()
                + " size=" + loadedSchematic.sizeX() + "x" + loadedSchematic.sizeY() + "x" + loadedSchematic.sizeZ()
                + " botPos=" + fake.blockPosition().toShortString());
        return job;
    }

    /** 启动纯选区（pos1~pos2）挖掘清场任务，无需加载投影，支持多假人 join 分区协作挖掘。 */
    public static PrinterJob startRegionClearJob(String playerName, BlockPos min, BlockPos max) throws IOException {
        if (server == null) throw new IOException("服务器尚未启动");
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
                throw new IOException("假人 " + playerName + " 已有进行中的任务，请先 pause/stop");
            }
            JOBS.remove(playerName);
        }
        ServerLevel level = (ServerLevel) fake.level();
        int sizeX = max.getX() - min.getX() + 1;
        int sizeY = max.getY() - min.getY() + 1;
        int sizeZ = max.getZ() - min.getZ() + 1;
        if (min.getY() < level.getMinY() || max.getY() > level.getMaxY()) {
            throw new IOException("挖掘选区超出世界高度 [" + level.getMinY() + ", " + level.getMaxY() + "]");
        }
        if ((long) sizeX * sizeY * sizeZ > 4_000_000L) {
            throw new IOException("单次挖掘选区过大（超过 4,000,000 格），请分块框选");
        }
        LitematicSchematic emptyArea = new LitematicSchematic(
                "选区挖掘清场", "", "", "", sizeX, sizeY, sizeZ, Map.of(), List.of(), 1, 0, 0);
        RedstoneAnalysis emptyAnalysis = RedstoneAnalyzer.analyze(emptyArea);
        PrinterJob job = new PrinterJob(playerName, emptyArea, emptyAnalysis, level, min, null, null, true);
        try {
            ((ServerPlayerInterface) fake).getActionPack().stopAll();
        } catch (Throwable ignored) {
        }
        JOBS.put(playerName, job);
        TaskPersistence.remove(playerName);
        TempDebugLog.event(playerName, "START_REGION_CLEAR", "选区清场启动 min=" + min.toShortString()
                + " max=" + max.toShortString() + " botPos=" + fake.blockPosition().toShortString());
        return job;
    }

    /**
     * 一键从 Litematica 投影放置信息加载并启动打印/清场（支持旋转与镜像，无需手动 pos1/pos2 或 load）。
     */
    public static PrinterJob startFromPlacement(MinecraftServer s, String playerName, String fileName,
                                                BlockPos anchor,
                                                net.minecraft.world.level.block.Rotation rotation,
                                                net.minecraft.world.level.block.Mirror mirror,
                                                boolean clearOnly) throws IOException {
        if (schematicsDir == null) startServer(s);
        String normalizedName = normalizeSchematicName(fileName);
        Path path = resolveSchematic(normalizedName);
        if (!Files.isRegularFile(path)) {
            throw new IOException("服务端找不到投影文件：'" + normalizedName + "'（请确认文件位于 schematics/ 目录）");
        }
        LitematicSchematic raw = LitematicParser.load(path, normalizedName);
        LitematicSchematic schematic = raw.transformed(rotation, mirror);
        RedstoneAnalysis analysis = RedstoneAnalyzer.analyze(schematic);
        loadedSchematic = schematic;
        loadedAnalysis = analysis;
        loadedFileName = normalizedName;
        previewNote = "已直接同步 Litematica 投影放置（旋转=" + rotation.name() + "，镜像=" + mirror.name() + "）";
        return clearOnly
                ? startClearJob(playerName, anchor, null)
                : startJob(playerName, anchor, null);
    }

    /** 让一个新假人加入已有任务，共享目标/脚手架租约、流体缓存与层屏障。 */
    public static PrinterJob joinJob(String memberName, String hostName) throws IOException {
        if (server == null) throw new IOException("服务器尚未启动");
        if (!PrinterSettings.allowCollab()) {
            throw new IOException("协作已关闭（fakeplayerPrinterAllowCollab=false）");
        }
        PrinterJob host = JOBS.get(hostName);
        if (host == null) {
            throw new IOException("找不到主任务假人 " + hostName + "；请先 start 一个打印任务");
        }
        if (host.state() != PrinterJob.State.RUNNING && host.state() != PrinterJob.State.PAUSED) {
            throw new IOException("主任务假人 " + hostName + " 的任务已结束或不可恢复");
        }
        if (memberName == null || memberName.equals(hostName)) {
            throw new IOException("不能让自己加入自己的协作任务");
        }
        PrinterJob existing = JOBS.get(memberName);
        if (existing != null && (existing.state() == PrinterJob.State.RUNNING
                || existing.state() == PrinterJob.State.PAUSED)) {
            throw new IOException("假人 " + memberName + " 已有进行中的打印任务");
        }
        ServerPlayer player = server.getPlayerList().getPlayerByName(memberName);
        if (player == null) {
            throw new IOException("找不到玩家 " + memberName + "；请先 /player " + memberName + " spawn");
        }
        if (!(player instanceof EntityPlayerMPFake fake)) {
            throw new IOException(memberName + " 不是 Carpet 假人（EntityPlayerMPFake）");
        }
        if (fake.level() != host.level()) {
            throw new IOException("成员与主任务不在同一维度");
        }
        CollabTaskContext context = host.collab();
        if (context == null) {
            context = new CollabTaskContext(host);
            context.addMember(host);
        }
        PrinterJob job = new PrinterJob(memberName, host.schematic(), host.redstone(), host.level(),
                host.anchor(), host.regionClip(), context);
        job.setBuildOrderOverride(host.buildOrder());
        context.addMember(job);
        try {
            ((ServerPlayerInterface) fake).getActionPack().stopAll();
        } catch (Throwable ignored) {
        }
        JOBS.put(memberName, job);
        TaskPersistence.remove(memberName);
        TempDebugLog.event(memberName, "JOIN", "加入协作 host=" + hostName
                + " layer=" + job.currentLayer() + " preClear=" + job.preClearing()
                + " botPos=" + fake.blockPosition().toShortString());
        return job;
    }

    public static boolean pauseJob(String playerName) {
        PrinterJob job = JOBS.get(playerName);
        if (job == null || !job.pause()) return false;
        TaskPersistence.remember(job);
        TempDebugLog.event(playerName, "PAUSE", "任务已暂停 layer=" + job.currentLayer());
        return true;
    }

    public static boolean resumeJob(String playerName) {
        PrinterJob job = JOBS.get(playerName);
        if (job == null || !job.resume()) return false;
        TaskPersistence.remove(playerName);
        TempDebugLog.event(playerName, "RESUME", "任务已继续 layer=" + job.currentLayer());
        return true;
    }

    public static boolean stopJob(String playerName) {
        PrinterJob job = JOBS.remove(playerName);
        if (job == null) return false;
        job.forceStop();
        TaskPersistence.remove(playerName);
        TempDebugLog.event(playerName, "STOP", "任务已手动停止");
        return true;
    }

    public static boolean hasPendingTask(String playerName) {
        return TaskPersistence.hasPending(playerName);
    }

    public static List<String> pendingTaskNames() {
        return TaskPersistence.pendingNames();
    }

    public static PrinterJob resumeSavedTask(String playerName) throws IOException {
        if (server == null) throw new IOException("服务器尚未启动");
        TaskPersistence.SavedTask saved = TaskPersistence.getPending(playerName);
        if (saved == null) throw new IOException("没有可恢复的已保存任务");
        ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
        if (player == null) {
            throw new IOException("找不到玩家 " + playerName + "；请先 /player " + playerName + " spawn，再执行 resume");
        }
        if (!(player instanceof EntityPlayerMPFake fake)) {
            throw new IOException(playerName + " 不是 Carpet 假人");
        }
        ServerLevel level = (ServerLevel) fake.level();
        String currentDimension = level.dimension().identifier().toString();
        if (!currentDimension.equals(saved.dimension())) {
            throw new IOException("已保存任务在维度 " + saved.dimension() + "，假人当前在 " + currentDimension);
        }
        Path path = resolveSchematic(saved.schematic());
        if (!Files.isRegularFile(path)) {
            throw new IOException("恢复失败：找不到原投影 " + saved.schematic());
        }
        LitematicSchematic rawSchematic = LitematicParser.load(path, saved.schematic());
        net.minecraft.world.level.block.Rotation rotation = parseRotation(saved.rotation());
        net.minecraft.world.level.block.Mirror mirror = parseMirror(saved.mirror());
        LitematicSchematic schematic = rawSchematic.transformed(rotation, mirror);
        RedstoneAnalysis analysis = RedstoneAnalyzer.analyze(schematic);
        RegionClip clip = saved.clip();
        if (clip != null && clip.targets(schematic).isEmpty()) {
            throw new IOException("恢复失败：保存的子区域与原投影没有交集");
        }
        PrinterJob existing = JOBS.get(playerName);
        if (existing != null && (existing.state() == PrinterJob.State.RUNNING
                || existing.state() == PrinterJob.State.PAUSED)) {
            throw new IOException("假人 " + playerName + " 已有进行中的任务，不能从存档恢复");
        }
        PrinterJob job = new PrinterJob(playerName, schematic, analysis, level, saved.anchor(), clip);
        if (saved.resumePos() != null && !player.blockPosition().equals(saved.resumePos())) {
            BlockPos safeResume = findSafeResumePos(level, saved.resumePos());
            if (safeResume != null) {
                player.teleportTo(safeResume.getX() + 0.5, safeResume.getY(), safeResume.getZ() + 0.5);
            }
        }
        job.restorePersistedState(saved.currentLayer(), saved.finalizing(), saved.placedCount(),
                saved.brokenCount(), saved.verification(), BuildOrder.parse(saved.buildOrder()),
                saved.waits(), saved.blocked());
        SupplyPointManager.clear(playerName);
        for (SupplyPointManager.SupplyPoint point : saved.supplies()) {
            SupplyPointManager.add(playerName, point.pos(), point.label());
        }
        try {
            ((ServerPlayerInterface) fake).getActionPack().stopAll();
        } catch (Throwable ignored) {
        }
        JOBS.put(playerName, job);
        TaskPersistence.remove(playerName);
        TempDebugLog.event(playerName, "RESUME_SAVED", "读档恢复 schematic=" + saved.schematic()
                + " anchor=" + saved.anchor().toShortString()
                + " rot=" + rotation.name() + " mir=" + mirror.name()
                + " layer=" + saved.currentLayer() + " finalizing=" + saved.finalizing()
                + " botPos=" + player.blockPosition().toShortString());
        return job;
    }

    private static net.minecraft.world.level.block.Rotation parseRotation(String raw) {
        if (raw == null || raw.isBlank()) return net.minecraft.world.level.block.Rotation.NONE;
        try {
            return net.minecraft.world.level.block.Rotation.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return net.minecraft.world.level.block.Rotation.NONE;
        }
    }

    private static net.minecraft.world.level.block.Mirror parseMirror(String raw) {
        if (raw == null || raw.isBlank()) return net.minecraft.world.level.block.Mirror.NONE;
        try {
            return net.minecraft.world.level.block.Mirror.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return net.minecraft.world.level.block.Mirror.NONE;
        }
    }

    /** 恢复传送前校验区块已加载且脚下有落脚点（向下搜寻安全站立点，避免脚手架已拆除后传送悬空摔死）。 */
    private static BlockPos findSafeResumePos(ServerLevel level, BlockPos savedPos) {
        if (savedPos == null || !level.isLoaded(savedPos)) return null;
        if (dev.carpetlitematicaai.movement.ServerPathfinder.isStandable(level, savedPos)) {
            return savedPos;
        }
        int minY = Math.max(level.getMinY() + 1, savedPos.getY() - 64);
        for (int y = savedPos.getY() - 1; y >= minY; y--) {
            BlockPos candidate = new BlockPos(savedPos.getX(), y, savedPos.getZ());
            if (dev.carpetlitematicaai.movement.ServerPathfinder.isStandable(level, candidate)) {
                return candidate;
            }
        }
        int maxY = Math.min(level.getMaxY() - 2, savedPos.getY() + 6);
        for (int y = savedPos.getY() + 1; y <= maxY; y++) {
            BlockPos candidate = new BlockPos(savedPos.getX(), y, savedPos.getZ());
            if (dev.carpetlitematicaai.movement.ServerPathfinder.isStandable(level, candidate)) {
                return candidate;
            }
        }
        return null;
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
        SupplyPointManager.SupplyPoint point = SupplyPointManager.add(playerName, pos, label);
        PrinterJob job = JOBS.get(playerName);
        if (job != null) job.onSupplyChanged();
        return point;
    }

    public static List<SupplyPointManager.SupplyPoint> supplyPoints(String playerName) {
        return SupplyPointManager.points(playerName);
    }

    public static boolean removeSupply(String playerName, String indexOrLabel) {
        boolean removed = SupplyPointManager.remove(playerName, indexOrLabel);
        if (removed) {
            PrinterJob job = JOBS.get(playerName);
            if (job != null) job.onSupplyChanged();
        }
        return removed;
    }

}
