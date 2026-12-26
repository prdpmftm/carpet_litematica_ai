package dev.carpetlitematicaai.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;

/**
 * 仿 Litematica 风格的快捷操作面板（深色半透明底 + 青蓝细边框 + 顶部分页标签）。
 * 所有按钮通过标准 /fakeplayerprint、/player、/carpet 指令驱动服务端，无需额外网络包。
 */
public final class PrinterQuickScreen extends Screen {
    private enum Tab {
        TASK("任务控制"),
        REGION("选区定位"),
        RULES("规则配置");

        final String label;
        Tab(String label) { this.label = label; }
    }

    private static Tab activeTab = Tab.TASK;
    private static String lastFakeplayer = "Builder";
    private static String lastSchematic = "";
    private static String lastHost = "";

    private final Screen parent;
    private EditBox fakeplayerBox;
    private EditBox schematicBox;
    private EditBox hostBox;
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

    @Override
    protected void init() {
        this.panelWidth = Math.min(396, this.width - 20);
        this.panelHeight = 236;
        this.panelLeft = (this.width - panelWidth) / 2;
        this.panelTop = Math.max(12, (this.height - panelHeight) / 2);

        int x = panelLeft + 10;
        int innerW = panelWidth - 20;
        int gap = 4;

        // 顶部 Litematica 风格分页标签栏
        int tabY = panelTop + 24;
        int tabW = (innerW - gap * 2) / 3;
        Tab[] tabs = Tab.values();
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
            case REGION -> initRegionTab(x, contentY, innerW, gap);
            case RULES -> initRulesTab(x, contentY, innerW, gap);
        }

        // 底部关闭按钮
        int closeW = 78;
        addRenderableWidget(Button.builder(Component.literal("关闭"), b -> onClose())
                .bounds(panelLeft + panelWidth - closeW - 10, panelTop + panelHeight - 24, closeW, 18).build());
    }

    private void initTaskTab(int x, int y, int innerW, int gap) {
        int nameW = 92;
        int loadBtnW = 68;
        int fileW = innerW - nameW - loadBtnW - gap * 2;

        fakeplayerBox = new EditBox(this.font, x, y, nameW, 18, Component.literal("假人名"));
        fakeplayerBox.setMaxLength(32);
        fakeplayerBox.setValue(lastFakeplayer);
        fakeplayerBox.setHint(Component.literal("假人名"));
        fakeplayerBox.setResponder(v -> lastFakeplayer = v.trim());
        addRenderableWidget(fakeplayerBox);

        schematicBox = new EditBox(this.font, x + nameW + gap, y, fileW, 18, Component.literal("投影文件名"));
        schematicBox.setMaxLength(128);
        schematicBox.setValue(lastSchematic);
        schematicBox.setHint(Component.literal("投影文件 (.litematic)"));
        schematicBox.setResponder(v -> lastSchematic = v.trim());
        addRenderableWidget(schematicBox);

        addRenderableWidget(Button.builder(Component.literal("加载投影"), b -> {
            String file = schematicBox.getValue().trim();
            if (file.isEmpty()) {
                feedback = "请先填写投影文件名";
                return;
            }
            sendCmd("fakeplayerprint load " + file);
        }).bounds(x + nameW + gap + fileW + gap, y, loadBtnW, 18).build());

        // 假人准备与协作
        y += 24;
        int hostW = 92;
        int btn3W = (innerW - hostW - gap * 3) / 3;
        hostBox = new EditBox(this.font, x, y, hostW, 18, Component.literal("协作主机"));
        hostBox.setMaxLength(32);
        hostBox.setValue(lastHost);
        hostBox.setHint(Component.literal("协作主机(选填)"));
        hostBox.setResponder(v -> lastHost = v.trim());
        addRenderableWidget(hostBox);

        int bx = x + hostW + gap;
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
                feedback = "请先填写协作主控假人名";
                return;
            }
            sendCmd("fakeplayerprint join " + n + " " + host);
        })).bounds(bx + (btn3W + gap) * 2, y, innerW - hostW - gap * 3 - btn3W * 2, 18).build());

        // 主任务控制（3 行 × 4 列）
        int col4 = (innerW - gap * 3) / 4;
        y += 30;
        addRenderableWidget(Button.builder(Component.literal("选区启动"), b -> withFake(n -> sendCmd("fakeplayerprint start " + n)))
                .bounds(x, y, col4, 18).build());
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
        y += 24;
        addRenderableWidget(Button.builder(Component.literal("放水: 开"), b -> sendCmd("carpet fakeplayerPrinterAllowFluid true"))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("放水: 关"), b -> sendCmd("carpet fakeplayerPrinterAllowFluid false"))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("脚手架: 开"), b -> sendCmd("carpet fakeplayerPrinterAllowScaffold true"))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("脚手架: 关"), b -> sendCmd("carpet fakeplayerPrinterAllowScaffold false"))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 22;
        addRenderableWidget(Button.builder(Component.literal("逐层校验: 开"), b -> sendCmd("carpet fakeplayerPrinterVerifyEachLayer true"))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("逐层校验: 关"), b -> sendCmd("carpet fakeplayerPrinterVerifyEachLayer false"))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("红石防护: 开"), b -> sendCmd("carpet fakeplayerPrinterRedstoneSafety true"))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("红石防护: 关"), b -> sendCmd("carpet fakeplayerPrinterRedstoneSafety false"))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 22;
        addRenderableWidget(Button.builder(Component.literal("HUD: 开"), b -> sendCmd("carpet fakeplayerPrinterShowHud true"))
                .bounds(x, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("HUD: 关"), b -> sendCmd("carpet fakeplayerPrinterShowHud false"))
                .bounds(x + col4 + gap, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("总开关: 开"), b -> sendCmd("carpet fakeplayerPrinterEnabled true"))
                .bounds(x + (col4 + gap) * 2, y, col4, 18).build());
        addRenderableWidget(Button.builder(Component.literal("总开关: 关"), b -> sendCmd("carpet fakeplayerPrinterEnabled false"))
                .bounds(x + (col4 + gap) * 3, y, innerW - (col4 + gap) * 3, 18).build());

        y += 24;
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
            graphics.drawString(this.font, Component.literal("任务快捷操作"), panelLeft + 10, panelTop + 94, 0xFF8ECAE6);
        }

        if (!feedback.isEmpty()) {
            String shown = this.font.plainSubstrByWidth(feedback, panelWidth - 104);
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

    private void withFake(Consumer<String> action) {
        String name = (fakeplayerBox != null ? fakeplayerBox.getValue() : lastFakeplayer).trim();
        if (name.isEmpty()) {
            feedback = "请先填写假人名";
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
