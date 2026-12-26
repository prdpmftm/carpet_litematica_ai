package dev.carpetlitematicaai.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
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
}
