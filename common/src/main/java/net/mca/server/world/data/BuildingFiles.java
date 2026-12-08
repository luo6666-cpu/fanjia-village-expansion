package net.mca.server.world.data;

import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 建筑落地方式（chs.67/72）：
 * 1. **优先**用已转换好的原版结构 `data/mca/structures/<类型>.nbt`（由 `convert_litematic.py` 从你的 litematic 转出），
 *    用原版 `/place template` 放置——不依赖投影模组、不会运行时解析 litematic；
 * 2. 没有转换文件才退回运行时 litematic 粘贴；
 * 3. 再没有就退回原版村庄结构（{@link BuildingTemplates}）。
 */
public final class BuildingFiles {
    /**
     * 用户放 litematic 的目录（chs.81）。
     *
     * <p>原来写死成 {@code D:\凡家物语\litematic 建筑文件\}，这个绝对路径会被打进发布包：
     * 换台机器、换个用户名，运行时 litematic 兜底就静默失效（还查不出原因）。
     * 现在按优先级取：系统属性 {@code -Dmca.litematic.dir=...} → 游戏目录下的 {@code litematic} 文件夹。
     */
    private static final String DIR = resolveDir();

    private static String resolveDir() {
        String override = System.getProperty("mca.litematic.dir");
        if (override != null && !override.isBlank()) {
            return override.endsWith(File.separator) || override.endsWith("/") ? override : override + File.separator;
        }
        return "litematic" + File.separator;
    }

    /** 已经有转换好的原版结构（`resources/data/mca/structures/<type>.nbt`）的类型。 */
    private static final Set<String> CONVERTED = Set.of(
            "house", "farm_storage", "library", "church", "storage", "butcher", "blacksmith");

    /** 建筑类型 → 文件名。 */
    public static final Map<String, String> FILES = new LinkedHashMap<>();

    static {
        FILES.put("farm_storage", "农库.litematic");
        FILES.put("house", "住房.litematic");
        FILES.put("library", "图书馆.litematic");
        FILES.put("church", "教堂.litematic");
        FILES.put("storage", "税库.litematic");
        FILES.put("butcher", "肉铺.litematic");
        FILES.put("blacksmith", "铁匠铺_三.litematic");
    }

    /** 每种建筑的占地（X/Z），用于选址避让。 */
    public static final Map<String, int[]> SIZE = new LinkedHashMap<>();

    /** 底部跳几层（chs.74：全部不跳——删底层会让房子悬空）。 */
    private static final Map<String, Integer> SKIP_BOTTOM = Map.of();

    static {
        SIZE.put("house", new int[]{13, 15});
        SIZE.put("farm_storage", new int[]{19, 16});
        SIZE.put("library", new int[]{26, 38});
        SIZE.put("church", new int[]{19, 26});
        SIZE.put("storage", new int[]{20, 22});
        SIZE.put("butcher", new int[]{10, 6});
        SIZE.put("blacksmith", new int[]{21, 24});
    }

    /** 某类型的占地（X,Z）；没有就按 7×8 小屋算。 */
    public static int[] sizeOf(String type) {
        return SIZE.getOrDefault(type, new int[]{7, 8});
    }

    /** 最多往上抬几格（地形太夸张就放弃抬升，保持原高度）。 */
    private static final int MAX_LIFT = 8;

    /**
     * 落地高度：把建筑抬到"整块占地范围内都是空气"的那一层。
     *
     * <p>原因：{@code /place template} 会把结构里自带的空气格也写进世界，
     * 所以贴着地面放会把脚下的草/土/树冠/水面整片抹掉（这就是"建完附近方块没了"）。
     * 抬到最高地表之上，结构就只覆盖空气，原有地形一格都不动。
     *
     * @return 抬升后的落点（X/Z 不变）；抬不动时返回原坐标
     */
    public static BlockPos safeOrigin(ServerWorld world, String type, BlockPos origin) {
        int[] size = sizeOf(type);
        return safeOrigin(world, size[0], size[1], origin);
    }

