package dev.carpetlitematicaai.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.carpetlitematicaai.CarpetLitematicaAiMod;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

/**
 * 可选客户端入口：注册快捷操作 UI 面板的快捷键（默认未绑定）与客户端打开指令（/fpui、/fakeplayerprintui）。
 * 专用服务端不会加载本类；未安装客户端模组仍可完全通过 /fakeplayerprint 指令使用。
 */
public final class CarpetLitematicaAiClient implements ClientModInitializer {
    private static final KeyMapping.Category KEY_CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath(CarpetLitematicaAiMod.MOD_ID, "main"));

    private static KeyMapping openPanelKey;
    private static boolean pendingOpenFromCommand = false;

    @Override
    public void onInitializeClient() {
        // 默认不设快捷键（UNKNOWN），玩家可在“选项 → 按键绑定”中自行绑定。
        openPanelKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.carpet_litematica_ai.open_panel",
                InputConstants.Type.KEYSYM,
                InputConstants.UNKNOWN.getValue(),
                KEY_CATEGORY
        ));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("fpui")
                    .executes(ctx -> {
                        pendingOpenFromCommand = true;
                        return 1;
                    }));
            dispatcher.register(ClientCommandManager.literal("fakeplayerprintui")
                    .executes(ctx -> {
                        pendingOpenFromCommand = true;
                        return 1;
                    }));
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null) {
                pendingOpenFromCommand = false;
                return;
            }
            if (pendingOpenFromCommand && client.screen == null) {
                pendingOpenFromCommand = false;
                openPanel(client);
            }
            while (openPanelKey.consumeClick()) {
                if (client.screen == null) {
                    openPanel(client);
                }
            }
        });
    }

    public static void openPanel(Minecraft client) {
        if (client.player == null) return;
        client.setScreen(new PrinterQuickScreen(null));
    }
}
