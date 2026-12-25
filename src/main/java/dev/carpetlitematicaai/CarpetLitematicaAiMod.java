package dev.carpetlitematicaai;

import carpet.CarpetServer;
import dev.carpetlitematicaai.command.FakeplayerPrintCommand;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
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
        LOGGER.info("Carpet Litematica AI loaded: 使用 /fakeplayerprint 管理假人投影打印");
    }
}
