package cn.blockforge.generated.orebiomereborn;

import cn.blockforge.generated.orebiomereborn.command.OreBiomeCommand;
import cn.blockforge.generated.orebiomereborn.config.OreBiomeSettings;
import cn.blockforge.generated.orebiomereborn.registry.ModFeatures;
import cn.blockforge.generated.orebiomereborn.worldgen.OreBiomeLocator;
import cn.blockforge.generated.orebiomereborn.worldgen.SpawnGuard;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;

/** 矿石生态群系的通用入口，独立服务器不需要加载设置界面。 */
@Mod(OreBiomeReborn.MOD_ID)
public final class OreBiomeReborn {
    public static final String MOD_ID = "ore_biome_reforged";

    public OreBiomeReborn(IEventBus modBus) {
        ModFeatures.FEATURES.register(modBus);
        OreBiomeSettings.reload();

        NeoForge.EVENT_BUS.addListener(OreBiomeCommand::register);
        NeoForge.EVENT_BUS.addListener(OreBiomeLocator::onServerTick);
        NeoForge.EVENT_BUS.addListener(OreBiomeLocator::onServerStopping);
        NeoForge.EVENT_BUS.addListener(SpawnGuard::onLevelLoad);
        NeoForge.EVENT_BUS.addListener(SpawnGuard::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(SpawnGuard::onServerAboutToStart);
        NeoForge.EVENT_BUS.addListener(SpawnGuard::onServerStopping);
    }
}
