package dev.carpetlitematicaai.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

public final class PrinterQuickScreen extends Screen {
    private static final int PANEL_WIDTH = 480;
    private static final int BUTTON_WIDTH = 114;
    private static final int BUTTON_HEIGHT = 20;
    private static final int COLUMN_STEP = 120;
    private static final String DEFAULT_FAKE = "Builder";

    private static String lastName = DEFAULT_FAKE;
    private static String lastSchematic = "";
    private static String lastHost = "";
    private static String lastMessage = "尚未发送指令";

    private EditBox fakeField;
    private EditBox schematicField;
    private EditBox hostField;
    private int left;
    private int top;

    public PrinterQuickScreen() {
        super(Component.translatable("key.carpet_litematica_ai.open_panel"));
    }

    @Override
    protected void init() {
        this.left = this.width / 2 - PANEL_WIDTH / 2;
        this.top = Math.max(18, (this.height - 300) / 2);

        this.fakeField = new EditBox(this.font, left, top + 11, 150, 18, Component.literal("假人名"));
        this.fakeField.setMaxLength(64);
        this.fakeField.setValue(lastName.isBlank() ? DEFAULT_FAKE : lastName);
        this.addRenderableWidget(this.fakeField);

        this.schematicField = new EditBox(this.font, left + 160, top + 11, 150, 18, Component.literal("投影文件名"));
        this.schematicField.setMaxLength(128);
        this.schematicField.setValue(lastSchematic);
        this.addRenderableWidget(this.schematicField);

        this.hostField = new EditBox(this.font, left + 320, top + 11, 150, 18, Component.literal("协作主机名（选填）"));
        this.hostField.setMaxLength(64);
        this.hostField.setValue(lastHost);
        this.addRenderableWidget(this.hostField);

        int prepRow = top + 48;
        addButton("加载投影", left, prepRow, this::loadSchematic);
        addButton("生成假人", left + COLUMN_STEP, prepRow, this::spawnFake);
        addButton("传到我这", left + COLUMN_STEP * 2, prepRow, this::teleportFake);
        addButton("加入协作", left + COLUMN_STEP * 3, prepRow, this::joinCollab);

        int taskRow1 = top + 86;
        int taskRow2 = top + 108;
        addButton("选区启动", left, taskRow1, this::startFromRegion);
        addButton("脚下启动", left + COLUMN_STEP, taskRow1, this::startAtFeet);
        addButton("暂停", left + COLUMN_STEP * 2, taskRow1, this::pause);
        addButton("继续", left + COLUMN_STEP * 3, taskRow1, this::resume);
        addButton("停止任务", left, taskRow2, this::stop);
        addButton("查看状态", left + COLUMN_STEP, taskRow2, this::status);
        addButton("手动校验", left + COLUMN_STEP * 2, taskRow2, this::verify);
        addButton("脚下补给", left + COLUMN_STEP * 3, taskRow2, this::supplyAtFeet);

        int regionRow1 = top + 146;
        int regionRow2 = top + 168;
        addButton("设 pos1", left, regionRow1, this::setPos1);
        addButton("设 pos2", left + COLUMN_STEP, regionRow1, this::setPos2);
        addButton("选区信息", left + COLUMN_STEP * 2, regionRow1, this::regionInfo);
        addButton("粒子预览", left + COLUMN_STEP * 3, regionRow1, this::regionPreview);
        addButton("对齐模式", left, regionRow2, this::modeAlign);
        addButton("子区模式", left + COLUMN_STEP, regionRow2, this::modeSubset);
        addButton("脚下原点", left + COLUMN_STEP * 2, regionRow2, this::originAtFeet);
        addButton("清空选区", left + COLUMN_STEP * 3, regionRow2, this::regionClear);

        int ruleRow1 = top + 206;
        int ruleRow2 = top + 228;
        addButton("顺序 LAYER_ASC", left, ruleRow1, () -> send("carpet fakeplayerPrinterBuildOrder LAYER_ASC"));
        addButton("顺序 NEAREST", left + COLUMN_STEP, ruleRow1, () -> send("carpet fakeplayerPrinterBuildOrder NEAREST_FIRST"));
        addButton("顺序 CLUSTER", left + COLUMN_STEP * 2, ruleRow1, () -> send("carpet fakeplayerPrinterBuildOrder CLUSTER_BFS"));
        addButton("允许放水", left + COLUMN_STEP * 3, ruleRow1, () -> send("carpet fakeplayerPrinterAllowFluid true"));
        addButton("禁止放水", left, ruleRow2, () -> send("carpet fakeplayerPrinterAllowFluid false"));
        addButton("开脚手架", left + COLUMN_STEP, ruleRow2, () -> send("carpet fakeplayerPrinterAllowScaffold true"));
        addButton("关脚手架", left + COLUMN_STEP * 2, ruleRow2, () -> send("carpet fakeplayerPrinterAllowScaffold false"));

        this.addRenderableWidget(Button.builder(Component.literal("关闭"), button -> this.onClose())
                .bounds(left + 360, top + 268, 80, 20)
                .build());
    }

