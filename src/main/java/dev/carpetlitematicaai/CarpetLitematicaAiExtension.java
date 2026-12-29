package dev.carpetlitematicaai;

import carpet.CarpetExtension;
import carpet.CarpetServer;
import carpet.utils.Translations;
import dev.carpetlitematicaai.print.PrinterManager;
import net.minecraft.server.MinecraftServer;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Carpet 扩展入口：注册独立的规则管理器（自定义 litematica_ai 分类），
 * 并把服务器生命周期交给 PrinterManager。
 */
public final class CarpetLitematicaAiExtension implements CarpetExtension {
    private boolean parsed = false;

    @Override
    public void onGameStarted() {
        // 与 GCA/TIS 等附加包相同：解析进 Carpet 主规则管理器，使规则可通过
        // /carpet fakeplayerPrinterEnabled ... 修改并出现在 /carpet 分类中。
        // 必须等语言表加载后再解析，否则 ParsedRule 会因缺少翻译键而失败。
        if (!parsed) {
            CarpetServer.settingsManager.parseSettingsClass(PrinterRules.class);
            parsed = true;
        }
    }

    @Override
    public void onServerLoaded(MinecraftServer server) {
        PrinterManager.startServer(server);
    }

    @Override
    public void onTick(MinecraftServer server) {
        PrinterManager.tick(server);
    }

    @Override
    public void onServerClosed(MinecraftServer server) {
        PrinterManager.shutdown();
    }

    @Override
    public Map<String, String> canHasTranslations(String lang) {
        // 从本模组 jar 的 assets 中读取语言表，并转换成 Carpet 主规则管理器使用的
        // 完整键格式：carpet.rule.<name>.name / carpet.rule.<name>.desc / carpet.category.<category>。
        // 这些规则解析进 Carpet 主管理器，所以前缀固定为 carpet.。
        Map<String, String> source = Translations.getTranslationFromResourcePath(
                "assets/carpet_litematica_ai/lang/" + lang + ".json");
        if (source == null || source.isEmpty()) {
            source = Translations.getTranslationFromResourcePath("assets/carpet_litematica_ai/lang/en_us.json");
        }
        if (source == null) return Map.of();
        Map<String, String> result = new LinkedHashMap<>();
        String prefix = CarpetLitematicaAiMod.MOD_ID + ".";
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String key = entry.getKey();
            if (key.startsWith(prefix)) key = "carpet." + key.substring(prefix.length());
            result.put(key, entry.getValue());
        }
        return result;
    }

    @Override
    public String version() {
        return "0.0.27-beta";
    }
}