    /** 同上，直接给占地尺寸（普通住房用 7×8 的小屋模板）。 */
    public static BlockPos safeOrigin(ServerWorld world, int sizeX, int sizeZ, BlockPos origin) {
        // chs.178 修复（用户反馈"工地地面比原地形高一格"）：
        // 原来取占地内**最高**的那一列 → 地形只要有 1 格起伏，整栋楼就被抬高 1 格，
        // 看起来就像"房子飘在地面上"。改成取**中位数**：房子落在大多数地面的高度上，
        // 高出来的边角由村民按图纸挖掉（chs.143）。
        java.util.List<Integer> tops = new java.util.ArrayList<>();
        int limit = origin.getY() + MAX_LIFT;
        for (int dx = 0; dx < Math.max(1, sizeX); dx++) {
            for (int dz = 0; dz < Math.max(1, sizeZ); dz++) {
                int px = origin.getX() + dx;
                int pz = origin.getZ() + dz;
                if (!world.getChunkManager().isChunkLoaded(px >> 4, pz >> 4)) {
                    continue;
                }
                tops.add(world.getTopY(Heightmap.Type.MOTION_BLOCKING, px, pz));
            }
        }
        if (tops.isEmpty()) {
            return origin;
        }
        tops.sort(Integer::compareTo);
        int best = tops.get(tops.size() / 2);
        if (Boolean.getBoolean("mca.houseAcceptance")) {
            net.mca.MCA.LOGGER.info("[MCA/Site] 选址高度 {}x{}: 最低={} 中位={} 最高={} -> 采用 {}（原来会取最高 {}）",
                    sizeX, sizeZ, tops.get(0), best, tops.get(tops.size() - 1), best, tops.get(tops.size() - 1));
        }
        if (best > limit) {
            return origin;
        }
        return new BlockPos(origin.getX(), best, origin.getZ());
    }

    private BuildingFiles() {
    }

    // —————————————————— 第零规则：结构必须由村民逐块放置（chs.83）——————————————————

    /** 哪些建筑类型真的有 `data/mca/structures/<type>.nbt`（缓存；缺文件的类型不能开工）。 */
    private static final java.util.Map<String, Boolean> HAS_STRUCTURE = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 这个类型有没有可供村民逐块放置的结构文件。
     *
     * <p>chs.109 修：`BUILD_ORDER` 里的 pasture / infirmary 只有原版模板，没有 nbt 资源，
     * 结果每 10 秒“开工 → 立刻撤销”刷屏。开工前必须先问这里，不能等工地建好才发现。
     */
    public static boolean hasBlockStructure(String type) {
        if (type == null || type.isEmpty()) {
            return false;
        }
        return HAS_STRUCTURE.computeIfAbsent(type, key -> {
            try (java.io.InputStream in = BuildingFiles.class.getResourceAsStream("/data/mca/structures/" + key + ".nbt")) {
                return in != null;
            } catch (java.io.IOException e) {
                return false;
            }
        });
    }

    /**
     * 把 `data/mca/structures/<type>.nbt` 的方块摊平成"待放置清单"，写进 {@code Build}。
     *
     * @return false 表示没有这个结构文件（调用方应放弃这栋建筑，不得退回 `/place template`）
     */
    public static boolean loadStructureForWork(ServerWorld world, String type, BlockPos origin,
                                               java.util.List<BlockPos> outPos, java.util.List<net.minecraft.block.BlockState> outState,
                                               java.util.List<net.minecraft.nbt.NbtCompound> outBlockEntity) {
        outPos.clear();
        outState.clear();
        if (outBlockEntity != null) {
            outBlockEntity.clear();
        }
        net.minecraft.nbt.NbtCompound root;
        try (java.io.InputStream in = BuildingFiles.class.getResourceAsStream("/data/mca/structures/" + type + ".nbt")) {
            if (in == null) {
                return false;
            }
            root = net.minecraft.nbt.NbtIo.readCompressed(in);
        } catch (Exception e) {
            net.mca.MCA.LOGGER.warn("[MCA/RuleZero] 读取结构 {} 失败：{}", type, e.toString());
            return false;
        }
        if (root == null) {
            return false;
        }
        net.minecraft.nbt.NbtList palette = root.getList("palette", 10);
        net.minecraft.nbt.NbtList blocks = root.getList("blocks", 10);
        if (palette.isEmpty() || blocks.isEmpty()) {
            return false;
        }
        for (int i = 0; i < blocks.size(); i++) {
            net.minecraft.nbt.NbtCompound entry = blocks.getCompound(i);
            int stateIdx = entry.getInt("state");
            if (stateIdx < 0 || stateIdx >= palette.size()) {
                continue;
            }
            net.minecraft.nbt.NbtCompound pal = palette.getCompound(stateIdx);
            String name = pal.getString("Name");
            // chs.102：陶土（陶瓦）在村庄周围根本采不到 —— 结构里的陶土一律换成圆石（原石）
            if (name.endsWith("_terracotta")) {
                name = "minecraft:cobblestone";
            }
            // chs.100：Forge 1.20.1 已把 short_grass 重命名为 grass，按 ID 注册查找时旧名不存在。
            // 精确映射到实际存在的 grass，避免这 9 格被静默丢弃；asset NBT 与其它材质均不变。
            if ("minecraft:short_grass".equals(name)) {
                name = "minecraft:grass";
            }
            if (name.isEmpty() || "minecraft:air".equals(name) || "minecraft:cave_air".equals(name)) {
                continue;
            }
            net.minecraft.util.Identifier id = net.minecraft.util.Identifier.tryParse(name);
            if (id == null) {
                continue;
            }
            net.minecraft.block.Block block = net.minecraft.registry.Registries.BLOCK.get(id);
            net.minecraft.block.BlockState st = block.getDefaultState();
            // chs.139 修复（用户反馈"泥土被建在房子上面"）：结构文件里混进了扫描时框进去的**地形方块**
            // （实测 blacksmith.nbt 有 268 个 grass_block、butcher.nbt 有 51 个 grass_block + 7 个 dirt），
            // 村民严格按图纸放，结果草皮/泥土被砌到建筑上。这里直接把纯地形方块过滤掉。
            if (isTerrainBlock(block)) {
                continue;
            }
            if (pal.contains("Properties", 10)) {
                net.minecraft.nbt.NbtCompound props = pal.getCompound("Properties");
                for (String key : props.getKeys()) {
                    net.minecraft.state.property.Property<?> property = block.getStateManager().getProperty(key);
                    if (property == null) {
                        continue;
                    }
                    st = withProperty(st, property, props.getString(key));
                }
            }
            net.minecraft.nbt.NbtList posList = entry.getList("pos", 3);
            if (posList.size() != 3) {
                continue;
            }
            outPos.add(origin.add(posList.getInt(0), posList.getInt(1), posList.getInt(2)));
            outState.add(st);
            if (outBlockEntity != null && entry.contains("nbt", 10)) {
                outBlockEntity.add(entry.getCompound("nbt").copy());
            } else if (outBlockEntity != null) {
                outBlockEntity.add(new net.minecraft.nbt.NbtCompound());
            }
        }
        return !outPos.isEmpty();
    }