    private void addButton(String label, int x, int y, Runnable action) {
        this.addRenderableWidget(Button.builder(Component.literal(label), button -> action.run())
                .bounds(x, y, BUTTON_WIDTH, BUTTON_HEIGHT)
                .build());
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);
        guiGraphics.drawCenteredString(this.font, this.title, this.width / 2, top - 14, 0xFFFFFFFF);
        guiGraphics.drawString(this.font, "假人名", left, top, 0xFFA0A0A0, false);
        guiGraphics.drawString(this.font, "投影文件名", left + 160, top, 0xFFA0A0A0, false);
        guiGraphics.drawString(this.font, "协作主机名（选填）", left + 320, top, 0xFFA0A0A0, false);
        guiGraphics.drawString(this.font, "准备 / 协作", left, top + 36, 0xFFFFD700, false);
        guiGraphics.drawString(this.font, "任务控制", left, top + 74, 0xFFFFD700, false);
        guiGraphics.drawString(this.font, "选区定位", left, top + 134, 0xFFFFD700, false);
        guiGraphics.drawString(this.font, "常用规则", left, top + 194, 0xFFFFD700, false);
        String message = lastMessage.length() > 50 ? lastMessage.substring(0, 47) + "..." : lastMessage;
        guiGraphics.drawString(this.font, message, left, top + 250, 0xFFFFFFAA, false);
    }

    @Override
    public void onClose() {
        remember();
        super.onClose();
    }

    private void remember() {
        if (fakeField != null) lastName = fakeField.getValue().trim();
        if (schematicField != null) lastSchematic = schematicField.getValue().trim();
        if (hostField != null) lastHost = hostField.getValue().trim();
    }

    private String fakeName() {
        String name = fakeField == null ? "" : fakeField.getValue().trim();
        return name.isEmpty() ? DEFAULT_FAKE : name;
    }

    private String schematicName() {
        String name = schematicField == null ? "" : schematicField.getValue().trim();
        if (name.isEmpty()) {
            lastMessage = "请先填写投影文件名";
            return "";
        }
        return name;
    }

    private String hostName() {
        String host = hostField == null ? "" : hostField.getValue().trim();
        return host.isEmpty() ? DEFAULT_FAKE : host;
    }

    private String playerName() {
        Minecraft mc = Minecraft.getInstance();
        return mc.player == null ? "" : mc.player.getScoreboardName();
    }

    private BlockPos feet() {
        Minecraft mc = Minecraft.getInstance();
        return mc.player == null ? null : mc.player.blockPosition();
    }

    private void send(String command) {
        remember();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.player.connection == null) {
            lastMessage = "尚未连接到世界";
            return;
        }
        mc.player.connection.sendCommand(command);
        lastMessage = "最近发送：/" + command;
    }

    private void loadSchematic() {
        String file = schematicName();
        if (!file.isEmpty()) send("fakeplayerprint load " + file);
    }

    private void spawnFake() {
        send("player " + fakeName() + " spawn");
    }

    private void teleportFake() {
        String player = playerName();
        if (player.isEmpty()) {
            lastMessage = "尚未连接到世界";
            return;
        }
        send("tp " + fakeName() + " " + player);
    }

    private void joinCollab() {
        send("fakeplayerprint join " + fakeName() + " " + hostName());
    }

    private void startFromRegion() {
        send("fakeplayerprint start " + fakeName());
    }

    private void startAtFeet() {
        BlockPos pos = feet();
        if (pos != null) send("fakeplayerprint start " + fakeName() + " " + pos.getX() + " " + pos.getY() + " " + pos.getZ());
    }

    private void pause() {
        send("fakeplayerprint pause " + fakeName());
    }

    private void resume() {
        send("fakeplayerprint resume " + fakeName());
    }

    private void stop() {
        send("fakeplayerprint stop " + fakeName());
    }

    private void status() {
        send("fakeplayerprint status " + fakeName());
    }

    private void verify() {
        send("fakeplayerprint verify " + fakeName());
    }

    private void supplyAtFeet() {
        BlockPos pos = feet();
        if (pos != null) send("fakeplayerprint supply add " + fakeName() + " " + pos.getX() + " " + pos.getY() + " " + pos.getZ());
    }

    private void setPos1() {
        send("fakeplayerprint pos1");
    }

    private void setPos2() {
        send("fakeplayerprint pos2");
    }

    private void regionInfo() {
        send("fakeplayerprint region info");
    }

    private void regionPreview() {
        send("fakeplayerprint region preview");
    }

    private void modeAlign() {
        send("fakeplayerprint region mode align");
    }

    private void modeSubset() {
        send("fakeplayerprint region mode subset");
    }

    private void originAtFeet() {
        BlockPos pos = feet();
        if (pos != null) send("fakeplayerprint region origin " + pos.getX() + " " + pos.getY() + " " + pos.getZ());
    }

    private void regionClear() {
        send("fakeplayerprint region clear");
    }
}
