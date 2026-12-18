package com.modsync;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

import java.nio.file.Path;

/**
 * Fabric PreLaunch entrypoint: executes BEFORE Minecraft classes load or Fabric Mixins transform.
 */
public final class PreLaunchBootstrap implements PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        Path gameDir = FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize();
        SyncConfig cfg = SyncConfig.load(gameDir);

        if (cfg.isHost()) {
            HostHttpServer.ensureRunning(gameDir, cfg);
        } else {
            ClientPreLaunchSyncer.runPreLaunch(gameDir, cfg);
        }
    }
}
