package cn.blockforge.generated.orebiomereborn.worldgen;

import cn.blockforge.generated.orebiomereborn.config.OreBiomeSettings;

import java.util.ArrayList;
import java.util.List;

/**
 * 给矿石群系增加一层只影响水平面的片区遮罩（圆斑方案）。
 *
 * <p>做法：按档位格距 L 铺一张隐形网格，每个格子用坐标 + 世界种子哈希出
 * 「放不放一片」（出斑率见 {@link OreBiomeSettings.BiomeSize}）、斑心在格内的抖动、
 * 斑的半径 r ∈ [patchRadiusMin, patchRadiusMax]·L。落在任何一片圆斑里的坐标就保留
 * 矿石群系，斑外维持原版群系。半径再叠两层低频平滑噪声做起伏，边界不是死板的正圆。</p>
 *
 * <p>这套遮罩是片区大小的唯一决定者：矿石群系不登记进原版气候表参与「最近邻」竞争
 * （那会把片区切成气候噪声尺度的碎块，档位形同虚设），而是由注入在遮罩通过后当场改名，
 * 所以直径就是半径 ×2，参数和观感一一对应。</p>
 *
 * <p>生成和定位共用同一个出斑率：降低这个门槛只会减少候选片区，不会改变同一种子下
 * 剩余片区的圆心、半径和边缘形状。</p>
 *
 * <p>海洋、河流、沙滩、海岸、恶地则由 {@link OreBiomeLandFilter} 按群系 ID 单独排除。</p>
 */
public final class OreBiomePatchMask {

    /** 防止圆斑网格和世界坐标轴完全对齐。 */
    private static final double OFFSET_X = 173.0D;
    private static final double OFFSET_Z = -421.0D;

    /** 同一格子的四个哈希各用一个盐值，互不相关。 */
    private static final long SALT_PRESENT = 0L;
    private static final long SALT_JITTER_X = 0x5DEECE66DL;
    private static final long SALT_JITTER_Z = 0x0E52B9D7L;
    private static final long SALT_RADIUS = 0x2545F491L;
    /** 边界起伏用的两层低频噪声的格距系数（相对档位格距 L）。 */
    private static final double WOBBLE_CELL_A = 0.9D;
    private static final double WOBBLE_CELL_B = 2.3D;
    private static final double WOBBLE_AMP_A = 0.10D;
    private static final double WOBBLE_AMP_B = 0.06D;
    /** 半径最大可被起伏放大到的倍数，先按它做一次便宜的粗筛。 */
    private static final double WOBBLE_MAX_SCALE = 1.25D;

    private OreBiomePatchMask() {
    }

    /** 当前坐标是否落在某片矿石圆斑里。只做少量算术，适合世界生成线程调用。 */
    public static boolean allows(int blockX, int blockZ) {
        return allows(blockX, blockZ, OreBiomeSettings.get().biomeSize(), SpawnGuard.worldSeed());
    }

