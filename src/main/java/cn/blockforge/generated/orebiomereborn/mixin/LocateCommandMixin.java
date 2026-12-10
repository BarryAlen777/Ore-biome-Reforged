package cn.blockforge.generated.orebiomereborn.mixin;

import cn.blockforge.generated.orebiomereborn.registry.ModBiomes;
import cn.blockforge.generated.orebiomereborn.worldgen.OreBiomeLocator;
import cn.blockforge.generated.orebiomereborn.worldgen.SpawnGuard;
import com.mojang.datafixers.util.Pair;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.commands.LocateCommand;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.time.Duration;

/** 只接管按 ID 搜索矿石群系的命令，其他群系和标签仍由原版处理。 */
@Mixin(LocateCommand.class)
public abstract class LocateCommandMixin {
    @Inject(method = "locateBiome", at = @At("HEAD"), cancellable = true, require = 0)
    private static void orebiomereborn$locateOreBiome(CommandSourceStack source,
            ResourceOrTagArgument.Result<Biome> result, CallbackInfoReturnable<Integer> cir) {
        if (!result.unwrap().left().flatMap(ref -> ref.unwrapKey())
                .filter(ModBiomes.ORE_BIOME::equals).isPresent()) {
            return;
        }
        var level = source.getLevel();
        if (!Level.OVERWORLD.equals(level.dimension())) {
            source.sendFailure(Component.translatable("commands.orebiome.overworld_only"));
            cir.setReturnValue(0);
            return;
        }
        var ore = SpawnGuard.oreBiomeHolder();
        if (ore == null) {
            source.sendFailure(Component.translatable("commands.locate.biome.not_found", result.asPrintable()));
            cir.setReturnValue(0);
            return;
        }
        var origin = BlockPos.containing(source.getPosition());
        long started = System.nanoTime();
        var request = OreBiomeLocator.start(level, origin, false, found -> {
            if (found.position() == null) {
                orebiomereborn$sendSearchFailure(source, result, found.failure());
                return;
            }
            var hit = found.position();
            // 保留原版可点击的 XYZ 坐标，但显示与搜索口径一致的水平距离。
            var horizontalOrigin = new BlockPos(origin.getX(), hit.getY(), origin.getZ());
            LocateCommand.showLocateResult(source, result, horizontalOrigin, Pair.of(hit, ore),
                    "commands.locate.biome.success", true, Duration.ofNanos(System.nanoTime() - started));
        });
        if (request == OreBiomeLocator.Start.STARTED) {
            source.sendSuccess(() -> Component.translatable("commands.orebiome.searching"), false);
            cir.setReturnValue(1);
        } else {
            source.sendFailure(Component.translatable(request == OreBiomeLocator.Start.BUSY
                    ? "commands.orebiome.busy" : "commands.orebiome.unavailable"));
            cir.setReturnValue(0);
        }
    }

    private static void orebiomereborn$sendSearchFailure(CommandSourceStack source,
            ResourceOrTagArgument.Result<Biome> result, OreBiomeLocator.Failure failure) {
        if (failure == OreBiomeLocator.Failure.LIMIT) {
            source.sendFailure(Component.translatable("commands.orebiome.search_limit"));
        } else if (failure == OreBiomeLocator.Failure.READ_ERROR) {
            source.sendFailure(Component.translatable("commands.orebiome.read_error"));
        } else {
            source.sendFailure(Component.translatable("commands.locate.biome.not_found", result.asPrintable()));
        }
    }
}
