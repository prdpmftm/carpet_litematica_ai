package dev.carpetlitematicaai.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * 仿 Litematica 风格的快捷操作面板（深色半透明底 + 青蓝细边框 + 顶部分页标签）。
 * 支持在线假人一键切换、本地投影目录浏览/筛选选择、选区定位与常用 Carpet 规则切换。
 * 所有按钮通过标准 /fakeplayerprint、/player、/carpet 指令驱动服务端，无需额外网络包。
 */
public final class PrinterQuickScreen extends Screen {
    private enum Tab {
        TASK("任务控制"),
        SCHEMATICS("投影选择"),
        REGION("选区定位"),
        RULES("规则配置");

        final String label;
        Tab(String label) { this.label = label; }
    }

    private static final int SCHEMATICS_PER_PAGE = 6;

    private static Tab activeTab = Tab.TASK;
    private static boolean fakeplayerInitialized = false;
    private static String lastFakeplayer = "Builder";
    private static String lastSchematic = "";
    private static String lastHost = "";
    private static String lastSearch = "";

    private final Screen parent;
    private EditBox fakeplayerBox;
    private EditBox schematicBox;
    private EditBox hostBox;
    private EditBox searchBox;
    private List<String> onlinePlayers = List.of();
    private List<String> allSchematics = List.of();
    private boolean schematicsLoaded = false;
    private boolean restoreSearchFocus = false;
    private int schematicsPerPage = SCHEMATICS_PER_PAGE;
    private int schematicPage = 0;
    private int schematicPageBarY = 0;
    private LitematicaBridge.PlacementInfo standingPlacement;
    private String feedback = "提示：点击任意按钮将自动发送对应指令";

    private int panelLeft;
    private int panelTop;
    private int panelWidth;
    private int panelHeight;

    public PrinterQuickScreen() {
        this(null);
    }

    public PrinterQuickScreen(Screen parent) {
        super(Component.literal("Carpet Litematica AI - 快捷控制"));
        this.parent = parent;
    }

    /** 供 /fpgo、/fpclear 读取当前选中的假人名（默认取最近选择或首个在线假人）。 */
    public static String resolveActiveFakeplayer(net.minecraft.client.Minecraft mc) {
        if (lastFakeplayer != null && !lastFakeplayer.isBlank()) {
            return lastFakeplayer.trim();
        }
        if (mc != null && mc.player != null && mc.player.connection != null) {
            String self = mc.player.getGameProfile().name();
            for (PlayerInfo info : mc.player.connection.getOnlinePlayers()) {
                String name = info.getProfile().name();
                if (name != null && !name.isBlank() && !name.equals(self)) {
                    return name;
                }
            }
        }
        return "Builder";
    }