    /** 定位的后台预筛用开始查找时记录的档位和种子，不读取服务端世界。 */
    static boolean allows(int blockX, int blockZ, OreBiomeSettings.BiomeSize size, long seed) {
        double lattice = size.patchLatticeBlocks();
        double probability = size.patchProbability();

        double x = blockX + OFFSET_X;
        double z = blockZ + OFFSET_Z;
        int cellX = (int) Math.floor(x / lattice);
        int cellZ = (int) Math.floor(z / lattice);

        // 半径最大 0.70·L，乘上起伏上限 1.25 再算上斑心抖动，最远也伸不过 1.2 个格距，
        // 所以检查周围 3×3 的格子就够。
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                int ci = cellX + dx;
                int cj = cellZ + dz;
                double present = hash(ci, cj, seed ^ SALT_PRESENT);
                if (present >= probability) {
                    continue;
                }
                double jitterX = hash(ci, cj, seed ^ SALT_JITTER_X);
                double jitterZ = hash(ci, cj, seed ^ SALT_JITTER_Z);
                double radiusHash = hash(ci, cj, seed ^ SALT_RADIUS);
                double centerX = center(ci, lattice, jitterX);
                double centerZ = center(cj, lattice, jitterZ);
                double radius = radius(size, lattice, radiusHash);

                double vecX = x - centerX;
                double vecZ = z - centerZ;
                double distSq = vecX * vecX + vecZ * vecZ;
                double maxRadius = radius * WOBBLE_MAX_SCALE;
                if (distSq > maxRadius * maxRadius) {
                    continue; // 粗筛：绝大多数邻居格子到这里就排除了
                }
                double wobble = WOBBLE_AMP_A * (valueNoise(x, z, lattice * WOBBLE_CELL_A, seed) - 0.5D) * 2.0D
                        + WOBBLE_AMP_B * (valueNoise(x, z, lattice * WOBBLE_CELL_B, seed) - 0.5D) * 2.0D;
                double edge = radius * (1.0D + wobble);
                if (distSq <= edge * edge) {
                    return true;
                }
            }
        }
        return false;
    }

    record PatchBounds(double x, double z, double radius) {
    }

    /** 保守地圈住可能碰到搜索范围的圆斑；斑心可以在范围外，边缘仍有可能在范围内。 */
    static List<PatchBounds> intersectingPatches(int blockX, int blockZ, int searchRadius,
            OreBiomeSettings.BiomeSize size, long seed) {
        double lattice = size.patchLatticeBlocks();
        int baseX = (int) Math.floor((blockX + OFFSET_X) / lattice);
        int baseZ = (int) Math.floor((blockZ + OFFSET_Z) / lattice);
        int reach = (int) Math.ceil(searchRadius / lattice) + 2;

        List<PatchBounds> result = new ArrayList<>();
        for (int cj = baseZ - reach; cj <= baseZ + reach; cj++) {
            for (int ci = baseX - reach; ci <= baseX + reach; ci++) {
                if (hash(ci, cj, seed ^ SALT_PRESENT) >= size.patchProbability()) {
                    continue;
                }
                double x = center(ci, lattice, hash(ci, cj, seed ^ SALT_JITTER_X)) - OFFSET_X;
                double z = center(cj, lattice, hash(ci, cj, seed ^ SALT_JITTER_Z)) - OFFSET_Z;
                double bound = radius(size, lattice, hash(ci, cj, seed ^ SALT_RADIUS)) * WOBBLE_MAX_SCALE;
                // 群系取样还可能选中相邻群系格，候选范围额外留出边缘余量。
                double reachToEdge = searchRadius + bound + 8;
                double dx = x - blockX;
                double dz = z - blockZ;
                if (dx * dx + dz * dz <= reachToEdge * reachToEdge) {
                    result.add(new PatchBounds(x, z, bound));
                }
            }
        }
        return result;
    }

    private static double center(int cell, double lattice, double jitter) {
        return (cell + 0.5D + (jitter - 0.5D) * 0.55D) * lattice;
    }

    private static double radius(OreBiomeSettings.BiomeSize size, double lattice, double radiusHash) {
        return (size.patchRadiusMin() + (size.patchRadiusMax() - size.patchRadiusMin()) * radiusHash) * lattice;
    }

    /**
     * 二维平滑值噪声：四个网格角点做双线性插值，并用 smoothstep 让边界不生硬。
     * 这里只用来给圆斑边缘加起伏，格距和档位格距成比例，所以四档观感一致。
     */
    private static double valueNoise(double x, double z, double cell, long seed) {
        double cellX = Math.floor(x / cell);
        double cellZ = Math.floor(z / cell);
        double localX = x / cell - cellX;
        double localZ = z / cell - cellZ;
        double tx = smooth(localX);
        double tz = smooth(localZ);

        double a = hash((int) cellX, (int) cellZ, seed ^ 0xB16B00B5L);
        double b = hash((int) cellX + 1, (int) cellZ, seed ^ 0xB16B00B5L);
        double c = hash((int) cellX, (int) cellZ + 1, seed ^ 0xB16B00B5L);
        double d = hash((int) cellX + 1, (int) cellZ + 1, seed ^ 0xB16B00B5L);
        double top = a + (b - a) * tx;
        double bottom = c + (d - c) * tx;
        return top + (bottom - top) * tz;
    }

    private static double smooth(double value) {
        return value * value * (3.0D - 2.0D * value);
    }

    /** 稳定的 64 位坐标 + 种子哈希，不依赖世界随机数，重启也不会变。 */
    private static double hash(int x, int z, long seed) {
        long value = ((long) x * 0x9E3779B97F4A7C15L)
                ^ ((long) z * 0xC2B2AE3D27D4EB4FL)
                ^ (seed * 0xD1B54A32D192ED03L);
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        value ^= value >>> 31;
        return (value >>> 11) * (1.0D / (1L << 53));
    }
}
