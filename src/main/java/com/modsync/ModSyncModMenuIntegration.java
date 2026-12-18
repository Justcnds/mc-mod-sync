package com.modsync;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/**
 * Registers FriendModSync settings screen directly inside ModMenu.
 */
public final class ModSyncModMenuIntegration implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return ModSyncScreen::new;
    }
}