    /** chs.139：纯地形方块（扫描结构时带进去的地面），施工方案里一律跳过。 */
    static boolean isTerrainBlock(net.minecraft.block.Block block) {
        return block == net.minecraft.block.Blocks.GRASS_BLOCK
                || block == net.minecraft.block.Blocks.DIRT
                || block == net.minecraft.block.Blocks.COARSE_DIRT
                || block == net.minecraft.block.Blocks.ROOTED_DIRT
                || block == net.minecraft.block.Blocks.PODZOL
                || block == net.minecraft.block.Blocks.MYCELIUM
                || block == net.minecraft.block.Blocks.DIRT_PATH;
    }

    @SuppressWarnings("unchecked")
    private static <T extends Comparable<T>> net.minecraft.block.BlockState withProperty(
            net.minecraft.block.BlockState state, net.minecraft.state.property.Property<T> property, String value) {
        return property.parse(value).map(parsed -> state.with(property, parsed)).orElse(state);
    }

    /** 逐块放置：每次最多 budget 格，全部由 {@code worker} 亲手放；没放完返回 false（下一轮继续）。 */
    /** @return 新的游标（== positions.size() 表示整栋放完；中途被拒绝则停在原处） */
    public static int placeByVillagers(ServerWorld world, net.mca.entity.VillagerEntityMCA worker,
                                       java.util.List<BlockPos> positions,
                                       java.util.List<net.minecraft.block.BlockState> states,
                                       int cursor, int budget) {
        if (positions.isEmpty()) {
            return 0;
        }
        int i = cursor;
        int placed = 0;
        for (; i < positions.size() && placed < budget; i++) {
            if (!net.mca.server.world.data.VillageWork.place(world, worker, positions.get(i), states.get(i), false)) {
                return i; // 第零规则：村民不在场/够不到 → 停下等，绝不代劳
            }
            placed++;
        }
        // chs.100：整栋放完就把手里当建材的那块方块放下（不留一坨方块黏在手上）
        if (i >= positions.size() && worker != null) {
            net.mca.server.world.data.VillageWork.clearBlockFromHand(worker);
        }
        return i;
    }

    public static String pathFor(String type) {
        String name = FILES.get(type);
        return name == null ? null : DIR + name;
    }

    /** 放一栋该类型的建筑：优先转换好的原版结构，其次运行时 litematic，最后原版村庄结构。返回是否成功。 */
    public static boolean place(ServerWorld world, String type, BlockPos origin) {
        if (CONVERTED.contains(type)) {
            ServerCommandSource source = world.getServer().getCommandSource().withSilent();
            int result = world.getServer().getCommandManager().executeWithPrefix(source,
                    "place template mca:" + type + " "
                            + origin.getX() + " " + origin.getY() + " " + origin.getZ());
            if (result > 0) {
                return true;
            }
        }
        String path = pathFor(type);
        if (path != null && new File(path).isFile()) {
            int skip = SKIP_BOTTOM.getOrDefault(type, 0);
            if (LitematicaPaster.paste(world, path, origin, skip) > 0) {
                return true;
            }
        }
        return BuildingTemplates.place(world, type, origin);
    }
}