    @Override
    protected void init() {
        refreshOnlinePlayers();
        if (!schematicsLoaded) {
            refreshSchematics();
            schematicsLoaded = true;
        }
        standingPlacement = LitematicaBridge.findPlacementAt(minecraft, playerPos());
        if (standingPlacement != null && lastSchematic.isEmpty()) {
            lastSchematic = standingPlacement.schematicRelativePath();
        }

        // 仅在首次打开或假人名为空时自动预选第一个在线假人，不覆盖用户手动选中的 "Builder"
        if ((!fakeplayerInitialized || lastFakeplayer.isEmpty()) && !onlinePlayers.isEmpty()) {
            lastFakeplayer = onlinePlayers.get(0);
        }
        fakeplayerInitialized = true;

        this.panelWidth = Math.max(240, Math.min(412, this.width - 16));
        this.panelHeight = Math.min(248, Math.max(206, this.height - 8));
        this.panelLeft = Math.max(0, (this.width - panelWidth) / 2);
        this.panelTop = Math.max(0, (this.height - panelHeight) / 2);
        this.schematicsPerPage = Math.max(3, Math.min(SCHEMATICS_PER_PAGE, (this.panelHeight - 128) / 20));

        int x = panelLeft + 10;
        int innerW = panelWidth - 20;
        int gap = 4;

        // 顶部 Litematica 风格 4 分页标签栏
        int tabY = panelTop + 24;
        Tab[] tabs = Tab.values();
        int tabW = (innerW - gap * (tabs.length - 1)) / tabs.length;
        for (int i = 0; i < tabs.length; i++) {
            Tab tab = tabs[i];
            int w = (i == tabs.length - 1) ? (innerW - (tabW + gap) * i) : tabW;
            String label = (tab == activeTab ? "▶ " : "") + tab.label;
            Button tabBtn = Button.builder(Component.literal(label), b -> {
                if (activeTab != tab) {
                    activeTab = tab;
                    rebuildWidgets();
                }
            }).bounds(x + (tabW + gap) * i, tabY, w, 18).build();
            tabBtn.active = (tab != activeTab);
            addRenderableWidget(tabBtn);
        }

        int contentY = tabY + 26;
        switch (activeTab) {
            case TASK -> initTaskTab(x, contentY, innerW, gap);
            case SCHEMATICS -> initSchematicsTab(x, contentY, innerW, gap);
            case REGION -> initRegionTab(x, contentY, innerW, gap);
            case RULES -> initRulesTab(x, contentY, innerW, gap);
        }

        // 底部关闭按钮
        int closeW = 72;
        addRenderableWidget(Button.builder(Component.literal("关闭"), b -> onClose())
                .bounds(panelLeft + panelWidth - closeW - 10, panelTop + panelHeight - 24, closeW, 18).build());
    }

