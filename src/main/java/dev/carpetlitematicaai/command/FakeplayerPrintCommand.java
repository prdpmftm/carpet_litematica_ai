package dev.carpetlitematicaai.command;

import carpet.patches.EntityPlayerMPFake;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import dev.carpetlitematicaai.analysis.RedstoneAnalysis;
import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import dev.carpetlitematicaai.print.PrinterJob;
import dev.carpetlitematicaai.print.PrinterManager;
import dev.carpetlitematicaai.print.PrintPreview;
import dev.carpetlitematicaai.print.SupplyPointManager;
import dev.carpetlitematicaai.region.RegionClip;
import dev.carpetlitematicaai.region.RegionManager;
import dev.carpetlitematicaai.region.RegionSelection;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.ChatFormatting;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * /fakeplayerprint 系列指令。
 *
 * <p>start/supply 的 x y z 都是普通整数坐标。start 的坐标对应投影包围盒的最小角；
 * 打印仍从投影的 Y 最小层开始向上逐层进行。</p>
 */
public final class FakeplayerPrintCommand {
    private FakeplayerPrintCommand() {}

    private static final SuggestionProvider<CommandSourceStack> FILES = (ctx, builder) -> {
        List<String> names = PrinterManager.listSchematics();
        if (names.isEmpty()) {
            return Suggestions.empty();
        }
        String prefix = builder.getRemaining();
        if (prefix.startsWith("\"") || prefix.startsWith("'")) {
            prefix = prefix.substring(1);
        }
        prefix = prefix.toLowerCase(Locale.ROOT);
        for (String name : names) {
            if (name.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                builder.suggest(name);
            }
        }
        return builder.buildFuture();
    };

