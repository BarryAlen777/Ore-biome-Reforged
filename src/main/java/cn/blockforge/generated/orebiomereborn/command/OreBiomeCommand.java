package cn.blockforge.generated.orebiomereborn.command;

import cn.blockforge.generated.orebiomereborn.config.OreBiomeSettings;
import cn.blockforge.generated.orebiomereborn.worldgen.OreBiomeDiagnostics;
import cn.blockforge.generated.orebiomereborn.worldgen.OreBiomeLocator;
import cn.blockforge.generated.orebiomereborn.worldgen.OrePool;
import cn.blockforge.generated.orebiomereborn.worldgen.SpawnGuard;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * {@code /orebiome}：矿石群系相关的几个小工具。
 *
 * <ul>
 *   <li>{@code /orebiome}：查出离你最近的矿石生态群系，只把坐标报给你，<b>不会</b>把你传过去；</li>
 *   <li>{@code /orebiome tp}：确实想立刻过去时才会传送（默认那条命令不传送）；</li>
 *   <li>{@code /orebiome status}：打印世界生成此刻真正读到的那份配置（密度、
 *       原版矿石开关、模组矿石清单），用来确认「界面上勾的」和「生成用的」是不是同一份；</li>
 *   <li>{@code /orebiome reload}：从 config 文件重新读一遍配置。</li>
 * </ul>
 *
 * <p>矿石生态群系就是普通主世界群系的一种，跟沙漠、平原一样长在地图里。
 * 矿石群系只存在于主世界，所以无论你此刻站在哪个维度，查找的都是主世界里的位置。</p>
 */
public final class OreBiomeCommand {
    private static final long LOCATED_TTL = TimeUnit.MINUTES.toNanos(5);
    private static final long MAX_ORIGIN_MOVEMENT_SQUARED = 128L * 128;
    // 以当前登录的玩家对象为键，值不持有玩家或世界引用；断线或换存档不会复用旧坐标。
    private static final Map<ServerPlayer, Located> LAST_LOCATED = new WeakHashMap<>();
    private static final Set<ServerPlayer> PENDING = Collections.newSetFromMap(new WeakHashMap<>());

    private record Located(net.minecraft.resources.ResourceKey<Level> dimension, BlockPos origin,
            BlockPos target, long time) {}

