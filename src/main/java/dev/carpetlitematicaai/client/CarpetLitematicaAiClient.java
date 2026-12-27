package dev.carpetlitematicaai.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public final class CarpetLitematicaAiClient implements ClientModInitializer {
    private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath("carpet_litematica_ai", "main"));

    private static KeyMapping openPanelKey;
    private static boolean pendingOpenFromCommand;

    @Override
    public void onInitializeClient() {
        openPanelKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.carpet_litematica_ai.open_panel",
                InputConstants.UNKNOWN.getValue(),
                CATEGORY));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("fpui").executes(ctx -> requestOpen()));
            dispatcher.register(ClientCommandManager.literal("fakeplayerprintui").executes(ctx -> requestOpen()));
            dispatcher.register(ClientCommandManager.literal("fpgo")
                    .executes(ctx -> startFromStandingPlacement(null, false))
                    .then(ClientCommandManager.argument("fakeplayer", StringArgumentType.word())
                            .executes(ctx -> startFromStandingPlacement(
                                    StringArgumentType.getString(ctx, "fakeplayer"), false))));
            dispatcher.register(ClientCommandManager.literal("fpclear")
                    .executes(ctx -> startFromStandingPlacement(null, true))
                    .then(ClientCommandManager.argument("fakeplayer", StringArgumentType.word())
                            .executes(ctx -> startFromStandingPlacement(
                                    StringArgumentType.getString(ctx, "fakeplayer"), true))));
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openPanelKey.consumeClick()) {
                if (client.screen == null) pendingOpenFromCommand = true;
            }
            if (pendingOpenFromCommand && client.screen == null) {
                pendingOpenFromCommand = false;
                client.setScreen(new PrinterQuickScreen());
            }
        });
    }

    private static int requestOpen() {
        pendingOpenFromCommand = true;
        return 1;
    }

    /** 站在 Litematica 已放置投影范围内直接启动打印或清场，无需手动选点或 load。 */
    public static int startFromStandingPlacement(String fakeplayerOverride, boolean clearOnly) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.player.connection == null) return 0;
        BlockPos pos = mc.player.blockPosition();
        LitematicaBridge.PlacementInfo info = LitematicaBridge.findPlacementAt(mc, pos);
        if (info == null) {
            mc.player.displayClientMessage(Component.literal(
                    "§e[Carpet Litematica AI] 未检测到你当前站在任何已启用的 Litematica 投影范围内；请先用投影模组放置好投影并走进投影范围内再试。"),
                    false);
            return 0;
        }
        String bot = (fakeplayerOverride != null && !fakeplayerOverride.isBlank())
                ? fakeplayerOverride.trim()
                : PrinterQuickScreen.resolveActiveFakeplayer(mc);
        if (bot.isEmpty()) {
            mc.player.displayClientMessage(Component.literal(
                    "§e[Carpet Litematica AI] 未指定假人名；请使用 /fpgo <假人名> 或先在 /fpui 选择假人。"),
                    false);
            return 0;
        }
        String subCmd = clearOnly ? "placeclear" : "place";
        BlockPos min = info.minPos();
        String cmd = "fakeplayerprint " + subCmd + " " + bot + " "
                + min.getX() + " " + min.getY() + " " + min.getZ() + " "
                + info.rotation().name() + " " + info.mirror().name() + " "
                + info.schematicRelativePath();
        mc.player.connection.sendCommand(cmd);
        return 1;
    }
}