    private void initTaskTab(int x, int y, int innerW, int gap) {
        // 第 1 行：假人选择器（◀ + 输入框 + ▶）+ 投影选择器（◀ + 输入框 + ▶ + 加载）
        int arrowW = 16;
        int nameBoxW = 68;
        int loadBtnW = 48;
        int leftBlockW = arrowW + nameBoxW + arrowW;
        int fileBoxW = Math.max(32, innerW - leftBlockW - gap * 2 - arrowW * 2 - loadBtnW);

        addRenderableWidget(Button.builder(Component.literal("◀"), b -> cycleFakeplayer(-1))
                .bounds(x, y, arrowW, 18).build());
        fakeplayerBox = new EditBox(this.font, x + arrowW, y, nameBoxW, 18, Component.literal("假人名"));
        fakeplayerBox.setMaxLength(32);
        fakeplayerBox.setValue(lastFakeplayer);
        fakeplayerBox.setHint(Component.literal("假人名"));
        fakeplayerBox.setResponder(v -> lastFakeplayer = v.trim());
        addRenderableWidget(fakeplayerBox);
        addRenderableWidget(Button.builder(Component.literal("▶"), b -> cycleFakeplayer(1))
                .bounds(x + arrowW + nameBoxW, y, arrowW, 18).build());

        int fx = x + leftBlockW + gap;
        addRenderableWidget(Button.builder(Component.literal("◀"), b -> cycleSchematic(-1))
                .bounds(fx, y, arrowW, 18).build());
        schematicBox = new EditBox(this.font, fx + arrowW, y, fileBoxW, 18, Component.literal("投影文件名"));
        schematicBox.setMaxLength(128);
        schematicBox.setValue(lastSchematic);
        schematicBox.setHint(Component.literal("投影文件 (.litematic)"));
        schematicBox.setResponder(v -> lastSchematic = v.trim());
        addRenderableWidget(schematicBox);
        addRenderableWidget(Button.builder(Component.literal("▶"), b -> cycleSchematic(1))
                .bounds(fx + arrowW + fileBoxW, y, arrowW, 18).build());

        addRenderableWidget(Button.builder(Component.literal("加载"), b -> {
            String file = schematicBox.getValue().trim();
            if (file.isEmpty()) {
                feedback = "请先选择或填写投影文件名（可切到「投影选择」页）";
                return;
            }
            sendCmd("fakeplayerprint load " + file);
        }).bounds(fx + arrowW * 2 + fileBoxW + gap, y, loadBtnW, 18).build());

        // 第 2 行：协作主机选择器（输入框 + 选）+ 假人准备按钮
        y += 24;
        int hostBoxW = 76;
        int pickHostW = 24;
        hostBox = new EditBox(this.font, x, y, hostBoxW, 18, Component.literal("协作主机"));
        hostBox.setMaxLength(32);
        hostBox.setValue(lastHost);
        hostBox.setHint(Component.literal("协作主机"));
        hostBox.setResponder(v -> lastHost = v.trim());
        addRenderableWidget(hostBox);
        addRenderableWidget(Button.builder(Component.literal("选"), b -> cycleHost())
                .bounds(x + hostBoxW, y, pickHostW, 18).build());

        int bx = x + hostBoxW + pickHostW + gap;
        int remainW = innerW - hostBoxW - pickHostW - gap;
        int btn3W = (remainW - gap * 2) / 3;
        addRenderableWidget(Button.builder(Component.literal("生成假人"), b -> withFake(n -> sendCmd("player " + n + " spawn")))
                .bounds(bx, y, btn3W, 18).build());
        addRenderableWidget(Button.builder(Component.literal("传到我这"), b -> withFake(n -> {
            if (minecraft != null && minecraft.player != null) {
                sendCmd("tp " + n + " " + minecraft.player.getGameProfile().name());
            }
        })).bounds(bx + btn3W + gap, y, btn3W, 18).build());
        addRenderableWidget(Button.builder(Component.literal("加入协作"), b -> withFake(n -> {
            String host = hostBox.getValue().trim();
            if (host.isEmpty()) {
                feedback = "请先选择或填写协作主控假人名";
                return;
            }
            sendCmd("fakeplayerprint join " + n + " " + host);
        })).bounds(bx + (btn3W + gap) * 2, y, remainW - (btn3W + gap) * 2, 18).build());

        // 主任务控制（4 行）
        int col4 = (innerW - gap * 3) / 4;
        y += 32;
        addRenderableWidget(Button.builder(Component.literal("投影内启动"), b -> withFake(n -> {
            LitematicaBridge.PlacementInfo info = LitematicaBridge.findPlacementAt(minecraft, playerPos());
            if (info != null) {
                standingPlacement = info;
                BlockPos min = info.minPos();
                sendCmd("fakeplayerprint place " + n + " "
                        + min.getX() + " " + min.getY() + " " + min.getZ() + " "
                        + info.rotation().name() + " " + info.mirror().name() + " "
                        + info.schematicRelativePath());
            } else {
                List<LitematicaBridge.PlacementInfo> all = LitematicaBridge.readAllPlacements(minecraft, playerPos());
                if (!all.isEmpty()) {
                    LitematicaBridge.PlacementInfo first = all.get(0);
                    feedback = "你未站在投影范围内（已放置投影在 " + first.minPos().toShortString() + "）";
                } else {
                    sendCmd("fakeplayerprint start " + n);
                }
            }
        })).bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("脚下启动"), b -> withFake(n -> {
            BlockPos p = playerPos();
            if (p != null) sendCmd("fakeplayerprint start " + n + " " + p.getX() + " " + p.getY() + " " + p.getZ());
        })).bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("暂停任务"), b -> withFake(n -> sendCmd("fakeplayerprint pause " + n)))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("继续任务"), b -> withFake(n -> sendCmd("fakeplayerprint resume " + n)))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 22;
        addRenderableWidget(Button.builder(Component.literal("停止任务"), b -> withFake(n -> sendCmd("fakeplayerprint stop " + n)))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("查看状态"), b -> withFake(n -> sendCmd("fakeplayerprint status " + n)))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("手动校验"), b -> withFake(n -> sendCmd("fakeplayerprint verify " + n)))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("打印预览"), b -> withFake(n -> sendCmd("fakeplayerprint preview " + n)))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 22;
        int col2 = (innerW - gap) / 2;
        addRenderableWidget(Button.builder(Component.literal("添加脚下为补给点"), b -> withFake(n -> {
            BlockPos p = playerPos();
            if (p != null) sendCmd("fakeplayerprint supply add " + n + " " + p.getX() + " " + p.getY() + " " + p.getZ());
        })).bounds(x, y, col2, 18).build());
        addRenderableWidget(Button.builder(Component.literal("查看补给点列表"), b -> withFake(n -> sendCmd("fakeplayerprint supply list " + n)))
                .bounds(x + col2 + gap, y, innerW - col2 - gap, 18).build());

        y += 22;
        addRenderableWidget(Button.builder(Component.literal("投影内清场"), b -> withFake(n -> {
            LitematicaBridge.PlacementInfo info = LitematicaBridge.findPlacementAt(minecraft, playerPos());
            if (info != null) {
                standingPlacement = info;
                BlockPos min = info.minPos();
                sendCmd("fakeplayerprint placeclear " + n + " "
                        + min.getX() + " " + min.getY() + " " + min.getZ() + " "
                        + info.rotation().name() + " " + info.mirror().name() + " "
                        + info.schematicRelativePath());
            } else {
                List<LitematicaBridge.PlacementInfo> all = LitematicaBridge.readAllPlacements(minecraft, playerPos());
                if (!all.isEmpty()) {
                    LitematicaBridge.PlacementInfo first = all.get(0);
                    feedback = "你未站在投影范围内（已放置投影在 " + first.minPos().toShortString() + "）";
                } else {
                    sendCmd("fakeplayerprint clear " + n);
                }
            }
        })).bounds(x, y, col2, 18).build());
        addRenderableWidget(Button.builder(Component.literal("脚下清场 (已加载投影)"), b -> withFake(n -> {
            BlockPos p = playerPos();
            if (p != null) sendCmd("fakeplayerprint clear " + n + " " + p.getX() + " " + p.getY() + " " + p.getZ());
        })).bounds(x + col2 + gap, y, innerW - col2 - gap, 18).build());
    }

    private void initSchematicsTab(int x, int y, int innerW, int gap) {
        // 搜索框 + 刷新 + 查服务端列表
        int refreshW = 46;
        int srvW = 76;
        int searchW = innerW - refreshW - srvW - gap * 2;

        searchBox = new EditBox(this.font, x, y, searchW, 18, Component.literal("搜索投影"));
        searchBox.setMaxLength(64);
        searchBox.setValue(lastSearch);
        searchBox.setHint(Component.literal("输入关键词筛选 .litematic"));
        searchBox.setResponder(v -> {
            if (!v.equals(lastSearch)) {
                lastSearch = v;
                schematicPage = 0;
                restoreSearchFocus = true;
                rebuildWidgets();
            }
        });
        addRenderableWidget(searchBox);
        if (restoreSearchFocus) {
            restoreSearchFocus = false;
            setFocused(searchBox);
            searchBox.setFocused(true);
        }

        addRenderableWidget(Button.builder(Component.literal("刷新"), b -> {
            refreshSchematics();
            schematicPage = 0;
            feedback = "已刷新本地投影目录：共 " + allSchematics.size() + " 个文件";
            rebuildWidgets();
        }).bounds(x + searchW + gap, y, refreshW, 18).build());

        addRenderableWidget(Button.builder(Component.literal("服务端列表"), b -> sendCmd("fakeplayerprint status"))
                .bounds(x + searchW + gap + refreshW + gap, y, srvW, 18).build());

        // 投影文件分页列表（仿 Litematica 列表行：左侧点击选中，右侧直接加载）
        List<String> filtered = filteredSchematics();
        int totalPages = Math.max(1, (filtered.size() + schematicsPerPage - 1) / schematicsPerPage);
        if (schematicPage >= totalPages) schematicPage = totalPages - 1;
        if (schematicPage < 0) schematicPage = 0;

        int listY = y + 22;
        int loadW = 46;
        int itemW = innerW - loadW - gap;
        int start = schematicPage * schematicsPerPage;
        int end = Math.min(filtered.size(), start + schematicsPerPage);
        for (int i = start; i < end; i++) {
            String file = filtered.get(i);
            boolean selected = file.equals(lastSchematic);
            int rowY = listY + (i - start) * 20;
            String display = this.font.plainSubstrByWidth((selected ? "✔ " : "  ") + file, itemW - 8);
            addRenderableWidget(Button.builder(Component.literal(display), b -> {
                lastSchematic = file;
                feedback = "已选中投影：" + file;
                rebuildWidgets();
            }).bounds(x, rowY, itemW, 18).build());

            addRenderableWidget(Button.builder(Component.literal("加载"), b -> {
                lastSchematic = file;
                sendCmd("fakeplayerprint load " + file);
                activeTab = Tab.TASK;
                rebuildWidgets();
            }).bounds(x + itemW + gap, rowY, loadW, 18).build());
        }

        // 分页栏
        int pageY = listY + schematicsPerPage * 20 + 2;
        schematicPageBarY = pageY;
        int pageBtnW = 58;
        Button prevBtn = Button.builder(Component.literal("上一页"), b -> {
            if (schematicPage > 0) {
                schematicPage--;
                rebuildWidgets();
            }
        }).bounds(x, pageY, pageBtnW, 18).build();
        prevBtn.active = schematicPage > 0;
        addRenderableWidget(prevBtn);

        Button nextBtn = Button.builder(Component.literal("下一页"), b -> {
            if (schematicPage + 1 < totalPages) {
                schematicPage++;
                rebuildWidgets();
            }
        }).bounds(x + pageBtnW + gap, pageY, pageBtnW, 18).build();
        nextBtn.active = schematicPage + 1 < totalPages;
        addRenderableWidget(nextBtn);
    }

    private void initRegionTab(int x, int y, int innerW, int gap) {
        int col2 = (innerW - gap) / 2;
        addRenderableWidget(Button.builder(Component.literal("设置角点 pos1（当前位置）"), b -> sendCmd("fakeplayerprint pos1"))
                .bounds(x, y, col2, 20).build());
        addRenderableWidget(Button.builder(Component.literal("设置角点 pos2（当前位置）"), b -> sendCmd("fakeplayerprint pos2"))
                .bounds(x + col2 + gap, y, innerW - col2 - gap, 20).build());

        y += 26;
        addRenderableWidget(Button.builder(Component.literal("对齐定位模式 (ALIGN)"), b -> sendCmd("fakeplayerprint region mode align"))
                .bounds(x, y, col2, 20).build());
        addRenderableWidget(Button.builder(Component.literal("子区域裁剪模式 (SUBSET)"), b -> sendCmd("fakeplayerprint region mode subset"))
                .bounds(x + col2 + gap, y, innerW - col2 - gap, 20).build());

        y += 26;
        addRenderableWidget(Button.builder(Component.literal("设置脚下为投影原点"), b -> {
            BlockPos p = playerPos();
            if (p != null) sendCmd("fakeplayerprint region origin " + p.getX() + " " + p.getY() + " " + p.getZ());
        }).bounds(x, y, col2, 20).build());
        addRenderableWidget(Button.builder(Component.literal("粒子显示选区边框"), b -> sendCmd("fakeplayerprint region preview"))
                .bounds(x + col2 + gap, y, innerW - col2 - gap, 20).build());

        y += 26;
        addRenderableWidget(Button.builder(Component.literal("查看当前选区信息"), b -> sendCmd("fakeplayerprint region info"))
                .bounds(x, y, col2, 20).build());
        addRenderableWidget(Button.builder(Component.literal("清空当前选区"), b -> sendCmd("fakeplayerprint region clear"))
                .bounds(x + col2 + gap, y, innerW - col2 - gap, 20).build());
    }

    private void initRulesTab(int x, int y, int innerW, int gap) {
        int col3 = (innerW - gap * 2) / 3;
        addRenderableWidget(Button.builder(Component.literal("顺序: 逐层"), b -> sendCmd("carpet fakeplayerPrinterBuildOrder LAYER_ASC"))
                .bounds(x, y, col3, 18).build());
        addRenderableWidget(Button.builder(Component.literal("顺序: 最近优先"), b -> sendCmd("carpet fakeplayerPrinterBuildOrder NEAREST_FIRST"))
                .bounds(x + col3 + gap, y, col3, 18).build());
        addRenderableWidget(Button.builder(Component.literal("顺序: 连通簇"), b -> sendCmd("carpet fakeplayerPrinterBuildOrder CLUSTER_BFS"))
                .bounds(x + (col3 + gap) * 2, y, innerW - (col3 + gap) * 2, 18).build());

        int col4 = (innerW - gap * 3) / 4;
        y += 22;
        addRenderableWidget(Button.builder(Component.literal("放水: 开"), b -> sendCmd("carpet fakeplayerPrinterAllowFluid true"))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("放水: 关"), b -> sendCmd("carpet fakeplayerPrinterAllowFluid false"))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("脚手架: 开"), b -> sendCmd("carpet fakeplayerPrinterAllowScaffold true"))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("脚手架: 关"), b -> sendCmd("carpet fakeplayerPrinterAllowScaffold false"))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 21;
        addRenderableWidget(Button.builder(Component.literal("逐层校验: 开"), b -> sendCmd("carpet fakeplayerPrinterVerifyEachLayer true"))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("逐层校验: 关"), b -> sendCmd("carpet fakeplayerPrinterVerifyEachLayer false"))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("红石防护: 开"), b -> sendCmd("carpet fakeplayerPrinterRedstoneSafety true"))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("红石防护: 关"), b -> sendCmd("carpet fakeplayerPrinterRedstoneSafety false"))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 21;
        addRenderableWidget(Button.builder(Component.literal("HUD: 开"), b -> sendCmd("carpet fakeplayerPrinterShowHud true"))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("HUD: 关"), b -> sendCmd("carpet fakeplayerPrinterShowHud false"))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("总开关: 开"), b -> sendCmd("carpet fakeplayerPrinterEnabled true"))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("总开关: 关"), b -> sendCmd("carpet fakeplayerPrinterEnabled false"))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 21;
        addRenderableWidget(Button.builder(Component.literal("预清空气: 开"), b -> sendCmd("carpet fakeplayerPrinterPreClearAir true"))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("预清空气: 关"), b -> sendCmd("carpet fakeplayerPrinterPreClearAir false"))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("脱困挖掘: 开"), b -> sendCmd("carpet fakeplayerPrinterAutoDigEscape true"))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("脱困挖掘: 关"), b -> sendCmd("carpet fakeplayerPrinterAutoDigEscape false"))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 21;
        addRenderableWidget(Button.builder(Component.literal("拟真挖掘: 开"), b -> sendCmd("carpet fakeplayerPrinterRealisticMining true"))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("拟真挖掘: 关"), b -> sendCmd("carpet fakeplayerPrinterRealisticMining false"))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("破坏权限: 开"), b -> sendCmd("carpet fakeplayerPrinterAllowBreak true"))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("破坏权限: 关"), b -> sendCmd("carpet fakeplayerPrinterAllowBreak false"))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 21;
        addRenderableWidget(Button.builder(Component.literal("延迟: 0t"), b -> sendCmd("carpet fakeplayerPrinterPlaceDelayTicks 0"))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("延迟: 1t"), b -> sendCmd("carpet fakeplayerPrinterPlaceDelayTicks 1"))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("延迟: 2t"), b -> sendCmd("carpet fakeplayerPrinterPlaceDelayTicks 2"))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("延迟: 4t"), b -> sendCmd("carpet fakeplayerPrinterPlaceDelayTicks 4"))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        int right = panelLeft + panelWidth;
        int bottom = panelTop + panelHeight;

        // Litematica 风格深色半透明底板 + 标题栏 + 青蓝色 1px 外框
        graphics.fill(panelLeft, panelTop, right, bottom, 0xD8141820);
        graphics.fill(panelLeft, panelTop, right, panelTop + 20, 0xF01C2432);
        graphics.fill(panelLeft, panelTop, right, panelTop + 1, 0xFF3FA7D6);
        graphics.fill(panelLeft, bottom - 1, right, bottom, 0xFF2B6F99);
        graphics.fill(panelLeft, panelTop, panelLeft + 1, bottom, 0xFF2B6F99);
        graphics.fill(right - 1, panelTop, right, bottom, 0xFF2B6F99);
        graphics.fill(panelLeft + 1, panelTop + 20, right - 1, panelTop + 21, 0xFF2B6F99);
        graphics.fill(panelLeft + 1, bottom - 29, right - 1, bottom - 28, 0x803FA7D6);

        super.render(graphics, mouseX, mouseY, partialTick);

        graphics.drawCenteredString(this.font, this.title, panelLeft + panelWidth / 2, panelTop + 6, 0xFFE6F4FF);

        if (activeTab == Tab.TASK) {
            if (standingPlacement != null) {
                String tip = "✔ 已定位投影：" + standingPlacement.schematicRelativePath()
                        + " @ " + standingPlacement.minPos().toShortString();
                String shownTip = this.font.plainSubstrByWidth(tip, panelWidth - 20);
                graphics.drawString(this.font, Component.literal(shownTip), panelLeft + 10, panelTop + 95, 0xFF7AE582);
            } else {
                String onlineTip = "可选假人：" + onlinePlayers.size() + "（站进 Litematica 投影内可点「投影内启动」或 /fpgo）";
                String shownTip = this.font.plainSubstrByWidth(onlineTip, panelWidth - 20);
                graphics.drawString(this.font, Component.literal(shownTip), panelLeft + 10, panelTop + 95, 0xFF8ECAE6);
            }
        } else if (activeTab == Tab.SCHEMATICS) {
            List<String> filtered = filteredSchematics();
            int totalPages = Math.max(1, (filtered.size() + schematicsPerPage - 1) / schematicsPerPage);
            String pageText = "第 " + (schematicPage + 1) + "/" + totalPages + " 页（共 " + filtered.size() + " 个）";
            graphics.drawString(this.font, Component.literal(pageText), panelLeft + 136, schematicPageBarY + 5, 0xFFB8C4D4);
            if (filtered.isEmpty()) {
                graphics.drawCenteredString(this.font,
                        Component.literal("本地 schematics/ 目录暂无匹配 .litematic，可点右上「服务端列表」"),
                        panelLeft + panelWidth / 2, panelTop + 122, 0xFF94A3B8);
            }
        }

        if (!feedback.isEmpty()) {
            String shown = this.font.plainSubstrByWidth(feedback, panelWidth - 98);
            graphics.drawString(this.font, Component.literal(shown), panelLeft + 10, bottom - 19, 0xFF8BE9FD);
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(this.parent);
        }
    }

    private void refreshOnlinePlayers() {
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            onlinePlayers = List.of();
            return;
        }
        String selfName = minecraft.player.getGameProfile().name();
        List<String> names = new ArrayList<>();
        for (PlayerInfo info : minecraft.player.connection.getOnlinePlayers()) {
            String name = info.getProfile().name();
            if (name != null && !name.isBlank() && !name.equals(selfName)) {
                names.add(name);
            }
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        onlinePlayers = names;
    }

    private void refreshSchematics() {
        if (minecraft == null || minecraft.gameDirectory == null) {
            allSchematics = List.of();
            return;
        }
        Path gameDir = minecraft.gameDirectory.toPath();
        List<Path> dirs = List.of(
                gameDir.resolve("schematics"),
                gameDir.resolve("config").resolve("carpet_litematica_ai").resolve("schematics")
        );
        java.util.Set<String> found = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Path dir : dirs) {
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> stream = Files.walk(dir, 5)) {
                stream.filter(Files::isRegularFile)
                        .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                        .filter(name -> name.toLowerCase(Locale.ROOT).endsWith(".litematic"))
                        .forEach(found::add);
            } catch (IOException ignored) {
            }
        }
        allSchematics = new ArrayList<>(found);
    }

    private List<String> filteredSchematics() {
        String q = lastSearch == null ? "" : lastSearch.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return allSchematics;
        List<String> out = new ArrayList<>();
        for (String name : allSchematics) {
            if (name.toLowerCase(Locale.ROOT).contains(q)) out.add(name);
        }
        return out;
    }

    private void cycleFakeplayer(int delta) {
        refreshOnlinePlayers();
        if (onlinePlayers.isEmpty()) {
            feedback = "当前无其他在线玩家/假人，可先输入名字后点「生成假人」";
            return;
        }
        int idx = onlinePlayers.indexOf(lastFakeplayer);
        int next = idx < 0 ? 0 : Math.floorMod(idx + delta, onlinePlayers.size());
        lastFakeplayer = onlinePlayers.get(next);
        if (fakeplayerBox != null) fakeplayerBox.setValue(lastFakeplayer);
        feedback = "已切换假人：" + lastFakeplayer + "（" + (next + 1) + "/" + onlinePlayers.size() + "）";
    }

    private void cycleHost() {
        refreshOnlinePlayers();
        List<String> hosts = new ArrayList<>();
        for (String name : onlinePlayers) {
            if (!name.equals(lastFakeplayer)) hosts.add(name);
        }
        if (hosts.isEmpty()) {
            feedback = "没有其他可选协作主控假人";
            return;
        }
        int idx = hosts.indexOf(lastHost);
        int next = (idx + 1) % hosts.size();
        lastHost = hosts.get(next);
        if (hostBox != null) hostBox.setValue(lastHost);
        feedback = "已选择协作主机：" + lastHost;
    }

    private void cycleSchematic(int delta) {
        refreshSchematics();
        if (allSchematics.isEmpty()) {
            feedback = "本地 schematics/ 目录为空，可手动输入或切到「投影选择」查服务端列表";
            return;
        }
        int idx = allSchematics.indexOf(lastSchematic);
        int next = idx < 0 ? 0 : Math.floorMod(idx + delta, allSchematics.size());
        lastSchematic = allSchematics.get(next);
        if (schematicBox != null) schematicBox.setValue(lastSchematic);
        feedback = "已切换投影：" + lastSchematic + "（" + (next + 1) + "/" + allSchematics.size() + "）";
    }

    private void withFake(Consumer<String> action) {
        String name = (fakeplayerBox != null ? fakeplayerBox.getValue() : lastFakeplayer).trim();
        if (name.isEmpty()) {
            feedback = "请先选择或填写假人名";
            return;
        }
        action.accept(name);
    }

    private BlockPos playerPos() {
        if (minecraft == null || minecraft.player == null) return null;
        return minecraft.player.blockPosition();
    }

    private void sendCmd(String commandWithoutSlash) {
        if (minecraft == null || minecraft.player == null || minecraft.player.connection == null) {
            feedback = "当前未连接到世界";
            return;
        }
        minecraft.player.connection.sendCommand(commandWithoutSlash);
        feedback = "已发送：/" + commandWithoutSlash;
    }
}
