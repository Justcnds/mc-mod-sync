package com.modsync;

import com.cnhub.api.CnHubApi;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.class_310;
import org.lwjgl.glfw.GLFW;

/**
 * Soft integration bridge for mc-cn-hub so mc-mod-sync can still PreLaunch
 * cleanly even before cnhub is pulled onto a brand-new friend client.
 */
final class CnHubIntegrationHook {
    private CnHubIntegrationHook() {}

    static void registerMain() {
        if (!FabricLoader.getInstance().isModLoaded("cnhub")) return;
        CnHubApi.registerMod(new CnHubApi.ModDescriptor(
                ModSyncMod.MOD_ID,
                "好友模组同步器",
                "PreLaunch 自动同步 · 游戏内热更新推送",
                CnHubApi.ModCategory.UTILITY,
                70,
                true,
                null
        ));
    }

    static void registerClient() {
        if (!FabricLoader.getInstance().isModLoaded("cnhub")) return;
        CnHubApi.bindClientKey(ModSyncMod.MOD_ID, "同步配置面板", GLFW.GLFW_KEY_F8, () -> ModSyncClientMod.KEY_MENU);
        CnHubApi.setClientMenuOpener(ModSyncMod.MOD_ID, () -> {
            class_310 mc = class_310.method_1551();
            if (mc != null) {
                mc.method_1507(new ModSyncScreen(mc.field_1755));
            }
        });
    }

    static boolean isEnabled() {
        if (!FabricLoader.getInstance().isModLoaded("cnhub")) return true;
        return CnHubApi.isEnabled(ModSyncMod.MOD_ID);
    }
}