    public static void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("orebiome")
                .requires(source -> source.hasPermission(2))
                .executes(context -> locate(context, false))
                .then(Commands.literal("tp")
                        .executes(context -> locate(context, true)))
                .then(Commands.literal("status").executes(context -> {
                    OreBiomeSettings settings = OreBiomeSettings.get();
                    OreBiomeSettings.Density density = settings.density();
                    int vanillaOn = 0;
                    for (String ore : OreBiomeSettings.VANILLA_ORES) {
                        if (settings.isVanillaOreEnabled(ore)) {
                            vanillaOn++;
                        }
                    }
                    List<String> enabled = new ArrayList<>();
                    for (Map.Entry<String, Boolean> entry : settings.modOres.entrySet()) {
                        if (Boolean.TRUE.equals(entry.getValue())) {
                            enabled.add(entry.getKey());
                        }
                    }
                    OrePool pool = OrePool.forSettings(settings);
                    List<Component> lines = new ArrayList<>();
                    lines.add(Component.literal("配置文件：" + OreBiomeSettings.file()));
                    lines.add(Component.literal("密度档位：" + settings.density
                            + "（地表往下 " + density.pick(6, 14, 26) + " 格、含矿率 "
                            + density.pick(60, 160, 340) / 10 + "%）"));
                    lines.add(Component.literal("群系大小：" + biomeSizeText(settings)
                            + "（改完立刻生效，已经生成过的老区块不变）"));
                    lines.add(Component.literal("出生点保护：" + spawnGuardText(settings, context)));
                    lines.add(biomeLine(context));
                    lines.add(Component.literal("原版矿石：开 " + vanillaOn + " / " + OreBiomeSettings.VANILLA_ORES.size()));
                    lines.add(Component.literal("模组矿石清单：共 " + settings.modOres.size()
                            + " 种，勾选 " + enabled.size() + " 种"));
                    for (int i = 0; i < Math.min(6, enabled.size()); i++) {
                        String key = enabled.get(i);
                        Block block = OrePool.blockOf(key);
                        lines.add(Component.literal("  " + key
                                + (block == null ? "   ← 这个方块已经不存在了" : "")));
                    }
                    if (enabled.size() > 6) {
                        lines.add(Component.literal("  ……其余 " + (enabled.size() - 6) + " 种略"));
                    }
                    lines.add(Component.literal("地表矿石层可用的矿种：" + pool.size()
                            + (pool.isEmpty()
                            ? "   ← 一种都没有，矿石群系里只会铺石头，不会出矿"
                            : "")));
                    lines.add(Component.literal("区块群系重写：已处理 " + OreBiomeDiagnostics.chunks()
                            + " 个区块，替换 " + OreBiomeDiagnostics.replacedCount() + " 格群系"));
                    lines.add(Component.literal("拦截原因：出生点 " + OreBiomeDiagnostics.protectedAreaCount()
                            + "，遮罩外 " + OreBiomeDiagnostics.maskRejectedCount()
                            + "，水域/恶地 " + OreBiomeDiagnostics.nonLandCount()
                            + "，句柄缺失 " + OreBiomeDiagnostics.holderMissingCount()));
                    lines.add(Component.literal("群系源类型：" + OreBiomeDiagnostics.biomeSourceClass()
                            + "（换了群系模组时这里会跟着变，用来排查兼容问题）"));
                    lines.add(Component.literal(OreBiomeDiagnostics.chunks() == 0
                            ? "诊断：还没有捕获到区块生成，请先走一段路再执行一次"
                            : (OreBiomeDiagnostics.replacedCount() == 0
                            ? "诊断：钩子已运行，但当前还没有替换成功"
                            : "诊断：正在把圆斑内的陆地换成矿石群系")));
                    lines.add(Component.literal("提示：已经生成过的老区块不会变，想看效果要去没走过的新区域"));
                    lines.add(Component.literal(healthText()));
                    for (Component line : lines) {
                        context.getSource().sendSuccess(() -> line, false);
                    }
                    return 1;
                }))
                .then(Commands.literal("reload").executes(context -> {
                    OreBiomeSettings.reload();
                    context.getSource().sendSuccess(
                            () -> Component.translatable("commands.orebiome.reloaded"), false);
                    return 1;
                })));
    }

    /**
     * 找最近的矿石生态群系。
     *
     * @param teleport {@code false} 只报坐标（默认），{@code true} 才真的把人送过去
     */
    private static int locate(CommandContext<CommandSourceStack> context, boolean teleport)
            throws CommandSyntaxException {
        ServerPlayer player = context.getSource().getPlayerOrException();
        CommandSourceStack source = context.getSource();
        if (PENDING.contains(player)) {
            source.sendFailure(Component.translatable("commands.orebiome.busy"));
            return 0;
        }
        ServerLevel level = player.server.getLevel(Level.OVERWORLD);
        BlockPos origin = BlockPos.containing(source.getPosition());
        var dimension = source.getLevel().dimension();
        Located previous = LAST_LOCATED.get(player);
        if (level != null && teleport && previous != null && previous.dimension() == dimension
                && System.nanoTime() - previous.time() < LOCATED_TTL
                && OreBiomeLocator.distanceSquared(origin.getX(), origin.getZ(),
                        previous.origin().getX(), previous.origin().getZ()) <= MAX_ORIGIN_MOVEMENT_SQUARED) {
            PENDING.add(player);
            source.sendSuccess(() -> Component.translatable("commands.orebiome.checking_landing"), false);
            checkLanding(player, source, level, previous.target(),
                    () -> searchLandingNear(player, source, level, previous.target()));
            return 1;
        }
        var request = OreBiomeLocator.start(level, origin, teleport, result -> {
            if (!isOnline(player)) {
                PENDING.remove(player);
                return;
            }
            BlockPos target = result.position();
            if (target == null) {
                PENDING.remove(player);
                sendSearchFailure(source, result, teleport
                        ? "commands.orebiome.no_landing" : "commands.orebiome.not_found", OreBiomeLocator.SEARCH_RADIUS);
                return;
            }
            if (teleport) {
                checkLanding(player, source, level, target, () -> landingChanged(player, source));
                return;
            }
            PENDING.remove(player);
            LAST_LOCATED.put(player, new Located(dimension, origin, target, System.nanoTime()));
            long distance = Math.round(Math.sqrt(OreBiomeLocator.distanceSquared(
                    target.getX(), target.getZ(), origin.getX(), origin.getZ())));
            source.sendSuccess(() -> Component.translatable("commands.orebiome.found",
                    target.getX(), target.getY(), target.getZ(), distance), false);
            source.sendSuccess(() -> Component.translatable("commands.orebiome.tp_hint"), false);
        });
        if (request != OreBiomeLocator.Start.STARTED) {
            sendStartFailure(source, request);
            return 0;
        }
        PENDING.add(player);
        if (!teleport) LAST_LOCATED.remove(player);
        source.sendSuccess(() -> Component.translatable("commands.orebiome.searching"), false);
        return 1;
    }

    private static boolean isOnline(ServerPlayer player) {
        return player.server.getPlayerList().getPlayer(player.getUUID()) == player;
    }

    private static void searchLandingNear(ServerPlayer player, CommandSourceStack source, ServerLevel level,
            BlockPos anchor) {
        var request = OreBiomeLocator.startLandingNear(level, anchor, result -> {
            if (!isOnline(player)) {
                PENDING.remove(player);
                return;
            }
            if (result.position() == null) {
                PENDING.remove(player);
                sendSearchFailure(source, result, "commands.orebiome.no_nearby_landing", OreBiomeLocator.LANDING_RADIUS);
                return;
            }
            checkLanding(player, source, level, result.position(), () -> landingChanged(player, source));
        });
        if (request != OreBiomeLocator.Start.STARTED) {
            PENDING.remove(player);
            sendStartFailure(source, request);
        }
    }

    private static void checkLanding(ServerPlayer player, CommandSourceStack source, ServerLevel level,
            BlockPos anchor, Runnable onUnsafe) {
        OreBiomeLocator.verifyLanding(level, anchor, target -> {
            if (!isOnline(player)) {
                PENDING.remove(player);
                return;
            }
            if (target == null) {
                onUnsafe.run();
                return;
            }
            PENDING.remove(player);
            player.teleportTo(level, target.getX() + 0.5D, target.getY(), target.getZ() + 0.5D,
                    Set.of(), player.getYRot(), player.getXRot());
            if (player.serverLevel() != level || !player.blockPosition().equals(target)) {
                landingChanged(player, source);
                return;
            }
            source.sendSuccess(() -> Component.translatable("commands.orebiome.success",
                    target.getX(), target.getZ()), false);
        });
    }

    private static void landingChanged(ServerPlayer player, CommandSourceStack source) {
        PENDING.remove(player);
        source.sendFailure(Component.translatable("commands.orebiome.landing_changed"));
    }

    private static void sendStartFailure(CommandSourceStack source, OreBiomeLocator.Start reason) {
        source.sendFailure(Component.translatable(reason == OreBiomeLocator.Start.BUSY
                ? "commands.orebiome.busy" : "commands.orebiome.unavailable"));
    }

    private static void sendSearchFailure(CommandSourceStack source, OreBiomeLocator.Result result,
            String noResultKey, int radius) {
        if (result.failure() == OreBiomeLocator.Failure.LIMIT) {
            source.sendFailure(Component.translatable(radius == OreBiomeLocator.LANDING_RADIUS
                    ? "commands.orebiome.landing_limit" : "commands.orebiome.search_limit"));
        } else if (result.failure() == OreBiomeLocator.Failure.READ_ERROR) {
            source.sendFailure(Component.translatable("commands.orebiome.read_error"));
        } else {
            source.sendFailure(Component.translatable(noResultKey, radius));
        }
    }

    /** 给 {@code /orebiome status} 用的一句话健康结论。 */
    private static String healthText() {
        if (!OreBiomeDiagnostics.injectionAlive()) {
            return "群系替换：⚠ 没有生效（区块生成钩子没被触发）——矿石群系不会生成，请联系模组作者";
        }
        if (OreBiomeDiagnostics.chunks() == 0) {
            return "群系替换：已生效；这次登录还没生成过新区块，走远一点再看看";
        }
        if (OreBiomeDiagnostics.replacedCount() == 0) {
            return "群系替换：已生效，但一次都没替换过（检查保护圈半径，或周围是否全是海洋）";
        }
        return "群系替换：正常（已替换 " + OreBiomeDiagnostics.replacedCount() + " 格群系）";
    }

    /** 「你脚下的群系是什么、是不是矿石群系」这一行，直接回答「这儿为什么没矿」。 */
    private static Component biomeLine(CommandContext<CommandSourceStack> context) {
        Holder<Biome> here;
        try {
            ServerPlayer player = context.getSource().getPlayerOrException();
            here = player.serverLevel().getBiome(player.blockPosition());
        } catch (Exception ignored) {
            // 服务端控制台执行时没有玩家，这一行就不带了
            return Component.literal("你脚下的群系：控制台没有坐标，略过");
        }
        String id = here.unwrapKey().map(key -> key.location().toString()).orElse("未知");
        Component name = here.unwrapKey()
                .<Component>map(key -> Component.translatable(
                        "biome." + key.location().getNamespace() + "." + key.location().getPath()))
                .orElse(Component.literal("未知"));
        boolean ore = SpawnGuard.isOreBiome(here);
        return Component.literal("你脚下的群系：").append(name)
                .append(Component.literal("（" + id + "）"))
                .append(Component.literal(ore
                        ? "  ← 就是矿石群系，这里一定有矿"
                        : "  ← 不是矿石群系，所以这附近没有模组的矿"));
    }

    /** 群系大小档位的中文说法，显示实际片区直径。 */
    private static String biomeSizeText(OreBiomeSettings settings) {
        OreBiomeSettings.BiomeSize size = settings.biomeSize();
        String label = switch (size) {
            case SMALL -> "小";
            case MEDIUM -> "中";
            case LARGE -> "大";
            case HUGE -> "超大";
        };
        int diameter = switch (size) {
            case SMALL -> 170;
            case MEDIUM -> 340;
            case LARGE -> 690;
            case HUGE -> 1840;
        };
        String coverage = switch (size) {
            case SMALL -> "0.03%";
            case MEDIUM -> "0.13%";
            case LARGE -> "0.55%";
            case HUGE -> "0.22%";
        };
        return label + "（片区直径约 " + diameter + " 格，地形筛选前估算占比 " + coverage + "）";
    }

    private static String spawnGuardText(OreBiomeSettings settings,
            CommandContext<CommandSourceStack> context) {
        int guard = settings.spawnDistance();
        if (guard <= 0) {
            return "关闭（贴着出生点也刷矿）";
        }
        String text = "距出生点 " + guard + " 格以内没有矿石群系（更不会有矿）";
        try {
            ServerPlayer player = context.getSource().getPlayerOrException();
            // 保护圈是按主世界出生点算的，站在下界/末地时也要拿主世界的出生点，
            // 否则报出来的「离出生点多远」是错的。
            ServerLevel overworld = player.server.getLevel(Level.OVERWORLD);
            BlockPos spawn = (overworld != null ? overworld : player.serverLevel()).getSharedSpawnPos();
            long dx = player.blockPosition().getX() - spawn.getX();
            long dz = player.blockPosition().getZ() - spawn.getZ();
            long dist = Math.round(Math.sqrt(dx * dx + dz * dz));
            text += "；你当前离出生点约 " + dist + " 格（"
                    + (dist < guard ? "还在保护圈内" : "已出保护圈") + "）";
        } catch (Exception ignored) {
            // 服务端控制台执行时没有玩家，就不带这句
        }
        return text;
    }

    private OreBiomeCommand() {
    }
}
