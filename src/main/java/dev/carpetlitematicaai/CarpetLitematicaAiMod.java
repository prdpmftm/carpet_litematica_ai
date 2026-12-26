package dev.carpetlitematicaai;

import carpet.CarpetServer;
import dev.carpetlitematicaai.command.FakeplayerPrintCommand;
import dev.carpetlitematicaai.print.PrinterManager;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CarpetLitematicaAiMod implements ModInitializer {
    public static final String MOD_ID = "carpet_litematica_ai";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        CarpetServer.manageExtension(new CarpetLitematicaAiExtension());
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                FakeplayerPrintCommand.register(dispatcher));
        PlayerBlockBreakEvents.AFTER.register((level, player, pos, state, blockEntity) -> {
            if (level instanceof ServerLevel serverLevel) {
                PrinterManager.notifyBlockChange(serverLevel, pos);
            }
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            String name = handler.getPlayer().getGameProfile().name();
            if (PrinterManager.hasPendingTask(name)) {
                handler.getPlayer().sendSystemMessage(Component.literal(
                        "[Carpet Litematica AI] 检测到保存的打印任务，可使用 /fakeplayerprint resume "
                                + name + " 恢复。"));
            }
        });
        LOGGER.info("Carpet Litematica AI loaded: 使用 /fakeplayerprint 管理假人投影打印");
    }
}
