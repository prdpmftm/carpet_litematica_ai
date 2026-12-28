package dev.carpetlitematicaai.print;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.carpetlitematicaai.CarpetLitematicaAiMod;
import dev.carpetlitematicaai.region.RegionClip;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把进行中/已暂停的打印任务保存到存档目录下的
 * {@code carpet_litematica_ai/tasks.json}。
 *
 * <p>已完成方块以世界中的实际 BlockState 为准，恢复时重新核对；这里保存进度计数、
 * 当前位置、构建顺序、选区、延后/阻塞队列与补给点，足以无损接续任务。</p>
 */
public final class TaskPersistence {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Map<String, SavedTask> PENDING = new LinkedHashMap<>();
    private static Path file;

    private TaskPersistence() {}

    public record SavedTask(
            String playerName,
            String schematic,
            String dimension,
            BlockPos anchor,
            BlockPos resumePos,
            String rotation,
            String mirror,
            String buildOrder,
            int currentLayer,
            boolean finalizing,
            int placedCount,
            int brokenCount,
            String verification,
            RegionClip clip,
            List<PrinterJob.PersistedWait> waits,
            List<PrinterJob.PersistedBlocked> blocked,
            List<SupplyPointManager.SupplyPoint> supplies
    ) {}

    public static void init(MinecraftServer server) {
        PENDING.clear();
        file = server.getWorldPath(LevelResource.ROOT)
                .resolve(CarpetLitematicaAiMod.MOD_ID).resolve("tasks.json");
        if (!Files.isRegularFile(file)) return;
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray tasks = root.getAsJsonArray("tasks");
            if (tasks == null) return;
            for (JsonElement element : tasks) {
                if (!element.isJsonObject()) continue;
                try {
                    SavedTask task = readTask(element.getAsJsonObject());
                    if (task != null) PENDING.put(task.playerName(), task);
                } catch (RuntimeException e) {
                    CarpetLitematicaAiMod.LOGGER.warn("忽略无法解析的持久化打印任务：{}", e.getMessage());
                }
            }
            if (!PENDING.isEmpty()) {
                CarpetLitematicaAiMod.LOGGER.info("发现 {} 个可恢复的打印任务：{}", PENDING.size(), PENDING.keySet());
            }
        } catch (Exception e) {
            CarpetLitematicaAiMod.LOGGER.warn("读取任务持久化文件失败：{}", file, e);
        }
    }

    public static boolean hasPending(String playerName) {
        return PENDING.containsKey(playerName);
    }

    public static List<String> pendingNames() {
        return List.copyOf(PENDING.keySet());
    }

    public static SavedTask getPending(String playerName) {
        return PENDING.get(playerName);
    }

    public static void remove(String playerName) {
        if (PENDING.remove(playerName) != null) save();
    }

    public static void remember(PrinterJob job) {
        if (job == null || job.clearOnly()) return;
        PENDING.put(job.playerName(), snapshot(job));
        save();
    }

    /** 周期/关服保存：活跃任务更新快照，已完成或阻塞的任务移除快照。 */
    public static void saveJobs(Collection<PrinterJob> jobs) {
        boolean changed = false;
        for (PrinterJob job : jobs) {
            if (job.clearOnly()) continue;
            if (job.state() == PrinterJob.State.RUNNING || job.state() == PrinterJob.State.PAUSED) {
                PENDING.put(job.playerName(), snapshot(job));
                changed = true;
            } else if (PENDING.remove(job.playerName()) != null) {
                changed = true;
            }
        }
        if (changed) save();
    }

    public static SavedTask snapshot(PrinterJob job) {
        var player = job.level().getServer().getPlayerList().getPlayerByName(job.playerName());
        BlockPos resumePos = player == null ? null : player.blockPosition();
        if (resumePos == null) {
            SavedTask previous = PENDING.get(job.playerName());
            if (previous != null) resumePos = previous.resumePos();
        }
        return new SavedTask(
                job.playerName(),
                job.schematic().fileName(),
                job.level().dimension().identifier().toString(),
                job.anchor(),
                resumePos,
                job.schematic().rotation().name(),
                job.schematic().mirror().name(),
                job.buildOrder().name(),
                job.currentLayer(),
                job.finalizing(),
                job.placedCount(),
                job.brokenCount(),
                job.verificationSummary(),
                job.regionClip(),
                job.persistedWaits(),
                job.persistedBlocked(),
                SupplyPointManager.points(job.playerName())
        );
    }

    private static void save() {
        if (file == null) return;
        JsonObject root = new JsonObject();
        root.addProperty("version", 1);
        JsonArray tasks = new JsonArray();
        for (SavedTask task : PENDING.values()) tasks.add(writeTask(task));
        root.add("tasks", tasks);
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(temp, GSON.toJson(root), StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            CarpetLitematicaAiMod.LOGGER.warn("写入任务持久化文件失败：{}", file, e);
        }
    }

    private static JsonObject writeTask(SavedTask task) {
        JsonObject o = new JsonObject();
        o.addProperty("playerName", task.playerName());
        o.addProperty("schematic", task.schematic());
        o.addProperty("dimension", task.dimension());
        o.add("anchor", posArray(task.anchor()));
        if (task.resumePos() != null) o.add("playerPos", posArray(task.resumePos()));
        o.addProperty("rotation", task.rotation() == null ? "NONE" : task.rotation());
        o.addProperty("mirror", task.mirror() == null ? "NONE" : task.mirror());
        o.addProperty("buildOrder", task.buildOrder());
        o.addProperty("currentLayer", task.currentLayer());
        o.addProperty("finalizing", task.finalizing());
        o.addProperty("placedCount", task.placedCount());
        o.addProperty("brokenCount", task.brokenCount());
        o.addProperty("completedCount", task.placedCount());
        o.addProperty("verification", task.verification());
        if (task.clip() != null) {
            JsonObject clip = new JsonObject();
            clip.add("min", posArray(task.clip().minLocal()));
            clip.add("max", posArray(task.clip().maxLocal()));
            o.add("clip", clip);
        }
        JsonArray waits = new JsonArray();
        for (PrinterJob.PersistedWait wait : task.waits()) {
            JsonObject w = new JsonObject();
            w.add("pos", posArray(wait.rel()));
            w.addProperty("kind", wait.kind());
            w.addProperty("message", wait.message());
            w.addProperty("skippable", wait.skippable());
            waits.add(w);
        }
        o.add("deferred", waits);
        JsonArray blocked = new JsonArray();
        for (PrinterJob.PersistedBlocked item : task.blocked()) {
            JsonObject b = new JsonObject();
            b.add("pos", posArray(item.rel()));
            b.addProperty("message", item.message());
            blocked.add(b);
        }
        o.add("blocked", blocked);
        JsonArray supplies = new JsonArray();
        for (SupplyPointManager.SupplyPoint point : task.supplies()) {
            JsonObject s = new JsonObject();
            s.addProperty("label", point.label());
            s.add("pos", posArray(point.pos()));
            supplies.add(s);
        }
        o.add("supplies", supplies);
        o.addProperty("savedAt", System.currentTimeMillis());
        return o;
    }

    private static SavedTask readTask(JsonObject o) {
        String playerName = o.get("playerName").getAsString();
        BlockPos anchor = readPos(o.get("anchor"));
        if (playerName == null || playerName.isBlank() || anchor == null) return null;
        RegionClip clip = null;
        if (o.has("clip") && o.get("clip").isJsonObject()) {
            JsonObject c = o.getAsJsonObject("clip");
            BlockPos min = readPos(c.get("min"));
            BlockPos max = readPos(c.get("max"));
            if (min != null && max != null) clip = new RegionClip(min, max);
        }
        List<PrinterJob.PersistedWait> waits = new ArrayList<>();
        if (o.has("deferred") && o.get("deferred").isJsonArray()) {
            for (JsonElement element : o.getAsJsonArray("deferred")) {
                if (!element.isJsonObject()) continue;
                JsonObject w = element.getAsJsonObject();
                BlockPos pos = readPos(w.get("pos"));
                if (pos == null) continue;
                waits.add(new PrinterJob.PersistedWait(pos,
                        stringOr(w, "kind", "SOFT"),
                        stringOr(w, "message", ""),
                        w.has("skippable") && w.get("skippable").getAsBoolean()));
            }
        }
        List<PrinterJob.PersistedBlocked> blocked = new ArrayList<>();
        if (o.has("blocked") && o.get("blocked").isJsonArray()) {
            for (JsonElement element : o.getAsJsonArray("blocked")) {
                if (!element.isJsonObject()) continue;
                JsonObject b = element.getAsJsonObject();
                BlockPos pos = readPos(b.get("pos"));
                if (pos == null) continue;
                blocked.add(new PrinterJob.PersistedBlocked(pos, stringOr(b, "message", "无法还原")));
            }
        }
        List<SupplyPointManager.SupplyPoint> supplies = new ArrayList<>();
        if (o.has("supplies") && o.get("supplies").isJsonArray()) {
            for (JsonElement element : o.getAsJsonArray("supplies")) {
                if (!element.isJsonObject()) continue;
                JsonObject s = element.getAsJsonObject();
                BlockPos pos = readPos(s.get("pos"));
                if (pos != null) supplies.add(new SupplyPointManager.SupplyPoint(stringOr(s, "label", "补给点"), pos));
            }
        }
        return new SavedTask(
                playerName,
                stringOr(o, "schematic", ""),
                stringOr(o, "dimension", "minecraft:overworld"),
                anchor,
                o.has("playerPos") ? readPos(o.get("playerPos")) : null,
                stringOr(o, "rotation", "NONE"),
                stringOr(o, "mirror", "NONE"),
                stringOr(o, "buildOrder", "LAYER_ASC"),
                intOr(o, "currentLayer", 0),
                o.has("finalizing") && o.get("finalizing").getAsBoolean(),
                intOr(o, "placedCount", 0),
                intOr(o, "brokenCount", 0),
                stringOr(o, "verification", "尚未校验"),
                clip,
                List.copyOf(waits),
                List.copyOf(blocked),
                List.copyOf(supplies)
        );
    }

    private static JsonArray posArray(BlockPos pos) {
        JsonArray array = new JsonArray();
        array.add(pos.getX());
        array.add(pos.getY());
        array.add(pos.getZ());
        return array;
    }

    private static BlockPos readPos(JsonElement element) {
        if (element == null || !element.isJsonArray() || element.getAsJsonArray().size() < 3) return null;
        JsonArray a = element.getAsJsonArray();
        try {
            return new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String stringOr(JsonObject o, String key, String fallback) {
        try {
            return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static int intOr(JsonObject o, String key, int fallback) {
        try {
            return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsInt() : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