    private static final SuggestionProvider<CommandSourceStack> FAKE_PLAYERS = (ctx, builder) -> {
        List<String> names = new ArrayList<>();
        for (ServerPlayer player : ctx.getSource().getServer().getPlayerList().getPlayers()) {
            if (player instanceof EntityPlayerMPFake) names.add(player.getGameProfile().name());
        }
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> JOB_NAMES = (ctx, builder) -> {
        List<String> names = new ArrayList<>();
        for (PrinterJob job : PrinterManager.jobs()) names.add(job.playerName());
        return SharedSuggestionProvider.suggest(names, builder);
    };

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> root =
                Commands.literal("fakeplayerprint")
                        .requires(source -> source.permissions().hasPermission(
                                net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER));

        root.then(Commands.literal("load")
                .then(Commands.argument("file", StringArgumentType.greedyString())
                        .suggests(FILES)
                        .executes(FakeplayerPrintCommand::load)));

        root.then(Commands.literal("start")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(FAKE_PLAYERS)
                        .executes(FakeplayerPrintCommand::startFromRegion)
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("y", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(FakeplayerPrintCommand::start))))));

        root.then(Commands.literal("clear")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(FAKE_PLAYERS)
                        .executes(FakeplayerPrintCommand::clearFromRegion)
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("y", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(FakeplayerPrintCommand::clearAtCoords))))));

        root.then(Commands.literal("place")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(FAKE_PLAYERS)
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("y", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .then(Commands.argument("rotation", StringArgumentType.word())
                                                        .then(Commands.argument("mirror", StringArgumentType.word())
                                                                .then(Commands.argument("file", StringArgumentType.greedyString())
                                                                        .suggests(FILES)
                                                                        .executes(ctx -> startFromPlacement(ctx, false))))))))));

        root.then(Commands.literal("placeclear")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(FAKE_PLAYERS)
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("y", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .then(Commands.argument("rotation", StringArgumentType.word())
                                                        .then(Commands.argument("mirror", StringArgumentType.word())
                                                                .then(Commands.argument("file", StringArgumentType.greedyString())
                                                                        .suggests(FILES)
                                                                        .executes(ctx -> startFromPlacement(ctx, true))))))))));

        root.then(Commands.literal("join")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(FAKE_PLAYERS)
                        .then(Commands.argument("hostFakeplayerName", StringArgumentType.word())
                                .suggests(JOB_NAMES)
                                .executes(FakeplayerPrintCommand::join))));

        root.then(Commands.literal("pos1")
                .executes(ctx -> setPosHere(ctx, true))
                .then(Commands.argument("x", IntegerArgumentType.integer())
                        .then(Commands.argument("y", IntegerArgumentType.integer())
                                .then(Commands.argument("z", IntegerArgumentType.integer())
                                        .executes(ctx -> setPosCoords(ctx, true))))));

        root.then(Commands.literal("pos2")
                .executes(ctx -> setPosHere(ctx, false))
                .then(Commands.argument("x", IntegerArgumentType.integer())
                        .then(Commands.argument("y", IntegerArgumentType.integer())
                                .then(Commands.argument("z", IntegerArgumentType.integer())
                                        .executes(ctx -> setPosCoords(ctx, false))))));

        root.then(Commands.literal("region")
                .then(Commands.literal("info").executes(FakeplayerPrintCommand::regionInfo))
                .then(Commands.literal("clear").executes(FakeplayerPrintCommand::regionClear))
                .then(Commands.literal("preview").executes(FakeplayerPrintCommand::regionPreview))
                .then(Commands.literal("mode")
                        .then(Commands.literal("align").executes(ctx -> regionMode(ctx, RegionSelection.Mode.ALIGN)))
                        .then(Commands.literal("subset").executes(ctx -> regionMode(ctx, RegionSelection.Mode.SUBSET))))
                .then(Commands.literal("origin")
                        .executes(FakeplayerPrintCommand::originInfo)
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("y", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(FakeplayerPrintCommand::originSet))))));

        root.then(Commands.literal("supply")
                .then(Commands.literal("add")
                        .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                                .suggests(FAKE_PLAYERS)
                                .then(Commands.argument("x", IntegerArgumentType.integer())
                                        .then(Commands.argument("y", IntegerArgumentType.integer())
                                                .then(Commands.argument("z", IntegerArgumentType.integer())
                                                        .executes(FakeplayerPrintCommand::supplyAdd)
                                                        .then(Commands.argument("label", StringArgumentType.greedyString())
                                                                .executes(FakeplayerPrintCommand::supplyAdd)))))))
                .then(Commands.literal("list")
                        .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                                .suggests(FAKE_PLAYERS)
                                .executes(FakeplayerPrintCommand::supplyList)))
                .then(Commands.literal("remove")
                        .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                                .suggests(FAKE_PLAYERS)
                                .then(Commands.argument("indexOrLabel", StringArgumentType.greedyString())
                                        .executes(FakeplayerPrintCommand::supplyRemove))))
                // 兼容旧版单点语法：一次性替换为该假人的“默认”补给点。
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(FAKE_PLAYERS)
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("y", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(FakeplayerPrintCommand::supply))))));

        root.then(Commands.literal("verify")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(JOB_NAMES)
                        .then(Commands.argument("layerY", IntegerArgumentType.integer())
                                .executes(FakeplayerPrintCommand::verify))
                        .executes(FakeplayerPrintCommand::verify)));

        root.then(Commands.literal("status")
                .executes(ctx -> status(ctx, null))
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(JOB_NAMES)
                        .executes(ctx -> status(ctx, StringArgumentType.getString(ctx, "fakeplayerName")))));

        root.then(Commands.literal("preview")
                .executes(ctx -> preview(ctx, null))
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(FAKE_PLAYERS)
                        .executes(ctx -> preview(ctx, StringArgumentType.getString(ctx, "fakeplayerName")))));

        root.then(Commands.literal("gui")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(JOB_NAMES)
                        .executes(ctx -> gui(ctx, StringArgumentType.getString(ctx, "fakeplayerName")))));

        root.then(Commands.literal("pause")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(JOB_NAMES)
                        .executes(ctx -> pauseResume(ctx, false))));

        root.then(Commands.literal("resume")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(JOB_NAMES)
                        .executes(ctx -> pauseResume(ctx, true))));

        root.then(Commands.literal("stop")
                .then(Commands.argument("fakeplayerName", StringArgumentType.word())
                        .suggests(JOB_NAMES)
                        .executes(FakeplayerPrintCommand::stop)));

        dispatcher.register(root);
    }

    private static void reply(CommandContext<CommandSourceStack> ctx, String text) {
        ctx.getSource().sendSuccess(() -> Component.literal(text), false);
    }

    private static void error(CommandContext<CommandSourceStack> ctx, String text) {
        ctx.getSource().sendFailure(Component.literal(text));
    }

    private static void replyComponent(CommandContext<CommandSourceStack> ctx, Component component) {
        ctx.getSource().sendSuccess(() -> component, false);
    }

    private static int load(CommandContext<CommandSourceStack> ctx) {
        String file = StringArgumentType.getString(ctx, "file");
        CommandSourceStack source = ctx.getSource();
        ServerLevel previewLevel = source.getLevel();
        BlockPos previewAnchor = null;
        ServerPlayer player = source.getPlayer();
        if (player != null) {
            previewAnchor = player.blockPosition();
        }
        try {
            PrinterManager.LoadReport report = PrinterManager.loadSchematic(source.getServer(), file, previewLevel, previewAnchor);
            LitematicSchematic s = report.schematic();
            RedstoneAnalysis r = report.analysis();
            reply(ctx, "已加载投影 '" + s.name() + "'（" + s.fileName() + "）");
            reply(ctx, "尺寸 " + s.sizeX() + "×" + s.sizeY() + "×" + s.sizeZ() + "，区域 " + s.regionCount()
                    + "，非空气方块 " + s.totalBlocks() + "，作者 " + (s.author().isBlank() ? "未知" : s.author()));
            reply(ctx, "流体源 " + s.sourceFluidCount() + "，流动流体元 " + s.flowFluidCount()
                    + "，无法用物品还原 " + (s.unplaceableCount() + s.unresolvedCount())
                    + "（未注册 " + s.unresolvedCount() + "）");
            if (s.blockEntityDataCount() > 0) {
                reply(ctx, "方块实体 NBT：" + s.blockEntityDataCount() + " 个可还原"
                        + (dev.carpetlitematicaai.PrinterSettings.allowBlockEntityNbt() ? "" : "（规则当前关闭）"));
            }
            if (s.pairedMainCount() > 0 || s.preprocessedPistonCount() > 0) {
                reply(ctx, "预处理：成对目标 " + s.pairedMainCount() + " 组，伸出活塞 "
                        + s.preprocessedPistonCount() + " 个"
                        + (s.skippedTargetCount() > 0 ? "，自动补全/跳过 " + s.skippedTargetCount() + " 个瞬时或副半格" : ""));
            }
            reply(ctx, "红石：" + String.join("；", r.warnings().isEmpty() ? List.of("未发现侦测器链/红石风险") : r.warnings()));
            if (report.previewSources() > 0) {
                reply(ctx, "流体预演：检查 " + report.previewSources() + " 个源，安全 " + report.previewSafe()
                        + "，需延后 " + report.previewUnsafe() + "。");
            }
            reply(ctx, report.previewNote());
            if (s.warnings().size() > 0) {
                reply(ctx, "加载警告 " + s.warnings().size() + " 条，例如：" + s.warnings().get(0));
            }
            for (String warning : s.warnings().stream().skip(1).limit(2).toList()) {
                reply(ctx, "  - " + warning);
            }
            reply(ctx, "使用 /fakeplayerprint pos1 / pos2 框选后，/fakeplayerprint start <假人> 可直接定位；也可以 start <假人> <最小角x> <最小角y> <最小角z> 显式指定锚点");
            return 1;
        } catch (Exception e) {
            error(ctx, "加载失败：" + e.getMessage());
            return 0;
        }
    }

    private static int join(CommandContext<CommandSourceStack> ctx) {
        String member = StringArgumentType.getString(ctx, "fakeplayerName");
        String host = StringArgumentType.getString(ctx, "hostFakeplayerName");
        try {
            PrinterJob job = PrinterManager.joinJob(member, host);
            reply(ctx, "假人 " + member + " 已加入 " + host + " 的协作任务（锚点 " + job.anchor().toShortString()
                    + "，当前层 " + job.currentLayer() + "），共享目标/脚手架租约、流体缓存与逐层屏障");
            return 1;
        } catch (Exception e) {
            error(ctx, "加入协作失败：" + e.getMessage());
            return 0;
        }
    }

    private static int start(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        BlockPos anchor = new BlockPos(
                IntegerArgumentType.getInteger(ctx, "x"),
                IntegerArgumentType.getInteger(ctx, "y"),
                IntegerArgumentType.getInteger(ctx, "z"));
        try {
            RegionSelection sel = RegionManager.selection();
            LitematicSchematic s = PrinterManager.loadedSchematic();
            if (s == null) {
                throw new IllegalArgumentException("请先使用 /fakeplayerprint load <file> 加载投影");
            }
            RegionClip clip = null;
            if (!sel.complete() && sel.mode() == RegionSelection.Mode.SUBSET) {
                throw new IllegalArgumentException("子区域模式需要完整选区；请先用 pos1 / pos2 框选，或切回 /fakeplayerprint region mode align");
            }
            if (sel.complete() && sel.mode() == RegionSelection.Mode.SUBSET) {
                ServerLevel fakeLevel = requireFakeLevel(ctx, name);
                if (!sel.matchesDimension(fakeLevel)) {
                    throw new IllegalArgumentException("选区与假人不在同一维度；请在假人所在维度重新框选");
                }
                clip = sel.clipFor(s, anchor);
                if (clip == null) {
                    throw new IllegalArgumentException("选区与按该锚点放置的投影没有交集");
                }
            }
            PrinterJob job = PrinterManager.startJob(name, anchor, clip);
            responseStart(ctx, job, anchor);
            if (clip != null) {
                reply(ctx, "子区域打印：显式坐标作为投影原点，选区裁剪已开启");
            } else if (sel.complete() && sel.mode() == RegionSelection.Mode.ALIGN) {
                reply(ctx, "使用显式锚点按完整投影打印；当前选区为对齐定位模式，不参与裁剪");
            }
            return 1;
        } catch (Exception e) {
            error(ctx, "启动失败：" + e.getMessage());
            return 0;
        }
    }

    private static int startFromRegion(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        try {
            LitematicSchematic s = PrinterManager.loadedSchematic();
            if (s == null) {
                throw new IllegalArgumentException("请先使用 /fakeplayerprint load <file> 加载投影");
            }
            RegionSelection sel = RegionManager.selection();
            if (!sel.complete()) {
                throw new IllegalArgumentException("没有完整选区；请先用 /fakeplayerprint pos1 与 pos2 框选，或使用 start <假人> <x> <y> <z>");
            }
            ServerLevel fakeLevel = requireFakeLevel(ctx, name);
            if (!sel.matchesDimension(fakeLevel)) {
                throw new IllegalArgumentException("选区与假人不在同一维度；请在假人所在维度重新框选");
            }
            BlockPos anchor;
            RegionClip clip;
            if (sel.mode() == RegionSelection.Mode.ALIGN) {
                anchor = sel.min();
                clip = null;
            } else {
                if (sel.origin() == null) {
                    throw new IllegalArgumentException("子区域模式需要投影原点：/fakeplayerprint region origin <x> <y> <z>，或使用 start <假人> <x> <y> <z> 指定原点");
                }
                anchor = sel.origin();
                clip = sel.clipFor(s, anchor);
                if (clip == null) {
                    throw new IllegalArgumentException("选区与投影范围没有交集");
                }
            }
            PrinterJob job = PrinterManager.startJob(name, anchor, clip);
            responseStart(ctx, job, anchor);
            if (sel.mode() == RegionSelection.Mode.ALIGN) {
                boolean matches = sel.sizeX() == s.sizeX() && sel.sizeY() == s.sizeY() && sel.sizeZ() == s.sizeZ();
                reply(ctx, "对齐定位：选区最小角作为投影原点；选区尺寸 " + sel.sizeX() + "×" + sel.sizeY() + "×" + sel.sizeZ()
                        + (matches ? "，与投影尺寸一致" : "，与投影尺寸不同（仍按完整投影打印）"));
            } else {
                reply(ctx, "子区域打印：投影原点 " + sel.origin().toShortString() + "，只打印/校验选区内目标");
            }
            return 1;
        } catch (Exception e) {
            error(ctx, "启动失败：" + e.getMessage());
            return 0;
        }
    }

    private static int clearAtCoords(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        BlockPos anchor = new BlockPos(
                IntegerArgumentType.getInteger(ctx, "x"),
                IntegerArgumentType.getInteger(ctx, "y"),
                IntegerArgumentType.getInteger(ctx, "z"));
        try {
            LitematicSchematic s = PrinterManager.loadedSchematic();
            if (s == null) {
                throw new IllegalArgumentException("指定坐标清场需要先 load 投影；如要清理纯选区请直接执行 /fakeplayerprint clear " + name);
            }
            RegionSelection sel = RegionManager.selection();
            RegionClip clip = null;
            if (sel.complete() && sel.mode() == RegionSelection.Mode.SUBSET) {
                ServerLevel fakeLevel = requireFakeLevel(ctx, name);
                if (!sel.matchesDimension(fakeLevel)) {
                    throw new IllegalArgumentException("选区与假人不在同一维度；请在假人所在维度重新框选");
                }
                clip = sel.clipFor(s, anchor);
                if (clip == null) {
                    throw new IllegalArgumentException("选区与按该锚点放置的投影没有交集");
                }
            }
            PrinterJob job = PrinterManager.startClearJob(name, anchor, clip);
            reply(ctx, "已启动假人 " + name + " 投影空气区挖掘清场（原点 " + job.anchor().toShortString()
                    + "，自上而下 Y=" + (job.anchor().getY() + job.clearMaxY())
                    + " → " + (job.anchor().getY() + job.clearMinY())
                    + "）；其他假人可用 /fakeplayerprint join <假人> " + name + " 协作分区挖掘");
            return 1;
        } catch (Exception e) {
            error(ctx, "启动清场失败：" + e.getMessage());
            return 0;
        }
    }

    private static int clearFromRegion(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        try {
            RegionSelection sel = RegionManager.selection();
            LitematicSchematic s = PrinterManager.loadedSchematic();
            if (!sel.complete()) {
                throw new IllegalArgumentException("没有完整选区；请先用 /fakeplayerprint pos1 与 pos2 框选，或使用 clear <假人> <x> <y> <z>");
            }
            ServerLevel fakeLevel = requireFakeLevel(ctx, name);
            if (!sel.matchesDimension(fakeLevel)) {
                throw new IllegalArgumentException("选区与假人不在同一维度；请在假人所在维度重新框选");
            }
            PrinterJob job;
            if (s != null && sel.mode() == RegionSelection.Mode.SUBSET && sel.origin() != null) {
                RegionClip clip = sel.clipFor(s, sel.origin());
                if (clip == null) {
                    throw new IllegalArgumentException("选区与投影范围没有交集");
                }
                job = PrinterManager.startClearJob(name, sel.origin(), clip);
                reply(ctx, "已启动假人 " + name + " 投影子区域空气清场（原点 " + sel.origin().toShortString()
                        + "，自上而下 Y=" + (job.anchor().getY() + job.clearMaxY())
                        + " → " + (job.anchor().getY() + job.clearMinY()) + "）");
            } else if (s != null && sel.mode() == RegionSelection.Mode.ALIGN) {
                job = PrinterManager.startClearJob(name, sel.min(), null);
                reply(ctx, "已启动假人 " + name + " 投影空气区挖掘清场（原点 " + sel.min().toShortString()
                        + "，自上而下 Y=" + (job.anchor().getY() + job.clearMaxY())
                        + " → " + (job.anchor().getY() + job.clearMinY()) + "）");
            } else {
                job = PrinterManager.startRegionClearJob(name, sel.min(), sel.max());
                reply(ctx, "已启动假人 " + name + " 选区全量挖掘清场（" + sel.min().toShortString()
                        + " → " + sel.max().toShortString() + "，尺寸 "
                        + sel.sizeX() + "×" + sel.sizeY() + "×" + sel.sizeZ() + "）");
            }
            reply(ctx, "其他假人可用 /fakeplayerprint join <假人> " + name + " 加入分区协作挖掘");
            return 1;
        } catch (Exception e) {
            error(ctx, "启动清场失败：" + e.getMessage());
            return 0;
        }
    }

    private static int startFromPlacement(CommandContext<CommandSourceStack> ctx, boolean clearOnly) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        BlockPos anchor = new BlockPos(
                IntegerArgumentType.getInteger(ctx, "x"),
                IntegerArgumentType.getInteger(ctx, "y"),
                IntegerArgumentType.getInteger(ctx, "z"));
        String rotRaw = StringArgumentType.getString(ctx, "rotation");
        String mirRaw = StringArgumentType.getString(ctx, "mirror");
        String file = StringArgumentType.getString(ctx, "file");
        try {
            net.minecraft.world.level.block.Rotation rotation = parseRotation(rotRaw);
            net.minecraft.world.level.block.Mirror mirror = parseMirror(mirRaw);
            PrinterJob job = PrinterManager.startFromPlacement(
                    ctx.getSource().getServer(), name, file, anchor, rotation, mirror, clearOnly);
            if (clearOnly) {
                reply(ctx, "已按 Litematica 投影位置启动清场：" + file
                        + " @ " + anchor.toShortString()
                        + "（旋转=" + rotation.name() + "，镜像=" + mirror.name() + "）");
            } else {
                responseStart(ctx, job, anchor);
                reply(ctx, "已自动同步 Litematica 投影位置：" + file
                        + "（旋转=" + rotation.name() + "，镜像=" + mirror.name() + "）");
            }
            return 1;
        } catch (Exception e) {
            error(ctx, (clearOnly ? "按投影位置清场失败：" : "按投影位置启动失败：") + e.getMessage());
            return 0;
        }
    }

    private static net.minecraft.world.level.block.Rotation parseRotation(String raw) {
        if (raw == null) return net.minecraft.world.level.block.Rotation.NONE;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "CLOCKWISE_90", "CW_90", "90" -> net.minecraft.world.level.block.Rotation.CLOCKWISE_90;
            case "CLOCKWISE_180", "CW_180", "180" -> net.minecraft.world.level.block.Rotation.CLOCKWISE_180;
            case "COUNTERCLOCKWISE_90", "CCW_90", "270" -> net.minecraft.world.level.block.Rotation.COUNTERCLOCKWISE_90;
            default -> net.minecraft.world.level.block.Rotation.NONE;
        };
    }

    private static net.minecraft.world.level.block.Mirror parseMirror(String raw) {
        if (raw == null) return net.minecraft.world.level.block.Mirror.NONE;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "LEFT_RIGHT" -> net.minecraft.world.level.block.Mirror.LEFT_RIGHT;
            case "FRONT_BACK" -> net.minecraft.world.level.block.Mirror.FRONT_BACK;
            default -> net.minecraft.world.level.block.Mirror.NONE;
        };
    }

    private static ServerLevel requireFakeLevel(CommandContext<CommandSourceStack> ctx, String name) {
        ServerPlayer player = ctx.getSource().getServer().getPlayerList().getPlayerByName(name);
        if (player == null) {
            throw new IllegalArgumentException("找不到玩家 " + name + "；请先用 Carpet 的 /player " + name + " spawn 生成假人");
        }
        if (!(player instanceof EntityPlayerMPFake)) {
            throw new IllegalArgumentException(name + " 不是 Carpet 假人（EntityPlayerMPFake）");
        }
        return (ServerLevel) player.level();
    }

    private static void responseStart(CommandContext<CommandSourceStack> ctx, PrinterJob job, BlockPos anchor) {
        LitematicSchematic s = job.schematic();
        BlockPos max = anchor.offset(s.sizeX() - 1, s.sizeY() - 1, s.sizeZ() - 1);
        reply(ctx, "假人 " + job.playerName() + " 开始打印 '" + s.name() + "'，锚点 " + anchor.toShortString()
                + "（投影最小角），尺寸 " + s.sizeX() + "×" + s.sizeY() + "×" + s.sizeZ());
        reply(ctx, "投影覆盖范围：" + boundsText(anchor, max) + "；朝向：不旋转");
        var order = dev.carpetlitematicaai.PrinterSettings.buildOrder();
        reply(ctx, "构建顺序：" + order.name()
                + (order.usesLayers()
                ? "（逐层校验" + (dev.carpetlitematicaai.PrinterSettings.verifyEachLayer() ? "开启" : "关闭") + "）"
                : "（全局顺序，最终全量校验）")
                + "；销毁/放置间隔 " + dev.carpetlitematicaai.PrinterSettings.placeDelayTicks()
                + " tick；红石防护 " + (dev.carpetlitematicaai.PrinterSettings.redstoneSafety() ? "开启" : "关闭")
                + "；流体权限 " + (dev.carpetlitematicaai.PrinterSettings.allowFluid() ? "开启" : "关闭"));
        RegionClip clip = job.regionClip();
        if (clip != null) {
            reply(ctx, "子区域裁剪：开启；局部范围 " + clip.describeLocal()
                    + "，世界范围 " + boundsText(anchor.offset(clip.minLocal()), anchor.offset(clip.maxLocal()))
                    + "；本次目标 " + job.scopedTotal() + "/" + s.totalBlocks());
        } else {
            reply(ctx, "子区域裁剪：关闭；本次目标 " + s.totalBlocks() + " 个");
        }
        if (!job.supplyPoints().isEmpty()) {
            SupplyPointManager.SupplyPoint first = job.supplyPoints().get(0);
            reply(ctx, "补给点：" + job.supplyPoints().size() + " 个，最近候选会按距离与库存自动选择；首个："
                    + first.label() + " @ " + first.pos().toShortString());
        }
        if (!s.warnings().isEmpty()) reply(ctx, "注意：投影含 " + s.warnings().size() + " 条加载警告/不支持项，status 会显示无法还原的方块");
        reply(ctx, "提示：主控假人需在打印区域附近（区块会按目标动态加载）；不要同时用 /player 控制这个假人。");
    }

    private static String boundsText(BlockPos min, BlockPos max) {
        return "[" + min.getX() + ".." + max.getX() + ", "
                + min.getY() + ".." + max.getY() + ", "
                + min.getZ() + ".." + max.getZ() + "]";
    }

    private static int setPosHere(CommandContext<CommandSourceStack> ctx, boolean first) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            error(ctx, "只有玩家才能用当前位置设置选区点；请提供 x y z 坐标");
            return 0;
        }
        setSelectionPoint(ctx, first, (ServerLevel) player.level(), player.blockPosition());
        return 1;
    }

    private static int setPosCoords(CommandContext<CommandSourceStack> ctx, boolean first) {
        ServerLevel level = ctx.getSource().getLevel();
        BlockPos pos = new BlockPos(
                IntegerArgumentType.getInteger(ctx, "x"),
                IntegerArgumentType.getInteger(ctx, "y"),
                IntegerArgumentType.getInteger(ctx, "z"));
        setSelectionPoint(ctx, first, level, pos);
        return 1;
    }

    private static void setSelectionPoint(CommandContext<CommandSourceStack> ctx, boolean first,
                                          ServerLevel level, BlockPos pos) {
        RegionSelection sel = RegionManager.selection();
        sel.setPoint(level.dimension(), first, pos);
        reply(ctx, "已设置 pos" + (first ? "1" : "2") + "：" + pos.toShortString()
                + "（维度 " + level.dimension().identifier() + "）");
        if (sel.complete()) {
            reply(ctx, "当前选区：" + boundsText(sel.min(), sel.max())
                    + "，尺寸 " + sel.sizeX() + "×" + sel.sizeY() + "×" + sel.sizeZ()
                    + "，模式 " + modeText(sel.mode()));
        } else {
            reply(ctx, "选区尚未完整，还需要设置 " + (sel.pos1() == null ? "pos1" : "pos2"));
        }
    }

    private static String modeText(RegionSelection.Mode mode) {
        return mode == RegionSelection.Mode.ALIGN ? "对齐定位" : "子区域裁剪";
    }

    private static int regionInfo(CommandContext<CommandSourceStack> ctx) {
        RegionSelection sel = RegionManager.selection();
        if (sel.dimension() == null) {
            reply(ctx, "尚未设置选区。使用 /fakeplayerprint pos1 与 pos2 框选。");
            return 1;
        }
        reply(ctx, "选区维度：" + sel.dimension().identifier());
        reply(ctx, "pos1：" + (sel.pos1() == null ? "未设置" : sel.pos1().toShortString())
                + "；pos2：" + (sel.pos2() == null ? "未设置" : sel.pos2().toShortString()));
        reply(ctx, "选区模式：" + modeText(sel.mode())
                + "；投影原点：" + (sel.origin() == null ? "未设置" : sel.origin().toShortString()));
        if (!sel.complete()) {
            reply(ctx, "选区尚未完整，还需要设置 " + (sel.pos1() == null ? "pos1" : "pos2"));
            return 1;
        }
        reply(ctx, "范围：" + boundsText(sel.min(), sel.max())
                + "；尺寸：" + sel.sizeX() + "×" + sel.sizeY() + "×" + sel.sizeZ()
                + "；体积：" + sel.volume() + "；朝向：不旋转");

        LitematicSchematic s = PrinterManager.loadedSchematic();
        if (s == null) {
            reply(ctx, "尚未加载投影，无法比较尺寸或统计选区内目标。");
            return 1;
        }
        boolean matches = sel.sizeX() == s.sizeX() && sel.sizeY() == s.sizeY() && sel.sizeZ() == s.sizeZ();
        reply(ctx, "已加载投影尺寸：" + s.sizeX() + "×" + s.sizeY() + "×" + s.sizeZ()
                + (matches ? "（与选区尺寸匹配）" : "（与选区尺寸不匹配）"));
        BlockPos anchor;
        if (sel.mode() == RegionSelection.Mode.SUBSET) {
            anchor = sel.origin();
            if (anchor == null) {
                reply(ctx, "子区域模式需要投影原点：/fakeplayerprint region origin <x> <y> <z>，或使用 start <假人> <x> <y> <z>");
                return 1;
            }
        } else {
            anchor = sel.min();
        }
        BlockPos projectionMax = anchor.offset(s.sizeX() - 1, s.sizeY() - 1, s.sizeZ() - 1);
        reply(ctx, "投影覆盖范围（按该原点）：" + boundsText(anchor, projectionMax));
        reply(ctx, "选区内投影目标方块：" + countTargets(sel, anchor, s)
                + (sel.mode() == RegionSelection.Mode.SUBSET ? "（子区域裁剪将只处理这些目标）" : "（对齐定位仍打印完整投影）"));
        return 1;
    }

    private static int regionClear(CommandContext<CommandSourceStack> ctx) {
        RegionManager.reset();
        reply(ctx, "已清空选区，并恢复对齐定位模式。");
        return 1;
    }

    private static int regionPreview(CommandContext<CommandSourceStack> ctx) {
        RegionSelection sel = RegionManager.selection();
        if (!sel.complete()) {
            error(ctx, "选区尚未完整，无法预览。请先用 pos1 / pos2 框选。");
            return 0;
        }
        ServerLevel level = ctx.getSource().getServer().getLevel(sel.dimension());
        if (level == null) {
            error(ctx, "选区所在维度尚未加载");
            return 0;
        }
        drawSelectionBox(level, sel.min(), sel.max());
        if (sel.origin() != null) {
            BlockPos origin = sel.origin();
            level.sendParticles(ParticleTypes.END_ROD, origin.getX() + 0.5, origin.getY() + 0.5, origin.getZ() + 0.5,
                    3, 0.1, 0.1, 0.1, 0.0);
        }
        reply(ctx, "已发送选区边框粒子（绿色）；投影原点（若已设置）用 END_ROD 标记。");
        return 1;
    }

    private static int regionMode(CommandContext<CommandSourceStack> ctx, RegionSelection.Mode mode) {
        RegionSelection sel = RegionManager.selection();
        sel.setMode(mode);
        if (mode == RegionSelection.Mode.ALIGN) {
            reply(ctx, "选区模式：对齐定位。start <假人> 会使用选区最小角作为投影原点，打印完整投影。");
        } else {
            reply(ctx, "选区模式：子区域裁剪。start <假人> 只打印选区内目标；请先设置 pos1/pos2 与 region origin，或使用 start <假人> <x> <y> <z> 指定投影原点。");
        }
        return 1;
    }

    private static int originInfo(CommandContext<CommandSourceStack> ctx) {
        RegionSelection sel = RegionManager.selection();
        if (sel.origin() == null) {
            reply(ctx, "尚未设置投影原点。使用 /fakeplayerprint region origin <x> <y> <z>。");
        } else {
            reply(ctx, "投影原点：" + sel.origin().toShortString() + "（维度 "
                    + (sel.dimension() == null ? "未知" : sel.dimension().identifier()) + "）");
        }
        return 1;
    }

    private static int originSet(CommandContext<CommandSourceStack> ctx) {
        RegionSelection sel = RegionManager.selection();
        ServerLevel level = ctx.getSource().getLevel();
        if ((sel.pos1() != null || sel.pos2() != null)
                && sel.dimension() != null && !sel.matchesDimension(level)) {
            error(ctx, "选区与投影原点必须在同一维度；请先在当前维度重新框选");
            return 0;
        }
        BlockPos pos = new BlockPos(
                IntegerArgumentType.getInteger(ctx, "x"),
                IntegerArgumentType.getInteger(ctx, "y"),
                IntegerArgumentType.getInteger(ctx, "z"));
        sel.setOrigin(level.dimension(), pos);
        reply(ctx, "已设置投影原点：" + pos.toShortString() + "（用于子区域裁剪；可用 region mode subset 启用）");
        return 1;
    }

    private static int countTargets(RegionSelection sel, BlockPos anchor, LitematicSchematic s) {
        int count = 0;
        for (BlockTarget target : s.targets().values()) {
            BlockPos world = s.toWorld(anchor, target);
            if (sel.contains(world)) count++;
        }
        return count;
    }

    private static void drawSelectionBox(ServerLevel level, BlockPos min, BlockPos max) {
        List<Integer> xs = sampleAxis(min.getX(), max.getX());
        List<Integer> ys = sampleAxis(min.getY(), max.getY());
        List<Integer> zs = sampleAxis(min.getZ(), max.getZ());
        int[] yCorners = {min.getY(), max.getY()};
        int[] zCorners = {min.getZ(), max.getZ()};
        int[] xCorners = {min.getX(), max.getX()};
        for (int x : xs) {
            for (int y : yCorners) {
                for (int z : zCorners) sendParticle(level, x, y, z);
            }
        }
        for (int y : ys) {
            for (int x : xCorners) {
                for (int z : zCorners) sendParticle(level, x, y, z);
            }
        }
        for (int z : zs) {
            for (int x : xCorners) {
                for (int y : yCorners) sendParticle(level, x, y, z);
            }
        }
    }

    private static List<Integer> sampleAxis(int min, int max) {
        List<Integer> values = new ArrayList<>();
        long span = (long) max - (long) min;
        long step = Math.max(1L, span / 64L);
        for (long v = min; v <= max; v += step) values.add((int) v);
        if (values.isEmpty() || values.get(values.size() - 1) != max) values.add(max);
        return values;
    }

    private static void sendParticle(ServerLevel level, int x, int y, int z) {
        level.sendParticles(ParticleTypes.HAPPY_VILLAGER,
                x + 0.5, y + 0.5, z + 0.5, 1, 0.0, 0.0, 0.0, 0.0);
    }

    private static int supplyAdd(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        BlockPos pos = new BlockPos(
                IntegerArgumentType.getInteger(ctx, "x"),
                IntegerArgumentType.getInteger(ctx, "y"),
                IntegerArgumentType.getInteger(ctx, "z"));
        String label;
        try {
            label = StringArgumentType.getString(ctx, "label");
        } catch (IllegalArgumentException ignored) {
            label = "";
        }
        SupplyPointManager.SupplyPoint point = PrinterManager.addSupply(name, pos, label);
        List<SupplyPointManager.SupplyPoint> points = PrinterManager.supplyPoints(name);
        reply(ctx, "已为假人 " + name + " 添加补给点 #" + (points.indexOf(point) + 1)
                + " " + point.label() + " @ " + point.pos().toShortString());
        return 1;
    }

    private static int supplyList(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        List<SupplyPointManager.SupplyPoint> points = PrinterManager.supplyPoints(name);
        if (points.isEmpty()) {
            reply(ctx, "假人 " + name + " 还没有补给点；使用 /fakeplayerprint supply add " + name
                    + " <x> <y> <z> [label]");
            return 1;
        }
        reply(ctx, "假人 " + name + " 的补给点（搜索半径 "
                + dev.carpetlitematicaai.PrinterSettings.supplySearchRadius() + "）：");
        for (int i = 0; i < points.size(); i++) {
            SupplyPointManager.SupplyPoint point = points.get(i);
            reply(ctx, "  #" + (i + 1) + " " + point.label() + " @ " + point.pos().toShortString());
        }
        return 1;
    }

    private static int supplyRemove(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        String target = StringArgumentType.getString(ctx, "indexOrLabel");
        boolean removed = PrinterManager.removeSupply(name, target);
        if (!removed) {
            error(ctx, "假人 " + name + " 没有补给点 '" + target + "'；可用 supply list " + name + " 查看");
            return 0;
        }
        reply(ctx, "已移除假人 " + name + " 的补给点 '" + target + "'");
        return 1;
    }

    private static int supply(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        BlockPos pos = new BlockPos(
                IntegerArgumentType.getInteger(ctx, "x"),
                IntegerArgumentType.getInteger(ctx, "y"),
                IntegerArgumentType.getInteger(ctx, "z"));
        boolean applied = PrinterManager.setSupply(name, pos);
        PrinterJob job = PrinterManager.getJob(name);
        ServerLevel level = job != null ? job.level() : ctx.getSource().getLevel();
        boolean container = level.isLoaded(pos) && level.getBlockEntity(pos) instanceof Container;
        reply(ctx, (applied ? "已设置假人 " + name + " 的默认补给点（旧版单点语法，会替换现有多点列表）"
                : "已设置假人 " + name + " 的默认补给点（旧版单点语法，start 时生效）")
                + "：" + pos.toShortString());
        reply(ctx, container ? "该坐标当前是容器。" : "警告：该坐标当前不是已加载的容器（箱子/潜影盒）；补货时会再次检查。");
        return 1;
    }

    private static int verify(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        PrinterJob job = PrinterManager.getJob(name);
        if (job == null) {
            error(ctx, "假人 " + name + " 没有打印任务");
            return 0;
        }
        Integer layerY = null;
        try {
            layerY = ctx.getArgument("layerY", Integer.class);
        } catch (IllegalArgumentException ignored) {
        }
        Integer requested = layerY;
        try {
            if (layerY != null) {
                // 优先按世界 Y 解释；若明显越界但落在 [0, sizeY-1]，则视为相对层索引
                int minY = job.anchor().getY();
                int maxY = minY + job.schematic().sizeY() - 1;
                if (layerY < minY || layerY > maxY) {
                    if (layerY >= 0 && layerY < job.schematic().sizeY()) {
                        requested = minY + layerY;
                        reply(ctx, "输入 " + layerY + " 不在世界 Y 范围，按相对层索引解释为 Y=" + requested);
                    }
                }
            }
            PrinterJob.VerifyReport report = job.verifyManually(requested);
            String where = report.layerIndex() < 0 ? "全部层" : ("层 " + (report.layerIndex() + 1)
                    + " (Y=" + (job.anchor().getY() + report.layerIndex()) + ")");
            reply(ctx, "校验 " + name + " 的" + where + "：HARD=" + report.hard() + "，SOFT=" + report.soft());
            for (String sample : report.samples()) reply(ctx, "  - " + sample);
            reply(ctx, "注：校验会跳过仍在等待/明确延后的目标；最终完成判定会再看全部目标。");
            return report.hard() == 0 ? 1 : 0;
        } catch (Exception e) {
            error(ctx, "校验失败：" + e.getMessage());
            return 0;
        }
    }

    private static int status(CommandContext<CommandSourceStack> ctx, String name) {
        if (name != null) {
            PrinterJob job = PrinterManager.getJob(name);
            if (job == null) {
                if (PrinterManager.hasPendingTask(name)) {
                    reply(ctx, "假人 " + name + " 有已保存的打印任务；使用 /fakeplayerprint resume " + name + " 恢复。");
                    return 1;
                }
                error(ctx, "假人 " + name + " 没有打印任务");
                return 0;
            }
            for (String line : job.statusLines()) reply(ctx, line);
            return 1;
        }
        if (PrinterManager.loadedSchematic() == null) {
            reply(ctx, "尚未加载投影。使用 /fakeplayerprint load <file>；投影目录（优先 Litematica）："
                    + PrinterManager.litematicaSchematicsDir() + "，备用：" + PrinterManager.schematicsDir());
            List<String> files = PrinterManager.listSchematics();
            reply(ctx, files.isEmpty() ? "投影目录为空。" : "可用文件：" + String.join(", ", files.stream().limit(10).toList())
                    + (files.size() > 10 ? " ...（共 " + files.size() + " 个）" : ""));
        } else {
            LitematicSchematic s = PrinterManager.loadedSchematic();
            reply(ctx, "当前投影：'" + s.name() + "'（" + PrinterManager.loadedFileName() + "），"
                    + s.sizeX() + "×" + s.sizeY() + "×" + s.sizeZ() + "，非空气方块 " + s.totalBlocks());
            reply(ctx, "红石：" + String.join("；", PrinterManager.loadedAnalysis().warnings()));
            if (!PrinterManager.previewNote().isBlank()) reply(ctx, "流体：" + PrinterManager.previewNote());
        }
        if (PrinterManager.jobs().isEmpty()) {
            reply(ctx, "没有打印任务。");
        } else {
            reply(ctx, "任务列表：");
            for (PrinterJob job : PrinterManager.jobs()) {
                List<String> lines = job.statusLines();
                reply(ctx, "  - " + job.playerName() + "：" + lines.get(0)
                        + (job.collab() != null ? "；协作=" + job.collabStateName() : "")
                        + (lines.size() > 1 ? "；" + lines.get(1) : ""));
            }
        }
        if (!PrinterManager.pendingTaskNames().isEmpty()) {
            reply(ctx, "已保存、可恢复的任务：" + String.join("，", PrinterManager.pendingTaskNames())
                    + "；使用 /fakeplayerprint resume <假人>");
        }
        return 1;
    }

    private static int preview(CommandContext<CommandSourceStack> ctx, String name) {
        LitematicSchematic schematic = PrinterManager.loadedSchematic();
        if (schematic == null) {
            error(ctx, "请先使用 /fakeplayerprint load <file> 加载投影");
            return 0;
        }
        ServerLevel level = ctx.getSource().getLevel();
        ServerPlayer player = null;
        if (name != null) {
            player = ctx.getSource().getServer().getPlayerList().getPlayerByName(name);
            if (player == null) {
                error(ctx, "找不到玩家 " + name + "；请先 /player " + name + " spawn");
                return 0;
            }
            if (!(player instanceof EntityPlayerMPFake)) {
                error(ctx, name + " 不是 Carpet 假人");
                return 0;
            }
            level = (ServerLevel) player.level();
        } else {
            player = ctx.getSource().getPlayer();
        }
        RegionSelection sel = RegionManager.selection();
        BlockPos anchor = null;
        RegionClip clip = null;
        if (sel.complete() && sel.matchesDimension(level)) {
            if (sel.mode() == RegionSelection.Mode.ALIGN) {
                anchor = sel.min();
            } else {
                if (sel.origin() == null) {
                    error(ctx, "子区域模式需要投影原点：/fakeplayerprint region origin <x> <y> <z>");
                    return 0;
                }
                anchor = sel.origin();
                clip = sel.clipFor(schematic, anchor);
                if (clip == null) {
                    error(ctx, "选区与按该原点放置的投影没有交集");
                    return 0;
                }
            }
        } else if (name != null && sel.complete()) {
            error(ctx, "选区与假人不在同一维度；无法据此预览");
            return 0;
        } else if (player != null) {
            // 没有选区时，用假人/执行者当前位置作为预览锚点；只影响流体与材料核对，不启动任务。
            anchor = player.blockPosition();
        }
        for (String line : PrintPreview.lines(schematic, PrinterManager.loadedAnalysis(),
                level, anchor, clip, player)) {
            reply(ctx, line);
        }
        return 1;
    }

    private static int gui(CommandContext<CommandSourceStack> ctx, String name) {
        PrinterJob job = PrinterManager.getJob(name);
        if (job == null) {
            if (PrinterManager.hasPendingTask(name)) {
                replyComponent(ctx, Component.literal("已保存任务 " + name + "  ")
                        .append(guiButton("[恢复]", "/fakeplayerprint resume " + name, ChatFormatting.GREEN))
                        .append(Component.literal(" "))
                        .append(guiButton("[状态]", "/fakeplayerprint status " + name, ChatFormatting.GRAY)));
                return 1;
            }
            error(ctx, "假人 " + name + " 没有打印任务");
            return 0;
        }
        List<String> lines = job.statusLines();
        replyComponent(ctx, Component.literal("—— " + name + " 打印面板 ——").withStyle(ChatFormatting.GOLD));
        for (int i = 0; i < Math.min(4, lines.size()); i++) {
            reply(ctx, lines.get(i));
        }
        boolean running = job.state() == PrinterJob.State.RUNNING;
        boolean paused = job.state() == PrinterJob.State.PAUSED;
        MutableComponent actions = Component.literal("操作：");
        if (running) {
            actions = actions.append(guiButton("[暂停]", "/fakeplayerprint pause " + name, ChatFormatting.YELLOW))
                    .append(Component.literal(" "));
        } else if (paused) {
            actions = actions.append(guiButton("[继续]", "/fakeplayerprint resume " + name, ChatFormatting.GREEN))
                    .append(Component.literal(" "));
        }
        actions = actions.append(guiButton("[校验]", "/fakeplayerprint verify " + name, ChatFormatting.AQUA))
                .append(Component.literal(" "))
                .append(guiButton("[状态]", "/fakeplayerprint status " + name, ChatFormatting.GRAY))
                .append(Component.literal(" "))
                .append(guiButton("[停止]", "/fakeplayerprint stop " + name, ChatFormatting.RED));
        replyComponent(ctx, actions);
        return 1;
    }

    private static Component guiButton(String label, String command, ChatFormatting color) {
        return Component.literal(label).withStyle(color)
                .withStyle(style -> style.withClickEvent(new ClickEvent.RunCommand(command)));
    }

    private static int pauseResume(CommandContext<CommandSourceStack> ctx, boolean resume) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        boolean ok = false;
        if (resume) {
            ok = PrinterManager.resumeJob(name);
            if (!ok && PrinterManager.hasPendingTask(name)) {
                try {
                    PrinterJob recovered = PrinterManager.resumeSavedTask(name);
                    reply(ctx, "已从存档恢复并继续 " + name + " 的打印任务（投影 "
                            + recovered.schematic().fileName() + "，锚点 " + recovered.anchor().toShortString() + "）");
                    return 1;
                } catch (Exception e) {
                    error(ctx, "恢复存档任务失败：" + e.getMessage());
                    return 0;
                }
            }
        } else {
            ok = PrinterManager.pauseJob(name);
        }
        if (!ok) {
            error(ctx, "无法" + (resume ? "恢复" : "暂停") + " " + name + "：没有对应的" + (resume ? "已暂停" : "运行中") + "任务");
            return 0;
        }
        reply(ctx, (resume ? "已恢复 " : "已暂停 ") + name + " 的打印任务");
        return 1;
    }

    private static int stop(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "fakeplayerName");
        PrinterJob job = PrinterManager.getJob(name);
        if (job != null && job.state() != PrinterJob.State.DONE && job.state() != PrinterJob.State.DONE_WITH_WARNINGS
                && job.state() != PrinterJob.State.BLOCKED) {
            reply(ctx, "任务在完成前被停止；临时脚手架会被立即回收，动态区块票据也会释放。");
        }
        if (!PrinterManager.stopJob(name)) {
            error(ctx, "假人 " + name + " 没有打印任务");
            return 0;
        }
        reply(ctx, "已停止并移除假人 " + name + " 的打印任务");
        return 1;
    }
}
