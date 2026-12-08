package net.mca.server.world.data;

import net.mca.entity.VillagerEntityMCA;
import net.mca.ProfessionsMCA;
import net.mca.entity.ai.Memories;
import net.mca.server.SpawnQueue;
import net.mca.util.WorldUtils;
import net.minecraft.block.BedBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CropBlock;
import net.minecraft.block.FarmlandBlock;
import net.minecraft.block.PlantBlock;
import net.minecraft.block.enums.BedPart;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.SwordItem;
import net.minecraft.item.Items;
import net.minecraft.loot.context.LootContextParameterSet;
import net.minecraft.loot.context.LootContextParameters;
import net.minecraft.loot.context.LootContextTypes;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockBox;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.GlobalPos;
import net.minecraft.village.VillagerProfession;
import net.minecraft.world.Heightmap;
import net.minecraft.world.PersistentState;
import net.minecraft.world.poi.PointOfInterestStorage;
import net.minecraft.world.poi.PointOfInterestTypes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 村庄自治：
 * 1) 把加载范围内的原版村民转成 MCA 村民（保留职业/交易/等级）；
 * 2) 给失业的 MCA 村民按附近工作站分配原版职业；
 * 3) 住房不足时，村民自己盖房（可多栋并行施工；盖好即登记成正式 MCA 建筑，村界随之扩张）。
 */
public class VillageUpkeep extends PersistentState {
    private static final String DATA_ID = "mca_village_upkeep";

    private static final int PEACE_BUILD_SECONDS = 90;
    /** 和平时期的并行工地数。 */
    private static final int PEACE_MAX_CONCURRENT = 4;

    /** chs.109：缺结构文件的提示（村 id:类型 只打一次日志，不刷屏）。 */
    private static final Set<String> MISSING_STRUCTURE_WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static int buildSeconds(Village village) {
        return VillageGrowth.boosted(village) ? net.mca.Config.getInstance().houseBuildSeconds : PEACE_BUILD_SECONDS;
    }
    /** 同一个村**同时开工**的房数上限：多个村民一起盖，不再一栋一栋排队。 */
    /** chs.81：并行工地数 —— 战争村用配置（默认 8），和平村用原版 4。 */
    private static int maxConcurrentBuilds(Village village) {
        if (VillageGrowth.boosted(village)) {
            return Math.max(1, net.mca.Config.getInstance().maxConcurrentBuilds);
        }
        return PEACE_MAX_CONCURRENT;
    }
    /** 两栋房**开工**之间的间隔（10 秒）：错开一点只是让粒子/广播别糊在一起。 */
    private static final int NEXT_BUILD_TICKS = 200;
    /** chs.81：两栋房之间的间隔也按发展速度压缩（原 10 秒，3× 时约 3.3 秒，下限 40 tick）。 */
    /** chs.81：两栋之间的间隔 —— 战争村按倍率压缩（10 秒 → 约 3.3 秒），和平村保持原版 10 秒。 */
    private static int nextBuildTicks(Village village) {
        if (!VillageGrowth.boosted(village)) {
            return NEXT_BUILD_TICKS;
        }
        return Math.max(40, (int) (NEXT_BUILD_TICKS / Math.max(1.0f, VillageGrowth.speed(village))));
    }
    /** chs.81：选址失败后的冷却（tick）。一次 findSiteFor 可能扫几十万个方块，不能每 10 秒重来。 */
    private static final int SITE_FAIL_COOLDOWN = 1200;
    /** 自建房与任何已有房屋（含玩家/别人盖的）之间要留的最小水平间距。 */
    private static final int HOUSE_GAP = 5;

    /** 自建住房的占地，与结构文件一致。 */
    static final int HOUSE_X = 13;
    static final int HOUSE_Y = 8;
    static final int HOUSE_Z = 15;

    /** 房子外墙外这一圈必须基本平（树、石头堆、土坡都会被挡掉）。 */
    private static final int CLEAR_MARGIN = 2;
    /** 再往外这一圈不能有树/高地：高出地面 2 格以上就否决。 */
    private static final int TREE_MARGIN = 4;

    /** 工地保存落点与临时用料，路径和进度从村民、世界实际状态重建。 */
    public static final class Build {
        final BlockPos origin;
        final String type;
        Identifier blueprintId;
        VillageBlueprint blueprint;
        VillageBuildSupply supply;
        Item needItem;
        int needCount;
        int needMinimum;
        String status;
        boolean returningToSite;
        UUID builder;
        boolean planned;
        boolean materialsTaken;
        List<BlockPos> pendingPos;
        List<BlockState> pendingState;
        boolean[] placedFlags;
        /** chs.113：上一次全量校验 placedFlags 的时间（0 = 还没扫过）。 */
        long layerScanAt;
        /** chs.114：建造工卡住检测（位置 + 最后移动时间）与清理超时。 */
        BlockPos lastWorkerPos;
        long lastWorkerMoveAt;
        long cleanupSince;
        /** chs.117：最后一次真正放了方块的时间（卡住判定要按"有没有进展"，不能只看人有没有动）。 */
        long lastProgressAt;
        /** chs.118：正在走去哪个村库箱子取料（null = 没在取料）。 */
        BlockPos fetchTarget;
        /** chs.118：这次去村库要搬哪一类材料（null = 脚手架方块）。 */
        VillageMaterials.Category fetchCategory;
        /** chs.119：当前到底缺哪一类材料（告诉采集工，别去采另一种）。 */
        VillageMaterials.Category needCategory;
        /** chs.180：玩家在蓝图里点了"停工"（放人、不消耗材料、不推进）。 */
        boolean paused;
        /** chs.176：为了"远程施工"而强制加载的区块（chunkLong）。 */
        final java.util.Set<Long> forcedChunks = new java.util.HashSet<>();
        /** chs.147：VillageBuilder 内部的"原地不动"检测（和 advanceBuilds 的卡住判定分开，互不干扰）。 */
        net.minecraft.util.math.Vec3d builderLastPos;
        long builderLastMoveAt;
        /** chs.124：卡住传送的冷却与次数（否则会每 8 秒把同一个工人传送一次，死循环）。 */
        long lastUnstuckAt;
        int unstuckCount;
        /** chs.127：从什么时候开始一直缺材料（超过 5 分钟就撤销工地，别越堆越多）。 */
        long waitingSince;
        /** chs.114：连续几次超时才真正撤场（单次卡住只换人，不毁掉工地）。 */
        int stallCancels;
        BlockPos placeAt;
        long idleSince;
        boolean structureMissing;
        double maxPlaceDistance;
        boolean waitingMaterials;
        boolean cleanup;
        String cancelReason;
        long nextAction;
        /** chs.136：缺料后"重新尝试派建造工"的独立节流时间（与 nextAction 解耦）。
         *  原来 WAITING_MATERIALS 把 nextAction 推到 now+60、advanceBuilds 又用 nextAction 挡整轮、
         *  派工再要求 time%20==0 —— 三个时间戳互相推后，工地几乎永远派不到人。现在派工只看这个字段。 */
        long nextDispatchAt;
        int minX, maxX, minY, maxY, minZ, maxZ;
        final BuilderRoute route = new BuilderRoute();
        final Set<BlockPos> targetPositions = new HashSet<>();
        final Map<BlockPos, ItemStack> steps = new LinkedHashMap<>();
        /** 蓝图里永远放不住的装饰块（缺土壤/支撑），跳过后在这里记账。 */
        final Set<Long> unsupported = new HashSet<>();
        int skippedUnsupported;
        /** chs.207：整层一件都放不上的起始时间（0 = 没卡住）。连续卡满 600 tick 才标记 unsupported。 */
        long stallLayerAt;
        /** chs.207：currentLayer 的结果缓存 + 脏标记（放了方块 / 标了 unsupported / 全量校验后置脏）。 */
        List<Integer> cachedLayer;
        boolean layerDirty = true;
        /** chs.207：建造工走到钉住的站位的时刻（0 = 还没到）。站稳一小会儿才允许判"这里放不了"。 */
        long standArrivedAt;
        int stallTicks;
        /** chs.204：当前钉住的目标索引（-1 = 没钉）。只放内存，不写 NBT。
         *  不钉住的话，VillageBuilder 每 tick 按"离村民最近"重排目标，村民走到两块中间时
         *  目标会来回翻，表现出来就是原地往返（实测反向 184 次、净位移 1 格、活动范围 8 格）。 */
        int targetIndex = -1;
        /** chs.204：黏住的站位与到期时间（不写 NBT）。防止每 tick 重新挑站位导致两点往返。 */
        net.minecraft.util.math.Vec3d standTarget;
        long standUntil;
        /** chs.204：当前路线已经指向的站位（避免每 tick 重建路径）。 */
        net.minecraft.util.math.Vec3d routeGoal;
        /** chs.204：建造工"走不到工地"检测用（不写 NBT）。 */
        net.minecraft.util.math.BlockPos lastApproachPos;
        long lastApproachAt;
        /** chs.112：离线脚手架施工方案（所有 nbt 建筑通用）。 */
        BuildPlan plan;
        int planCursor;
        int planPhase;
        boolean planAttempted;
        final Set<Long> holeDone = new HashSet<>();

        Build(BlockPos origin, String type) {
            this.origin = origin;
            this.type = type;
        }

        boolean exact() { return blueprintId != null; }
    }

    /** 每个村正在施工的房（key = 村庄 id，可以同时好几栋）。 */
    private final Map<Integer, List<Build>> builds = new HashMap<>();
    private final Map<Integer, Long> lastBuilt = new HashMap<>();
    private final List<Long> houseSites = new ArrayList<>();
    /** chs.76：本存档加载后只跑一次的建筑修复（早期版本留下的悬空建筑补地基）。 */
    private boolean repairedOnce;
    /** 旧存档补登记失败过的房址（只在内存里，重进存档再试一次）。 */
    private final List<Long> backfillFailed = new ArrayList<>();
    /** 「找不到地」提示的防刷屏记录（村 id → 上次广播时间）。 */
    private final Map<Integer, Long> lastNoSiteHint = new HashMap<>();
    /** chs.81：每村上一次选址失败的 tick（用于冷却，见 {@link #SITE_FAIL_COOLDOWN}）。 */
    private final Map<Integer, Long> lastSiteFail = new HashMap<>();
    /** chs.204：缺料播报已经升到第几级（key = 工地 origin.asLong()），每级每工地只播一次。
     *  只放内存、不写 NBT（Build 要序列化，不想为播报去动存档格式）。 */
    private static final java.util.Map<Long, Integer> STARVE_LEVEL = new java.util.concurrent.ConcurrentHashMap<>();

    public VillageUpkeep() {
    }

    public VillageUpkeep(NbtCompound nbt) {
        NbtCompound map = nbt.getCompound("builds");
        for (String key : map.getKeys()) {
            try {
                int id = Integer.parseInt(key);
                NbtElement entry = map.get(key);
                if (entry instanceof NbtList list) {
                    // 新格式：一个村可以有多栋同时在施工
                    for (NbtElement e : list) {
                        if (e instanceof NbtCompound b) {
                            Build build = new Build(BlockPos.fromLong(b.getLong("origin")),
                                    b.getString("type").isEmpty() ? null : b.getString("type"));
                            build.planned = b.getBoolean("planned");
                            build.materialsTaken = b.getBoolean("materialsTaken");
                            readConstruction(b, build);
                            builds.computeIfAbsent(id, k -> new ArrayList<>()).add(build);
                        }
                    }
                } else if (entry instanceof NbtCompound b) {
                    // 旧格式：一个村最多一栋
                    Build build = new Build(BlockPos.fromLong(b.getLong("origin")),
                            b.getString("type").isEmpty() ? null : b.getString("type"));
                    readConstruction(b, build);
                    builds.computeIfAbsent(id, k -> new ArrayList<>()).add(build);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        NbtCompound last = nbt.getCompound("lastBuilt");
        for (String key : last.getKeys()) {
            try {
                lastBuilt.put(Integer.parseInt(key), last.getLong(key));
            } catch (NumberFormatException ignored) {
            }
        }
        for (long site : nbt.getLongArray("houseSites")) {
            houseSites.add(site);
        }
    }

    private static void readConstruction(NbtCompound nbt, Build build) {
        if (nbt.contains("blueprint")) build.blueprintId = Identifier.tryParse(nbt.getString("blueprint"));
        if (nbt.containsUuid("builder")) build.builder = nbt.getUuid("builder");
        if (nbt.contains("placeAt")) build.placeAt = BlockPos.fromLong(nbt.getLong("placeAt"));
        build.cleanup = nbt.getBoolean("cleanup");
        build.paused = nbt.getBoolean("paused");
        build.cancelReason = nbt.getString("cancelReason");
        for (NbtElement element : nbt.getList("steps", NbtElement.COMPOUND_TYPE)) {
            NbtCompound step = (NbtCompound) element;
            ItemStack item = ItemStack.fromNbt(step.getCompound("item"));
            if (VillageMaterials.isStep(item)) build.steps.put(BlockPos.fromLong(step.getLong("pos")), item);
        }
    }

    public static VillageUpkeep get(ServerWorld world) {
        return world.getPersistentStateManager().getOrCreate(VillageUpkeep::new, VillageUpkeep::new, DATA_ID);
    }

    /** 给材料保障系统读某村工地用（只读）。 */
    static java.util.Collection<List<Build>> buildsFor(ServerWorld world, int villageId) {
        VillageUpkeep upkeep = get(world);
        java.util.Collection<List<Build>> all = upkeep.builds.values();
        java.util.List<List<Build>> result = new java.util.ArrayList<>();
        List<Build> own = upkeep.builds.get(villageId);
        if (own != null) result.add(own);
        return result;
    }

    // —————— chs.180：蓝图界面的工地管理（查看 / 删除 / 移动 / 停工 / 开工）——————

    /** chs.180：把某村工地打包成蓝图「工地」页需要的网络数据。 */
    public static net.mca.network.s2c.BuildListData buildListData(ServerWorld world, int villageId) {
        List<Build> list = get(world).buildsOf(villageId);
        int n = list.size();
        long[] origins = new long[n];
        String[] types = new String[n];
        int[] placed = new int[n];
        int[] total = new int[n];
        boolean[] paused = new boolean[n];
        String[] builders = new String[n];
        for (int i = 0; i < n; i++) {
            Build build = list.get(i);
            origins[i] = build.origin.asLong();
            types[i] = build.type == null ? "house" : build.type;
            placed[i] = placedOf(build);
            total[i] = totalOf(build);
            paused[i] = build.paused;
            builders[i] = "";
            if (build.builder != null) {
                net.minecraft.entity.Entity entity = world.getEntity(build.builder);
                if (entity != null) builders[i] = entity.getName().getString();
            }
        }
        int[] minX = new int[n];
        int[] minZ = new int[n];
        int[] maxX = new int[n];
        int[] maxZ = new int[n];
        // chs.204：缺料等待时长（0 = 不缺料），蓝图地图按它把工地标红/标橙
        int[] waitTicks = new int[n];
        for (int i = 0; i < n; i++) {
            Build build = list.get(i);
            minX[i] = build.minX;
            minZ[i] = build.minZ;
            maxX[i] = build.maxX;
            maxZ[i] = build.maxZ;
            waitTicks[i] = build.waitingMaterials
                    ? (int) Math.min(Integer.MAX_VALUE, world.getTime() - build.waitingSince)
                    : 0;
            // chs.200：还没加载图纸的工地，占地字段是 0 → 地图上会缩成一个点、点不中。
            // 用建筑类型的尺寸补上，保证每个工地在地图上都是可点的一块区域。
            if (maxX[i] <= minX[i] || maxZ[i] <= minZ[i]) {
                int[] size = BuildingFiles.sizeOf(types[i]);
                if (size != null && size.length >= 2 && size[0] > 0 && size[1] > 0) {
                    minX[i] = build.origin.getX();
                    minZ[i] = build.origin.getZ();
                    maxX[i] = minX[i] + size[0] - 1;
                    maxZ[i] = minZ[i] + size[1] - 1;
                }
            }
        }
        return new net.mca.network.s2c.BuildListData(origins, types, placed, total, paused, builders,
                minX, minZ, maxX, maxZ, waitTicks);
    }

    /** chs.202：把工地状态打到日志（管理命令 siteDump 用）。 */
    public void logAllBuilds() {
        for (var entry : builds.entrySet()) {
            for (Build build : entry.getValue()) {
                net.mca.MCA.LOGGER.info("[MCA/Site] 工地 village={} {} @ {} {}/{} paused={} builder={}",
                        entry.getKey(), build.type, build.origin.toShortString(),
                        placedOf(build), totalOf(build), build.paused, build.builder);
            }
        }
    }

    /**
     * chs.203：贴地修复（chs.178）的实测对照 ——
     * 对同一个工地，用**新算法（取中位数）**重算一遍落地高度，和存档里存的 placeAt（旧算法取最高）对比。
     */
    public void logSiteHeights(ServerWorld world) {
        for (var entry : builds.entrySet()) {
            for (Build build : entry.getValue()) {
                String type = build.type == null ? "house" : build.type;
                int[] size = BuildingFiles.sizeOf(type);
                BlockPos fresh = BuildingFiles.safeOrigin(world, size[0], size[1], build.origin);
                net.mca.MCA.LOGGER.info("[MCA/Site] 贴地对照 {} @ {}: 存档 placeAt Y={} → 新算法 Y={} (差 {})",
                        type, build.origin.toShortString(),
                        build.placeAt == null ? -1 : build.placeAt.getY(), fresh.getY(),
                        (build.placeAt == null ? 0 : build.placeAt.getY() - fresh.getY()));
            }
        }
    }

    /** chs.180：给网络层读进度用。 */
    public static int placedOf(Build build) {
        return VillageBuilder.placedCount(build);
    }

    /** chs.180：给网络层读总数用。 */
    public static int totalOf(Build build) {
        return VillageBuilder.totalCount(build);
    }

    /** 列出某村所有工地（只读）。 */
    public List<Build> buildsOf(int villageId) {
        return builds.getOrDefault(villageId, List.of());
    }

    private Build findBuild(long origin) {
        for (List<Build> list : builds.values()) {
            for (Build b : list) {
                if (b.origin.asLong() == origin) return b;
            }
        }
        return null;
    }

    private int villageIdOf(Build build) {
        for (var entry : builds.entrySet()) {
            if (entry.getValue().contains(build)) return entry.getKey();
        }
        return -1;
    }

    /** 停工 / 开工。停工时立刻放人并把人带到工地外侧。 */
    public boolean pauseBuildAt(ServerWorld world, long origin, boolean paused) {
        Build build = findBuild(origin);
        if (build == null) return false;
        build.paused = paused;
        if (paused) {
            if (build.builder != null && world.getEntity(build.builder) instanceof VillagerEntityMCA worker) {
                worker.releaseConstructionControl(build.origin);
                unstuckWorker(world, build, worker);
            }
            build.builder = null;
            build.nextAction = 0;
        } else {
            build.nextDispatchAt = 0;
            build.waitingSince = 0;
        }
        markDirty();
        return true;
    }

    /** 删除工地（保留已放方块，脚手架会由清理流程拆掉）。 */
    public boolean cancelBuildAt(ServerWorld world, long origin) {
        Build build = findBuild(origin);
        if (build == null) return false;
        int villageId = villageIdOf(build);
        cancelBuild(world, villageId, build, "玩家撤销");
        return true;
    }

    /** 把工地搬到新位置（保留类型与进度：进度会从 0 重新算，因为蓝图位置变了）。 */
    public boolean moveBuildAt(ServerWorld world, long origin, BlockPos target) {
        for (var entry : builds.entrySet()) {
            List<Build> list = entry.getValue();
            for (int i = 0; i < list.size(); i++) {
                Build build = list.get(i);
                if (build.origin.asLong() != origin) continue;
                // chs.186 修复（用户反馈"换地址后村民在两个工地之间来回动"）：
                // ① 旧位置**继续占位**（houseSites 不移除），否则 startBuilds 会立刻在原地再开一栋，
                //    两个工地抢同一个建造工 → 来回跑；
                // ② 新位置离别的工地太近也拒绝（同样会抢工人）。
                // 修复（半改状态）：原来「放人 + 释放强制加载票」在**校验之前**就执行了，
                // 校验失败 return false 时工人已经被放掉、区块票也已经退了，工地却还在原地 ——
                // 留下一堆不一致。现在先校验，全部通过才动状态。
                for (List<Build> other : builds.values()) {
                    for (Build b : other) {
                        if (b == build) continue;
                        if (Math.abs(b.origin.getX() - target.getX()) < 16
                                && Math.abs(b.origin.getZ() - target.getZ()) < 16) {
                            return false;
                        }
                    }
                }
                if (build.builder != null && world.getEntity(build.builder) instanceof VillagerEntityMCA worker) {
                    worker.releaseConstructionControl(build.origin);
                    unstuckWorker(world, build, worker);
                }
                releaseChunks(world, build);
                Build moved = new Build(target, build.type);
                moved.paused = build.paused;
                // 修复（丢蓝图 + 脚手架成无主方块）：原来只复制 paused ——
                // blueprintId 丢了 → exact() 变 false → loadPlan 按 type 找不到结构 → structureMissing
                // → BROKEN 撤销；steps 丢了 → 已搭的脚手架没有任何账本，永远没人拆。
                // 蓝图工地搬走后图纸要按新原点重新展开，所以 steps / 进度不搬（图纸位置变了）。
                moved.blueprintId = build.blueprintId;
                moved.planned = build.planned;
                moved.materialsTaken = build.materialsTaken;
                list.set(i, moved);
                houseSites.add(target.asLong());
                markDirty();
                return true;
            }
        }
        return false;
    }

    @Override
    public NbtCompound writeNbt(NbtCompound nbt) {
        NbtCompound map = new NbtCompound();
        builds.forEach((id, list) -> {
            NbtList l = new NbtList();
            for (Build build : list) {
                NbtCompound b = new NbtCompound();
                b.putLong("origin", build.origin.asLong());
                if (build.type != null) b.putString("type", build.type);
                if (build.exact()) b.putString("blueprint", build.blueprintId.toString());
                b.putBoolean("planned", build.planned);
                b.putBoolean("materialsTaken", build.materialsTaken);
                if (build.builder != null) b.putUuid("builder", build.builder);
                if (build.placeAt != null) b.putLong("placeAt", build.placeAt.asLong());
                b.putBoolean("cleanup", build.cleanup);
                b.putBoolean("paused", build.paused);
                if (build.cancelReason != null) b.putString("cancelReason", build.cancelReason);
                NbtList steps = new NbtList();
                build.steps.forEach((pos, item) -> {
                    NbtCompound step = new NbtCompound();
                    step.putLong("pos", pos.asLong());
                    step.put("item", item.writeNbt(new NbtCompound()));
                    steps.add(step);
                });
                b.put("steps", steps);
                l.add(b);
            }
            map.put(String.valueOf(id), l);
        });
        nbt.put("builds", map);

        NbtCompound last = new NbtCompound();
        lastBuilt.forEach((id, time) -> last.putLong(String.valueOf(id), time));
        nbt.put("lastBuilt", last);

        nbt.putLongArray("houseSites", houseSites.stream().mapToLong(Long::longValue).toArray());
        return nbt;
    }

    /**
     * chs.204：居民登记修复。
     *
     * <p>实测某村：世界里 80 个村民，村里只登记了 7 个居民，其中 6 个还是士兵 ——
     * 采集工配额算出来是 3、实际可用 1，长期 `gatherers=0`，工地永远等料。
     * 这里把"站在村界内、却没有所属村庄"的成年村民直接登记进来。
     */
    private void adoptOrphans(ServerWorld world) {
        VillageManager manager = VillageManager.get(world);
        int adopted = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            if (villager.getResidency().getHomeVillage().isPresent()) {
                continue;
            }
            if (!isAdultVillager(villager)) {
                continue;
            }
            Village village = manager.findNearestVillage(villager).orElse(null);
            if (village == null || !village.isWithinBorder(villager)) {
                continue;
            }
            villager.getResidency().joinVillage(village);
            adopted++;
        }
        if (adopted > 0 && VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Village] 登记了 {} 个无村村民", adopted);
        }
    }


    public void tick(ServerWorld world) {
        lastWorld = world;
        if (!forcedCleanupDone) {
            forcedCleanupDone = true;
            // chs.204：**不再清空所有强制加载票**。
            // 原来这里会把世界里的 forceload 全部取消 —— 包括玩家自己 /forceload 的区域，
            // 以及测试环境手动加的采集区。实测重启后 840 个区块掉回 169 个，
            // 采集工立刻找不到木头（"找不到原料" 363 次），产量从 20 块/分钟掉到 0.3 块/分钟。
            // 遗留的票最多几十个，代价远小于把玩家的加载区清掉。
        }
        if (world.getTime() % 200 == 0) adoptOrphans(world);
        // chs.199：把"地图工地页"拿到的数据打一份到日志，方便核对（不需要玩家点界面也能验证）
        if (world.getTime() % 6000 == 300 && VillageWork.AUDIT_HOUSE) {
            for (var entry : builds.entrySet()) {
                for (Build build : entry.getValue()) {
                    // 和发给客户端的占地保持一致（没图纸时用建筑类型尺寸兜底）
                    String typeName = build.type == null ? "house" : build.type;
                    int fx1 = build.minX, fx2 = build.maxX, fz1 = build.minZ, fz2 = build.maxZ;
                    if (fx2 <= fx1 || fz2 <= fz1) {
                        int[] size = BuildingFiles.sizeOf(typeName);
                        fx1 = build.origin.getX();
                        fz1 = build.origin.getZ();
                        fx2 = fx1 + size[0] - 1;
                        fz2 = fz1 + size[1] - 1;
                    }
                    net.mca.MCA.LOGGER.info("[MCA/Site] 地图工地: {} @ {} {}/{} 占地 x{}..{} z{}..{} paused={}",
                            typeName, build.origin.toShortString(),
                            placedOf(build), totalOf(build), fx1, fx2, fz1, fz2, build.paused);
                }
            }
        }
        if (world.getTime() % 6000 == 0 && VillageWork.AUDIT_HOUSE) {
            int count = 0, placed = 0, total = 0;
            for (var entry : builds.entrySet()) {
                for (Build build : entry.getValue()) {
                    count++;
                    placed += VillageBuilder.placedCount(build);
                    total += VillageBuilder.totalCount(build);
                }
            }
            net.mca.MCA.LOGGER.info("[MCA/Progress] 工地 {} 个，已放 {}/{}，累计完工 {} 个",
                    count, placed, total, FINISHED_TOTAL);
        }
        if (world.getTime() % 20 != 0) {
            advanceBuilds(world);
            return;
        }
        // chs.204：采集工派活从每 200 tick 提到每 20 tick。beginWork 只给 40 tick 控制权，
        // 200 tick 才派一次活 → 每 200 tick 只有 40 tick 在走向目标，60~150 格的路永远走不完
        // （实测 9 分钟 0 次交付、材料池恒 0）。40 tick 控制 > 20 tick 派活间隔，控制权首尾相接；
        // VillageSupply.tick 内部有 !isConstructionControlled() 过滤，不会重复派活。
        VillageSupply.tickGlobal(world);
        convertVanillaVillagers(world);
        if (!repairedOnce) {
            repairedOnce = true;
            SaveRepair.repairFloatingBuildings(world);
        }
        if (world.getTime() % 200 == 0) {
            // chs.81：每轮巡查前清空容器扫描缓存（原来每个村民每 10 秒都把整栋建筑体积重扫一遍）
            chestScanCache.clear();
            assignJobs(world);
            immigrationTick(world);
            assignHouses(world);   // chs.82：系统分房（取代村民自己认床）
            warPatrol(world);      // chs.82：战时敌对索敌
            warriorGear(world);
            startBuilds(world);
            backfillHouseSites(world);
            enforceResidency(world);
            fixInconsistentAges(world);
            dissolveMinorMarriages(world); // chs.105：清掉"未成年却已婚"的旧数据
            doctorHealing(world);
            clearVacantHouseOwners(world); // 先判空
            refreshHouseFamilies(world);   // 家属=床在这栋房里的人
            autoAssignHouses(world);       // 再补位（内部也会再判一次，避免中间状态）
            ensureBedsInEmptyHouses(world); // chs.102：空房没床的，让无房村民自己合一张补进去
            ensureVillageContainers(world);
            pruneHouseSites(world);
            trimExcessBuilds(world);
            farmerWork(world);
            advanceWorkTasks(world);
            pastureWork(world);
            clericWork(world);
            craftWork(world);
            fishermanWork(world);
            minerWork(world);
            marriageHousing(world);
            // 旧存档里早就交叉的建筑也并成一栋（顺带兜住自动扫描产生的新交叉）。
            // 修复（村界自己长大）：原来这里对**所有村**无条件 calculateDimensions()，
            // 而 chs.204 在 VillageManager.processBuilding 里刚立的规则是
            // 「扫描到的建筑不扩张村界，只有村民真盖完一栋才扩」（见该处 543-549 行注释）。
            // 两处直接冲突：村民路过村外一栋老房子 → 被扫描登记进 buildings → 10 秒后这里
            // 无条件重算，村界照旧膨胀。而 calculateDimensions 对房屋区域是单向棘轮
            // （区域中心永远落在已扩张的盒内），一旦撑大就再也缩不回去。
            // 现在只在「真的并掉了交叉建筑」时才重算边界，扫描登记不再推动村界。
            for (Village village : VillageManager.get(world)) {
                if (village.mergeOverlappingBuildings() > 0) {
                    village.calculateDimensions();
                    village.markDirty();
                }
            }
        }
        if (world.getTime() % 1200 == 0) {
            updateVillageHeads(world);
            if (!VillageWork.AUDIT_HOUSE) planNpcMayors(world);
        }
        if (world.getTime() % 24000 == 0) {
            economyTick(world);
        }
        advanceBuilds(world);
        // chs.207：建造/采集链路耗时汇总（每 10 秒一行），用来验证优化是否真的生效。
        if (world.getTime() % 200 == 0) {
            VillagePerf.dump(world);
        }
        // chs.101：到点的箱子盖合上（开盖 2 秒后自动关）
        VillageContainer.tick(world);
        markDirty();
    }

    /** 村民对村长好感的下限（“不可以为 0”）。 */
    private void updateVillageHeads(ServerWorld world) {
        for (Village village : VillageManager.get(world)) {
            List<VillagerEntityMCA> loadedResidents = village.getResidents(world).stream()
                    .filter(VillagerEntityMCA::isAlive).toList();
            List<PlayerEntity> players = world.getPlayers().stream()
                    .filter(player -> village.isWithinBorder(player)).map(player -> (PlayerEntity) player).toList();
            List<UUID> voters = new ArrayList<>(village.getResidentNames().keySet());
            players.stream().map(PlayerEntity::getUuid).filter(id -> !voters.contains(id)).forEach(voters::add);
            List<VillagerEntityMCA> candidates = loadedResidents.stream()
                    .filter(v -> !v.isBaby())
                    .filter(v -> net.mca.server.world.data.FamilyTree.get(world).getOrEmpty(v.getUuid())
                            .map(node -> !node.isDeceased()).orElse(true)).toList();
            List<UUID> candidateIds = new ArrayList<>(village.getMayoralCandidates());
            // Legacy residents are added to the durable electorate once observed as living adults.
            candidates.stream().map(VillagerEntityMCA::getUuid).forEach(id -> {
                village.registerMayoralCandidate(id);
                if (!candidateIds.contains(id)) candidateIds.add(id);
            });
            for (UUID id : village.getMayoralCandidates()) {
                if (village.getResidentNames().containsKey(id)
                        && net.mca.server.world.data.FamilyTree.get(world).getOrEmpty(id).map(node -> !node.isDeceased()).orElse(true)
                        && !candidateIds.contains(id)) candidateIds.add(id);
            }
            players.stream().map(PlayerEntity::getUuid).filter(id -> !candidateIds.contains(id)).forEach(candidateIds::add);
            if (candidateIds.isEmpty()) continue;

            // Seed each newly observed living resident pair once; a later zero remains a real zero.
            for (UUID a : voters) for (UUID b : voters) village.initializeResidentFavor(a, b);
            for (VillagerEntityMCA villager : loadedResidents) {
                for (PlayerEntity player : players) {
                    Memories memory = villager.getVillagerBrain().getMemoriesForPlayer(player);
                    if (village.initializePlayerHearts(villager.getUuid(), player.getUuid())) memory.setHearts(15);
                    village.setReputation(player, villager, memory.getHearts());
                }
            }

            int minimumScore = village.getPopulation() * 30;
            UUID current = village.getMayor().orElse(null);
            if (current == null && !village.hasEstablishedMayor()) {
                List<UUID> villagers = candidates.stream().map(VillagerEntityMCA::getUuid).toList();
                if (villagers.isEmpty()) continue;
                UUID initial = villagers.get(world.random.nextInt(villagers.size()));
                village.setMayor(initial);
                current = initial;
                village.setElectionScoreFloor(initial, minimumScore);
                establishMinimumMayorScore(world, village, initial, voters, minimumScore);
            } else if (current == null && village.isMayorVacant()) {
                UUID bestVillager = null;
                int bestVillagerScore = Integer.MIN_VALUE;
                for (VillagerEntityMCA candidate : candidates) {
                    int candidateScore = mayorScore(world, village, candidate.getUuid(), voters);
                    if (candidateScore > bestVillagerScore) {
                        bestVillager = candidate.getUuid();
                        bestVillagerScore = candidateScore;
                    }
                }
                PlayerEntity bestPlayer = players.stream()
                        .max(Comparator.comparingInt(p -> mayorScore(world, village, p.getUuid(), voters))).orElse(null);
                int bestPlayerScore = bestPlayer == null ? Integer.MIN_VALUE
                        : mayorScore(world, village, bestPlayer.getUuid(), voters);
                UUID winner = null;
                int winningScore = Integer.MIN_VALUE;
                if (bestPlayer != null && bestPlayerScore >= bestVillagerScore) {
                    winner = bestPlayer.getUuid();
                    winningScore = bestPlayerScore;
                } else if (bestVillager != null) {
                    winner = bestVillager;
                    winningScore = bestVillagerScore;
                }
                if (winner != null && winningScore >= minimumScore) {
                    village.setMayor(winner);
                    village.setElectionScoreFloor(winner, minimumScore);
                    establishMinimumMayorScore(world, village, winner, voters, minimumScore);
                    current = winner;
                }
            }
            if (current == null) continue;

            // chs.103：村长标记在**服务端**写 tracked value（会同步给客户端）。
            // 以前是 VillagerEntityMCA.tick 的客户端分支在写 —— 客户端根本拿不到村庄对象，
            // 于是 (ServerWorld) 强转 ClientLevel 崩了三次（chs.79 名签渲染 / chs.98 与 chs.102 的实体 tick）。
            for (VillagerEntityMCA resident : loadedResidents) {
                resident.setTrackedValue(net.mca.entity.VillagerLike.IS_MAYOR, resident.getUuid().equals(current));
            }

            if (world.getPlayerByUuid(current) == null && world.getEntity(current) == null) continue;
            int score = mayorScore(world, village, current, voters);
            if (score < minimumScore) {
                establishMinimumMayorScore(world, village, current, voters, minimumScore);
                score = mayorScore(world, village, current, voters);
            }
            village.setElectionScoreFloor(current, minimumScore);
            String mayorName = candidateName(world, village, current);
            if (world.getTime() % 24000 == 0) {
                // chs.185 修复（用户反馈：在圣魂村收到 Autumnhelm 的村长公告）：
                // 原来 getPlayerManager().broadcast(...) 是**全服广播**，别的村也会收到。
                // 现在只发给"站在这座村子范围内"的玩家。
                Text message = Text.literal("【村庄】" + village.getName()
                        + " 的村长是 " + mayorName + "（竞选分 " + score + " / 门槛 " + minimumScore + "）。");
                for (net.minecraft.server.network.ServerPlayerEntity player : world.getPlayers()) {
                    if (village.isWithinBorder(player.getBlockPos(), Village.BORDER_MARGIN)) {
                        player.sendMessage(message, false);
                    }
                }
            }
        }
    }

    private boolean hasActiveBuildingTask(int villageId, String type) {
        return builds.getOrDefault(villageId, List.of()).stream()
                .anyMatch(build -> type.equals(build.type));
    }

    private void planNpcMayors(ServerWorld world) {
        for (Village village : VillageManager.get(world)) {
            UUID mayorId = village.getMayor().orElse(null);
            if (mayorId == null || world.getPlayerByUuid(mayorId) != null) continue;
            VillagerEntityMCA mayor = world.getEntity(mayorId) instanceof VillagerEntityMCA v && v.isAlive() ? v : null;
            if (mayor == null) continue;

            List<VillagerEntityMCA> adults = village.getResidents(world).stream()
                    .filter(VillagerEntityMCA::isAlive).filter(v -> !v.isBaby()).toList();
            if (adults.isEmpty()) continue;
            Map<VillagerProfession, Long> jobs = adults.stream().collect(java.util.stream.Collectors.groupingBy(
                    VillagerEntityMCA::getProfession, java.util.stream.Collectors.counting()));
            long farmers = jobs.getOrDefault(VillagerProfession.FARMER, 0L);
            long miners = jobs.getOrDefault(ProfessionsMCA.MINER.get(), 0L);
            boolean hasFarmland = hasPotentialFarmPlot(world, village);

            // NPC mayor decisions use population, existing workforce and loaded terrain; player mayors remain manual.
            if (farmers == 0 && hasFarmland) {
                assignNpcProfession(village, adults, VillagerProfession.FARMER);
            } else if (miners == 0 && village.getBuildings().values().stream().noneMatch(b -> b.getType().equals("farm_storage"))) {
                assignNpcProfession(village, adults, ProfessionsMCA.MINER.get());
            }

            if (!hasFarmland && farmers > 0 && !village.hasWorkTask("gather:minecraft:wheat")) {
                village.publishWorkTask("gather:minecraft:wheat");
            }
            for (String type : BUILD_ORDER) {
                if (village.getBuildings().values().stream().anyMatch(b -> b.getType().equals(type) && b.isComplete())
                        || village.hasBuildingTask(type) || hasActiveBuildingTask(village.getId(), type)) continue;
                if (type.equals("farm_storage") && farmers == 0) continue;
                if (type.equals("blacksmith") && jobs.values().stream().mapToLong(Long::longValue).sum() < 2) continue;
                village.publishBuildingTask(type);
                break;
            }
        }
    }

    private void assignNpcProfession(Village village, List<VillagerEntityMCA> adults, VillagerProfession profession) {
        VillagerEntityMCA target = adults.stream().filter(v -> v.getProfession() == VillagerProfession.NONE)
                .min(Comparator.comparingInt(v -> village.getResidentFavor(v.getUuid(), village.getMayor().orElse(v.getUuid()))))
                .orElse(null);
        if (target == null) return;
        target.setProfession(profession);
        target.setVillagerData(target.getVillagerData().withLevel(1));
        target.setOffers(null);
        target.getOffers();
        target.reinitializeBrain((ServerWorld) target.getWorld());
    }

    private boolean hasPotentialFarmPlot(ServerWorld world, Village village) {
        BlockPos center = new BlockPos(village.getCenter());
        for (int x = -24; x <= 24; x += 2) for (int z = -24; z <= 24; z += 2) {
            BlockPos pos = center.add(x, 0, z);
            if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) continue;
            int y = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, pos.getX(), pos.getZ()) - 1;
            BlockPos soil = new BlockPos(pos.getX(), y, pos.getZ());
            if (!(world.getBlockState(soil).isOf(Blocks.DIRT) || world.getBlockState(soil).isOf(Blocks.GRASS_BLOCK))) continue;
            for (Direction direction : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
                BlockPos water = soil.offset(direction);
                if (world.getBlockState(water).isOf(Blocks.WATER) && hasIsolatedFarmWater(world, water)) return true;
            }
        }
        return false;
    }

    private void establishMinimumMayorScore(ServerWorld world, Village village, UUID mayor, List<UUID> candidates, int minimum) {
        if (world.getPlayerByUuid(mayor) != null) {
            int score = mayorScore(world, village, mayor, candidates);
            if (score < minimum) {
                List<VillagerEntityMCA> residents = village.getResidents(world).stream().filter(VillagerEntityMCA::isAlive).toList();
                int deficit = minimum - score;
                PlayerEntity player = world.getPlayerByUuid(mayor);
                for (VillagerEntityMCA resident : residents) {
                    if (deficit <= 0) break;
                    Memories memories = resident.getVillagerBrain().getMemoriesForPlayer(player);
                    int old = Math.max(0, memories.getHearts());
                    int add = Math.min(Math.max(0, 100 - old), deficit);
                    memories.setHearts(old + add);
                    village.setReputation(player, resident, old + add);
                    deficit -= add;
                }
            }
            return;
        }
        int score = village.getFavorScore(mayor, candidates);
        int deficit = Math.max(0, minimum - score);
        for (UUID voter : candidates) {
            if (voter.equals(mayor) || deficit <= 0) continue;
            int old = village.getResidentFavor(voter, mayor);
            int add = Math.min(100 - old, deficit);
            village.setResidentFavor(voter, mayor, old + add);
            deficit -= add;
        }
    }

    private int mayorScore(ServerWorld world, Village village, UUID candidate, List<UUID> candidates) {
        if (world.getEntity(candidate) instanceof VillagerEntityMCA) {
            return village.getFavorScore(candidate, candidates);
        }
        PlayerEntity player = world.getPlayerByUuid(candidate);
        if (player == null) return 0;
        int score = 0;
        for (UUID voter : village.getResidentNames().keySet()) {
            if (world.getEntity(voter) instanceof VillagerEntityMCA resident && resident.isAlive()) {
                score += Math.max(0, Math.min(100,
                        resident.getVillagerBrain().getMemoriesForPlayer(player).getHearts()));
            } else {
                score += Math.max(0, Math.min(100, village.getResidentReputation(candidate, voter)));
            }
        }
        return score;
    }

    private String candidateName(ServerWorld world, Village village, UUID id) {
        PlayerEntity player = world.getPlayerByUuid(id);
        if (player != null) return player.getName().getString();
        return village.getResidentNames().getOrDefault(id, id.toString().substring(0, 8));
    }


    /** 原版村民 → MCA 村民（保留职业/等级/交易）。 */
    private void convertVanillaVillagers(ServerWorld world) {
        int converted = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (converted >= 20) {
                break;
            }
            if (entity instanceof VillagerEntity villager && !(entity instanceof VillagerEntityMCA)
                    && !villager.isRemoved() && villager.isAlive()) {
                SpawnQueue.getInstance().convert(villager);
                converted++;
            }
        }
    }

    private static final Map<Block, VillagerProfession> JOBS = new HashMap<>();

    static {
        JOBS.put(Blocks.COMPOSTER, VillagerProfession.FARMER);
        JOBS.put(Blocks.BARREL, VillagerProfession.FISHERMAN);
        JOBS.put(Blocks.LOOM, VillagerProfession.SHEPHERD);
        JOBS.put(Blocks.FLETCHING_TABLE, VillagerProfession.FLETCHER);
        JOBS.put(Blocks.BREWING_STAND, VillagerProfession.CLERIC);
        JOBS.put(Blocks.LECTERN, VillagerProfession.LIBRARIAN);
        JOBS.put(Blocks.CARTOGRAPHY_TABLE, VillagerProfession.CARTOGRAPHER);
        JOBS.put(Blocks.BLAST_FURNACE, VillagerProfession.ARMORER);
        JOBS.put(Blocks.GRINDSTONE, VillagerProfession.WEAPONSMITH);
        JOBS.put(Blocks.SMITHING_TABLE, VillagerProfession.TOOLSMITH);
        JOBS.put(Blocks.SMOKER, VillagerProfession.BUTCHER);
        JOBS.put(Blocks.CAULDRON, VillagerProfession.LEATHERWORKER);
        JOBS.put(Blocks.STONECUTTER, VillagerProfession.MASON);
    }

    /** 战士：旧档里的"警卫/弓箭手"统一并入"战士"（同一个职业）。 */
    private void migrateWarriors(ServerWorld world) {
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (entity instanceof VillagerEntityMCA villager && isAdultVillager(villager)) {
                net.minecraft.village.VillagerProfession profession = villager.getProfession();
                if (profession == net.mca.ProfessionsMCA.GUARD.get()
                        || profession == net.mca.ProfessionsMCA.ARCHER.get()) {
                    villager.setProfession(net.mca.ProfessionsMCA.WARRIOR.get());
                    villager.reinitializeBrain(world);
                }
            }
        }
    }

    /** 战士要用的护甲槽位。 */
    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET
    };

    /**
     * 战士装备（chs.80 重做）。
     *
     * <p>旧版是「每 10 秒把军械库箱子里的枪瞬间塞进手里」，玩家看不到任何过程；而且
     * {@code EquipmentTask} 还会凭空发一套铁甲、把枪顶掉。现在拆成两步：
     * ① 先捡地上的枪/子弹（玩家扔给他的）；
     * ② 缺枪/缺弹/缺甲 → 走到军械库箱子旁边，再从箱子里拿。
     */
    private void warriorGear(ServerWorld world) {
        // 一轮里每个村子只扫一次「军械库里有哪些容器」，不然每个战士都重扫一遍建筑方块
        Map<Integer, List<BlockPos>> containerCache = new HashMap<>();
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA warrior) || !warrior.isAlive() || warrior.isBaby()) {
                continue;
            }
            if (warrior.getProfession() != net.mca.ProfessionsMCA.WARRIOR.get()) {
                continue;
            }
            if (pickupGroundGear(world, warrior)) {
                continue; // 这一轮正在捡东西，别再让他跑去军械库
            }
            // 背包里有枪就拿到手上（玩家手动塞进背包的枪以前一直躺在背包里不动）
            equipWeaponFromInventory(warrior);
            Village village = warrior.getResidency().getHomeVillage().orElse(null);
            if (village == null) {
                continue;
            }
            List<BlockPos> containers = containerCache.computeIfAbsent(village.getId(),
                    id -> armoryContainers(world, village));
            // 找最近的「确实有他要的东西」的容器：军械库里常有好几个箱子/木桶，最近那个可能是空的
            List<BlockPos> sorted = new ArrayList<>(containers);
            sorted.sort(Comparator.comparingDouble(pos -> pos.getSquaredDistance(warrior.getBlockPos())));
            BlockPos chest = null;
            for (BlockPos candidate : sorted) {
                if (warriorWantsGear(world, warrior, candidate)) {
                    chest = candidate;
                    break;
                }
            }
            if (chest == null) {
                continue;
            }
            if (!walkTo(warrior, chest, 2.5)) {
                continue; // 还没走到，下一轮继续走
            }
            takeWarriorGear(world, warrior, chest);
        }
    }

    /**
     * 捡地上的枪/子弹：玩家扔到战士脚边的武器会被他捡起来（枪拿手上，子弹进背包）。
     *
     * @return true = 这一轮在处理拾取（正在走过去 or 已经捡了），调用方别再安排别的事
     */
    private boolean pickupGroundGear(ServerWorld world, VillagerEntityMCA warrior) {
        ItemEntity nearest = null;
        double bestDist = Double.MAX_VALUE;
        for (ItemEntity drop : world.getEntitiesByClass(ItemEntity.class,
                warrior.getBoundingBox().expand(16.0),
                e -> e.isAlive() && !e.getStack().isEmpty()
                        && (GunSupport.isGun(e.getStack()) || GunSupport.isAmmo(e.getStack())))) {
            double d = drop.squaredDistanceTo(warrior);
            if (d < bestDist) {
                bestDist = d;
                nearest = drop;
            }
        }
        if (nearest == null) {
            return false;
        }
        if (bestDist > 4.0) {
            walkTo(warrior, nearest.getBlockPos(), 1.5);
            return true;
        }

        ItemStack leftover = nearest.getStack().copy();
        String pickedId = net.minecraft.registry.Registries.ITEM.getId(leftover.getItem()).toString();
        boolean toHand = false;
        if (GunSupport.isGun(leftover) && !GunSupport.isGun(warrior.getMainHandStack())) {
            ItemStack old = warrior.getMainHandStack();
            warrior.setStackInHand(Hand.MAIN_HAND, leftover.split(1));
            toHand = true;
            if (!old.isEmpty()) {
                Block.dropStack(world, warrior.getBlockPos(), old);
            }
        }
        insert(warrior.getInventory(), leftover);
        nearest.setStack(leftover); // 背包塞不下的先留在地上
        if (leftover.isEmpty()) {
            nearest.discard();
        }
        net.mca.MCA.LOGGER.info("[MCA/Gun] {} 捡起地上 {}（{}）", warrior.getName().getString(), pickedId,
                toHand ? "拿到手上" : "放背包");
        return true;
    }

    /** 军械库里还有他缺的东西吗？（有才值得跑一趟） */
    private boolean warriorWantsGear(ServerWorld world, VillagerEntityMCA warrior, BlockPos chest) {
        if (!(world.getBlockEntity(chest) instanceof Inventory inventory)) {
            return false;
        }
        boolean holdsGun = GunSupport.isGun(warrior.getMainHandStack());
        if (!holdsGun && hasMatching(inventory, GunSupport::isGun)) {
            return true;
        }
        if (holdsGun
                && countMatching(warrior.getInventory(), GunSupport::isAmmo) < 64
                && hasMatching(inventory, GunSupport::isAmmo)) {
            return true;
        }
        for (EquipmentSlot slot : ARMOR_SLOTS) {
            if (warrior.getEquippedStack(slot).isEmpty() && hasMatching(inventory, s -> isArmorFor(s, slot))) {
                return true;
            }
        }
        return warrior.getMainHandStack().isEmpty()
                && (hasMatching(inventory, s -> s.getItem() instanceof SwordItem)
                || hasMatching(inventory, s -> s.isOf(Items.BOW)));
    }

    /** 已经走到军械库箱子边上了：拿枪 → 子弹（最多一组）→ 缺的护甲 → 空手时拿剑/弓。 */
    private void takeWarriorGear(ServerWorld world, VillagerEntityMCA warrior, BlockPos chest) {
        ItemStack main = warrior.getMainHandStack();
        if (!GunSupport.isGun(main)) {
            ItemStack pick = takeMatching(world, warrior, chest, GunSupport::isGun, 1);
            if (pick.isEmpty()) {
                pick = takeMatching(world, warrior, chest, s -> s.getItem() instanceof SwordItem, 1);
            }
            if (pick.isEmpty()) {
                pick = takeMatching(world, warrior, chest, s -> s.isOf(Items.BOW), 1);
            }
            if (!pick.isEmpty()) {
                if (!main.isEmpty()) {
                    Block.dropStack(world, warrior.getBlockPos(), main);
                }
                warrior.setStackInHand(Hand.MAIN_HAND, pick);
                net.mca.MCA.LOGGER.info("[MCA/Gun] {} 从军械库拿到了 {}", warrior.getName().getString(),
                        net.minecraft.registry.Registries.ITEM.getId(pick.getItem()));
            }
        }

        if (GunSupport.isGun(warrior.getMainHandStack())) {
            int carried = countMatching(warrior.getInventory(), GunSupport::isAmmo);
            // TaCZ 的 tacz:ammo 每发占一格（最大堆叠 1），一次只能拿 1 个，所以要循环补齐
            while (carried < 64) {
                ItemStack ammo = takeMatching(world, warrior, chest, GunSupport::isAmmo, 1);
                if (ammo.isEmpty()) {
                    break;
                }
                insert(warrior.getInventory(), ammo);
                if (!ammo.isEmpty()) {
                    Block.dropStack(world, warrior.getBlockPos(), ammo);
                    break; // 背包满了
                }
                carried++;
            }
        }

        for (EquipmentSlot slot : ARMOR_SLOTS) {
            if (!warrior.getEquippedStack(slot).isEmpty()) {
                continue;
            }
            ItemStack armor = takeMatching(world, warrior, chest, s -> isArmorFor(s, slot), 1);
            if (!armor.isEmpty()) {
                warrior.equipStack(slot, armor);
            }
        }
    }

    private static boolean isArmorFor(ItemStack stack, EquipmentSlot slot) {
        return slot.getType() == EquipmentSlot.Type.ARMOR
                && LivingEntity.getPreferredEquipmentSlot(stack) == slot;
    }

    private static boolean hasMatching(Inventory inventory, java.util.function.Predicate<ItemStack> predicate) {
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isEmpty() && predicate.test(stack)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把背包里的武器拿到手上：枪 &gt; 剑 &gt; 弓。
     *
     * <p>玩家把枪塞进战士背包后，以前没有任何逻辑会把它换到主手（只有军械库/地上捡的才会），
     * 于是经常出现「背包里有枪、手上却是空的」。这里每轮检查一次，手里的东西换下来放进背包，不丢。
     */
    private void equipWeaponFromInventory(VillagerEntityMCA warrior) {
        Inventory inventory = warrior.getInventory();
        // 盾牌占着主手等于没有武器：副手空着就先挪到副手（以前会把盾牌当"武器"拿在手上）
        ItemStack mainHand = warrior.getMainHandStack();
        if (mainHand.getItem() instanceof net.minecraft.item.ShieldItem
                && warrior.getStackInHand(Hand.OFF_HAND).isEmpty()) {
            warrior.setStackInHand(Hand.OFF_HAND, mainHand);
            warrior.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            mainHand = ItemStack.EMPTY;
        }
        // 主食/种子/弹药之类占着主手：先放回背包，把手空出来（战士不打杂，手里只该有武器）
        if (weaponRank(mainHand) < 1 && !mainHand.isEmpty()
                && !(mainHand.getItem() instanceof net.minecraft.item.ShieldItem)) {
            // chs.81：原来 insert 的是 mainHand 的**副本**，背包只塞得下一部分时：
            // 副本里剩下的残量既不清手、主手原栈也一格没减 → 塞进去的那部分物品是凭空复制出来的。
            // 现在对主手本体做搬运，剩下的余量掉在脚下。
            ItemStack junk = mainHand;
            int before = junk.getCount();
            insert(inventory, junk);
            if (junk.isEmpty()) {
                warrior.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            } else if (junk.getCount() < before) {
                // insert 已经从本体扣掉搬走的部分，剩下的继续留在手上（不丢、也不复制）
                warrior.setStackInHand(Hand.MAIN_HAND, junk);
            }
        }
        // 副手有更好的武器（比如枪被塞到副手）先换过来
        ItemStack offhand = warrior.getStackInHand(Hand.OFF_HAND);
        if (weaponRank(offhand) > weaponRank(warrior.getMainHandStack())) {
            ItemStack main = warrior.getMainHandStack();
            warrior.setStackInHand(Hand.MAIN_HAND, offhand);
            warrior.setStackInHand(Hand.OFF_HAND, main);
        }
        int bestSlot = -1;
        int bestRank = Math.max(weaponRank(warrior.getMainHandStack()), 0);
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.isEmpty()) {
                continue;
            }
            int rank = weaponRank(stack);
            if (rank < 1) {
                continue; // 只认枪/剑/弓，麦子、种子、盾牌之类不许占主手
            }
            if (rank > bestRank) {
                bestRank = rank;
                bestSlot = i;
            }
        }
        if (bestSlot < 0) {
            return; // 背包里没有比手上更好的武器
        }
        ItemStack previous = warrior.getMainHandStack();
        ItemStack picked = inventory.removeStack(bestSlot, 1);
        if (picked.isEmpty()) {
            return;
        }
        warrior.setStackInHand(Hand.MAIN_HAND, picked);
        net.mca.MCA.LOGGER.info("[MCA/Gun] {} 从背包把 {} 拿到手上", warrior.getName().getString(),
                net.minecraft.registry.Registries.ITEM.getId(picked.getItem()));
        if (!previous.isEmpty()) {
            insert(inventory, previous); // 塞不下就掉脚边，不凭空消失
            if (!previous.isEmpty()) {
                Block.dropStack(warrior.getWorld(), warrior.getBlockPos(), previous);
            }
        }
    }

    /** 武器优先级：枪 3 &gt; 剑 2 &gt; 弓 1 &gt; 其它 0。 */
    private static int weaponRank(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return -1;
        }
        if (GunSupport.isGun(stack)) {
            return 3;
        }
        if (stack.getItem() instanceof SwordItem) {
            return 2;
        }
        return stack.isOf(Items.BOW) ? 1 : 0;
    }

    /** 军械库 → 盔甲铺 → 武器铺 → 铁匠铺 → 工具铺 → 税库里所有能当容器用的方块（箱子/木桶/熔炉…）。 */
    private List<BlockPos> armoryContainers(ServerWorld world, Village village) {
        List<BlockPos> result = new ArrayList<>();
        for (String type : new String[]{"armory", "armorer", "weaponsmith", "blacksmith", "toolsmith", "storage"}) {
            result.addAll(containersInType(world, village, type));
        }
        return result;
    }

    /** 某类建筑里的所有容器位置。 */
    private List<BlockPos> containersInType(ServerWorld world, Village village, String type) {
        List<BlockPos> found = new ArrayList<>();
        for (Building building : village.getBuildings().values()) {
            if (!type.equals(building.getType())) {
                continue;
            }
            boolean any = false;
            for (BlockPos pos : building.getBlockPosStream().toList()) {
                if (world.getBlockEntity(pos) instanceof Inventory) {
                    found.add(pos);
                    any = true;
                }
            }
            if (any) {
                continue; // 这栋建筑已经有容器了，不用再扫范围
            }
            // 箱子是后来放的、或没被记进建筑方块表：直接扫建筑范围
            BlockPos p0 = building.getRawPos0();
            BlockPos p1 = building.getRawPos1();
            for (int x = p0.getX(); x <= p1.getX(); x++) {
                for (int y = p0.getY(); y <= p1.getY(); y++) {
                    for (int z = p0.getZ(); z <= p1.getZ(); z++) {
                        BlockPos pos = new BlockPos(x, y, z);
                        if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) {
                            continue;
                        }
                        if (world.getBlockEntity(pos) instanceof Inventory) {
                            found.add(pos);
                        }
                    }
                }
            }
        }
        return found;
    }

    /** 从箱子里按条件取最多 max 个（返回取到的栈，放不下就留在箱子里）。 */
    private static ItemStack takeMatching(ServerWorld world, VillagerEntityMCA worker, BlockPos chest,
                                         java.util.function.Predicate<ItemStack> predicate, int max) {
        if (!(world.getBlockEntity(chest) instanceof Inventory inventory) || max <= 0) {
            return ItemStack.EMPTY;
        }
        // chs.101：拿东西前先把盖子掀开（原版 block event；够不到就不开，行为不变）
        VillageContainer.open(world, worker, chest);
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.isEmpty() || !predicate.test(stack)) {
                continue;
            }
            int take = Math.min(max, stack.getCount());
            ItemStack result = stack.split(take);
            inventory.markDirty();
            return result;
        }
        return ItemStack.EMPTY;
    }

    private static int countMatching(Inventory inventory, java.util.function.Predicate<ItemStack> predicate) {
        int count = 0;
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isEmpty() && predicate.test(stack)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    /** 是否成年（以 MCA 的 ageState 为准；原版 isBaby() 对 MCA 婴儿不可靠）。 */
    private static boolean isAdultVillager(VillagerEntityMCA villager) {
        return villager.getAgeState() == net.mca.entity.ai.relationship.AgeState.ADULT;
    }

    /**
     * chs.182（用户反馈"村民不会耕地/不收割"）：
     * 原来"收割"必须玩家在村民界面里手动指派，职业是农民的村民并不会自动干活。
     * 现在：职业 = minecraft:farmer 且没有任务的成年村民 → 自动接 Chore.HARVEST；
     * 没锄头的先从村库拿一把（村库也没有就不指派，避免"指派→没工具→放弃"反复刷）。
     */
    private void autoAssignFarming(ServerWorld world) {
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !isAdultVillager(villager)) continue;
            if (villager.getProfession() != VillagerProfession.FARMER) continue;
            if (villager.getVillagerBrain().getCurrentJob() != net.mca.entity.ai.Chore.NONE) continue;
            Village home = villager.getResidency().getHomeVillage().orElse(null);
            if (home == null) continue;
            if (!ensureHoe(world, home, villager)) continue;
            villager.getVillagerBrain().assignJobAuto(net.mca.entity.ai.Chore.HARVEST);
        }
    }

    /** 给村民发一把锄头（背包里没有就从村库拿），返回是否已经有锄头。 */
    private static boolean ensureHoe(ServerWorld world, Village village, VillagerEntityMCA villager) {
        if (net.mca.util.InventoryUtils.contains(villager.getInventory(), net.minecraft.item.HoeItem.class)
                || villager.hasStackEquipped(villager.getDominantSlot())) {
            return true;
        }
        for (BlockPos pos : VillageMaterials.containers(world, village)) {
            if (!(world.getBlockEntity(pos) instanceof Inventory inventory)) continue;
            for (int i = 0; i < inventory.size(); i++) {
                ItemStack stack = inventory.getStack(i);
                if (stack.getItem() instanceof net.minecraft.item.HoeItem) {
                    ItemStack taken = stack.split(1);
                    villager.getInventory().addStack(taken);
                    inventory.markDirty();
                    return true;
                }
            }
        }
        return false;
    }

    private void assignJobs(ServerWorld world) {
        migrateWarriors(world);
        autoAssignFarming(world);
        VillageManager manager = VillageManager.get(world);

        // chs.81：按「人口 → 职业编制」分配（模型见 VillageJobs）。
        // 原实现是"附近有哪个工作站就当哪个职业"，人数完全看工作站摆放的运气 ——
        // 20 人的村子可能 8 个图书管理员、一个农民都没有。现在先统计每个村的成年人口与在职人数，
        // 再让失业的人去补**缺口最大**的岗位；编制满了就保持无业（不再随便塞人）。
        Map<Integer, Integer> adults = new HashMap<>();
        Map<Integer, Map<String, Integer>> employed = new HashMap<>();
        List<VillagerEntityMCA> jobless = new ArrayList<>();
        List<Integer> joblessVillage = new ArrayList<>();

        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            // chs.80：**只有成年（AgeState.ADULT）才能有职业**。
            // 原来只判 isBaby()，而 MCA 的年龄记在 ageState/growthAmount 上，原版 breedingAge 可能是 0
            // → 婴儿 isBaby()==false → 被分配了职业（用户实测：刚出生的婴儿也有工作）。
            if (!(entity instanceof VillagerEntityMCA villager) || !isAdultVillager(villager)) {
                continue;
            }
            Village home = villager.getResidency().getHomeVillage().orElse(null);
            if (home == null) {
                // 归属村庄还没登记（原版村庄刚转过来）：按位置就近算，否则这些人永远分不到职业
                home = manager.findNearestVillage(villager.getBlockPos(), Village.BORDER_MARGIN).orElse(null);
            }
            if (home == null) {
                continue;
            }
            int villageId = home.getId();
            adults.merge(villageId, 1, Integer::sum);

            VillagerProfession current = villager.getProfession();
            if (current != VillagerProfession.NONE && current != VillagerProfession.NITWIT) {
                employed.computeIfAbsent(villageId, k -> new HashMap<>())
                        .merge(Registries.VILLAGER_PROFESSION.getId(current).toString(), 1, Integer::sum);
            }

            // 村长手工指定的职业不动；已经有职业的人也不动
            if (home.hasMayorAssignedJob(villager.getUuid())
                    || villager.getVillagerData().getProfession() != VillagerProfession.NONE) {
                continue;
            }
            jobless.add(villager);
            joblessVillage.add(villageId);
        }

        for (int i = 0; i < jobless.size(); i++) {
            VillagerEntityMCA villager = jobless.get(i);
            int villageId = joblessVillage.get(i);
            int population = adults.getOrDefault(villageId, 0);
            Map<String, Integer> current = employed.computeIfAbsent(villageId, k -> new HashMap<>());
            Map<String, Integer> quota = VillageJobs.plan(population);

            // 满编村直接跳过：这一步省掉的是"每个无业村民 2023 格方块扫描 × 每 10 秒"
            if (net.mca.Config.getInstance().enableJobQuota && !VillageJobs.hasVacancy(quota, current)) {
                continue;
            }

            // 先收集"手边真有的工作站"，每个职业只留最近的那一个
            Map<String, VillagerProfession> stations = new LinkedHashMap<>();
            Map<String, Double> stationDistance = new HashMap<>();
            BlockPos pos = villager.getBlockPos();
            for (int dx = -8; dx <= 8; dx++) {
                for (int dy = -3; dy <= 3; dy++) {
                    for (int dz = -8; dz <= 8; dz++) {
                        BlockPos station = pos.add(dx, dy, dz);
                        VillagerProfession profession = JOBS.get(world.getBlockState(station).getBlock());
                        if (profession == null) {
                            continue;
                        }
                        // chs.47：职业-建筑权限——工作站所在的建筑只允许它的「对应职业」上岗
                        if (!professionAllowedAt(manager, station, profession)) {
                            continue;
                        }
                        String id = Registries.VILLAGER_PROFESSION.getId(profession).toString();
                        double distance = station.getSquaredDistance(pos);
                        Double known = stationDistance.get(id);
                        if (known == null || distance < known) {
                            stations.put(id, profession);
                            stationDistance.put(id, distance);
                        }
                    }
                }
            }
            if (stations.isEmpty()) {
                continue;
            }

            String chosen;
            if (net.mca.Config.getInstance().enableJobQuota) {
                chosen = VillageJobs.mostNeeded(stations.keySet(), quota, current);
            } else {
                chosen = stations.keySet().iterator().next();
            }
            if (chosen == null) {
                // 编制已满：保持无业，等村里出现新建筑/人口增加再说
                continue;
            }

            VillagerProfession profession = stations.get(chosen);
            if (profession == null) {
                Identifier id = Identifier.tryParse(chosen);
                profession = id == null ? null : Registries.VILLAGER_PROFESSION.get(id);
            }
            if (profession == null) {
                continue;
            }
            villager.setVillagerData(villager.getVillagerData().withProfession(profession).withLevel(1));
            current.merge(chosen, 1, Integer::sum);
        }
    }

    /**
     * 村里成年人口（职业编制用；不含婴儿/幼童）。
     * <p>chs.82：口径统一成「**归属村庄**」（{@code Residency.VILLAGE}），和 {@code assignJobs} 完全一致 ——
     * 原来这里用"村界内"，两套分母会让"分配"和"盖楼判断"打架。
     */
    private int adultPopulation(ServerWorld world, Village village) {
        int count = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (entity instanceof VillagerEntityMCA villager
                    && isAdultVillager(villager)
                    && belongsTo(villager, village)) {
                count++;
            }
        }
        return count;
    }

    /** 找村里离某点最近、且在该距离内的村民（第零规则里"谁动手"的选取）。 */
    private VillagerEntityMCA nearestResident(ServerWorld world, Village village, BlockPos pos, double radius) {
        VillagerEntityMCA best = null;
        double bestDistance = radius * radius;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive() || villager.isBaby()) {
                continue;
            }
            if (!belongsTo(villager, village)) {
                continue;
            }
            double distance = villager.squaredDistanceTo(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = villager;
            }
        }
        return best;
    }

    /** 该村民是否归属于这个村（统一口径的唯一入口）。 */
    private static boolean belongsTo(VillagerEntityMCA villager, Village village) {
        return villager.getResidency().getHomeVillage()
                .map(home -> home.getId() == village.getId())
                .orElse(false);
    }

    /** 村里各职业当前在职人数（职业编制用）。 */
    private Map<String, Integer> professionCounts(ServerWorld world, Village village) {
        Map<String, Integer> counts = new HashMap<>();
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (entity instanceof VillagerEntityMCA villager
                    && isAdultVillager(villager)
                    && belongsTo(villager, village)) {
                VillagerProfession profession = villager.getProfession();
                if (profession != VillagerProfession.NONE && profession != VillagerProfession.NITWIT) {
                    counts.merge(Registries.VILLAGER_PROFESSION.getId(profession).toString(), 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    /**
     * 移民（chs.81）：有床位时按间隔往村里送新居民。
     *
     * <p>为什么需要：自然生育的链路太慢 —— 5%/分钟的受孕概率、6.7 分钟孕期、**童年 38.4 万 tick
     * （约 5.3 小时）**、产后冷却 1 小时。一个 10 人村大半天才多一个成年人，战争玩法永远只能到
     * "帮派规模"。移民是唯一能在几十分钟内把村子推到几十人的机制。
     */
    private void immigrationTick(ServerWorld world) {
        int every = net.mca.Config.getInstance().villageImmigrationEveryTicks;
        int perBatch = net.mca.Config.getInstance().villageImmigrantsPerBatch;
        if (every <= 0 || perBatch <= 0) {
            return;
        }
        long now = world.getTime();
        for (Village village : VillageManager.get(world)) {
            if (now - lastImmigration.getOrDefault(village.getId(), 0L) < every) {
                continue;
            }
            // chs.81：移民只服务**参战**的村子（和平村子按原版节奏自然繁衍）
            if (!village.isAtWar()) {
                continue;
            }
            int population = village.getPopulation();
            int beds = Math.min(village.getMaxPopulation(), net.mca.Config.getInstance().villageMaxPopulation);
            // 住满了就别硬塞（否则会造出一堆睡大街的村民）
            if (population >= beds * net.mca.Config.getInstance().villagePopulateThreshold) {
                continue;
            }
            if (!WorldUtils.isChunkLoaded(world, new BlockPos(village.getCenter()))) {
                continue;
            }
            lastImmigration.put(village.getId(), now);
            // chs.81：区块未加载期间攒下的欠账，玩家一回来就补齐（上限 = 每批 × 4）
            int budget = perBatch + village.takePendingImmigrants(6);
            int added = 0;
            for (int i = 0; i < budget && population + added < beds; i++) {
                if (spawnImmigrant(world, village)) {
                    added++;
                }
            }
            if (added > 0) {
                village.markDirty();
                world.getServer().getPlayerManager().broadcast(net.minecraft.text.Text.literal(
                        "【村庄】" + village.getName() + " 来了 " + added + " 名新居民（现有 " + village.getPopulation() + " 人）。"), false);
            }
        }
    }

    /** 在村界内找一块空地生成一个成年移民，并让他加入这个村。 */
    private boolean spawnImmigrant(ServerWorld world, Village village) {
        net.minecraft.util.math.Vec3i center = village.getCenter();
        BlockPos base = new BlockPos(center.getX(), center.getY(), center.getZ());
        for (int attempt = 0; attempt < 16; attempt++) {
            int dx = world.random.nextInt(25) - 12;
            int dz = world.random.nextInt(25) - 12;
            BlockPos column = base.add(dx, 0, dz);
            if (!village.isWithinBorder(column, 0)) {
                continue;
            }
            if (!world.getChunkManager().isChunkLoaded(column.getX() >> 4, column.getZ() >> 4)) {
                continue;
            }
            BlockPos surface = world.getTopPosition(Heightmap.Type.WORLD_SURFACE, column);
            if (!world.getBlockState(surface).isAir() || !world.getBlockState(surface.up()).isAir()) {
                continue;
            }
            var gender = net.mca.entity.ai.relationship.Gender.getRandom();
            VillagerEntityMCA immigrant = gender.getVillagerType().spawn(world, surface, net.minecraft.entity.SpawnReason.EVENT);
            if (immigrant == null) {
                continue;
            }
            // 成年、直接入村（seekHome 会把 VILLAGE 追踪值写成本村并登记居民）
            immigrant.setBreedingAge(0);
            immigrant.setAgeState(net.mca.entity.ai.relationship.AgeState.ADULT);
            immigrant.getResidency().seekHome();
            village.updateResident(immigrant);
            return true;
        }
        return false;
    }

    /** chs.81：每村的移民计时（内存即可，重启后重新计）。 */
    private final Map<Integer, Long> lastImmigration = new HashMap<>();

    /**
     * 系统分房（chs.82）：取代"村民靠近床自己去认"的旧逻辑。
     *
     * <p>规则（按用户要求）：
     * <ol>
     *   <li>每个**成年**村民要有一栋自己的房子：先分配村里**无主**的空房（系统直接给，不用走过去）；</li>
     *   <li>没有空房 → 什么都不做，交给 {@code startBuilds} 按"无床人数"盖新房（村民自己去村外砍树挖石）；</li>
     *   <li>**未成年**（婴儿/幼童/少年）不单独占房：跟着母亲（或直系父母）的床睡。</li>
     * </ol>
     */
    private void assignHouses(ServerWorld world) {
        HouseRegions regions = HouseRegions.get(world);
        List<HouseRegions.Region> all = new ArrayList<>(regions.regions());
        // chs.115：没有房屋区域也要往下走 —— 第三遍会给村民认领"没登记成住房"的床（原版村庄）。
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            Village home = villager.getResidency().getHomeVillage().orElse(null);
            if (home == null) {
                continue;
            }
            boolean hasHome = villager.getResidency().getHome().isPresent();

            if (!isAdultVillager(villager)) {
                // 未成年：没有床位就跟着母亲（族谱 mother）睡；母亲不在附近就跟着父亲
                if (!hasHome) {
                    java.util.UUID parentId = villager.getRelationships().getFamilyEntry().mother();
                    if (parentId == null) {
                        parentId = villager.getRelationships().getFamilyEntry().father();
                    }
                    if (parentId != null && world.getEntity(parentId) instanceof VillagerEntityMCA parent) {
                        parent.getResidency().getHome()
                                .filter(parentHome -> houseHasRoom(world, parentHome.getPos()))
                                .ifPresent(parentHome -> villager.getBrain()
                                        .remember(net.minecraft.entity.ai.brain.MemoryModuleType.HOME, parentHome));
                    }
                }
                continue;
            }
            if (hasHome) {
                continue;
            }
            // 成年：找村里"没有屋主、且有床"的空房，按距离取最近的
            HouseRegions.Region empty = null;
            double best = Double.MAX_VALUE;
            for (HouseRegions.Region region : all) {
                if (region.getOwner() != null) {
                    continue;
                }
                if (!home.getBox().expand(Village.BORDER_MARGIN).contains(region.getCenter())) {
                    continue;
                }
                if (HouseRegions.findBed(world, region) == null) {
                    continue;
                }
                double distance = region.getCenter().getSquaredDistance(villager.getBlockPos());
                if (distance < best) {
                    best = distance;
                    empty = region;
                }
            }
            if (empty != null && HouseRegions.moveVillagerIn(world, empty, villager)) {
                empty.setOwner(villager.getUuid());
                regions.markDirty();
            }
        }
        // chs.115 修复（用户反馈）：第二遍 —— 有房主但**还有空床**的房子（big_house / 多人房）也要能收留无家可归者。
        // 原来两条分配路径都只认"没有房主的房"，于是空床永远空着，而村里还有村民没床睡。
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            if (!isAdultVillager(villager) || !villager.requiresHome()) {
                continue;
            }
            if (villager.getResidency().getHome().isPresent()) {
                continue;
            }
            Village home = villager.getResidency().getHomeVillage().orElse(null);
            if (home == null) {
                continue;
            }
            HouseRegions.Region target = null;
            double best = Double.MAX_VALUE;
            for (HouseRegions.Region region : all) {
                if (region.getOwner() == null) {
                    continue; // 空房第一遍已处理
                }
                if (isPlayerOwner(world, region.getOwner())) {
                    continue; // chs.116：玩家自己的房子不自动塞村民（要住人请在房屋界面手动加）
                }
                if (!home.getBox().expand(Village.BORDER_MARGIN).contains(region.getCenter())) {
                    continue;
                }
                BlockPos freeBed = HouseRegions.findFreeBed(world, region);
                if (freeBed == null) {
                    continue;
                }
                // 尊重玩家在房屋界面里设的权限/黑名单
                if (!HouseRegions.bedAllowedFor(world, villager, freeBed)) {
                    continue;
                }
                double distance = region.getCenter().getSquaredDistance(villager.getBlockPos());
                if (distance < best) {
                    best = distance;
                    target = region;
                }
            }
            if (target != null && HouseRegions.moveVillagerIn(world, target, villager)) {
                target.addMember(villager.getUuid());
                regions.markDirty();
            }
        }
        // chs.115 第三遍：村里还有"没登记成房屋区域"的空床（原版村庄 / 玩家随手放的床）→ 直接认领。
        // 这样即使村庄没有 MCA 住房建筑，无家可归的村民也能先有张床睡。每轮最多 8 个。
        java.util.Set<Long> claimedBeds = new java.util.HashSet<>();
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (entity instanceof VillagerEntityMCA other) {
                other.getResidency().getHome()
                        .filter(h -> h.getDimension() == world.getRegistryKey())
                        .ifPresent(h -> claimedBeds.add(h.getPos().asLong()));
            }
        }
        int claimed = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (claimed >= 8) {
                break;
            }
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()
                    || !isAdultVillager(villager) || !villager.requiresHome()) {
                continue;
            }
            if (villager.getResidency().getHome().isPresent()) {
                continue;
            }
            Village home = villager.getResidency().getHomeVillage().orElse(null);
            if (home == null) {
                continue;
            }
            final VillagerEntityMCA claimant = villager;
            BlockPos bed = world.getPointOfInterestStorage().getPositions(
                            type -> type.matchesKey(PointOfInterestTypes.HOME),
                            pos -> !claimedBeds.contains(pos.asLong())
                                    && home.isWithinBorder(pos, 0)
                                    && home.isPositionValidBed(pos)
                                    && HouseRegions.bedAllowedFor(world, claimant, pos),
                            villager.getBlockPos(), 64,
                            PointOfInterestStorage.OccupationStatus.ANY)
                    .min(java.util.Comparator.comparingDouble(pos -> pos.getSquaredDistance(claimant.getBlockPos())))
                    .orElse(null);
            if (bed == null) {
                continue;
            }
            villager.getBrain().remember(MemoryModuleType.HOME,
                    GlobalPos.create(world.getRegistryKey(), bed));
            villager.getResidency().seekHome();
            claimedBeds.add(bed.asLong());
            claimed++;
        }
    }

    /**
     * 战时索敌（chs.82）：参战村的战士主动锁定**敌对村庄**的村民。
     *
     * <p>判定依据就是阵营/村庄归属（{@code Residency.VILLAGE}），不是"靠近谁就攻击谁"：
     * 只有对方村庄在 {@code warTargets} 里才算敌人，平民之间不会互相攻击。
     */
    private void warPatrol(ServerWorld world) {
        List<VillagerEntityMCA> warriors = new ArrayList<>();
        List<VillagerEntityMCA> candidates = new ArrayList<>();
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive() || villager.isBaby()) {
                continue;
            }
            candidates.add(villager);
            if (villager.isWarrior()) {
                warriors.add(villager);
            }
        }
        if (warriors.isEmpty()) {
            return;
        }
        for (VillagerEntityMCA warrior : warriors) {
            Village home = warrior.getResidency().getHomeVillage().orElse(null);
            if (home == null || !home.isAtWar()) {
                continue;
            }
            // 已经有活着的目标就不要抢
            var existing = warrior.getBrain()
                    .getOptionalMemory(net.minecraft.entity.ai.brain.MemoryModuleType.ATTACK_TARGET)
                    .orElse(null);
            if (existing != null && existing.isAlive()) {
                continue;
            }
            VillagerEntityMCA enemy = null;
            double best = 48 * 48;
            for (VillagerEntityMCA other : candidates) {
                if (other == warrior) {
                    continue;
                }
                int otherVillage = other.getResidency().getHomeVillage().map(Village::getId).orElse(-1);
                if (otherVillage < 0 || !home.isAtWarWith(otherVillage)) {
                    continue;
                }
                double distance = other.squaredDistanceTo(warrior);
                if (distance < best) {
                    best = distance;
                    enemy = other;
                }
            }
            if (enemy != null) {
                warrior.getBrain().remember(net.minecraft.entity.ai.brain.MemoryModuleType.ATTACK_TARGET, enemy);
            }
        }
    }

    /**
     * 工作站所在的建筑是否允许这个职业（chs.47）。
     * 建筑类型里没写「对应职业」的（以及不在任何 MCA 建筑里的工作站）一律放行，
     * 避免把原版村庄里没被扫描成建筑的工作站全废掉。
     */
    private boolean professionAllowedAt(VillageManager manager, BlockPos station, VillagerProfession profession) {
        Village village = manager.findNearestVillage(station, 0).orElse(null);
        if (village == null) {
            return true;
        }
        Building building = village.getBuildingAt(station).orElse(null);
        if (building == null) {
            return true;
        }
        List<String> allowed = net.mca.resources.BuildingTypes.getInstance()
                .getBuildingType(building.getType())
                .professions();
        if (allowed.isEmpty()) {
            return true;
        }
        return allowed.contains(net.minecraft.registry.Registries.VILLAGER_PROFESSION
                .getId(profession).toString());
    }

    /**
     * 决定“这个村庄该盖房了”，每 10 秒跑一次（选址要扫方块，不用每秒扫）：
     * 人口 ≥ 3 + **还有人没床睡** + 施工中的房还没把没床的人盖满 → 再开一栋。
     * 多个村民**并行**盖：同时最多 maxConcurrentBuilds(village) 栋、每隔 nextBuildTicks(village) 开工一栋。
     */
    /**
     * chs.132 修复（用户反馈"房子建一部分就不建了"）：老版本 bug 让一个村堆了几十个工地
     * （实测 43 个），工人被摊薄到每个工地都只盖一点，谁也盖不完。
     *
     * <p>这里做一次清理：每个村最多保留 {@code maxConcurrentBuilds} 个**进度最多**的工地，
     * 其余工地从列表里移除（已经放的方块保留，地基占位也保留，避免新工地压上去）。
     */
    private void trimExcessBuilds(ServerWorld world) {
        for (Village village : VillageManager.get(world)) {
            List<Build> list = builds.get(village.getId());
            if (list == null || list.size() <= 2) {
                continue;
            }
            int limit = Math.max(2, maxConcurrentBuilds(village));
            // 修复（口径不一致）：startBuilds 统计并发名额时已经排除 paused 工地（chs.22 修复），
            // 这里却仍用 list.size()（含 paused）—— 玩家停工一个工地后，
            // startBuilds 以为腾出了名额可以开工，下一轮 trimExcessBuilds 又按旧口径
            // 把新工地裁掉（实测：testBuild 开工 4 秒后就被裁）。
            // 两条路径必须同一口径：暂停的工地是玩家主动冻结的，不参与并发竞争。
            List<Build> candidates = new ArrayList<>(list.stream().filter(b -> !b.paused).toList());
            if (candidates.size() <= limit) {
                continue;
            }
            // 只在**未暂停**的工地里裁：暂停是玩家的明确决定，系统不该替他撤掉。
            candidates.sort(Comparator.comparingInt(VillageBuilder::placedCount).reversed());
            List<Build> excess = new ArrayList<>(candidates.subList(limit, candidates.size()));
            for (Build build : excess) {
                releaseBuilder(world, build);
                // 修复（强制加载票泄漏 + 工人被困）：原来只 releaseBuilder + list.remove，
                // 没走 removeBuild → build.forcedChunks 的区块永远 setChunkForced(true)、
                // FORCED_SITES 计数不减（每裁一次泄漏一批）；工人也仍站在半成品房里出不来
                // （chs.114 修过的"撤销后村民卡在工地"在这里复现）。
                if (build.builder != null && world.getEntity(build.builder) instanceof VillagerEntityMCA stuck) {
                    unstuckWorker(world, build, stuck);
                }
                removeBuild(village.getId(), build);
            }
            markDirty();
            playerBroadcast(world, "【村庄】" + village.getName() + " 有 " + excess.size()
                    + " 个半成品工地长期没进展，已暂停（保留已放方块），村里先集中盖完剩下的 "
                    + list.size() + " 个。");
        }
    }

    private void startBuilds(ServerWorld world) {
        for (Village village : VillageManager.get(world)) {
            int id = village.getId();
            // chs.127 修复（实测：7 小时开了 80 个工地、一个都没盖完、同时堆着 48 个）：
            // 原来"在施工"只算**不缺料**的工地，缺料的工地不占并发名额 → 每 10 秒又能开一个新工地，
            // 工人被摊薄到几十个工地上，谁也盖不完。现在缺料/清理中的工地也算在施工。
            // 修复（停工后村子再也开不了新楼）：玩家在蓝图里"停工"的工地仍然占名额，
            // 而暂停的工地既不推进也不超时 —— 停 4 个就等于把全村并发名额占满，
            // 之后 startBuilds 永远 continue。暂停是玩家主动冻结的，不该挡住别人开工。
            int active = (int) builds.getOrDefault(id, List.of()).stream()
                    .filter(b -> !b.paused)
                    .count();
            if (active >= maxConcurrentBuilds(village)) {
                continue;
            }
            boolean playerTask = village.peekBuildingTask() != null;
            if (!playerTask && world.getTime() - lastBuilt.getOrDefault(id, -24000L) < nextBuildTicks(village)) {
                continue;
            }
            // chs.114：村里没有能干活的人（全是战士/婴儿/在睡觉）就别开工 ——
            // 开了也只会因为"没有建造工"超时撤销，白白刷屏。
            if (!playerTask && village.getResidents(world).stream().noneMatch(VillageUpkeep::availableBuilder)) {
                continue;
            }
            // chs.81：玩家/村长发布的建造任务优先；否则先看公共建筑缺不缺（neededBuilding），
            // 再退回住房。原来这里直接写 null —— 公共建筑自动补齐那条路径完全不会触发。
            String buildType = playerTask ? village.peekBuildingTask() : neededBuilding(world, village, id);
            // chs.109：玩家/村长点的类型如果没有结构文件，立刻取消任务并说清楚，不要开工后再撤销刷屏。
            if (playerTask && !BuildingFiles.hasBlockStructure(buildType)) {
                village.completeBuildingTask(buildType);
                playerBroadcast(world, "【村庄】" + Text.translatable("buildingType." + buildType).getString()
                        + " 还没有可用的结构文件，已取消这次建造任务。");
                continue;
            }

            // chs.115 修复（用户反馈）：用"真正没家的人"判断要不要盖房。
            // 原来用 村民数 - 床位POI数，会把别人村的床、没登记成住房的床、已满员房子的床都算进容量，
            // 于是"床位够"但具体某个村民没床时，村子再也不会盖新房。
            int homeless = countHomeless(world, village);
            if (!playerTask && buildType == null && (village.getPopulation() < 3 || homeless <= active)) {
                continue;
            }
            // 村中心没加载就别找地：找地要查上千个高度图位置，会把远处的区块同步加载起来
            if (!WorldUtils.isChunkLoaded(world, new BlockPos(village.getCenter()))) {
                continue;
            }
            BlockPos site;
            // chs.81：找不到地时别每 10 秒重扫一遍（findSiteFor 一次最多几十万个方块读取）。
            // 失败后冷却 60 秒再试；玩家发来的建造任务不受冷却限制（不然会显得"点了没反应"）。
            if (!playerTask && world.getTime() - lastSiteFail.getOrDefault(id, 0L) < SITE_FAIL_COOLDOWN) {
                continue;
            }
            if (buildType != null) {
                // chs.77：按建筑真实占地、从村中心由近到远（最远 128 格）在空地上找位置
                int[] footprint = BuildingFiles.sizeOf(buildType);
                site = findSiteFor(world, village, footprint[0], footprint[1]);
            } else {
                // chs.122 修复（用户反馈"周围大把空地却说 160 格内都试过了"）：
                // 住房原来走的是老的 findSite()：只搜到 64 格、而且要求占地**严格 0 高差**
                // （自然地形几乎不可能），所以明明有空地也永远找不到。
                // 现在住房也用 chs.104 的四段式搜索（村界内 96 / 村界外 160，先严格后放宽）。
                site = findSiteFor(world, village, HOUSE_X, HOUSE_Z);
            }

            if (site == null) {
                lastSiteFail.put(id, world.getTime());
                // 以前这里静默跳过：村民站着不动、又看不到任何原因。广播一下（5 分钟最多一次防刷屏）
                long now = world.getTime();
                // chs.81：`now - (-Long.MAX_VALUE)` 会溢出成负数 → 条件恒 false，
                // 每个村"第一次找不到地"的提示永远不出现。改成 0 做默认值。
                if (now - lastNoSiteHint.getOrDefault(id, 0L) > 6000) {
                    lastNoSiteHint.put(id, now);
                    world.getServer().getPlayerManager().broadcast(Text.literal("【村庄】" + village.getName()
                            + (buildType != null
                            ? " 想盖" + Text.translatable("buildingType." + buildType).getString()
                            + "，但附近找不到能盖房的地（要一块平地，四周别贴着树、石头堆或别的房子）。"
                            : " 还有 " + homeless + " 人没床睡，但村里找不到能盖房的地"
                            + "（村界内 96 格、村界外 " + MAX_SITE_SEARCH + " 格都试过了：要一块平地、上方 6 格净空、四周别贴着树/石头堆/别的房子）。")), false);
                }
                continue;
            }
            // 开工就把地基记进永久占位：10 秒后可能就在旁边再开一栋，不记会选到同一块地
            Build build = new Build(site, buildType);
            houseSites.add(site.asLong());
            builds.computeIfAbsent(id, k -> new ArrayList<>()).add(build);
            if (playerTask) village.completeBuildingTask(buildType);
            lastBuilt.put(id, world.getTime());
            world.getServer().getPlayerManager().broadcast(Text.literal(buildType != null
                    ? "【村庄】" + village.getName() + " 缺少" + Text.translatable("buildingType." + buildType).getString()
                    + "，村民开始自己盖。"
                    : "【村庄】" + village.getName() + " 还有 " + homeless + " 人没床睡，村民开始自己盖房。"), false);
        }
    }

    /**
     * 按建筑真实占地 (sx×sz) 从村中心由近到远找空地（chs.77）：最远 128 格。
     * 要求：整块地面高差 ≤2、上方 6 格是空气/草花、下方是实心方块；越界/被占（房屋区域/已有建筑/房址）自动换位置。
     */
    /** chs.104：选址搜索的最大半径（从村中心算，格）。 */
    private static final int MAX_SITE_SEARCH = 160;

    /**
     * 给**已知类型**的建筑找地（医务室/图书馆/教堂/农库……）。
     *
     * <p>chs.104 修了两个硬伤：
     * <ol>
     *   <li>老写法只返回「第一个地形合适」的点，随后 {@code startBuilds} 再拿 {@code hasSpaceFor} 验一次，
     *       撞上已有建筑就**直接把 site 置空、整轮放弃**（还要冷却 60 秒）—— 所以经常看到
     *       "想盖医务室，但附近找不到能盖房的地"，其实旁边就有空地。</li>
     *   <li>完全没有"村界外"这条路：村界里塞满了就永远盖不出来。现在先在村界内找，
     *       村界内确实没地方，就到**村界外**找（离村界不超过 {@link Village#MERGE_MARGIN} 格，
     *       盖好后 {@code calculateDimensions()} 会把村界撑大，所以"不要太远"也满足）。</li>
     * </ol>
     */
    private BlockPos findSiteFor(ServerWorld world, Village village, int sx, int sz) {
        // chs.122：失败时统计"卡在哪一步"，写日志方便排查（每次失败只打一条）
        int[] stats = new int[3];
        // ① 村界内（严格地形）
        BlockPos site = findSiteForRing(world, village, sx, sz, false, 96, 2, 6, stats);
        if (site != null) {
            return site;
        }
        // ② 村界外（严格地形；离村界 ≤ MERGE_MARGIN，盖完村界会跟着长）
        site = findSiteForRing(world, village, sx, sz, true, MAX_SITE_SEARCH, 2, 6, stats);
        if (site != null) {
            return site;
        }
        // ③ 还是不行 → 村界外放宽地形（允许 4 格高差、4 格净空）。
        //    落点仍会被 BuildingFiles.safeOrigin 抬到"整块占地都是空气"的那一层，
        //    底下的空档由 SaveRepair.repairFloatingBuildings 让村民补地基 —— 总比永远盖不出来强。
        site = findSiteForRing(world, village, sx, sz, true, MAX_SITE_SEARCH, 4, 4, stats);
        if (site != null) {
            return site;
        }
        // ④ 最后放宽到村界内
        site = findSiteForRing(world, village, sx, sz, false, 96, 4, 4, stats);
        if (site != null) {
            return site;
        }
        net.mca.MCA.LOGGER.info("[MCA/Site] 村 {} 找不到 {}x{} 的建房用地：未加载区块 {} / 地形不合格 {} / 与建筑重叠 {}",
                village.getName(), sx, sz, stats[0], stats[1], stats[2]);
        return null;
    }

    /**
     * @param outsideOnly true = 只接受「村界外、且在 MERGE_MARGIN 以内」的位置
     */
    private BlockPos findSiteForRing(ServerWorld world, Village village, int sx, int sz,
                                     boolean outsideOnly, int maxRadius, int tolerance, int airHeight,
                                     int[] stats) {
        BlockPos center = new BlockPos(village.getCenter());
        int centerY = center.getY();
        // chs.123 修复（用户反馈"周围大把空地却说没地方"）：
        // 搜索半径原来是**固定 160 格（从村中心算）**。村子一旦长到半径 100+，160 格内几乎全在村界里，
        // 村界外那一圈根本搜不到 —— 明明外面是空地也判"没地"。
        // 现在按村界包围盒算：从"村界外 4 格"开始往外找，最多再扩 96 格。
        int half = 0;
        try {
            var box = village.getBox();
            if (box != null) {
                half = Math.max(box.getMaxX() - box.getMinX(), box.getMaxZ() - box.getMinZ()) / 2;
            }
        } catch (Exception ignored) {
        }
        int start = outsideOnly ? Math.max(8, half + 4) : 8;
        int limit = outsideOnly ? Math.max(maxRadius, start + 96) : Math.max(96, half);
        for (int r = start; r <= limit; r += 4) {
            // 远处的圈稀疏一点，避免大村子一次选址读几百万格
            int step = r > 96 ? 8 : 4;
            for (int dx = -r; dx <= r; dx += step) {
                for (int dz = -r; dz <= r; dz += step) {
                    if (Math.abs(dx) != r && Math.abs(dz) != r) {
                        continue;
                    }
                    int x = center.getX() + dx;
                    int z = center.getZ() + dz;
                    // 未加载区块不参与选址：getTopY/getBlockState 会同步加载（甚至现场生成）远端区块
                    if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)
                            || !world.getChunkManager().isChunkLoaded((x + sx - 1) >> 4, (z + sz - 1) >> 4)) {
                        if (stats != null) stats[0]++;
                        continue;
                    }
                    BlockPos probe = new BlockPos(x, centerY, z);
                    if (outsideOnly
                            && (village.isWithinBorder(probe, 0) || !village.isWithinBorder(probe, Village.MERGE_MARGIN))) {
                        if (stats != null) stats[1]++;
                        continue;
                    }
                    if (!roughlyFlat(world, x, z, sx, sz, tolerance + 1)) {
                        if (stats != null) stats[1]++;
                        continue;
                    }
                    // 先做便宜的占位检查（只遍历已有建筑/房屋区域），再做昂贵的逐格地形检查
                    if (!hasSpaceFor(world, village, probe, sx, sz)) {
                        if (stats != null) stats[2]++;
                        continue;
                    }
                    BlockPos site = fitSite(world, x, z, sx, sz, tolerance, airHeight);
                    if (site == null) {
                        if (stats != null) stats[1]++;
                        continue;
                    }
                    return site;
                }
            }
        }
        return null;
    }

    /** 廉价地形预筛：四角 + 中心 5 个高度图采样，高差超过 tolerance 直接判不合格。 */
    private boolean roughlyFlat(ServerWorld world, int x, int z, int sx, int sz, int tolerance) {
        int baseY = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x + sx / 2, z + sz / 2);
        int[][] corners = new int[][]{{0, 0}, {sx - 1, 0}, {0, sz - 1}, {sx - 1, sz - 1}};
        for (int[] corner : corners) {
            int top = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x + corner[0], z + corner[1]);
            if (Math.abs(top - baseY) > tolerance) {
                return false;
            }
        }
        return true;
    }
    /** 这一块 (x,z) 起点、sx×sz 能不能盖房：高差小、上方空、下方实。 */
    private BlockPos fitSite(ServerWorld world, int x, int z, int sx, int sz) {
        return fitSite(world, x, z, sx, sz, 2, 6);
    }

    /**
     * @param tolerance 允许的高差（格）
     * @param airHeight 上方要求的净空（格）
     */
    private BlockPos fitSite(ServerWorld world, int x, int z, int sx, int sz, int tolerance, int airHeight) {
        int baseY = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x + sx / 2, z + sz / 2);
        for (int gx = 0; gx < sx; gx += 2) {
            for (int gz = 0; gz < sz; gz += 2) {
                int top = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x + gx, z + gz);
                if (Math.abs(top - baseY) > tolerance) {
                    return null;
                }
            }
        }
        for (int gx = 0; gx < sx; gx += 3) {
            for (int gz = 0; gz < sz; gz += 3) {
                for (int y = 1; y <= airHeight; y++) {
                    BlockState state = world.getBlockState(new BlockPos(x + gx, baseY + y, z + gz));
                    if (!state.isAir() && !(state.getBlock() instanceof PlantBlock) && !state.isOf(Blocks.SNOW)) {
                        return null;
                    }
                }
                BlockPos below = new BlockPos(x + gx, baseY - 1, z + gz);
                if (!world.getBlockState(below).isSolidBlock(world, below)) {
                    return null;
                }
            }
        }
        return new BlockPos(x, baseY, z);
    }

    /** site 处按 (sx,sz) 占地放建筑，会不会和已有建筑/房址/房屋区域重叠（含 5 格间距）。 */
    private boolean hasSpaceFor(ServerWorld world, Village village, BlockPos site, int sx, int sz) {
        int x0 = site.getX() - HOUSE_GAP;
        int z0 = site.getZ() - HOUSE_GAP;
        int x1 = site.getX() + sx - 1 + HOUSE_GAP;
        int z1 = site.getZ() + sz - 1 + HOUSE_GAP;

        for (Building building : village.getBuildings().values()) {
            if (!building.isComplete()) {
                continue;
            }
            BlockPos p0 = building.getRawPos0();
            BlockPos p1 = building.getRawPos1();
            if (x0 <= p1.getX() && p0.getX() <= x1 && z0 <= p1.getZ() && p0.getZ() <= z1) {
                return false;
            }
        }
        for (long s : houseSites) {
            BlockPos o = BlockPos.fromLong(s);
            // chs.81：原来一律按 7×8 的小屋算，但 houseSites 里也有 library(26×38)/storage(20×22)
            // 这些规划工地 → 大建筑的 5 格安全距离被严重低估。这里按实际占地下标反推尺寸。
            int w = HOUSE_X;
            int h = HOUSE_Z;
            Build known = findBuildAt(s);
            if (known != null && known.type != null) {
                int[] footprint = buildFootprint(known);
                w = footprint[0];
                h = footprint[1];
            }
            int ox0 = o.getX() - HOUSE_GAP;
            int oz0 = o.getZ() - HOUSE_GAP;
            int ox1 = o.getX() + w + HOUSE_GAP;
            int oz1 = o.getZ() + h + HOUSE_GAP;
            if (x0 <= ox1 && ox0 <= x1 && z0 <= oz1 && oz0 <= z1) {
                return false;
            }
        }
        for (HouseRegions.Region region : HouseRegions.get(world).regions()) {
            if (x0 <= region.getMax().getX() && region.getMin().getX() <= x1
                    && z0 <= region.getMax().getZ() && region.getMin().getZ() <= z1) {
                return false;
            }
        }
        return true;
    }

    /** 按工地原点反查是哪一栋（可能要按它真实的占地算安全距离）。 */
    private Build findBuildAt(long site) {
        for (List<Build> list : builds.values()) {
            for (Build build : list) {
                if (build.origin.asLong() == site) {
                    return build;
                }
            }
        }
        return null;
    }

    /** 缺哪些建筑就盖哪些（按优先级）。要求村里有对应职业的成年村民，或者这个建筑是全村共用的（农库/税库）。 */
    /**
     * 自动补齐的建筑顺序（chs.82 起**不含农库/税库**）。
     *
     * <p>用户要求：农库（farm_storage）和税库（storage）不能自动建造，必须由玩家/村长组织村民盖
     * （蓝图「建造」或村长任务）。所以它们从自动列表里移除，只能通过
     * {@code PlanBuildMessage} / {@code MayorActionMessage} 触发。
     */
    private static final String[] BUILD_ORDER = {
            "pasture", "butcher", "library", "church", "blacksmith", "infirmary"
    };

    /**
     * 村里下一栋该盖的公共建筑（没有就返回 null = 该盖住房了）。
     *
     * <p>chs.81 修正两件事：
     * <ol>
     *   <li><b>这个方法之前根本没被调用</b> —— 交接文档写的"每 10 秒按 农库→税库→牧场→… 自动补齐"
     *       实际不生效（chs.80 重构时把调用点丢了），村子只能靠村长任务/玩家规划才有公共建筑；</li>
     *   <li>原来"村里有对应职业的村民才盖这栋楼"，而这个职业又只能从这栋楼里的工作站得到 ——
     *       新村子永远长不出图书馆/医务室。现在改成：编制表要求这个职业（人口到门槛）就先盖楼，
     *       盖好后再由 assignJobs 按配额把人分过去。</li>
     * </ol>
     */
    private String neededBuilding(ServerWorld world, Village village, int id) {
        if (village.getPopulation() < 3) {
            return null;
        }
        int adults = adultPopulation(world, village);
        Map<String, Integer> staff = professionCounts(world, village);
        List<Build> active = builds.getOrDefault(id, List.of());
        for (String type : BUILD_ORDER) {
            if (village.getBuildingsOfType(type).findFirst().isPresent()) {
                continue;
            }
            if (active.stream().anyMatch(build -> type.equals(build.type))) {
                continue;
            }
            // chs.109：没有 nbt 结构文件的类型（牧场/医务室目前就是这样）永远盖不出来，
            // 不能让它占着“下一个该盖的楼”的位置，否则会每 10 秒开工→撤销刷屏。
            if (!BuildingFiles.hasBlockStructure(type)) {
                if (MISSING_STRUCTURE_WARNED.add(id + ":" + type)) {
                    net.mca.MCA.LOGGER.info("[MCA/Build] 跳过 {}：缺少 data/mca/structures/{}.nbt（补上后自动恢复）",
                            type, type);
                }
                continue;
            }
            {
                List<String> professions = net.mca.resources.BuildingTypes.getInstance()
                        .getBuildingType(type).professions();
                boolean wantedByQuota = net.mca.Config.getInstance().enableJobQuota
                        && VillageJobs.buildingWanted(professions, adults, staff);
                if (!wantedByQuota && !hasProfessionIn(world, village, type)) {
                    continue;
                }
            }
            return type;
        }
        return null;
    }

    /** 村里有没有能负责这种建筑的成年村民（按建筑类型的 professions 字段匹配）。 */
    private boolean hasProfessionIn(ServerWorld world, Village village, String buildingType) {
        List<String> professions = net.mca.resources.BuildingTypes.getInstance()
                .getBuildingType(buildingType).professions();
        if (professions.isEmpty()) {
            return false;
        }
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (entity instanceof VillagerEntityMCA villager
                    && villager.isAlive()
                    && !villager.isBaby()
                    && village.getBox().expand(Village.BORDER_MARGIN).contains(villager.getBlockPos())
                    && professions.contains(net.minecraft.registry.Registries.VILLAGER_PROFESSION
                    .getId(villager.getProfession()).toString())) {
                return true;
            }
        }
        return false;
    }

    /** 村里有没有成年农夫。 */
    private boolean hasFarmerIn(ServerWorld world, Village village) {
        return hasProfessionIn(world, village, "farm_storage");
    }

    /**
     * 村里“需要住处但没有床位”的成年村民数量（= 无家可归）。
     * 判定用“村民数 > 床位数”，不用 HOME 记忆：MCA 的床记忆只有玩家手动指认才会写，
     * 拿它判断会变成“全村都无家可归”，一天盖一栋。
     */
    private int countBedless(ServerWorld world, Village village) {
        int villagers = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (entity instanceof VillagerEntityMCA villager
                    && !villager.isBaby()
                    && villager.requiresHome()
                    && village.isWithinBorder(villager.getBlockPos(), 0)) {
                villagers++;
            }
        }
        return villagers - village.getMaxPopulation();
    }

    /**
     * chs.115 修复（用户反馈"有的村民还是没有房子"）：
     * 真正**无家可归**的人数 —— 有住房需求、成年、活着、当前没有床，且属于这个村（或在村界内）。
     *
     * <p>原来建房判定用的是 {@code 村民数 - 床位POI数}：床位是按"村中心 + 半径"扫出来的，
     * 会把**别人村的床、没登记成住房的床、房子已满员的床**都算进容量里 —— 于是"床位够"但
     * 具体某个村民没床，村子就再也不盖新房了。这里改成直接数"没有家的人"。
     */
    private int countHomeless(ServerWorld world, Village village) {
        int n = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()
                    || villager.isBaby() || !villager.requiresHome()) {
                continue;
            }
            if (villager.getResidency().getHome().isPresent()) {
                continue;
            }
            boolean belongs = villager.getResidency().getHomeVillage()
                    .map(v -> v.getId() == village.getId()).orElse(false);
            if (belongs || village.isWithinBorder(villager.getBlockPos(), 0)) {
                n++;
            }
        }
        return n;
    }

    // —————— chs.176：远程工地强制加载 ——————
    /** 当前被我们强制加载的区块（chunkLong → 引用计数）。 */
    private static final java.util.Map<Long, Integer> FORCED_SITES = new java.util.concurrent.ConcurrentHashMap<>();
    /** 同时最多强制加载多少个区块（防止把主世界区块全钉住）。 */
    private static final int MAX_FORCED_SITES = 8;
    /** 启动时清一次上次崩溃/退出遗留的强制加载。 */
    private static boolean forcedCleanupDone = false;
    /** chs.176：最近一次 tick 的世界（removeBuild 等无 world 参数的地方用它释放强制加载）。 */
    private static ServerWorld lastWorld;

    /**
     * chs.176（用户要求"不要靠玩家站旁边才能施工"）：
     * 离玩家远的区块不 tick，村民实体也就不会动。这里给"正在施工的工地"加**强制加载票**，
     * 让工地所在区块（以及建造工所在区块）保持实体 ticking，村民照常干活。
     * 工地完工/撤场时释放；启动时清掉遗留票，避免越积越多。
     */
    private static void ensureBuildChunksTicking(ServerWorld world, Build build) {
        if (world.shouldTickEntity(build.origin)) {
            return;
        }
        forceChunk(world, build, build.origin.getX() >> 4, build.origin.getZ() >> 4);
        net.minecraft.entity.Entity builderEntity = build.builder == null ? null : world.getEntity(build.builder);
        if (builderEntity != null) {
            forceChunk(world, build, builderEntity.getBlockX() >> 4, builderEntity.getBlockZ() >> 4);
        }
    }

    private static boolean forceChunk(ServerWorld world, Build build, int cx, int cz) {
        long key = net.minecraft.util.math.ChunkPos.toLong(cx, cz);
        if (build.forcedChunks.contains(key)) {
            return true;
        }
        if (FORCED_SITES.size() >= MAX_FORCED_SITES) {
            return false;
        }
        world.setChunkForced(cx, cz, true);
        build.forcedChunks.add(key);
        FORCED_SITES.merge(key, 1, Integer::sum);
        if (VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Build] 强制加载区块 {} {} 让远程工地继续施工", cx, cz);
        }
        return true;
    }

    private static void releaseChunks(ServerWorld world, Build build) {
        if (build.forcedChunks.isEmpty()) {
            return;
        }
        for (long key : build.forcedChunks) {
            Integer count = FORCED_SITES.get(key);
            if (count == null) {
                continue;
            }
            if (count <= 1) {
                FORCED_SITES.remove(key);
                net.minecraft.util.math.ChunkPos pos = new net.minecraft.util.math.ChunkPos(key);
                world.setChunkForced(pos.x, pos.z, false);
            } else {
                FORCED_SITES.put(key, count - 1);
            }
        }
        build.forcedChunks.clear();
    }

    /** chs.207：缺料工地的材料池扫描缓存（key = 村 id<<8 | 类别序号），同一 tick 内复用。 */
    private static final java.util.Map<Long, Integer> POOL_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<Long, Long> POOL_CACHE_AT = new java.util.concurrent.ConcurrentHashMap<>();

    private void advanceBuilds(ServerWorld world) {
        if (builds.isEmpty()) return;
        for (var entry : new ArrayList<>(builds.entrySet())) {
            int villageId = entry.getKey();
            Village village = VillageManager.get(world).getOrEmpty(villageId).orElse(null);
            for (Build build : new ArrayList<>(entry.getValue())) {
                long now = world.getTime(); // chs.136：统一本 tick 时间戳，派工/缺料节流共用
                // chs.114 修复（用户反馈 1/6）：夜间施工接管会 stopAllTasks + 锁死移动，
                // 村民整夜被困在工地回不了家。夜间直接停工放人，天亮自动复工。
                if (!world.isDay()) {
                    if (build.builder != null) {
                        releaseBuilder(world, build);
                        build.builder = null;
                    }
                    build.cleanupSince = 0;
                    continue;
                }
                // chs.134：诊断日志（每 10 秒一条，看每个工地到底卡在哪一步）
                if (VillageWork.AUDIT_HOUSE && world.getTime() % 200 == 0) {
                    net.mca.MCA.LOGGER.info("[MCA/BuildDbg] {} {} waiting={} paused={} cat={} builder={} placed={}/{} fetch={} next={} status={}",
                            build.type == null ? "house" : build.type, build.origin.toShortString(),
                            build.waitingMaterials, build.paused, build.needCategory, build.builder,
                            VillageBuilder.placedCount(build), VillageBuilder.totalCount(build),
                            build.fetchTarget, build.nextAction - world.getTime(), build.status);
                }
                // chs.177 修复（用户反馈"停工后村民卡在施工地区想走也走不了"）：
                // 撤销工地后如果还有脚手架要拆，会进入 cleanup 模式；一旦拆不动（够不着/被方块卡住），
                // 村民会永远留在工地里。这里给清理加 30 秒上限：超时强制放人 + 删掉工地。
                if (build.cleanup) {
                    if (build.cleanupSince == 0) {
                        build.cleanupSince = now;
                    } else if (now - build.cleanupSince > 600) {
                        if (build.builder != null && world.getEntity(build.builder) instanceof VillagerEntityMCA stuck) {
                            unstuckWorker(world, build, stuck);
                            stuck.releaseConstructionControl(build.origin);
                        }
                        build.builder = null;
                        removeBuild(villageId, build);
                        // 修复（永久死地）：这条路径原来没删 houseSites —— 该坐标被 hasSpaceFor
                        // 永久判为占用，而 pruneHouseSites 只在"该处有完工建筑"时才清，
                        // 于是这块地再也盖不了任何东西。
                        houseSites.remove(build.origin.asLong());
                        markDirty();
                        continue;
                    }
                }
                // chs.180：玩家在蓝图里"停工"的工地 —— 放人、不推进、不消耗材料
                if (build.paused) {
                    if (build.builder != null) {
                        if (world.getEntity(build.builder) instanceof VillagerEntityMCA pausedWorker) {
                            pausedWorker.releaseConstructionControl(build.origin);
                        }
                        build.builder = null;
                    }
                    continue;
                }
                // chs.176：远处工地先强制加载，让村民照常施工（不再依赖玩家站旁边）
                ensureBuildChunksTicking(world, build);
                if (!world.shouldTickEntity(build.origin)) {
                    // chs.204：区块没 tick 诊断
                    if (VillageWork.AUDIT_HOUSE && now % 200 == 0) {
                        net.mca.MCA.LOGGER.info("[MCA/Build] {} @ {} 区块未 tick，本轮放人", build.type, build.origin.toShortString());
                    }
                    releaseBuilder(world, build);
                    continue;
                }
                if (build.exact() && build.pendingPos == null && !build.cleanup) {
                    try {
                        build.blueprint = VillageBlueprint.load(world, build.blueprintId);
                        VillageBuilder.loadBlueprint(build);
                    } catch (java.io.IOException | IllegalArgumentException error) {
                        cancelBuild(world, villageId, build, error.getMessage());
                        continue;
                    }
                }
                if (village == null && !build.cleanup) {
                    cancelBuild(world, villageId, build, "村庄已不存在");
                    continue;
                }
                if (build.planned && !build.materialsTaken && !build.cleanup) {
                    // 修复（计划工地永久挂着）：原来这里 continue 之后，下面 2472 行起的
                    // "缺料超时撤销"整段都被跳过 —— 玩家规划的工地只要一直备不齐料
                    // （村库空、附近采不到），就永远停在备料阶段，既不推进也不撤销，
                    // 还一直占着并发名额。现在先走一遍超时判断，再决定要不要继续备料。
                    if (build.waitingMaterials) {
                        if (build.waitingSince == 0) build.waitingSince = now;
                        if (now - build.waitingSince > 12000 && VillageBuilder.placedCount(build) == 0) {
                            playerBroadcast(world, "【村庄】工地一直备不齐材料，已撤销，位置 " + build.origin.toShortString());
                            cancelBuild(world, villageId, build, "备料超时");
                            continue;
                        }
                    }
                    if (world.getTime() % 20 != 0 || !preparePlannedBuild(world, village, build)) continue;
                }
                // chs.131 修复（用户反馈"房子建一部分就不建了"）：缺料超时**只撤销一块都没放的工地**
                // （那种基本是选址/结构问题）。已经盖了一半的工地不撤销 —— 等材料到了会继续盖，
                // 撤销只会留下一堆半成品。
                if (build.waitingMaterials) {
                    if (build.waitingSince == 0) build.waitingSince = world.getTime();
                    if (world.getTime() - build.waitingSince > 12000) {
                        if (VillageBuilder.placedCount(build) == 0) {
                            playerBroadcast(world, "【村庄】工地一直缺材料，已撤销，位置 " + build.origin.toShortString());
                            cancelBuild(world, villageId, build, "缺材料太久");
                            continue;
                        }
                        // 已经盖了一部分：只重置计时，继续等材料（别撤销）
                        build.waitingSince = world.getTime();
                    }
                }
                // chs.136 修复（根因 1/2）：原来 waitingMaterials 时用 nextAction 挡住整轮处理，
                // 而 nextAction 又在 WAITING_MATERIALS 分支被反复推到 now+60/+20，
                // 导致"派工"这一步永远轮不到。现在 nextAction 只管 VillageBuilder.tick 的动作节奏，
                // 是否尝试派工只看独立的 nextDispatchAt（缺料且 builder=null 时每 40 tick 重试一次）。
                // 关键：只在 builder==null 时节流；一旦派到工就不再挡，让工人连续取料/建造。
                if (build.waitingMaterials && build.builder == null && now < build.nextDispatchAt) continue;
                // chs.204：缺料 + 村库这一类材料还是 0 的时候，**不要派建造工**。
                // 派出去也只能原地等，40 tick 后又被 WAITING_MATERIALS 放人、被采集系统接管去砍树，
                // 40 tick 后再派回来 —— 村民就在工地和树之间无限往返（实测某村民 10 分钟
                // 走 1145 格、方向反转 376 次、净位移只有 285 格）。缺料时把路让给采集工。
                if (build.waitingMaterials && build.builder == null && village != null) {
                    // chs.207：原来每 tick 对每个缺料工地都跑一遍 available()（遍历全部容器）
                    // + carried()（遍历全部居民背包）。8 个工地 × 20 TPS = 每秒 160 次全村扫描。
                    // 改成每 20 tick 算一次、同一 tick 内同村同类别共用结果。
                    long poolKey = ((long) villageId << 8)
                            | (build.needCategory == null ? 6 : build.needCategory.ordinal());
                    int pool;
                    Long cachedAt = POOL_CACHE_AT.get(poolKey);
                    if (cachedAt != null && cachedAt == now) {
                        Integer cached = POOL_CACHE.get(poolKey);
                        pool = cached == null ? 0 : cached;
                    } else {
                        VillageMaterials.Category needCat = build.needCategory;
                        if (needCat != null) {
                            pool = VillageMaterials.available(world, village, needCat)
                                    + VillageMaterials.carried(world, village, needCat);
                        } else {
                            pool = VillageMaterials.available(world, village, VillageMaterials.Category.WOOD)
                                    + VillageMaterials.available(world, village, VillageMaterials.Category.STONE)
                                    + VillageMaterials.carried(world, village, VillageMaterials.Category.WOOD)
                                    + VillageMaterials.carried(world, village, VillageMaterials.Category.STONE);
                        }
                        POOL_CACHE.put(poolKey, pool);
                        POOL_CACHE_AT.put(poolKey, now);
                    }
                    if (pool <= 0) {
                        continue;
                    }
                }
                // chs.135 修复（实测：两个盖到 164/183 的房子卡死在"缺玻璃"）：
                // 原来这里要求"村库里必须有**成品**这一类材料"才派人，可村民本来就能现做
                // （沙子→玻璃、剪羊毛、圆石→石头）。这道门直接把"现做"路径也堵死了，
                // 于是工地永远等不到人。现在不再拦：让建造工去试，做不出来再退回缺料状态。
                VillagerEntityMCA worker = build.builder != null && world.getEntity(build.builder) instanceof VillagerEntityMCA v ? v : null;
                // chs.204：玩家命令「跟随我 / 留在此地」的村民，立刻从工地上放人 ——
                // 否则下面每 tick 的 takeConstructionControl 会把人拽回工地，命令等于没下。
                if (worker != null && worker.getVillagerBrain().getMoveState() != net.mca.entity.ai.MoveState.MOVE) {
                    releaseBuilder(world, build);
                    build.builder = null;
                    worker = null;
                }
                if (!availableBuilder(worker) || worker.isConstructionControlled() && !worker.controlsConstructionAt(build.origin)) {
                    releaseBuilder(world, build);
                    build.builder = null;
                    // chs.136 修复（根因 2）：原来这里要求 world.getTime() % 20 == 0 才找人，
                    // 但 advanceBuilds 每个 tick 都被调用（tick() 里 %20 != 0 也会调），
                    // 缺料时 nextAction 又被推到 now+60 —— 两处时间戳互相错开，
                    // 找不到"既 time%20==0 又 nextAction 已到"的时刻，builder 永远是 null。
                    // 现在改为：用独立的 nextDispatchAt 节流，每 40 tick 尝试派一次，不看 time%20。
                    if (now < build.nextDispatchAt) continue;
                    build.nextDispatchAt = now + (build.waitingMaterials ? 40L : 20L);
                    var residents = village == null
                            ? world.getEntitiesByClass(VillagerEntityMCA.class,
                                    new net.minecraft.util.math.Box(build.origin).expand(32), v -> true)
                            : village.getResidents(world);
                    worker = residents.stream().filter(VillageUpkeep::availableBuilder)
                            .filter(v -> !v.isConstructionControlled())
                            // chs.204：被命令跟随/留下的村民不派工
                            .filter(v -> v.getVillagerBrain().getMoveState() == net.mca.entity.ai.MoveState.MOVE)
                            .min(Comparator.<VillagerEntityMCA, Boolean>comparing(v -> build.type == null
                                            && v.getResidency().getHome().isPresent())
                                    .thenComparingDouble(v -> v.squaredDistanceTo(Vec3d.ofCenter(build.origin))))
                            .orElse(null);
                    if (worker == null) {
                        // chs.136 修复（根因 3）：缺料工地暂时找不到人时，原来会无条件走
                        // timeoutBuild → stallCancels 累加 → 3 次后 cancelBuild，把已盖一半的工地撤掉。
                        // 现在缺料时只安静等待，nextDispatchAt 已设好，40 tick 后再试；
                        // 只有非缺料的正常工地才保留原来的超时换人逻辑。
                        if (!build.cleanup && !build.waitingMaterials) timeoutBuild(world, villageId, build, "没有建造工");
                        else if (cleanupTimedOut(world, villageId, build)) continue;
                        continue;
                    }
                    build.builder = worker.getUuid();
                    build.lastWorkerPos = null;
                    build.lastWorkerMoveAt = world.getTime();
                    build.lastProgressAt = world.getTime();
                }
                // chs.128 修复（实测：读档瞬间 14 个建造工同时被"卡在工地外，已送到"）：
                // 读档时 build 的占地范围还没算出来（maxX==minX==0），所有工人都被当成"在工地外"，
                // 于是刚分配就被传送走，永远干不了活。
                // 现在：① 没算出占地范围就完全不判定；② 不再传送（传送反而把人从工地拽走），
                //        只在"长时间没进展"时换人。
                if (worker != null && build.builder != null && build.maxX > build.minX && build.maxZ > build.minZ) {
                    BlockPos cur = worker.getBlockPos();
                    boolean insideWorkArea = cur.getX() >= build.minX - 8 && cur.getX() <= build.maxX + 8
                            && cur.getZ() >= build.minZ - 8 && cur.getZ() <= build.maxZ + 8;
                    boolean moved = build.lastWorkerPos == null || !cur.equals(build.lastWorkerPos);
                    if (moved) {
                        build.lastWorkerPos = cur;
                        build.lastWorkerMoveAt = world.getTime();
                    } else if (!insideWorkArea
                            && world.getTime() - build.lastWorkerMoveAt > 100
                            && world.getTime() - build.lastProgressAt > 400) {
                        // 换人重试（不传送）：另一个工人可能站得到位置
                        net.mca.MCA.LOGGER.info("[MCA/Build] 建造工 {} 在工地外没进展，换人重试",
                                worker.getUuid());
                        releaseBuilder(world, build);
                        build.builder = null;
                        build.lastWorkerPos = null;
                        build.nextAction = now + 20;
                        // chs.136：换人后同步节流时间，缺料工地保证 40 tick 内能重新派到工
                        build.nextDispatchAt = Math.max(build.nextDispatchAt, now + 40L);
                        continue;
                    }
                }
                // chs.118：取料途中 —— 真的走到村库箱子旁边才拿，到了就搬进背包再回工地
                if (build.fetchTarget != null) {
                    if (VillageContainer.inReach(worker, build.fetchTarget)) {
                        VillageMaterials.Category cat = build.fetchCategory;
                        if (cat == null) {
                            VillageMaterials.pickUpInto(world, village, worker, VillageMaterials::isStep);
                        } else {
                            VillageMaterials.pickUpInto(world, village, worker,
                                    stack -> VillageMaterials.matches(stack, cat));
                        }
                        build.fetchTarget = null;
                        build.fetchCategory = null;
                    } else {
                        // chs.204：去村库取料这条路 approachConstructionSite 不续期控制权，
                        // 40 tick 后大脑恢复就把导航覆盖掉了；advanceBuilds 每 tick 都跑到这里，
                        // 于是每次 now+3 续一次，控制不断。
                        worker.takeConstructionControl(world, build.origin);
                        worker.approachConstructionSite(build.fetchTarget);
                        build.nextAction = world.getTime() + 10;
                        continue;
                    }
                }
                boolean approaching = !worker.controlsConstructionAt(build.origin) || worker.isApproachingConstructionSite();
                // chs.204：村民可能正被采集系统控制（constructionSite 指向树/箱子），
                // 此时 takeConstructionControl 会拒绝 → 下面的 continue 让工地永远轮不到。
                // 建造工优先：先无条件放掉上一次的控制，再接管本站。
                if (!build.waitingMaterials && !worker.controlsConstructionAt(build.origin)) {
                    worker.abandonConstructionWork();
                }
                if (!worker.takeConstructionControl(world, build.origin)) {
                    // chs.204：接管失败诊断（每 10 秒一条），用来定位"建造工站着不动、placed 恒 0"。
                    if (VillageWork.AUDIT_HOUSE && now % 200 == 0) {
                        net.mca.MCA.LOGGER.info("[MCA/Build] {} @ {} 接管失败 worker={} controlled={} sleeping={} customer={}",
                                build.type, build.origin.toShortString(), worker.getUuid(),
                                worker.isConstructionControlled(), worker.isSleeping(), worker.hasCustomer());
                    }
                    continue;
                }
                if (VillageWork.AUDIT_HOUSE) {
                    Vec3d p = worker.getPos();
                    net.mca.MCA.LOGGER.info("[MCA/HouseMotion] {} {} {} {} {}", worker.getUuid(),
                            world.getTime(), p.x, p.y, p.z);
                }
                if (build.exact() && !build.cleanup && build.needItem != null) {
                    if (build.supply == null) build.supply = new VillageBuildSupply();
                    if (world.getTime() % 4 == 0) build.supply.tick(world, village, build, worker);
                    continue;
                }
                BlockPos approach = build.origin;
                if (build.exact()) {
                    approaching |= build.returningToSite;
                    if (approaching) {
                        int surface = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES,
                                build.origin.getX(), build.origin.getZ());
                        approach = new BlockPos(build.origin.getX(), surface, build.origin.getZ());
                    }
                }
                // chs.204：图纸已加载（pendingPos != null）时，走位**完全交给 BuilderRoute**，
                // 这里不再强制"回原点"。两套导航同时抢一个村民，就会在原地来回走
                // （实测 library 建造工 10 分钟反向 179 次、净位移 3 格、活动范围 8 格）。
                // 只有图纸还没加载（不知道该站哪）时才用"先到工地"这个粗导航。
                if (build.pendingPos == null
                        && approaching && worker.getPos().squaredDistanceTo(Vec3d.ofCenter(approach)) > 24 * 24) {
                    // chs.204：走不到就"挪过去"。原来这里只会每 20 tick 重发一次导航，
                    // 人卡在 200 格外一步不动 —— 实测 3 个建造工 12 小时位置只有一个取值。
                    if (build.lastApproachPos == null || !build.lastApproachPos.equals(worker.getBlockPos())) {
                        build.lastApproachPos = worker.getBlockPos();
                        build.lastApproachAt = now;
                    } else if (now - build.lastApproachAt > 100) {
                        unstuckWorker(world, build, worker);
                        build.lastApproachAt = now;
                        if (VillageWork.AUDIT_HOUSE) {
                            net.mca.MCA.LOGGER.info("[MCA/Build] {} 建造工 5 秒没挪窝，直接送到工地外侧", build.type);
                        }
                    }
                    worker.approachConstructionSite(approach);
                    if (!build.cleanup && !build.waitingMaterials) timeoutBuild(world, villageId, build, "建造工走不到工地");
                    continue;
                }
                build.returningToSite = false;
                if (build.placeAt == null) {
                    String type = build.type == null ? "house" : build.type;
                    build.placeAt = BuildingFiles.safeOrigin(world, type, build.origin);
                    build.idleSince = 0;
                    markDirty();
                }
                // chs.112：首次进入时尝试加载离线施工方案；只在 pendingPos 还没建时做，
                // 避免每 tick 访问 resource manager 并重建 placedFlags（那会扰乱建造节奏）。
                if (!build.exact() && !build.planAttempted && build.type != null && !build.cleanup) {
                    build.planAttempted = true;
                    // chs.112 实验：多段螺旋方案运行时转场不可靠，先让所有建筑走反应式 builder
                    // （house 已验证 600/600）；需要时用 -Dmca.planBuilder=true 恢复方案路径。
                    build.plan = Boolean.getBoolean("mca.planBuilder")
                            ? BuildPlan.load(world, build.type, build.placeAt, build.origin) : null;
                    build.planCursor = 0;
                    if (build.plan != null) {
                        build.pendingPos = new java.util.ArrayList<>();
                        build.pendingState = new java.util.ArrayList<>();
                        BuildingFiles.loadStructureForWork(world, build.type, build.placeAt,
                                build.pendingPos, build.pendingState, null);
                        build.placedFlags = new boolean[build.pendingPos.size()];
                        build.targetPositions.addAll(build.pendingPos);
                        VillageBuilder.setBounds(build, build.pendingPos);
                    }
                }
                // chs.204：方案/图纸状态诊断（每 10 秒一条）
                if (VillageWork.AUDIT_HOUSE && now % 200 == 0) {
                    net.mca.MCA.LOGGER.info("[MCA/BuildDiag] {} plan={} pending={} missing={} flags={} phase={} cursor={}",
                            build.type, build.plan != null,
                            build.pendingPos == null ? -1 : build.pendingPos.size(),
                            build.structureMissing,
                            build.placedFlags == null ? -1 : build.placedFlags.length,
                            build.planPhase, build.planCursor);
                }
                VillageBuilder.Result result = build.plan != null
                        ? VillagePlanBuilder.tick(world, village, build, worker)
                        : VillageBuilder.tick(world, village, build, worker);
                switch (result) {
                    case PROGRESS -> {
                        build.waitingMaterials = false;
                        build.waitingSince = 0;
                        // chs.204：材料到了就清掉播报等级，下次再缺料重新从 L1 播起。
                        STARVE_LEVEL.remove(build.origin.asLong());
                        build.idleSince = 0;
                        // chs.117：记录"真的放下了方块"的时间，卡住判定用
                        build.lastProgressAt = world.getTime();
                        // chs.119：有进展就清掉"缺料类别"
                        build.needCategory = null;
                        // 修复（误撤快完工的工地）：stallCancels 全文只有 timeoutBuild 里的 `++`，
                        // 从来没有复位过。注释写的是"连续 3 次卡住才撤场"，实际是**累计** 3 次 ——
                        // 工地早期卡 2 次、正常施工几小时后卡 1 次，一个几乎盖好的楼就被 cancelBuild 撤掉。
                        // 真的放下方块 = 卡住状态已解除，计数归零。
                        build.stallCancels = 0;
                        if (build.exact()) build.status = build.cleanup ? "CLEANUP" : "BUILDING";
                        markDirty();
                    }
                    case WAITING_MATERIALS -> {
                        // chs.131：超时判断统一放到循环开头（只撤销"一块都没放"的工地）
                        if (build.waitingSince == 0) build.waitingSince = world.getTime();
                        // chs.204：缺料播报分三级，每级每工地只播一次（去重只看内存里的 STARVE_LEVEL）。
                        // L1 刚缺料 / L2 60 秒还没料 / L3 5 分钟还没料 → 提醒玩家往村库放料。
                        long starved = world.getTime() - build.waitingSince;
                        int starveLevel = starved >= 6000L ? 3 : starved >= 1200L ? 2 : 1;
                        Integer oldStarve = STARVE_LEVEL.get(build.origin.asLong());
                        if (oldStarve == null || oldStarve < starveLevel) {
                            STARVE_LEVEL.put(build.origin.asLong(), starveLevel);
                            String mat = materialName(build.needCategory);
                            if (starveLevel == 1) {
                                playerBroadcast(world, "【村庄】工地缺材料，已停工等待补料，位置 " + build.origin.toShortString());
                            } else if (starveLevel == 2) {
                                playerBroadcast(world, "【村庄】" + mat + "不够，已派村民去村外采集，位置 "
                                        + build.origin.toShortString());
                            } else {
                                playerBroadcast(world, "【村庄】村外 160 格内已经找不到" + mat + "了，往村库放点" + mat
                                        + "或种几棵树，位置 " + build.origin.toShortString());
                            }
                        }
                        build.waitingMaterials = true;
                        build.idleSince = 0;
                        // chs.114 修复（用户反馈）：缺料时原来只 releaseBuilder，但 build.builder 还指着这个村民，
                        // 下一 tick 又会被 takeConstructionControl 抓回来 —— 村民被锁在工地干等。
                        // 这里连 builder 一起清掉，让村民先去干别的（采集/吃饭/回家）。
                        // chs.136 修复（根因 4）：原来清完 builder 还设 nextAction=now+60，
                        // 而 advanceBuilds 开头用 "waitingMaterials && now<nextAction → continue" 挡整轮，
                        // builder=null 后这 60 tick 里没有任何派工机会，下一轮 VillageBuilder 又立刻缺料
                        // → 再推 +60 → 永久卡在 builder=null。
                        // 现在：不再推 nextAction（它只管动作节奏），改用 nextDispatchAt 节流，
                        // 每 40 tick 就重新派一次建造工去 VillageBuilder.tick —— 它会自己 takeOrCraft
                        // （沙子→玻璃/圆石→石头/现做）+ 走仓库取料。做出料就 PROGRESS，做不出就回到等待。
                        if (!build.exact() && build.plan == null) {
                            releaseBuilder(world, build);
                            build.builder = null;
                            build.lastWorkerPos = null;
                            build.nextAction = now; // chs.136：不推迟动作节奏，交给 nextDispatchAt 节流
                            build.nextDispatchAt = Math.max(build.nextDispatchAt, now + 40L);
                        }
                    }
                    case WAITING -> {
                        // chs.114 修复（用户反馈 6）：脚手架清理长期做不完 → 强制撤场并放人，
                        // 否则村民会被永久锁在工地上（原来 cleanup 分支没有超时）。
                        if (cleanupTimedOut(world, villageId, build)) continue;
                        // 有施工方案的工地（高层攀爬）给更长的无进展宽限，
                        // 否则 300 秒会被误判为卡死而撤场，脚手架搭一半就拆掉。
                        if (!build.cleanup && !build.waitingMaterials) {
                            if (build.plan != null) {
                                long limit = 1800L * 20L;
                                if (build.idleSince == 0) build.idleSince = world.getTime();
                                else if (world.getTime() - build.idleSince > limit) {
                                    cancelBuild(world, villageId, build, "脚手架方案长期无进展");
                                }
                            } else {
                                timeoutBuild(world, villageId, build, "找不到可达站位或目标格被占用");
                            }
                        }
                    }
                    case BROKEN -> cancelBuild(world, villageId, build, build.structureMissing
                            ? "缺少结构文件：" + (build.type == null ? "house" : build.type)
                            : "结构无法放置");
                    case DONE -> {
                        releaseBuilder(world, build);
                        if (build.cleanup) cancelBuild(world, villageId, build, build.cancelReason);
                        else {
                            finishCompletedBuild(world, villageId, village, build, worker);
                            removeBuild(villageId, build);
                            markDirty();
                        }
                    }
                }
            }
        }
    }

    private static boolean availableBuilder(VillagerEntityMCA worker) {
        return worker != null && worker.isAlive() && !worker.isRemoved() && isAdultVillager(worker)
                && !worker.isAiDisabled() && !worker.hasVehicle() && !worker.isSleeping() && !worker.hasCustomer()
                // chs.114：战士/警卫的职责是保卫村庄，不抽去当建造工（用户反馈：战士不该搬砖）
                && !worker.isWarrior();
    }

    private static void releaseBuilder(ServerWorld world, Build build) {
        if (build.builder != null && world.getEntity(build.builder) instanceof VillagerEntityMCA worker) {
            worker.releaseConstructionControl(build.origin);
        }
        build.route.reset();
        build.fetchTarget = null;
        // chs.207：换人时把上一个建造工"钉住"的目标/站位一并清掉。
        // 原来只清 route，于是新工人一上来就继承旧工人的站位和目标索引，
        // 站在原地对着一个够不着的目标空转到 standUntil 过期（200 tick）。
        build.targetIndex = -1;
        build.standTarget = null;
        build.standUntil = 0;
        build.standArrivedAt = 0;
        build.routeGoal = null;
        build.builderLastPos = null;
        build.builderLastMoveAt = 0;
    }

    /**
     * chs.114：把建造工从工地里"带出来"。
     *
     * <p>原来撤销工地只是 {@code releaseConstructionControl}，如果村民正站在脚手架/半成品房子里
     * （四面是墙、门还没放），放人之后仍然走不出去（用户反馈 6）。这里直接送到工地**外侧**的安全地面。
     */
    static void unstuckWorker(ServerWorld world, Build build, VillagerEntityMCA worker) {
        BlockPos safe = findSafeSpot(world, build);
        worker.requestTeleport(safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5);
        worker.getNavigation().stop();
    }

    /**
     * chs.207：带冷却的"脱困传送"。
     *
     * <p>{@link #unstuckWorker} 是硬传送，{@code VillageBuilder} 在"100 tick 没挪窝"时就会调它，
     * 而 {@code lastUnstuckAt} / {@code unstuckCount} 两个字段声明了却从来没被写过 ——
     * 结果同一个工人可以每 8 秒被传一次，永远在工地里打转、还打断正在进行的挖掘。
     *
     * <p>这里加上冷却（默认 600 tick = 30 秒）并记账：冷却期内只清掉钉住的站位让下一轮重新选，
     * 不传送。连续传送 3 次以上说明不是"卡住"而是"设计上到不了"，打日志便于定位。
     *
     * @return true = 真的传送了
     */
    static boolean unstuckWorkerThrottled(ServerWorld world, Build build, VillagerEntityMCA worker) {
        long now = world.getTime();
        if (build.lastUnstuckAt != 0 && now - build.lastUnstuckAt < UNSTUCK_COOLDOWN) {
            build.standTarget = null;
            build.standUntil = 0;
            build.routeGoal = null;
            return false;
        }
        build.lastUnstuckAt = now;
        build.unstuckCount++;
        if (build.unstuckCount >= 3 && VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Build] {} @ {} 建造工 {} 已连续脱困 {} 次",
                    build.type, build.origin.toShortString(), worker.getUuid(), build.unstuckCount);
        }
        unstuckWorker(world, build, worker);
        return true;
    }

    /** chs.207：同一个工地两次脱困传送之间的最短间隔（tick）。 */
    private static final long UNSTUCK_COOLDOWN = 600L;

    /**
     * 在工地**外侧**找一个"脚下实心、头脚两格空气"的落脚点。
     *
     * <p>必须排除工地占地范围：半成品房子四面是墙，把人放进房子里等于没救。
     */
    private static BlockPos findSafeSpot(ServerWorld world, Build build) {
        BlockPos center = build.placeAt != null ? build.placeAt : build.origin;
        boolean hasBounds = build.maxX > build.minX && build.maxZ > build.minZ;
        for (int r = 0; r <= 12; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.abs(dx) != r && Math.abs(dz) != r) {
                        continue;
                    }
                    int x = center.getX() + dx;
                    int z = center.getZ() + dz;
                    if (hasBounds && x >= build.minX - 1 && x <= build.maxX + 1
                            && z >= build.minZ - 1 && z <= build.maxZ + 1) {
                        continue;
                    }
                    if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    int top = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z);
                    BlockPos feet = new BlockPos(x, top, z);
                    if (world.getBlockState(feet).isAir() && world.getBlockState(feet.up()).isAir()
                            && world.getBlockState(feet.down()).isSolidBlock(world, feet.down())) {
                        return feet;
                    }
                }
            }
        }
        return center.up();
    }

    /** chs.114：脚手架清理超时（默认 3 分钟）→ 强制撤场并放人。返回 true 表示已撤销。 */
    private boolean cleanupTimedOut(ServerWorld world, int villageId, Build build) {
        if (!build.cleanup) {
            return false;
        }
        long now = world.getTime();
        if (build.cleanupSince == 0) {
            build.cleanupSince = now;
            return false;
        }
        if (now - build.cleanupSince <= 180L * 20L) {
            return false;
        }
        releaseBuilder(world, build);
        if (build.builder != null && world.getEntity(build.builder) instanceof VillagerEntityMCA worker) {
            unstuckWorker(world, build, worker);
        }
        removeBuild(villageId, build);
        houseSites.remove(build.origin.asLong());
        playerBroadcast(world, "【村庄】脚手架清理超时，工地已撤销（残留方块需手动清理）");
        return true;
    }

    /** 从 builds 里安全移除（空 list 时同时删 key）。 */
    private void removeBuild(int villageId, Build build) {
        if (lastWorld != null && !build.forcedChunks.isEmpty()) {
            releaseChunks(lastWorld, build);
        }
        List<Build> list = builds.get(villageId);
        if (list == null) return;
        list.remove(build);
        if (list.isEmpty()) builds.remove(villageId);
    }

    /** 正式块保留；有临时台阶时，村民清理后才能撤销工地。 */
    private void cancelBuild(ServerWorld world, int villageId, Build build, String reason) {
        releaseBuilder(world, build);
        // chs.114 修复（用户反馈 6）：撤销后把建造工从工地里带出来，别让他站在脚手架/方块里出不去
        if (build.builder != null && world.getEntity(build.builder) instanceof VillagerEntityMCA worker) {
            unstuckWorker(world, build, worker);
        }
        markDirty();
        if (!build.steps.isEmpty()) {
            build.cleanup = true;
            build.cancelReason = reason;
            build.waitingMaterials = false;
            build.idleSince = 0;
            return;
        }
        removeBuild(villageId, build);
        houseSites.remove(build.origin.asLong());
        playerBroadcast(world, "【村庄】工地已撤销（" + reason + "），位置 " + build.origin.toShortString());
    }

    /** 连续 maxBuildIdleSeconds 没有进展 → 撤场；返回 true 表示已经撤掉。 */
    private boolean timeoutBuild(ServerWorld world, int villageId, Build build, String reason) {
        long now = world.getTime();
        // chs.113 修复：夜里村民都在睡觉，availableBuilder() 把 sleeping 排除掉 → 判定"没有建造工"，
        // 一整夜（约 10 分钟）远超 maxBuildIdleSeconds（默认 5 分钟），工地会被撤销、房子半成品永久残留。
        // 夜间不计入空闲时间。
        if (!world.isDay()) {
            build.idleSince = now;
            return false;
        }
        if (build.idleSince == 0) {
            build.idleSince = now;
            return false;
        }
        long limit = Math.max(30, net.mca.Config.getInstance().maxBuildIdleSeconds) * 20L;
        if (now - build.idleSince < limit) return false;
        // chs.114 修复（用户反馈 5）：单次"卡住/到不了场"不再直接毁掉工地 ——
        // 先换人（把建造工放回自由状态），连续 3 次才真正撤场。
        if (++build.stallCancels < 3) {
            releaseBuilder(world, build);
            build.builder = null;
            build.lastWorkerPos = null;
            build.idleSince = 0;
            playerBroadcast(world, "【村庄】建造工卡住（" + reason + "），已换人重试，位置 "
                    + build.origin.toShortString());
            return false;
        }
        cancelBuild(world, villageId, build, reason);
        return true;
    }

    /** chs.157：本存档累计完工数（诊断用）。 */
    private static int FINISHED_TOTAL = 0;

    /** 完工收尾：补床/认床/划区/登记建筑/扩村界/广播（原 advanceBuilds 的后半段）。 */
    private void finishCompletedBuild(ServerWorld world, int villageId, Village buildVillage, Build build,
                                      VillagerEntityMCA builder) {
        BlockPos placeAt = build.placeAt;
        FINISHED_TOTAL++;
        net.mca.MCA.LOGGER.info("[MCA/Build] finished {} at {} worker={} placed={}/{} maxDist={} steps={} skipped={}",
                build.type == null ? "house" : build.type, placeAt.toShortString(), builder.getUuid(),
                VillageBuilder.placedCount(build), VillageBuilder.totalCount(build), build.maxPlaceDistance,
                build.steps.size(), build.skippedUnsupported);
        lastBuilt.put(villageId, world.getTime());
        String type = build.type == null ? "house" : build.type;
        // chs.115：house 和 big_house 都要登记成房屋区域（原来只处理 "house"，
        // 玩家盖的大房子有床却没人能住进去）；区域尺寸按建筑真实占地算。
        if (isHouseType(type)) {
            int[] fp = BuildingFiles.sizeOf(type);
            VillagerEntityMCA owner = assignBed(world, placeAt, buildVillage, fp);
            HouseRegions regions = HouseRegions.get(world);
            HouseRegions.Region region = regions.mark(placeAt,
                    placeAt.add(fp[0] - 1, HOUSE_Y - 1, fp[1] - 1), null);
            if (owner != null) {
                region.addMember(owner.getUuid());
                if (region.getOwner() == null) region.setOwner(owner.getUuid());
            }
            regions.markDirty();
        }
        // 修复（占地错）：原来一律用 BuildingFiles.sizeOf(type)，而蓝图工地的 type 是蓝图 id 字符串
        // （如 "mca:my_house"），在 SIZE 表里查不到 → 落到默认 {7,8}。
        // 结果：蓝图建筑按 7×8 登记，建筑框 / getBuildingAt / hasSpaceFor / 村界全算错，
        // 下一个工地会直接压在这栋楼上。同文件 buildFootprint(build) 才是正确口径。
        int[] footprint = buildFootprint(build);
        BlockPos inside = placeAt.add(footprint[0] / 2, 1, footprint[1] / 2);
        VillageManager manager = VillageManager.get(world);
        manager.processBuilding(inside, true, false);
        Building registered = manager.findNearestVillage(inside, Village.BORDER_MARGIN)
                .flatMap(v -> v.getBuildingAt(inside)).orElse(null);
        if (registered == null) registered = manager.registerPlacedBuilding(world, type, placeAt, footprint);
        registered.setTypeForced(true);
        registered.setType(type);
        buildVillage.calculateDimensions();
        buildVillage.markDirty();
        if ("farm_storage".equals(type) || "storage".equals(type)) ensureContainer(world, type, placeAt);
        playerBroadcast(world, "【村庄】村民 " + builder.getName().getString() + " 已建成 "
                + Text.translatable("buildingType." + type).getString() + "，位置 " + placeAt.toShortString());
    }

    /**
     * 玩家在蓝图里规划一栋建造：指定类型 + 位置。
     * 村库缺基础木/石时，先由村民采集，再进入逐块施工。
     */
    public boolean planBuild(ServerWorld world, Village village, String type, BlockPos origin) {
        if (type == null || type.isEmpty() || !BuildingFiles.hasBlockStructure(type)) {
            return false;
        }
        if (!village.isWithinBorder(origin, 0)) {
            return false;
        }
        int[] footprint = BuildingFiles.sizeOf(type);
        if (!hasSpaceFor(world, village, origin, footprint[0], footprint[1])) return false;
        Build build = new Build(origin, type);
        build.planned = true;
        builds.computeIfAbsent(village.getId(), k -> new ArrayList<>()).add(build);
        houseSites.add(origin.asLong());
        markDirty();
        return true;
    }

    /** Queue a strict data-pack blueprint without flattening or replacing terrain. */
    public BlockPos queueBlueprint(ServerWorld world, Identifier id, BlockPos origin, Village mayorsVillage)
            throws java.io.IOException {
        if (!world.isInBuildLimit(origin) || !world.getWorldBorder().contains(origin)) {
            throw new IllegalArgumentException("UNAVAILABLE_SITE " + origin.toShortString());
        }
        Village village = VillageManager.get(world).findNearestVillage(origin, Village.BORDER_MARGIN).orElse(null);
        if (mayorsVillage != null && village != mayorsVillage) {
            throw new IllegalArgumentException("SITE_OUTSIDE_YOUR_VILLAGE " + origin.toShortString());
        }
        // Validate every target before the worksite is created.
        VillageBlueprint blueprint = VillageBlueprint.load(world, id);
        if (village == null) throw new IllegalArgumentException("NO_VILLAGE " + origin.toShortString());
        BlockPos aligned = blueprint.align(world, origin);
        for (Village neighbour : VillageManager.get(world)) {
            if (!hasSpaceFor(world, neighbour, aligned, blueprint.width(), blueprint.depth())) {
                throw new IllegalArgumentException("SITE_OCCUPIED " + aligned.toShortString());
            }
        }
        if (builds.getOrDefault(village.getId(), List.of()).size() >= maxConcurrentBuilds(village)) {
            throw new IllegalArgumentException("VILLAGE_BUILD_QUEUE_FULL");
        }
        Build build = new Build(origin, id.toString());
        build.blueprintId = id;
        build.blueprint = blueprint;
        build.placeAt = aligned;
        build.status = "QUEUED";
        VillageBuilder.loadBlueprint(build);
        builds.computeIfAbsent(village.getId(), key -> new ArrayList<>()).add(build);
        houseSites.add(origin.asLong());
        markDirty();
        return aligned;
    }

    boolean isActiveBuildColumn(BlockPos pos) {
        for (List<Build> jobs : builds.values()) {
            for (Build build : jobs) {
                BlockPos base = build.placeAt == null ? build.origin : build.placeAt;
                int[] size = buildFootprint(build);
                if (pos.getX() >= base.getX() - 1 && pos.getX() <= base.getX() + size[0]
                        && pos.getZ() >= base.getZ() - 1 && pos.getZ() <= base.getZ() + size[1]) return true;
            }
        }
        return false;
    }

    private static int[] buildFootprint(Build build) {
        return build.blueprint != null ? new int[]{build.blueprint.width(), build.blueprint.depth()}
                : BuildingFiles.sizeOf(build.type == null ? "house" : build.type);
    }

    /**
     * 无头测试专用：直接在指定村/位置开一个普通工地（跳过 startBuilds 的人口/冷却/选址），
     * 用来验证脚手架运行时。生产路径不会调用它。
     */
    public boolean debugStartBuild(ServerWorld world, Village village, String type, BlockPos origin) {
        if (village == null || type == null || type.isEmpty() || !BuildingFiles.hasBlockStructure(type)) {
            return false;
        }
        if (findBuildAt(origin.asLong()) != null) return false;
        VillagerEntityMCA builder = village.getResidents(world).stream()
                .filter(VillageUpkeep::availableBuilder).filter(v -> !v.isConstructionControlled())
                .findFirst().orElse(null);
        if (builder == null) {
            return false;
        }
        Build build = new Build(origin, type);
        build.materialsTaken = true;
        build.builder = builder.getUuid();
        builds.computeIfAbsent(village.getId(), k -> new ArrayList<>()).add(build);
        houseSites.add(origin.asLong());
        markDirty();
        return true;
    }

    /** chs.107：调试用——每个工地的进度 / 卡住时长 / 最大放置距离。 */
    public java.util.List<String> buildDumpLines(ServerWorld world) {
        java.util.List<String> lines = new ArrayList<>();
        long now = world.getTime();
        for (Map.Entry<Integer, List<Build>> e : builds.entrySet()) {
            for (Build b : e.getValue()) {
                long idle = b.idleSince == 0 ? 0 : (now - b.idleSince) / 20L;
                lines.add("village=" + e.getKey()
                        + " type=" + (b.type == null ? "house" : b.type)
                        + " origin=" + b.origin.toShortString()
                        + " placed=" + VillageBuilder.placedCount(b) + "/" + VillageBuilder.totalCount(b)
                         + " idle=" + idle + "s"
                         + " maxDist=" + b.maxPlaceDistance
                         + " placeAt=" + (b.placeAt == null ? "-" : b.placeAt.toShortString())
                         + " builder=" + (b.builder == null ? "-" : b.builder)
                         + " steps=" + b.steps.size() + " next=" + b.route.next()
                        + " cleanup=" + b.cleanup + " waitingMaterials=" + b.waitingMaterials
                        + " skipped=" + b.skippedUnsupported
                         + (b.exact() ? " status=" + (b.status == null ? "QUEUED" : b.status) : ""));
            }
        }
        if (lines.isEmpty()) {
            lines.add("没有正在施工的工地。");
        }
        return lines;
    }

    /** 取消工地。已完成的部分保留，临时台阶由村民回收。 */
    public int cancelBuilds(ServerWorld world, int villageId) {
        List<Build> list = builds.get(villageId);
        if (list == null || list.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (Build b : new ArrayList<>(list)) {
            cancelBuild(world, villageId, b, "管理员撤销");
            n++;
        }
        return n;
    }

    /** chs.100：缺工具的提醒（每村每种工具只打一条日志，避免刷屏）。 */
    private static final Set<String> MISSING_TOOL_WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 手上/背包有对口工具就直接用（{@link VillageBreak#holdToolFor}）；
     * 没有、且这个方块本来就需要工具（石头/矿石）→ 去村仓库拿一把；都没有返回 false。
     */
    private boolean holdOrFetchTool(ServerWorld world, VillagerEntityMCA villager, BlockState state) {
        return holdOrFetchTool(world, villager, state, storageChest(world, villager));
    }

    private boolean holdOrFetchTool(ServerWorld world, VillagerEntityMCA villager, BlockState state, BlockPos chest) {
        if (VillageBreak.holdToolFor(world, villager, state)) {
            return true;
        }
        if (!VillageBreak.isToolRequired(state)) {
            return true; // 原木这类方块徒手也能挖、也照常掉落
        }
        return equipBestToolFromChest(world, villager, chest, state);
    }

    /** 从仓库箱子里挑一把最合适的工具拿到手上（石镐/木镐都算，原版按等级决定掉不掉）。 */
    private boolean equipBestToolFromChest(ServerWorld world, VillagerEntityMCA villager, BlockPos chest, BlockState state) {
        if (chest == null || !(world.getBlockEntity(chest) instanceof Inventory inventory)) {
            return false;
        }
        // chs.101：掀盖（村民就在箱子旁边时才开得动）
        VillageContainer.open(world, villager, chest);
        int bestSlot = -1;
        float bestSpeed = -1.0F;
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!VillageBreak.isToolFor(stack, state)) {
                continue;
            }
            if (stack.getMaxDamage() > 0 && stack.getDamage() >= stack.getMaxDamage()) {
                continue; // 坏掉的不拿
            }
            float speed = stack.getMiningSpeedMultiplier(state);
            if (speed > bestSpeed) {
                bestSpeed = speed;
                bestSlot = i;
            }
        }
        if (bestSlot < 0) {
            return false;
        }
        ItemStack tool = inventory.getStack(bestSlot).copy();
        tool.setCount(1);
        inventory.getStack(bestSlot).decrement(1);
        inventory.markDirty();
        VillageBreak.swapIntoHand(world, villager, tool);
        return true;
    }

    /** 没工具只提醒一次（每个村每种工具一条），别每 10 秒刷屏。 */
    private void warnMissingTool(Village village, boolean wood) {
        String key = "tool:" + village.getId() + ":" + (wood ? "axe" : "pickaxe");
        if (MISSING_TOOL_WARNED.add(key)) {
            net.mca.MCA.LOGGER.info("[MCA/Labor] 村庄 {} 没有{}，采料先停工（等仓库补工具）",
                    village.getName(), wood ? "斧头" : "镐子");
        }
    }

    private boolean preparePlannedBuild(ServerWorld world, Village village, Build build) {
        int minimum = VillageGrowth.boosted(village) ? net.mca.Config.getInstance().buildMaterialsNeeded : 32;
        boolean needWood = VillageMaterials.available(world, village, VillageMaterials.Category.WOOD) < minimum;
        boolean needStone = VillageMaterials.available(world, village, VillageMaterials.Category.STONE) < minimum;
        if (!needWood && !needStone) {
            build.materialsTaken = true;
            build.waitingMaterials = false;
            markDirty();
            return true;
        }
        if (!build.waitingMaterials) {
            playerBroadcast(world, "【村庄】正在为工地备料，位置 " + build.origin.toShortString());
            build.waitingMaterials = true;
        }
        village.getResidents(world).stream().filter(VillageUpkeep::availableBuilder)
                .filter(v -> !v.isConstructionControlled())
                .sorted(Comparator.comparingDouble(v -> v.squaredDistanceTo(Vec3d.ofCenter(build.origin))))
                .limit(5).forEach(worker -> gatherForBuild(world, village, worker, needWood, needStone));
        return false;
    }

    private void gatherForBuild(ServerWorld world, Village village, VillagerEntityMCA worker, boolean needWood, boolean needStone) {
        Inventory inventory = worker.getInventory();
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (needWood && VillageMaterials.matches(stack, VillageMaterials.Category.WOOD)
                    || needStone && VillageMaterials.matches(stack, VillageMaterials.Category.STONE)) {
                VillageMaterials.deposit(world, village, worker.getBlockPos(), inventory.removeStack(i));
                return;
            }
        }
        BlockPos target = findBuildMaterial(world, village, worker.getBlockPos(), needWood, needStone);
        if (target == null) return;
        if (worker.getPos().squaredDistanceTo(Vec3d.ofCenter(target)) > 9) {
            worker.getNavigation().startMovingTo(target.getX() + 0.5, target.getY(), target.getZ() + 0.5, 0.65);
            return;
        }
        BlockState state = world.getBlockState(target);
        if (holdOrFetchTool(world, worker, state)) VillageBreak.mine(world, worker, target);
        else warnMissingTool(village, state.isIn(BlockTags.LOGS));
    }

    /**
     * 找最近的、可采的原木/石头。**只去村庄外面采**：村界内的方块不碰
     * （不然村民会拆自己村、甚至拆玩家盖的房子和院子里的树）。
     */
    private BlockPos findBuildMaterial(ServerWorld world, Village village, BlockPos base,
                                       boolean needWood, boolean needStone) {
        HouseRegions regions = HouseRegions.get(world);
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int r = 4; r <= 64; r += 4) {
            for (int dx = -r; dx <= r; dx += 4) {
                for (int dz = -r; dz <= r; dz += 4) {
                    if (Math.abs(dx) != r && Math.abs(dz) != r) {
                        continue; // 只扫这一圈的周长
                    }
                    for (int dy = 0; dy >= -12; dy -= 4) {
                        BlockPos pos = base.add(dx, dy, dz);
                        if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) {
                            continue;
                        }
                        // 村庄范围内、以及任何被划分的房屋区域内，一律不采
                        if (village.isWithinBorder(pos, 0) || regions.regionAt(pos) != null
                                || village.getBuildingAt(pos).isPresent()) {
                            continue;
                        }
                        BlockState state = world.getBlockState(pos);
                        boolean wood = needWood && state.isIn(net.minecraft.registry.tag.BlockTags.LOGS);
                        boolean stone = needStone && (state.isOf(Blocks.STONE) || state.isOf(Blocks.DEEPSLATE)
                                || state.isOf(Blocks.ANDESITE) || state.isOf(Blocks.DIORITE)
                                || state.isOf(Blocks.GRANITE));
                        if (!wood && !stone) {
                            continue;
                        }
                        double d = pos.getSquaredDistance(base);
                        if (d < bestDist) {
                            bestDist = d;
                            best = pos;
                        }
                    }
                }
            }
            if (best != null) {
                return best; // 由近到远：最近的一圈找到就收工
            }
        }
        return null;
    }

    /**
     * chs.185：工地相关播报只发给**本村玩家**（原来全服广播，别的村也会收到）。
     * 用消息里带的工地位置反查最近的村庄。
     */
    private void playerBroadcast(ServerWorld world, String message) {
        BlockPos pos = extractPos(message);
        if (pos == null) {
            world.getServer().getPlayerManager().broadcast(Text.literal(message), false);
            return;
        }
        Village target = VillageManager.get(world).findNearestVillage(pos, Village.BORDER_MARGIN).orElse(null);
        Text text = Text.literal(message);
        for (net.minecraft.server.network.ServerPlayerEntity player : world.getPlayers()) {
            Village home = VillageManager.get(world).findNearestVillage(player.getBlockPos(), Village.BORDER_MARGIN).orElse(null);
            if (target == null || target == home) {
                player.sendMessage(text, false);
            }
        }
    }

    /** chs.204：把缺料类别映射成播报里的中文材料名（null → 通用「材料」）。 */
    private static String materialName(VillageMaterials.Category category) {
        if (category == null) return "材料";
        return switch (category) {
            case WOOD -> "木头";
            case STONE -> "石头";
            case EARTH -> "泥土";
            case GLASS -> "玻璃";
            case WOOL -> "羊毛";
            case IRON -> "铁";
        };
    }

    /** 从 "... 位置 x, y, z" 里抠出坐标（抠不到就返回 null → 退回全服广播）。 */
    private static BlockPos extractPos(String message) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("位置 (-?\\d+), (-?\\d+), (-?\\d+)").matcher(message);
        if (!matcher.find()) return null;
        try {
            return new BlockPos(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
                    Integer.parseInt(matcher.group(3)));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void advanceWorkTasks(ServerWorld world) {
        for (Village village : VillageManager.get(world)) {
            if (village.getWorkTasks().isEmpty()) continue;
            for (String task : village.getWorkTasks()) {
                if (task.equals("farmland")) {
                    advanceFarmlandTask(world, village, task);
                } else if (task.startsWith("gather:")) {
                    advanceGatherTask(world, village, task, task.substring("gather:".length()));
                }
            }
        }
    }

    private void advanceGatherTask(ServerWorld world, Village village, String task, String itemId) {
        Item requested = Registries.ITEM.get(new Identifier(itemId));
        if (requested == Items.AIR) {
            village.completeWorkTask(task);
            return;
        }
        VillagerProfession required = requested == Items.COAL || requested == Items.RAW_IRON || requested == Items.RAW_COPPER
                || requested == Items.RAW_GOLD ? ProfessionsMCA.MINER.get()
                : requested == Items.WHEAT || requested == Items.CARROT || requested == Items.POTATO ? VillagerProfession.FARMER
                : null;
        if (required == null) return;
        VillagerEntityMCA worker = village.getResidents(world).stream().filter(VillagerEntityMCA::isAlive)
                .filter(v -> isAdultVillager(v) && v.getProfession() == required)
                .findFirst().orElse(null);
        if (worker == null) return;
        BlockPos target = findGatherTarget(world, worker, requested);
        if (target == null) return;
        if (!walkTo(worker, target, 2.5)) return;
        BlockState state = world.getBlockState(target);
        boolean isCrop = state.getBlock() instanceof CropBlock;
        if (isCrop && !((CropBlock) state.getBlock()).isMature(state)) return;
        // chs.100：矿石/石头要先把手持工具拿好（原版：没镐挖了也不掉）
        if (!isCrop && !holdOrFetchTool(world, worker, state)) return;
        // chs.100：原版破坏 —— 掉落表/经验/方块实体走原版，掉落物由村民自己捡，再倒进村庄物资缓冲
        if (!VillageBreak.mine(world, worker, target)) return;
        drainPickedIntoBuffer(village, worker, requested);
        worker.getVillagerBrain().modifyMoodValue(1);
        village.completeWorkTask(task);
    }

    /** 把村民刚挖到/收上来的指定物品倒进村庄物资缓冲（上限 1024，和旧逻辑一致）。 */
    private void drainPickedIntoBuffer(Village village, VillagerEntityMCA villager, Item item) {
        for (int i = 0; i < villager.getInventory().size(); i++) {
            ItemStack stack = villager.getInventory().getStack(i);
            if (stack.isEmpty() || stack.getItem() != item) {
                continue;
            }
            if (village.storageBuffer.size() < 1024) {
                village.storageBuffer.add(stack.copy());
            }
            villager.getInventory().setStack(i, ItemStack.EMPTY);
        }
        villager.getInventory().markDirty();
    }

    private BlockPos findGatherTarget(ServerWorld world, VillagerEntityMCA worker, Item item) {
        BlockPos center = worker.getBlockPos();
        if (item == Items.WHEAT || item == Items.CARROT || item == Items.POTATO) {
            for (int r = 0; r <= 24; r++) {
                for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
                    BlockPos pos = center.add(dx, 0, dz);
                    BlockState state = world.getBlockState(pos);
                    boolean matches = item == Items.WHEAT && state.isOf(Blocks.WHEAT)
                            || item == Items.CARROT && state.isOf(Blocks.CARROTS)
                            || item == Items.POTATO && state.isOf(Blocks.POTATOES);
                    if (matches && state.getBlock() instanceof CropBlock crop && crop.isMature(state)) return pos;
                }
            }
        } else if (item == Items.COAL || item == Items.RAW_IRON || item == Items.RAW_COPPER || item == Items.RAW_GOLD) {
            Block wanted = item == Items.COAL ? Blocks.COAL_ORE : item == Items.RAW_IRON ? Blocks.IRON_ORE
                    : item == Items.RAW_COPPER ? Blocks.COPPER_ORE : Blocks.GOLD_ORE;
            Block deepslate = item == Items.COAL ? Blocks.DEEPSLATE_COAL_ORE
                    : item == Items.RAW_IRON ? Blocks.DEEPSLATE_IRON_ORE
                    : item == Items.RAW_COPPER ? Blocks.DEEPSLATE_COPPER_ORE : Blocks.DEEPSLATE_GOLD_ORE;
            for (int r = 0; r <= 16; r++) for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
                for (int dy = -8; dy <= 4; dy++) {
                    BlockPos pos = center.add(dx, dy, dz);
                    if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) continue;
                    if (world.getBlockState(pos).isOf(wanted) || world.getBlockState(pos).isOf(deepslate)) return pos;
                }
            }
        }
        return null;
    }

    private void advanceFarmlandTask(ServerWorld world, Village village, String task) {
        List<BlockPos> waterCells = new ArrayList<>();
        // 只扫村中心 32 格内：旧写法扫整个村界盒（150×150×20 ≈ 45 万次读方块），
        // 而且任务完成后仍每 10 秒重扫一次
        BlockPos center = new BlockPos(village.getCenter());
        for (int x = center.getX() - 32; x <= center.getX() + 32; x++) for (int z = center.getZ() - 32; z <= center.getZ() + 32; z++) {
            if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;
            for (int y = Math.max(world.getBottomY(), center.getY() - 10); y <= Math.min(world.getTopY(), center.getY() + 10); y++) {
                BlockPos water = new BlockPos(x, y, z);
                if (world.getBlockState(water).isOf(Blocks.WATER) && hasIsolatedFarmWater(world, water)) waterCells.add(water);
            }
            if (waterCells.size() > 256) {
                break;
            }
        }
        VillagerEntityMCA farmer = village.getResidents(world).stream().filter(VillagerEntityMCA::isAlive)
                .filter(v -> isAdultVillager(v) && v.getProfession() == VillagerProfession.FARMER).findFirst().orElse(null);
        if (farmer == null || waterCells.isEmpty()) return;
        waterCells.sort(Comparator.comparingDouble(pos -> pos.getSquaredDistance(farmer.getBlockPos())));
        BlockPos water = waterCells.get(0);
        if (!walkTo(farmer, water, 3.0)) return;
        int tilled = 0;
        for (Direction direction : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            BlockPos soil = water.offset(direction);
            BlockState state = world.getBlockState(soil);
            if ((state.isOf(Blocks.DIRT) || state.isOf(Blocks.GRASS_BLOCK)) && !world.getBlockState(soil.up()).isSolidBlock(world, soil.up())) {
                world.setBlockState(soil, Blocks.FARMLAND.getDefaultState(), Block.NOTIFY_ALL);
                tilled++;
            }
        }
        if (tilled > 0) {
            farmer.swingHand(Hand.MAIN_HAND);
            farmer.getVillagerBrain().modifyMoodValue(1);
        }
        village.completeWorkTask(task);
    }

    private boolean hasIsolatedFarmWater(ServerWorld world, BlockPos water) {
        String biomeId = world.getBiome(water).getKey().map(key -> key.getValue().getPath()).orElse("");
        if (biomeId.contains("river") || !world.getFluidState(water).isStill()) return false;
        // Any adjacent horizontal water makes this a pond, river bank, or connected water body.
        for (Direction direction : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            BlockPos neighbour = water.offset(direction);
            if (!world.getChunkManager().isChunkLoaded(neighbour.getX() >> 4, neighbour.getZ() >> 4)) return false;
            if (world.getFluidState(neighbour).isIn(FluidTags.WATER)) return false;
        }
        return true;
    }

    /** 已经盖成建筑的地基从占位表里删掉：旧写法只增不减，存档和选址扫描都会越玩越慢。 */
    private void pruneHouseSites(ServerWorld world) {
        if (houseSites.isEmpty()) {
            return;
        }
        VillageManager manager = VillageManager.get(world);
        houseSites.removeIf(site -> {
            if (findBuildAt(site) != null) return false;
            BlockPos pos = BlockPos.fromLong(site);
            return manager.findNearestVillage(pos, Village.BORDER_MARGIN)
                    .flatMap(village -> village.getBuildingAt(pos))
                    .filter(Building::isComplete)
                    .isPresent();
        });
    }

    private void ensureVillageContainers(ServerWorld world) {
        for (Village village : VillageManager.get(world)) {
            for (String type : new String[]{"farm_storage", "storage"}) {
                Building building = village.getBuildingsOfType(type).findFirst().orElse(null);
                if (building == null) {
                    continue;
                }
                if (buildingChest(world, village, type) != null) {
                    continue;
                }
                ensureContainer(world, type, building.getRawPos0());
            }
        }
    }

    /**
     * 保证某个建筑里有可用容器（chs.70）：农库/税库盖好后如果没有箱子/木桶，就在建筑范围内找一个
     * “脚下实心、上方两格空的室内位置”放一个箱子，这样收税/存粮一定有着落。
     */
    private void ensureContainer(ServerWorld world, String type, BlockPos origin) {
        Village village = VillageManager.get(world)
                .findNearestVillage(origin, Village.BORDER_MARGIN).orElse(null);
        if (village == null) {
            return;
        }
        if (buildingChest(world, village, type) != null) {
            return;
        }
        for (int dy = 1; dy <= 6; dy++) {
            for (int dx = 1; dx <= 9; dx++) {
                for (int dz = 1; dz <= 9; dz++) {
                    BlockPos pos = origin.add(dx, dy, dz);
                    if (!world.getBlockState(pos).isAir() || !world.getBlockState(pos.up()).isAir()) {
                        continue;
                    }
                    BlockPos below = pos.down();
                    if (!world.getBlockState(below).isSolidBlock(world, below)) {
                        continue;
                    }
                    // chs.83 第零规则：箱子也必须由**在场的村民**亲手放（没人就等下一轮）
                    VillagerEntityMCA placer = nearestResident(world, village, pos, 8.0);
                    // chs.102：箱子也要"做出来"——先找村里现成的，没有再让村民用木板合一个
                    if (placer != null) {
                        VillageCraft.ensure(world, village, placer, Items.CHEST, 1);
                    }
                    // chs.113 修复：原来合成失败（木板不够 / 关闭了村民合成）也照样 place —— 等于凭空造箱子。
                    // 现在必须背包里真的有一个箱子才放；没有就等下一轮。
                    if (placer == null || VillageCraft.countIn(placer.getInventory(), s -> s.isOf(Items.CHEST)) <= 0) {
                        return;
                    }
                    if (!VillageWork.place(world, placer, pos, Blocks.CHEST.getDefaultState(), false)) {
                        return;
                    }
                    consumeItem(placer.getInventory(), Items.CHEST, 1);
                    // chs.81：本轮缓存里还没有这个新箱子，必须失效，否则同一轮/下一轮会再放一个
                    chestScanCache.remove(village.getId() + ":" + type);
                    return;
                }
            }
        }
    }

    /**
     * 旧版本（chs.19~32）盖的房只在 houseSites 里、没登记成 MCA 建筑，村界不涨、「移除建筑」也不认。
     * 每 10 秒补登记一栋（旧 lil_house 没门，登记不上就记入 failed 不再重试）。
     */
    private void backfillHouseSites(ServerWorld world) {
        for (long site : houseSites) {
            if (findBuildAt(site) != null || backfillFailed.contains(site)) {
                continue;
            }
            BlockPos origin = BlockPos.fromLong(site);
            if (!WorldUtils.isChunkLoaded(world, origin)) {
                continue;
            }
            BlockPos inside = origin.add(HOUSE_X / 2, 1, HOUSE_Z / 2);
            if (VillageManager.get(world).findNearestVillage(inside, 0)
                    .flatMap(v -> v.getBuildingAt(inside)).isPresent()) {
                continue; // 已经是登记过的建筑
            }
            // 一次把能登记的都登记上：每栋只扫几百格，没必要 10 秒一栋挤牙膏
            if (VillageManager.get(world).processBuilding(inside, true, false) != Building.validationResult.SUCCESS) {
                // 校验没过（结构没门 / 缺建筑类型要求的方块）：如果这其实是模组自己盖的农库/税库，
                // 直接按内容认领成对应类型，否则旧世界会一直留着「盖了但不算数」的空壳结构。
                if (!adoptPlacedStructure(world, origin)) {
                    backfillFailed.add(site);
                }
            }
        }
    }

    /**
     * 认领「模组自己放过、但校验没通过」的工地结构。
     * 这类工地一定是本系统盖的（住房走 placeHouse 单独登记），剩下能到这里的只有农库/税库，
     * 按箱子数量区分：箱子多的是仓库类，直接按真实占地＋类型登记，不再靠门和类型 json 判定。
     */
    private boolean adoptPlacedStructure(ServerWorld world, BlockPos origin) {
        for (String type : new String[]{"farm_storage", "storage"}) {
            int[] footprint = BuildingFiles.sizeOf(type);
            // BuildingFiles.SIZE 只有 {X, Z}，高度这里按 16 格扫，够覆盖所有结构
            int sx = footprint[0];
            int sz = footprint.length > 1 ? footprint[1] : footprint[0];
            int chests = 0;
            for (int x = 0; x < sx && chests < 3; x++) {
                for (int y = 0; y < 16 && chests < 3; y++) {
                    for (int z = 0; z < sz && chests < 3; z++) {
                        BlockState state = world.getBlockState(origin.add(x, y, z));
                        if (state.isOf(Blocks.CHEST) || state.isOf(Blocks.TRAPPED_CHEST) || state.isOf(Blocks.BARREL)) {
                            chests++;
                        }
                    }
                }
            }
            if (chests >= 3) {
                VillageManager.get(world).registerPlacedBuilding(world, type, origin, footprint);
                ensureContainer(world, type, origin);
                return true;
            }
        }
        return false;
    }

    /** chs.61：每天用税库里的铁锭买回物资（物品 → {价格铁锭, 数量}）。 */
    private static final Map<Item, int[]> BUY_SUPPLIES = new java.util.LinkedHashMap<>();
    static {
        BUY_SUPPLIES.put(Items.WHEAT_SEEDS, new int[]{1, 6});
        BUY_SUPPLIES.put(Items.CARROT, new int[]{1, 4});
        BUY_SUPPLIES.put(Items.POTATO, new int[]{1, 4});
        BUY_SUPPLIES.put(Items.WHEAT, new int[]{1, 4});
        BUY_SUPPLIES.put(Items.PAPER, new int[]{1, 4});
        BUY_SUPPLIES.put(Items.LEATHER, new int[]{1, 2});
        BUY_SUPPLIES.put(Items.STICK, new int[]{1, 6});
        BUY_SUPPLIES.put(Items.COBBLESTONE, new int[]{1, 8});
        BUY_SUPPLIES.put(Items.FLINT, new int[]{1, 3});
        BUY_SUPPLIES.put(Items.FEATHER, new int[]{1, 3});
        // 工具：从税库出钱补，村民才有得用
        BUY_SUPPLIES.put(Items.IRON_HOE, new int[]{1, 1});
        // chs.100：村民现在真的靠「手持工具」挖方块 —— 没镐挖石头/矿石不掉东西，没斧砍树慢。
        // 所以村里必须能买到这两种工具（价格 1 铁锭，和别的补给同档）。
        BUY_SUPPLIES.put(Items.IRON_PICKAXE, new int[]{1, 1});
        BUY_SUPPLIES.put(Items.IRON_AXE, new int[]{1, 1});
        // chs.81：**不再买铁剑**。原来 1 铁锭买 1 把铁剑、次日又被 sellSurplus 当盈余卖成 1 金锭，
        // 而金锭没有任何消耗方 → 每个村每天凭空产金。工具只买没有"卖价"的那些。
        BUY_SUPPLIES.put(Items.FISHING_ROD, new int[]{1, 1});
    }

    /**
     * 资金回流（chs.61）：每天最多买几批——用税库的铁锭换种子/饲料/原料/工具，放进农库箱子，
     * 这样农民第二天有种子、牧羊人有饲料、屠夫和渔夫有工具。
     */
    private void buySupplies(ServerWorld world, Village village, Inventory treasury, VillagerEntityMCA clerk) {
        BlockPos target = buildingChest(world, village, "farm_storage");
        if (target == null || !(world.getBlockEntity(target) instanceof Inventory storage)) {
            return;
        }
        // chs.101：把买来的补给塞进箱子前掀盖
        VillageContainer.open(world, clerk, target);
        // chs.82：装了等价交换时用村庄公库的 EMC 付账（1 铁锭价 ≈ 铁锭的 EMC 值）
        boolean useEmc = net.mca.Config.getInstance().useProjectEEmc
                && net.mca.util.compat.EmcAdapter.available();
        if (useEmc) {
            long ironUnit = net.mca.util.compat.EmcAdapter.value(new ItemStack(Items.IRON_INGOT));
            if (ironUnit > 0) {
                for (Map.Entry<Item, int[]> entry : BUY_SUPPLIES.entrySet()) {
                    for (int lot = 0; lot < 2; lot++) {
                        long cost = ironUnit * entry.getValue()[0];
                        if (!village.takeEmc(cost)) {
                            break;
                        }
                        ItemStack bought = new ItemStack(entry.getKey(), entry.getValue()[1]);
                        insert(storage, bought);
                        if (!bought.isEmpty()) {
                            Block.dropStack(world, target, bought);
                        }
                    }
                }
                return;
            }
        }
        for (Map.Entry<Item, int[]> entry : BUY_SUPPLIES.entrySet()) {
            int price = entry.getValue()[0];
            int count = entry.getValue()[1];
            for (int lot = 0; lot < 2; lot++) {
                if (countItem(treasury, Items.IRON_INGOT) < price) {
                    break;
                }
                consumeItem(treasury, Items.IRON_INGOT, price);
                ItemStack bought = new ItemStack(entry.getKey(), count);
                insert(storage, bought);
                // 农库满了也要把货放下：铁锭已经扣了，不能既扣钱又没有物资
                if (!bought.isEmpty()) {
                    Block.dropStack(world, target, bought);
                }
            }
        }
    }

    private static int countItem(Inventory inventory, Item item) {
        int have = 0;
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isEmpty() && stack.getItem() == item) {
                have += stack.getCount();
            }
        }
        return have;
    }

    private static void consumeItem(Inventory inventory, Item item, int count) {
        int left = count;
        for (int i = 0; i < inventory.size() && left > 0; i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.isEmpty() || stack.getItem() != item) {
                continue;
            }
            int take = Math.min(left, stack.getCount());
            stack.decrement(take);
            left -= take;
            inventory.markDirty();
        }
    }

    // ———————————————— chs.57 村庄经济（每日售卖盈余） ————————————————

    /**
     * 每件物品的收购价：{多少件, 换几个币, 币种}。
     * 币种 0 = 铁锭（低价值货物），1 = 金锭（高价值货物）。
     * chs.58：绿宝石太贵不适合当货币，改成铁/金两档。
     */
    private static final Map<Item, int[]> SELL_RATES = new HashMap<>();
    private static final int CURRENCY_IRON = 0;
    private static final int CURRENCY_GOLD = 1;
    static {
        for (Item crop : new Item[]{Items.WHEAT, Items.CARROT, Items.POTATO, Items.BEETROOT}) {
            SELL_RATES.put(crop, new int[]{16, 1, CURRENCY_IRON});
        }
        for (Item meat : new Item[]{Items.BEEF, Items.PORKCHOP, Items.MUTTON, Items.CHICKEN, Items.COD, Items.SALMON}) {
            SELL_RATES.put(meat, new int[]{8, 1, CURRENCY_IRON});
        }
        SELL_RATES.put(Items.LEATHER, new int[]{4, 1, CURRENCY_IRON});
        SELL_RATES.put(Items.STONE_BRICKS, new int[]{16, 1, CURRENCY_IRON});
        SELL_RATES.put(Items.ARROW, new int[]{16, 1, CURRENCY_IRON});
        SELL_RATES.put(Items.LEATHER_BOOTS, new int[]{2, 1, CURRENCY_IRON});
        SELL_RATES.put(Items.BOOK, new int[]{4, 1, CURRENCY_IRON});
        // 高价值货物换金锭
        SELL_RATES.put(Items.MAP, new int[]{4, 1, CURRENCY_GOLD});
        SELL_RATES.put(Items.IRON_SWORD, new int[]{1, 1, CURRENCY_GOLD});
        // chs.100：镐子移出卖价表 —— 村里现在会花 1 铁锭买镐（村民要拿镐挖石头），
        // 如果还能 1 镐卖 1 金锭，就又变成"买进→卖出"的刷钱闭环（和 chs.81 的铁剑是同一个坑）。
        SELL_RATES.put(Items.IRON_CHESTPLATE, new int[]{1, 1, CURRENCY_GOLD});
    }

    /**
     * chs.101：找一位**就站在这个容器旁边**的成年村民（村长优先）当"税官"。
     *
     * <p>只有他真的够得到（{@link VillageContainer#reach()}），才由他掀盖结算；
     * 找不到人就返回 null —— 调用方照旧结算，只是箱子不会打开（远村没人时不至于经济停摆）。
     */
    private VillagerEntityMCA nearestClerk(ServerWorld world, Village village, BlockPos pos) {
        List<VillagerEntityMCA> adults = village.getResidents(world).stream()
                .filter(VillagerEntityMCA::isAlive)
                .filter(v -> !v.isBaby())
                .filter(v -> VillageContainer.inReach(v, pos))
                .toList();
        if (adults.isEmpty()) {
            return null;
        }
        UUID mayor = village.getMayor().orElse(null);
        if (mayor != null) {
            for (VillagerEntityMCA candidate : adults) {
                if (candidate.getUuid().equals(mayor)) {
                    return candidate;
                }
            }
        }
        return adults.stream()
                .min(Comparator.comparingDouble(v -> v.squaredDistanceTo(
                        pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)))
                .orElse(null);
    }

    /**
     * 村庄经济（chs.57/58）：每游戏日结算一次——把农库/肉铺/渔人小屋里的**盈余**按价目表卖给商队，
     * 换到的**铁锭/金锭**放进税库箱子（村庄的公共资金）。种子/饲料不在价目表里，不会被卖。
     */
    private void economyTick(ServerWorld world) {
        for (Village village : VillageManager.get(world)) {
            BlockPos treasury = buildingChest(world, village, "storage");
            if (treasury == null || !(world.getBlockEntity(treasury) instanceof Inventory treasuryInventory)) {
                continue;
            }
            // chs.101：每日结算也要有人动手 —— 在税库旁边的村民（村长优先）当"税官"，
            // 由他掀盖、卖盈余、买补给。一个人都不在附近时照旧结算（远村经济不能饿死），只是没开盖动画。
            VillagerEntityMCA clerk = nearestClerk(world, village, treasury);
            int[] earned = new int[2];
            // chs.82：装了等价交换（ProjectE）时，盈余直接卖成 **EMC** 进村庄公库；
            // 没装（或探测失败）就保持原来的铁锭/金锭物品经济。
            boolean useEmc = net.mca.Config.getInstance().useProjectEEmc
                    && net.mca.util.compat.EmcAdapter.available();
            long[] emcEarned = new long[]{0L};
            for (String type : new String[]{"farm_storage", "butcher", "fishermans_hut"}) {
                BlockPos chest = buildingChest(world, village, type);
                if (chest == null || !(world.getBlockEntity(chest) instanceof Inventory inventory)) {
                    continue;
                }
                // chs.101：卖盈余前把农库/肉铺/渔屋的箱子打开
                VillageContainer.open(world, clerk, chest);
                sellSurplus(inventory, earned, emcEarned, useEmc);
            }
            if (useEmc && emcEarned[0] > 0) {
                village.addEmc(emcEarned[0]);
            }
            VillageContainer.open(world, clerk, treasury);
            if (earned[CURRENCY_IRON] > 0) {
                ItemStack coins = new ItemStack(Items.IRON_INGOT, earned[CURRENCY_IRON]);
                insert(treasuryInventory, coins);
                // 税库塞不下就掉在箱子旁边，别让村民一天的收成凭空消失
                if (!coins.isEmpty()) {
                    Block.dropStack(world, treasury, coins);
                }
            }
            if (earned[CURRENCY_GOLD] > 0) {
                ItemStack coins = new ItemStack(Items.GOLD_INGOT, earned[CURRENCY_GOLD]);
                insert(treasuryInventory, coins);
                if (!coins.isEmpty()) {
                    Block.dropStack(world, treasury, coins);
                }
            }
            // chs.61：卖完再用钱买回第二天要用的东西
            buySupplies(world, village, treasuryInventory, clerk);
        }
    }

    /** 卖盈余：按价目表成组卖掉，绿宝石→铁锭/金锭分别记进 earned[0]/earned[1]。 */
    private static void sellSurplus(Inventory inventory, int[] earned) {
        sellSurplus(inventory, earned, null, false);
    }

    /**
     * 卖盈余（chs.82 扩展）。
     *
     * @param emcOut    EMC 模式下的收入累加器（长度 1）
     * @param useEmc    true = 按 ProjectE 的 EMC 值折算（整栈卖，不再按"多少件一组"）
     */
    private static void sellSurplus(Inventory inventory, int[] earned, long[] emcOut, boolean useEmc) {
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.isEmpty()) {
                continue;
            }
            if (useEmc) {
                long unit = net.mca.util.compat.EmcAdapter.value(stack);
                if (unit > 0) {
                    long gain = (long) (unit * stack.getCount()
                            * net.mca.Config.getInstance().emcSellFactor);
                    if (gain > 0) {
                        // 只卖价目表里有的东西（种子/饲料/工具不卖），和物品模式口径一致
                        if (SELL_RATES.containsKey(stack.getItem())) {
                            stack.setCount(0);
                            if (emcOut != null) {
                                emcOut[0] += gain;
                            }
                            inventory.markDirty();
                        }
                    }
                }
                continue;
            }
            int[] rate = SELL_RATES.get(stack.getItem());
            if (rate == null) {
                continue;
            }
            int lots = stack.getCount() / rate[0];
            if (lots <= 0) {
                continue;
            }
            stack.decrement(lots * rate[0]);
            earned[rate[2]] += lots * rate[1];
            inventory.markDirty();
        }
    }

    // ———————————————— chs.56 职业熟练度 ————————————————

    /**
     * 干活涨经验（chs.56）：经验够了就升一级（最高 5 级，交易会更值钱），升级顺带加一点心情。
     * 各职业的行为成功时调用（收割/播种/喂食/宰杀/捕鱼/制作）。
     */
    private static void workXp(VillagerEntityMCA villager, int amount) {
        int level = villager.getVillagerData().getLevel();
        if (level >= 5) {
            return;
        }
        int xp = villager.getExperience() + amount;
        int needed = level * 20;
        if (xp >= needed) {
            villager.setVillagerData(villager.getVillagerData().withLevel(level + 1));
            villager.setExperience(xp - needed);
            villager.getVillagerBrain().modifyMoodValue(2);
        } else {
            villager.setExperience(xp);
        }
    }

    // ———————————————— chs.54 手艺职业产出 ————————————————

    /** 一条“从仓库取原料 → 产出 → 归仓”的配方。 */
    private static final class Recipe {
        final Map<Item, Integer> inputs;
        final Item output;
        final int outputCount;

        Recipe(Item output, int outputCount, Map<Item, Integer> inputs) {
            this.output = output;
            this.outputCount = outputCount;
            this.inputs = inputs;
        }
    }

    private static final Map<VillagerProfession, Recipe> CRAFT_RECIPES = new HashMap<>();
    static {
        CRAFT_RECIPES.put(VillagerProfession.LIBRARIAN,
                new Recipe(Items.BOOK, 1, Map.of(Items.PAPER, 3, Items.LEATHER, 1)));
        CRAFT_RECIPES.put(VillagerProfession.MASON,
                new Recipe(Items.STONE_BRICKS, 4, Map.of(Items.COBBLESTONE, 4)));
        CRAFT_RECIPES.put(VillagerProfession.TOOLSMITH,
                new Recipe(Items.IRON_PICKAXE, 1, Map.of(Items.IRON_INGOT, 2, Items.STICK, 1)));
        CRAFT_RECIPES.put(VillagerProfession.WEAPONSMITH,
                new Recipe(Items.IRON_SWORD, 1, Map.of(Items.IRON_INGOT, 2, Items.STICK, 1)));
        CRAFT_RECIPES.put(VillagerProfession.ARMORER,
                new Recipe(Items.IRON_CHESTPLATE, 1, Map.of(Items.IRON_INGOT, 5)));
        CRAFT_RECIPES.put(VillagerProfession.FLETCHER,
                new Recipe(Items.ARROW, 4, Map.of(Items.STICK, 1, Items.FLINT, 1, Items.FEATHER, 1)));
        CRAFT_RECIPES.put(VillagerProfession.LEATHERWORKER,
                new Recipe(Items.LEATHER_BOOTS, 1, Map.of(Items.LEATHER, 4)));
        CRAFT_RECIPES.put(VillagerProfession.CARTOGRAPHER,
                new Recipe(Items.MAP, 1, Map.of(Items.PAPER, 8, Items.COMPASS, 1)));
        // chs.63：新职业的产出（沿用“从仓库取料 → 制作 → 归仓”的模型）
        CRAFT_RECIPES.put(net.mca.ProfessionsMCA.ALCHEMIST.get(),
                new Recipe(Items.POTION, 1, Map.of(Items.GLASS_BOTTLE, 3, Items.SUGAR, 1)));
        CRAFT_RECIPES.put(net.mca.ProfessionsMCA.OCCULTIST.get(),
                new Recipe(Items.EXPERIENCE_BOTTLE, 1, Map.of(Items.AMETHYST_SHARD, 4, Items.GLASS_BOTTLE, 1)));
        CRAFT_RECIPES.put(net.mca.ProfessionsMCA.HORTICULTURIST.get(),
                new Recipe(Items.BONE_MEAL, 3, Map.of(Items.BONE, 1)));
        CRAFT_RECIPES.put(net.mca.ProfessionsMCA.OCEANOGRAPHER.get(),
                new Recipe(Items.SEAGRASS, 1, Map.of(Items.KELP, 2)));
    }

    /**
     * 矿工挖矿（chs.63）：在石头/深板岩附近找矿石与石头，拿镐走过去挖掉，掉落归仓到自己的工作间箱子。
     * 矿工没有专门建筑，用「石坊 mason」或农库的箱子当仓库。
     */
    private void minerWork(ServerWorld world) {
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive()) {
                continue;
            }
            if (villager.getProfession() != net.mca.ProfessionsMCA.MINER.get()) {
                continue;
            }
            Village village = villager.getResidency().getHomeVillage().orElse(null);
            if (village == null) {
                continue;
            }
            BlockPos chest = buildingChest(world, village, "mason");
            if (chest == null) {
                chest = buildingChest(world, village, "farm_storage");
            }
            if (chest == null || !(world.getBlockEntity(chest) instanceof Inventory inventory)) {
                continue;
            }
            BlockPos base = villager.getBlockPos();
            BlockPos target = null;
            outer:
            for (int dx = -6; dx <= 6; dx++) {
                for (int dy = -3; dy <= 3; dy++) {
                    for (int dz = -6; dz <= 6; dz++) {
                        BlockPos pos = base.add(dx, dy, dz);
                        BlockState state = world.getBlockState(pos);
                        if (state.isOf(Blocks.COAL_ORE) || state.isOf(Blocks.IRON_ORE)
                                || state.isOf(Blocks.COPPER_ORE) || state.isOf(Blocks.DEEPSLATE_COAL_ORE)
                                || state.isOf(Blocks.DEEPSLATE_IRON_ORE)) {
                            target = pos;
                            break outer;
                        }
                    }
                }
            }
            if (target == null) {
                continue;
            }
            if (!walkTo(villager, target, 2.5)) {
                continue;
            }
            // chs.100：先把手持工具拿好（铁镐优先，石镐/木镐也能用——原版按等级决定掉不掉），
            // 再按原版进度挖。掉落物由村民自己捡，随后整批送进工作间箱子。
            if (!holdOrFetchTool(world, villager, world.getBlockState(target), chest)) {
                continue;
            }
            if (!VillageBreak.mine(world, villager, target)) {
                continue; // 还没挖穿（进度在 VillageBreak 里按世界时间累积）
            }
            // chs.101：回工作间存矿石时把箱子打开
            VillageContainer.open(world, villager, chest);
            VillageBreak.depositInventory(world, villager, inventory);
            workSwing(world, villager);
            workXp(villager, 3);
        }
    }

    /** 渔夫捕鱼（chs.55）：离水 6 格内、渔人小屋有箱子时，每 10 秒有几率捕到一条鱼放箱子里。 */
    private void fishermanWork(ServerWorld world) {
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive()) {
                continue;
            }
            if (villager.getProfession() != VillagerProfession.FISHERMAN) {
                continue;
            }
            Village village = villager.getResidency().getHomeVillage().orElse(null);
            if (village == null) {
                continue;
            }
            BlockPos chest = buildingChest(world, village, "fishermans_hut");
            if (chest == null) {
                chest = buildingChest(world, village, "farm_storage");
            }
            if (chest == null || !(world.getBlockEntity(chest) instanceof Inventory inventory)) {
                continue;
            }
            if (!waterNear(villager.getBlockPos(), world, 6)) {
                continue;
            }
            // chs.101：先从渔屋箱子里掀盖拿钓竿（站得远就只走流程，不开盖）
            VillageContainer.open(world, villager, chest);
            // chs.60/61：拿上钓竿（从仓库取），走到水边，到位才抛竿
            BlockPos waterSpot = findNearbyWater(villager.getBlockPos(), world, 6);
            if (waterSpot == null) {
                continue;
            }
            if (!equipTool(world, villager, chest, Items.FISHING_ROD)) {
                continue;
            }
            if (!walkTo(villager, waterSpot, 2.5)) {
                continue;
            }
            villager.swingHand(Hand.MAIN_HAND);
            wearTool(villager);
            if (world.random.nextFloat() > 0.5f) {
                continue;
            }
            Item fish = world.random.nextBoolean() ? Items.COD : Items.SALMON;
            ItemStack catchStack = new ItemStack(fish, 1);
            insert(inventory, catchStack);
            if (!catchStack.isEmpty()) {
                Block.dropStack(world, villager.getBlockPos(), catchStack);
            }
            workSwing(world, villager);
            workXp(villager, 2);
        }
    }

    /** 找到附近第一个水方块（渔夫走过去抛竿用）。 */
    private BlockPos findNearbyWater(BlockPos pos, ServerWorld world, int radius) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx * dx + dz * dz > radius * radius) {
                        continue;
                    }
                    BlockPos water = pos.add(dx, dy, dz);
                    if (world.getFluidState(water).isIn(FluidTags.WATER)) {
                        return water.up();
                    }
                }
            }
        }
        return null;
    }

    /** 指定半径内有水吗（渔夫用，含垂直方向）。 */
    private boolean waterNear(BlockPos pos, ServerWorld world, int radius) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx * dx + dz * dz > radius * radius) {
                        continue;
                    }
                    if (world.getFluidState(pos.add(dx, dy, dz)).isIn(FluidTags.WATER)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * 手艺职业干活（chs.54，每 10 秒）：在自己工作的建筑里，从箱子取原料、产出成品放回同一个箱子。
     * 原料不足就不做；箱子放不下就掉在村民脚下。只有下面表里的职业有配方。
     */
    private void craftWork(ServerWorld world) {
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive()) {
                continue;
            }
            Recipe recipe = CRAFT_RECIPES.get(villager.getProfession());
            if (recipe == null) {
                continue;
            }
            Village village = villager.getResidency().getHomeVillage().orElse(null);
            if (village == null) {
                continue;
            }
            String buildingType = net.mca.ProfessionsMCA.getFavoredBuilding(villager.getProfession());
            BlockPos chest = buildingType == null ? null : buildingChest(world, village, buildingType);
            if (chest == null) {
                chest = buildingChest(world, village, "farm_storage");
            }
            if (chest == null || !(world.getBlockEntity(chest) instanceof Inventory inventory)) {
                continue;
            }
            // chs.60：先走到工作间的箱子旁，到位才取料开工
            if (!walkTo(villager, chest, 2.5)) {
                continue;
            }
            // chs.101：掀盖（人在箱子旁边）
            VillageContainer.open(world, villager, chest);
            if (!hasInputs(inventory, recipe)) {
                continue;
            }
            consume(inventory, recipe);
            ItemStack result = new ItemStack(recipe.output, recipe.outputCount);
            insert(inventory, result);
            if (!result.isEmpty()) {
                Block.dropStack(world, villager.getBlockPos(), result);
            }
            workSwing(world, villager);
            workXp(villager, 2);
        }
    }

    private static boolean hasInputs(Inventory inventory, Recipe recipe) {
        for (Map.Entry<Item, Integer> entry : recipe.inputs.entrySet()) {
            int have = 0;
            for (int i = 0; i < inventory.size(); i++) {
                ItemStack stack = inventory.getStack(i);
                if (stack.getItem() == entry.getKey()) {
                    have += stack.getCount();
                }
            }
            if (have < entry.getValue()) {
                return false;
            }
        }
        return true;
    }

    private static void consume(Inventory inventory, Recipe recipe) {
        for (Map.Entry<Item, Integer> entry : recipe.inputs.entrySet()) {
            int left = entry.getValue();
            for (int i = 0; i < inventory.size() && left > 0; i++) {
                ItemStack stack = inventory.getStack(i);
                if (stack.getItem() != entry.getKey()) {
                    continue;
                }
                int take = Math.min(left, stack.getCount());
                stack.decrement(take);
                left -= take;
                inventory.markDirty();
            }
        }
    }

    // ———————————————— chs.52 结婚换房 ————————————————

    /**
     * 结婚换房（chs.52）：夫妻俩的床不在同一间屋里时，**持房一方保留主住房，另一方迁入**，
     * 并在主方的床旁边**并排加一张床**（左右优先，保持朝向一致；放不下就不动，村民自己找床）。
     * 迁出方原来的房屋解除屋主（“配偶的住房受限”）。离婚不在这里处理（chs.39 的限权巡查负责）。
     */
    private void marriageHousing(ServerWorld world) {
        // chs.82：**取消"结婚就并房 + 加床"**。
        // 用户要求：每个成年村民有自己的房子；床位只在"生孩子后、且房里放得下"时才加，
        // 放不下就跟着直系父母睡，再不行才新盖房子。所以这里什么都不做，住房统一交给 assignHouses。
        if (true) {
            return;
        }
        HouseRegions regions = HouseRegions.get(world);
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive()) {
                continue;
            }
            if (!villager.getRelationships().isMarried()) {
                continue;
            }
            VillagerEntityMCA spouse = villager.getRelationships().getPartner()
                    .filter(p -> p instanceof VillagerEntityMCA)
                    .map(p -> (VillagerEntityMCA) p)
                    .orElse(null);
            if (spouse == null || !spouse.isAlive() || spouse.isBaby()) {
                continue;
            }
            // 每对只处理一次
            if (villager.getUuid().compareTo(spouse.getUuid()) > 0) {
                continue;
            }
            BlockPos homeA = bedHead(world, villager);
            BlockPos homeB = bedHead(world, spouse);
            if (homeA == null || homeB == null) {
                continue;
            }
            HouseRegions.Region regionA = regions.regionAt(homeA);
            HouseRegions.Region regionB = regions.regionAt(homeB);
            if (regionA != null && regionA == regionB) {
                continue; // 已经住一起了
            }

            // 持房一方：房屋有屋主标记的优先，其次按 UUID 稳定取一个
            boolean aOwns = regionA != null && regionA.getOwner() != null && regionA.getOwner().equals(villager.getUuid());
            boolean bOwns = regionB != null && regionB.getOwner() != null && regionB.getOwner().equals(spouse.getUuid());
            VillagerEntityMCA provider;
            VillagerEntityMCA follower;
            if (aOwns != bOwns) {
                provider = aOwns ? villager : spouse;
                follower = aOwns ? spouse : villager;
            } else {
                provider = villager;
                follower = spouse;
            }
            BlockPos providerBed = provider == villager ? homeA : homeB;
            BlockPos followerBed = follower == villager ? homeA : homeB;

            // 已经睡在一起（同区域或紧挨着）就不要再放床，否则每次巡查都会多生一张床
            if (providerBed.getSquaredDistance(followerBed) <= 16
                    || (regionA != null && regionA.contains(followerBed))) {
                continue;
            }

            if (!tryAddBedNextTo(world, providerBed, provider == villager ? regionA : regionB)) {
                continue; // 区域内放不下：不动，让村民自己安放
            }
            BlockPos newBed = lastPlacedBedHead;
            if (newBed == null) {
                continue;
            }
            moveVillagerToBed(world, follower, newBed);

            // 迁出方的旧房屋解除屋主（屋子还在，但不再是他的家）
            HouseRegions.Region oldRegion = regions.regionAt(followerBed);
            if (oldRegion != null && oldRegion.getOwner() != null && oldRegion.getOwner().equals(follower.getUuid())) {
                oldRegion.setOwner(null);
                regions.markDirty();
            }
        }
    }

    /** 最近一次 tryAddBedNextTo 成功放下的床头位置。 */
    private BlockPos lastPlacedBedHead;

    /** 床头位置（传进来的可能是床头或床尾，统一归一成床头）。 */
    private BlockPos bedHead(ServerWorld world, VillagerEntityMCA villager) {
        return villager.getResidency().getHome()
                .filter(global -> global.getDimension() == world.getRegistryKey())
                .map(GlobalPos::getPos)
                .map(pos -> normalizeBedHead(world, pos))
                .orElse(null);
    }

    private BlockPos normalizeBedHead(ServerWorld world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (!(state.getBlock() instanceof BedBlock)) {
            return null;
        }
        if (state.get(BedBlock.PART) == BedPart.HEAD) {
            return pos;
        }
        Direction facing = state.get(BedBlock.FACING);
        BlockPos head = pos.offset(facing);
        BlockState headState = world.getBlockState(head);
        return headState.getBlock() instanceof BedBlock && headState.get(BedBlock.PART) == BedPart.HEAD
                ? head : null;
    }

    /**
     * 在指定床头旁边并排放一张同朝向的床（左右优先）。
     * 成功时把床头位置写进 lastPlacedBedHead。
     */
    /**
     * 生孩子后加床（chs.82）：在母亲房里并排放一张床；放不下就返回 null（孩子跟父母睡）。
     * 只在自己家的房屋区域内加床，避免"每生一个娃就在别人家放一张床"。
     */
    public static BlockPos addBedForNewborn(ServerWorld world, VillagerEntityMCA mother, VillagerEntityMCA child) {
        var home = mother.getResidency().getHome()
                .filter(pos -> pos.getDimension() == world.getRegistryKey())
                .orElse(null);
        if (home == null) {
            return null; // 母亲自己都没房：交给 assignHouses / 盖房流程
        }
        BlockPos bedPos = home.getPos();
        BlockPos head = bedHeadOf(world, bedPos);
        if (head == null) {
            return null;
        }
        HouseRegions.Region region = HouseRegions.get(world).regionAt(head);
        // chs.83 第零规则：床也得由人放 —— 母亲必须在床边（6 格内），否则等他回来
        if (mother.squaredDistanceTo(head.getX() + 0.5, head.getY() + 0.5, head.getZ() + 0.5) > 6 * 6) {
            return null;
        }
        BlockPos newHead = placeBedNextTo(world, head, region);
        if (newHead != null) {
            child.getBrain().remember(net.minecraft.entity.ai.brain.MemoryModuleType.HOME,
                    net.minecraft.util.math.GlobalPos.create(world.getRegistryKey(), newHead));
            return newHead;
        }
        // 放不下：孩子先跟母亲睡（HOME 指向母亲的床）
        child.getBrain().remember(net.minecraft.entity.ai.brain.MemoryModuleType.HOME, home);
        return null;
    }

    /** 把"可能是床尾"的坐标归一成床头；不是床返回 null。 */
    private static BlockPos bedHeadOf(ServerWorld world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (!(state.getBlock() instanceof BedBlock)) {
            return null;
        }
        if (state.get(BedBlock.PART) == BedPart.HEAD) {
            return pos;
        }
        Direction facing = state.get(BedBlock.FACING);
        BlockPos head = pos.offset(facing);
        BlockState headState = world.getBlockState(head);
        return headState.getBlock() instanceof BedBlock && headState.get(BedBlock.PART) == BedPart.HEAD
                ? head : null;
    }

    /** 在指定床头旁边并排放一张床（返回新床头，失败 null）。供"生孩子加床"和旧的婚配逻辑共用。 */
    private static BlockPos placeBedNextTo(ServerWorld world, BlockPos head, HouseRegions.Region region) {
        BlockState headState = world.getBlockState(head);
        if (!(headState.getBlock() instanceof BedBlock)) {
            return null;
        }
        Direction facing = headState.get(BedBlock.FACING);
        BlockPos foot = head.offset(facing.getOpposite());
        if (!(world.getBlockState(foot).getBlock() instanceof BedBlock)) {
            return null;
        }
        for (Direction side : new Direction[]{facing.rotateYClockwise(), facing.rotateYCounterclockwise()}) {
            BlockPos newHead = head.offset(side);
            BlockPos newFoot = foot.offset(side);
            if (region != null && (!region.contains(newHead) || !region.contains(newFoot))) {
                continue;
            }
            if (!canPutBedStatic(world, newHead) || !canPutBedStatic(world, newFoot)) {
                continue;
            }
            world.setBlockState(newFoot, Blocks.RED_BED.getDefaultState()
                    .with(BedBlock.FACING, facing).with(BedBlock.PART, BedPart.FOOT), Block.NOTIFY_ALL);
            world.setBlockState(newHead, Blocks.RED_BED.getDefaultState()
                    .with(BedBlock.FACING, facing).with(BedBlock.PART, BedPart.HEAD), Block.NOTIFY_ALL);
            return newHead;
        }
        return null;
    }

    private static boolean canPutBedStatic(ServerWorld world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (!state.isAir() && !(state.getBlock() instanceof net.minecraft.block.PlantBlock)) {
            return false;
        }
        BlockPos below = pos.down();
        return world.getBlockState(below).isSolidBlock(world, below);
    }

    private boolean tryAddBedNextTo(ServerWorld world, BlockPos head, HouseRegions.Region region) {
        lastPlacedBedHead = placeBedNextTo(world, head, region);
        return lastPlacedBedHead != null;
    }

    private boolean tryAddBedNextToLegacy(ServerWorld world, BlockPos head, HouseRegions.Region region) {
        lastPlacedBedHead = null;
        BlockState headState = world.getBlockState(head);
        if (!(headState.getBlock() instanceof BedBlock)) {
            return false;
        }
        Direction facing = headState.get(BedBlock.FACING);
        BlockPos foot = head.offset(facing.getOpposite());
        BlockState footState = world.getBlockState(foot);
        if (!(footState.getBlock() instanceof BedBlock)) {
            return false;
        }

        for (Direction side : new Direction[]{facing.rotateYClockwise(), facing.rotateYCounterclockwise()}) {
            BlockPos newHead = head.offset(side);
            BlockPos newFoot = foot.offset(side);
            // 只在房主自己的房屋区域内加床；放到区域外会导致“永远住不在一起”，每次巡查都再放一张
            if (region != null && (!region.contains(newHead) || !region.contains(newFoot))) {
                continue;
            }
            if (!canPutBed(world, newHead) || !canPutBed(world, newFoot)) {
                continue;
            }
            world.setBlockState(newFoot, Blocks.RED_BED.getDefaultState()
                    .with(BedBlock.FACING, facing).with(BedBlock.PART, BedPart.FOOT), Block.NOTIFY_ALL);
            world.setBlockState(newHead, Blocks.RED_BED.getDefaultState()
                    .with(BedBlock.FACING, facing).with(BedBlock.PART, BedPart.HEAD), Block.NOTIFY_ALL);
            lastPlacedBedHead = newHead;
            return true;
        }
        return false;
    }

    private boolean canPutBed(ServerWorld world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (!state.isAir() && !(state.getBlock() instanceof PlantBlock)) {
            return false;
        }
        BlockPos below = pos.down();
        return world.getBlockState(below).isSolidBlock(world, below);
    }

    /** 把村民的 HOME 记忆改到新床上（认领 POI，下次回家就去那张床）。 */
    private void moveVillagerToBed(ServerWorld world, VillagerEntityMCA villager, BlockPos bed) {
        world.getPointOfInterestStorage()
                .getPosition(type -> type.matchesKey(PointOfInterestTypes.HOME), (a, b) -> true, bed, 1);
        villager.releaseTicketFor(MemoryModuleType.HOME);
        villager.getBrain().forget(MemoryModuleType.HOME);
        villager.getBrain().remember(MemoryModuleType.HOME, GlobalPos.create(world.getRegistryKey(), bed));
        villager.getResidency().seekHome();
    }

    // ———————————————— chs.50 牧羊人 / 屠夫 ————————————————

    /** 牧场最多养多少只动物（超过就不喂了）。 */
    private static final int PASTURE_ANIMAL_CAP = 12;
    /** 屠夫至少留多少只动物在牧场里（留种）。 */
    private static final int BUTCHER_KEEP_MIN = 2;
    /** 能拿来喂动物的“农作物”（农库箱子里的）。 */
    private static final Set<Item> ANIMAL_FEED = Set.of(
            Items.WHEAT, Items.CARROT, Items.POTATO, Items.BEETROOT, Items.WHEAT_SEEDS);

    private void pastureWork(ServerWorld world) {
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive()) {
                continue;
            }
            if (villager.getProfession() == VillagerProfession.SHEPHERD) {
                shepherdWork(world, villager);
            } else if (villager.getProfession() == VillagerProfession.BUTCHER) {
                butcherWork(world, villager);
            }
        }
    }

    private Building pastureOf(VillagerEntityMCA villager) {
        Village village = villager.getResidency().getHomeVillage().orElse(null);
        if (village == null) {
            return null;
        }
        return village.getBuildingsOfType("pasture").findFirst().orElse(null);
    }

    private static net.minecraft.util.math.Box buildingBox(Building building) {
        BlockPos a = building.getPos0();
        BlockPos b = building.getPos1();
        return new net.minecraft.util.math.Box(a.getX(), a.getY(), a.getZ(),
                b.getX() + 1, b.getY() + 1, b.getZ() + 1);
    }

    /** 牧羊人：从农库箱子取农作物，喂牧场里的成年动物（催情繁殖），牧场动物满了就不喂。 */
    private void shepherdWork(ServerWorld world, VillagerEntityMCA villager) {
        Building pasture = pastureOf(villager);
        if (pasture == null) {
            return;
        }
        List<net.minecraft.entity.passive.AnimalEntity> animals = world.getEntitiesByClass(
                net.minecraft.entity.passive.AnimalEntity.class, buildingBox(pasture),
                animal -> animal.isAlive() && !animal.isBaby());
        if (animals.size() >= PASTURE_ANIMAL_CAP) {
            return;
        }
        for (net.minecraft.entity.passive.AnimalEntity animal : animals) {
            if (animal.isInLove() || animal.getHealth() < animal.getMaxHealth()) {
                continue;
            }
            // chs.60/61：先从农库拿一份饲料抓在手上，走到动物旁，到位才喂（饲料消耗掉）
            ItemStack inHand = villager.getStackInHand(Hand.MAIN_HAND);
            ItemStack feed;
            if (!inHand.isEmpty() && ANIMAL_FEED.contains(inHand.getItem())) {
                // 上一轮没走到：手里这份继续用，不再去仓库拿第二份
                feed = inHand;
            } else {
                if (!inHand.isEmpty()) {
                    // 手里可能是工具：先放回地上（不做背包插入，避免被饲料覆盖后凭空消失）
                    Block.dropStack(world, villager.getBlockPos(), inHand);
                    villager.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
                }
                feed = takeFeedItem(world, villager);
                if (feed.isEmpty()) {
                    return;
                }
                villager.setStackInHand(Hand.MAIN_HAND, feed);
            }
            if (!walkTo(villager, animal.getBlockPos(), 3.0)) {
                // 没走到：饲料留在手上，下一轮接着用（不要吞掉）
                return;
            }
            villager.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            animal.setLoveTicks(600);
            workSwing(world, villager);
            workXp(villager, 1);
            return;
        }
    }

    /** 从农库箱子拿一份饲料（整份抓在手里，喂食时消耗）。 */
    private ItemStack takeFeedItem(ServerWorld world, VillagerEntityMCA villager) {
        BlockPos chest = storageChest(world, villager);
        if (chest == null || !(world.getBlockEntity(chest) instanceof Inventory inventory)) {
            return ItemStack.EMPTY;
        }
        // chs.101：掀盖
        VillageContainer.open(world, villager, chest);
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isEmpty() && ANIMAL_FEED.contains(stack.getItem())) {
                ItemStack one = stack.copy();
                one.setCount(1);
                stack.decrement(1);
                inventory.markDirty();
                return one;
            }
        }
        return ItemStack.EMPTY;
    }

    /** 屠夫：牧场里成年动物超过留种数量时，宰杀离自己最近的一只（原版掉落，随后把掉落捡进肉铺箱子）。 */
    private void butcherWork(ServerWorld world, VillagerEntityMCA villager) {
        Building pasture = pastureOf(villager);
        if (pasture == null) {
            return;
        }
        List<net.minecraft.entity.passive.AnimalEntity> animals = world.getEntitiesByClass(
                net.minecraft.entity.passive.AnimalEntity.class, buildingBox(pasture),
                animal -> animal.isAlive() && !animal.isBaby());
        if (animals.size() <= BUTCHER_KEEP_MIN) {
            return;
        }
        animals.sort(Comparator.comparingDouble(animal -> animal.squaredDistanceTo(villager)));
        net.minecraft.entity.passive.AnimalEntity target = animals.get(0);
        Village village = villager.getResidency().getHomeVillage().orElse(null);
        BlockPos chest = village == null ? null : buildingChest(world, village, "butcher");
        // chs.60/61：从肉铺箱子里拿上刀，走过去，到位才宰杀；用完掉耐久
        if (!equipTool(world, villager, chest, Items.IRON_SWORD)) {
            return;
        }
        if (!walkTo(villager, target.getBlockPos(), 2.5)) {
            return;
        }
        BlockPos where = target.getBlockPos();
        target.damage(world.getDamageSources().genericKill(), Float.MAX_VALUE);
        workSwing(world, villager);
        wearTool(villager);
        workXp(villager, 3);

        // chs.53：“去售卖”——把掉落物收进肉铺（butcher）建筑的箱子；没有肉铺就留在原地
        if (chest == null || !(world.getBlockEntity(chest) instanceof Inventory inventory)) {
            return;
        }
        // chs.101：往肉铺箱子里放东西前掀盖
        VillageContainer.open(world, villager, chest);
        List<net.minecraft.entity.ItemEntity> items = world.getEntitiesByClass(
                net.minecraft.entity.ItemEntity.class,
                // chs.81：半径 6→3。原来 6 格内**所有**掉落物（含玩家扔的/死亡掉落）都被当成屠宰产物收走。
                net.minecraft.util.math.Box.of(net.minecraft.util.math.Vec3d.ofCenter(where), 3, 3, 3),
                item -> item.isAlive());
        for (net.minecraft.entity.ItemEntity item : items) {
            ItemStack stack = item.getStack();
            insert(inventory, stack);
            if (stack.isEmpty()) {
                item.discard();
            } else {
                item.setStack(stack);
            }
        }
    }

    /**
     * 牧师祈福（chs.53）：教堂里的牧师每 10 秒给附近（半径 8）心情低的村民 +1 心情。
     */
    private void clericWork(ServerWorld world) {
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA cleric) || cleric.isBaby() || !cleric.isAlive()) {
                continue;
            }
            if (cleric.getProfession() != VillagerProfession.CLERIC) {
                continue;
            }
            List<VillagerEntityMCA> nearby = world.getEntitiesByClass(
                    VillagerEntityMCA.class,
                    net.minecraft.util.math.Box.of(net.minecraft.util.math.Vec3d.ofCenter(cleric.getBlockPos()), 16, 8, 16),
                    other -> other.isAlive() && other != cleric);
            for (VillagerEntityMCA other : nearby) {
                if (other.getVillagerBrain().getMoodValue() < 5) {
                    other.getVillagerBrain().modifyMoodValue(1);
                }
            }
        }
    }

    // ———————————————— chs.60 村民拿着工具走过去干活 ————————————————

    /** 让村民走向目标：到位返回 true，否则一边走一边挥一下手。 */
    private static boolean walkTo(VillagerEntityMCA villager, BlockPos target, double closeDist) {
        if (villager.getBlockPos().getSquaredDistance(target) <= closeDist * closeDist) {
            return true;
        }
        villager.moveTowards(target, 0.5F, 1);
        return false;
    }

    /** 干活时把工具拿到手上（村民自己“用工具”，不是凭空生效）。 */
    private static void holdTool(VillagerEntityMCA villager, Item item) {
        ItemStack hand = villager.getMainHandStack();
        if (hand.isEmpty() || hand.getItem() != item) {
            villager.setStackInHand(Hand.MAIN_HAND, new ItemStack(item));
        }
    }

    /**
     * chs.61：真正的工具——从仓库箱子里取一把可用工具拿在手上；
     * 没有工具就干不了活（返回 false）。工具用一次掉 1 点耐久，坏了就扔、下次再取。
     */
    private boolean equipTool(ServerWorld world, VillagerEntityMCA villager, BlockPos chest, Item tool) {
        ItemStack hand = villager.getMainHandStack();
        if (!hand.isEmpty() && hand.getItem() == tool
                && (hand.getMaxDamage() <= 0 || hand.getDamage() < hand.getMaxDamage())) {
            return true;
        }
        ItemStack fresh = takeOne(world, villager, chest, tool);
        if (fresh.isEmpty()) {
            // 仓库里没有工具：手里这把还能用就先用着（比如优先保证开工）
            if (!hand.isEmpty() && hand.getItem() == tool) {
                return hand.getMaxDamage() <= 0 || hand.getDamage() < hand.getMaxDamage();
            }
            return false;
        }
        // chs.113 修复：原来直接 setStackInHand 顶掉手里的东西（不回收、不掉落）—— 每换一次工具销毁一件物品。
        // 统一走 VillageBreak.swapIntoHand：旧物先回背包，塞不下就掉在脚边。
        VillageBreak.swapIntoHand(world, villager, fresh);
        return true;
    }

    /** 工具耐久 -1；耗尽就把手里的清掉。 */
    private static void wearTool(VillagerEntityMCA villager) {
        ItemStack hand = villager.getMainHandStack();
        if (hand.isEmpty() || hand.getMaxDamage() <= 0) {
            return;
        }
        hand.setDamage(hand.getDamage() + 1);
        if (hand.getDamage() >= hand.getMaxDamage()) {
            villager.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
        }
    }

    /** 从箱子取 1 个指定物品。 */
    private static ItemStack takeOne(ServerWorld world, VillagerEntityMCA worker, BlockPos chest, Item item) {
        if (chest == null || !(world.getBlockEntity(chest) instanceof Inventory inventory)) {
            return ItemStack.EMPTY;
        }
        // chs.101：掀盖
        VillageContainer.open(world, worker, chest);
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isEmpty() && stack.getItem() == item) {
                ItemStack one = stack.copy();
                one.setCount(1);
                stack.decrement(1);
                inventory.markDirty();
                return one;
            }
        }
        return ItemStack.EMPTY;
    }

    /** 干活动作：挥手 + 一点成功粒子。 */
    private static void workSwing(ServerWorld world, VillagerEntityMCA villager) {
        villager.swingHand(Hand.MAIN_HAND);
        world.spawnParticles(ParticleTypes.HAPPY_VILLAGER,
                villager.getX(), villager.getY() + 1.2, villager.getZ(), 3, 0.3, 0.2, 0.3, 0.0);
    }

    // ———————————————— chs.60 村民拿着工具走过去干活 ————————————————
    private boolean takeFeed(ServerWorld world, VillagerEntityMCA villager) {
        BlockPos chest = storageChest(world, villager);
        if (chest == null || !(world.getBlockEntity(chest) instanceof Inventory inventory)) {
            return false;
        }
        // chs.101：掀盖
        VillageContainer.open(world, villager, chest);
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isEmpty() && ANIMAL_FEED.contains(stack.getItem())) {
                stack.decrement(1);
                inventory.markDirty();
                return true;
            }
        }
        return false;
    }

    // ———————————————— chs.49 农民行为 ————————————————

    /** 种子 → 作物方块（播种用）。 */
    private static final Map<Item, Block> SEED_CROPS = new HashMap<>();
    static {
        SEED_CROPS.put(Items.WHEAT_SEEDS, Blocks.WHEAT);
        SEED_CROPS.put(Items.CARROT, Blocks.CARROTS);
        SEED_CROPS.put(Items.POTATO, Blocks.POTATOES);
        SEED_CROPS.put(Items.BEETROOT_SEEDS, Blocks.BEETROOTS);
    }

    /** 每个农民每个游戏日的收获计数（内存）：uuid → [day, count]。 */
    private final Map<UUID, long[]> farmerHarvest = new HashMap<>();

    /** 上一次「找不到容器」告警的时间，避免刷屏。 */
    private long lastNoChestLog = -6000;

    /**
     * 农民干活（每 10 秒，每个村民一次只做一件事）：
     * ① 收割附近成熟作物 → 归仓到农库箱子（受每日上限约束）
     * ② 从农库箱子取种子 → 给附近空耕地播种
     * ③ 把水边（一格水半径 4 以内）的泥土/草方块耕成湿耕地
     */
    private void farmerWork(ServerWorld world) {
        // chs.81：原来用的是 world.getTimeOfDay()，它的值域只有 0..23999，/24000 恒为 0，
        // 于是"每日上限"的计数器永不重置 —— 农民攒满上限后终身只种不收。必须用 getTime()。
        long day = world.getTime() / 24000L;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive()) {
                continue;
            }
            if (villager.getProfession() != VillagerProfession.FARMER) {
                continue;
            }
            BlockPos chest = storageChest(world, villager);
            if (harvest(world, villager, chest, day)) {
                continue;
            }
            if (plant(world, villager, chest)) {
                continue;
            }
            till(world, villager, chest);
        }
    }

    /**
     * 农库里的容器（箱子/木桶…），取离村民最近的一个。
     * 遍历村里**所有**农库建筑（不只第一个），先查方块表再扫整个建筑范围，
     * 避免某栋建筑边界不准时永远找不到箱子、作物全掉在地上。
     */
    private BlockPos storageChest(ServerWorld world, VillagerEntityMCA villager) {
        Village village = villager.getResidency().getHomeVillage().orElse(null);
        if (village == null) {
            return null;
        }
        BlockPos farm = nearestChestInType(world, village, "farm_storage", villager.getBlockPos());
        if (farm != null) {
            return farm;
        }
        BlockPos tax = nearestChestInType(world, village, "storage", villager.getBlockPos());
        if (tax != null) {
            return tax;
        }
        // 兜底：建筑登记有问题时，退而找村民附近、村界内的任何容器
        return nearestContainerNearby(world, village, villager.getBlockPos());
    }

    /** 附近已加载区块内的容器（只算村界内），作为最后兜底。 */
    private BlockPos nearestContainerNearby(ServerWorld world, Village village, BlockPos origin) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        int cx = origin.getX() >> 4;
        int cz = origin.getZ() >> 4;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                net.minecraft.world.chunk.WorldChunk chunk = world.getChunkManager()
                        .getWorldChunk(cx + dx, cz + dz, false);
                if (chunk == null) {
                    continue;
                }
                for (net.minecraft.block.entity.BlockEntity be : chunk.getBlockEntities().values()) {
                    if (!(be instanceof Inventory) || !village.isWithinBorder(be.getPos(), 0)) {
                        continue;
                    }
                    double d = be.getPos().getSquaredDistance(origin);
                    if (d < bestDist) {
                        bestDist = d;
                        best = be.getPos();
                    }
                }
            }
        }
        return best;
    }

    private BlockPos nearestChestInType(ServerWorld world, Village village, String type, BlockPos origin) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : containersOfType(world, village, type)) {
            double d = pos.getSquaredDistance(origin);
            if (d < bestDist) {
                bestDist = d;
                best = pos;
            }
        }
        return best;
    }

    /** chs.81：容器扫描缓存（每轮巡查清一次）：key = 村 id + ":" + 建筑类型。 */
    private final Map<String, List<BlockPos>> chestScanCache = new HashMap<>();

    private List<BlockPos> containersOfType(ServerWorld world, Village village, String type) {
        return chestScanCache.computeIfAbsent(village.getId() + ":" + type,
                key -> scanContainers(world, village, type));
    }

    /**
     * 扫出某类建筑里全部容器位置（只扫一次，结果进缓存）。
     * 先查建筑方块表；某栋建筑从方块表查不到再扫它的完整范围（箱子是后来放的/没登记的兜底）。
     */
    private List<BlockPos> scanContainers(ServerWorld world, Village village, String type) {
        List<BlockPos> found = new ArrayList<>();
        for (Building building : village.getBuildings().values()) {
            if (!type.equals(building.getType())) {
                continue;
            }
            boolean fromBlockList = false;
            for (BlockPos pos : building.getBlockPosStream().toList()) {
                if (world.getBlockEntity(pos) instanceof Inventory) {
                    found.add(pos);
                    fromBlockList = true;
                }
            }
            // chs.81：原来这里是 `if (best != null) continue;` —— 一旦前面任何一栋建筑找到过容器，
            // 后面所有建筑就永远跳过范围兜底扫描（第二栋农库后来放的箱子永远找不到）。
            if (fromBlockList) {
                continue;
            }
            BlockPos p0 = building.getRawPos0();
            BlockPos p1 = building.getRawPos1();
            for (int x = p0.getX(); x <= p1.getX(); x++) {
                for (int y = p0.getY(); y <= p1.getY(); y++) {
                    for (int z = p0.getZ(); z <= p1.getZ(); z++) {
                        if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
                            continue;
                        }
                        BlockPos pos = new BlockPos(x, y, z);
                        if (world.getBlockEntity(pos) instanceof Inventory) {
                            found.add(pos);
                        }
                    }
                }
            }
        }
        return found;
    }

    /** 某类建筑里第一个能当容器用的方块（其他系统复用）。 */
    private BlockPos buildingChest(ServerWorld world, Village village, String type) {
        // chs.81：原来基准是 BlockPos.ORIGIN，于是"农库/税库的箱子"取的是**离世界原点最近**的那个，
        // 与村庄位置无关。改成以村庄中心为基准。
        return nearestChestInType(world, village, type, new BlockPos(village.getCenter()));
    }

    private boolean harvest(ServerWorld world, VillagerEntityMCA villager, BlockPos chest, long day) {
        int cap = net.mca.Config.getInstance().farmerDailyHarvestCap;
        long[] entry = farmerHarvest.computeIfAbsent(villager.getUuid(), k -> new long[]{day, 0});
        if (entry[0] != day) {
            entry[0] = day;
            entry[1] = 0;
        }
        if (cap > 0 && entry[1] >= cap) {
            return false;
        }

        // chs.63：先成片判断——附近所有成熟作物；优先摘最近的那片
        List<BlockPos> mature = new ArrayList<>();
        BlockPos base = villager.getBlockPos();
        for (int dx = -8; dx <= 8; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -8; dz <= 8; dz++) {
                    BlockPos pos = base.add(dx, dy, dz);
                    if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) continue;
                    BlockState state = world.getBlockState(pos);
                    if (state.getBlock() instanceof CropBlock crop && crop.isMature(state)) {
                        mature.add(pos);
                    }
                }
            }
        }
        if (mature.isEmpty()) {
            return false;
        }
        mature.sort(Comparator.comparingDouble(pos -> pos.getSquaredDistance(base)));
        // 徒手也能收割；寻路中的成熟作物留待到位后处理。
        if (!walkTo(villager, mature.get(0), 2.5)) {
            return true;
        }

        // 箱子位置和作物无关：整轮只查一次（旧写法每收一株都全建筑扫描一遍）
        Village village = villager.getResidency().getHomeVillage().orElse(null);
        BlockPos taxChest = village == null ? null : buildingChest(world, village, "storage");

        int harvested = 0;
        for (BlockPos pos : mature) {
            if (cap > 0 && entry[1] >= cap) {
                break;
            }
            if (pos.getSquaredDistance(villager.getBlockPos()) > 16) {
                continue;
            }
            BlockState state = world.getBlockState(pos);
            if (!(state.getBlock() instanceof CropBlock crop) || !crop.isMature(state)) {
                continue;
            }
            List<ItemStack> drops = crop.getDroppedStacks(state, new LootContextParameterSet.Builder(world)
                    .add(LootContextParameters.ORIGIN, net.minecraft.util.math.Vec3d.ofCenter(pos))
                    .add(LootContextParameters.TOOL, ItemStack.EMPTY)
                    .add(LootContextParameters.THIS_ENTITY, villager));
            // chs.100：走原版破坏接口（破坏音效/通知/方块实体清理都由原版做）；
            // 收成按 chs.51 的 50/50 分账进箱子，所以这里不额外掉落物品。
            if (!world.breakBlock(pos, false, villager)) {
                continue;
            }
            // chs.51：一半收成归税库（奇数少交 1），其余归农库
            store(world, chest, taxChest, villager, drops);
            entry[1]++;
            harvested++;
        }
        if (harvested > 0) {
            workSwing(world, villager);
            workXp(villager, 2);
        }
        return true;
    }

    private boolean hasPlantingSeed(ServerWorld world, BlockPos chest, VillagerEntityMCA villager) {
        if (chest != null && world.getBlockEntity(chest) instanceof Inventory inventory
                && inventoryContainsSeed(inventory)) return true;
        // 村民手上/身上已经拿着种子时也要能种下去，不能只认农库箱子
        return heldSeed(villager) != null;
    }

    /** 村民主手或副手里的种子（返回 null 表示没有）。 */
    private static ItemStack heldSeed(VillagerEntityMCA villager) {
        for (Hand hand : new Hand[]{Hand.MAIN_HAND, Hand.OFF_HAND}) {
            ItemStack stack = villager.getStackInHand(hand);
            if (!stack.isEmpty() && SEED_CROPS.containsKey(stack.getItem())) return stack;
        }
        return null;
    }

    private static boolean inventoryContainsSeed(Inventory inventory) {
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isEmpty() && SEED_CROPS.containsKey(stack.getItem())) return true;
        }
        return false;
    }

    private boolean plant(ServerWorld world, VillagerEntityMCA villager, BlockPos chest) {
        // chs.63：先成片判断——附近所有可种的空耕地；走过去后成片种
        List<BlockPos> spots = new ArrayList<>();
        BlockPos base = villager.getBlockPos();
        for (int dx = -8; dx <= 8; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -8; dz <= 8; dz++) {
                    BlockPos pos = base.add(dx, dy, dz);
                    if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) continue;
                    if (world.getBlockState(pos).isAir()
                            && world.getBlockState(pos.down()).getBlock() instanceof FarmlandBlock) {
                        spots.add(pos);
                    }
                }
            }
        }
        if (spots.isEmpty()) {
            return false;
        }
        spots.sort(Comparator.comparingDouble(pos -> pos.getSquaredDistance(base)));
        // 只有农库或村民身上有真实种子时才占用本轮工作；寻路时不伪造手持物。
        if (!hasPlantingSeed(world, chest, villager)) return false;
        if (!walkTo(villager, spots.get(0), 2.5)) return true;

        // chs.101：这轮播种要从农库拿种子，先把箱子掀开（够不到就不开）
        VillageContainer.open(world, villager, chest);
        int planted = 0;
        for (BlockPos spot : spots) {
            if (spot.getSquaredDistance(villager.getBlockPos()) > 16) {
                continue;
            }
            if (!world.getBlockState(spot).isAir()) {
                continue;
            }
            Block crop = null;
            if (chest != null && world.getBlockEntity(chest) instanceof Inventory inventory) {
                for (int i = 0; i < inventory.size(); i++) {
                    ItemStack stack = inventory.getStack(i);
                    if (!stack.isEmpty() && SEED_CROPS.containsKey(stack.getItem())) {
                        crop = SEED_CROPS.get(stack.getItem());
                        stack.decrement(1);
                        inventory.markDirty();
                        break;
                    }
                }
            }
            if (crop == null) {
                // 农库没种子了就用手上的，手上也没有才停
                ItemStack held = heldSeed(villager);
                if (held == null) break;
                crop = SEED_CROPS.get(held.getItem());
                held.decrement(1);
            }
            if (crop == null) {
                break;
            }
            world.setBlockState(spot, crop.getDefaultState(), Block.NOTIFY_ALL);
            planted++;
        }
        if (planted > 0) {
            workSwing(world, villager);
            workXp(villager, 1);
        }
        return true;
    }

    private void till(ServerWorld world, VillagerEntityMCA villager, BlockPos chest) {
        BlockPos base = villager.getBlockPos();
        // chs.81：先把这一片"可用水源"收集一次。
        // 原实现对每个候选土块都调用 isolatedWaterNear（41 格），845 格 × 41 ≈ 3.5 万次
        // getBlockState + getFluidState + 群系查询，每个农民每 10 秒一遍。现在只扫一次水体网格。
        List<BlockPos> waters = new ArrayList<>();
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -10; dx <= 10; dx++) {
                for (int dz = -10; dz <= 10; dz++) {
                    BlockPos water = base.add(dx, dy, dz);
                    if (!world.getChunkManager().isChunkLoaded(water.getX() >> 4, water.getZ() >> 4)) {
                        continue;
                    }
                    if (world.getBlockState(water).isOf(Blocks.WATER)
                            && world.getFluidState(water).isStill()
                            && hasIsolatedFarmWater(world, water)) {
                        waters.add(water);
                    }
                }
            }
        }
        if (waters.isEmpty()) {
            return;
        }
        for (int dx = -6; dx <= 6; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -6; dz <= 6; dz++) {
                    BlockPos pos = base.add(dx, dy, dz);
                    BlockState state = world.getBlockState(pos);
                    if (!state.isOf(Blocks.DIRT) && !state.isOf(Blocks.GRASS_BLOCK)) {
                        continue;
                    }
                    if (!world.getBlockState(pos.up()).isAir() || !waterInReach(waters, pos)) {
                        continue;
                    }
                    // 无需铁锄；只在走到目标后把土/草方块变成湿耕地。
                    if (!walkTo(villager, pos, 2.5)) return;
                    world.setBlockState(pos, Blocks.FARMLAND.getDefaultState()
                            .with(FarmlandBlock.MOISTURE, 7), Block.NOTIFY_ALL);
                    workSwing(world, villager);
                    return;
                }
            }
        }
    }

    /** 同层、水平曼哈顿距离 ≤4 内有没有可用水源（与原来 isolatedWaterNear 的判据一致）。 */
    private boolean waterInReach(List<BlockPos> waters, BlockPos pos) {
        for (BlockPos water : waters) {
            if (water.getY() == pos.getY()
                    && Math.abs(water.getX() - pos.getX()) + Math.abs(water.getZ() - pos.getZ()) <= 4) {
                return true;
            }
        }
        return false;
    }

    /** 收成归仓（chs.51）：50% 进税库（奇数少交 1），其余进农库；放不下掉在村民脚下。 */
    private void store(ServerWorld world, BlockPos chest, BlockPos taxChest, VillagerEntityMCA villager, List<ItemStack> drops) {
        if (chest == null && drops.stream().anyMatch(s -> !s.isEmpty())
                && world.getTime() - lastNoChestLog > 6000) {
            lastNoChestLog = world.getTime();
            net.mca.MCA.LOGGER.warn("[MCA] farmer {} harvested but found no farm_storage/storage container near {}",
                    villager.getName().getString(), villager.getBlockPos());
        }
        // chs.101：税库、农库都掀开（村民站在箱子旁边才开得动）
        VillageContainer.open(world, villager, taxChest);
        VillageContainer.open(world, villager, chest);
        for (ItemStack stack : drops) {
            if (stack.isEmpty()) {
                continue;
            }
            if (taxChest != null) {
                int tax = stack.getCount() / 2; // 奇数向下取整 = 少交一个
                if (tax > 0) {
                    ItemStack taxStack = stack.copy();
                    taxStack.setCount(tax);
                    if (world.getBlockEntity(taxChest) instanceof Inventory inventory) {
                        insert(inventory, taxStack);
                    }
                    if (!taxStack.isEmpty()) {
                        Block.dropStack(world, villager.getBlockPos(), taxStack);
                    }
                    stack.decrement(tax);
                }
            }
            if (!stack.isEmpty()) {
                if (chest != null && world.getBlockEntity(chest) instanceof Inventory inventory) {
                    insert(inventory, stack);
                }
                if (!stack.isEmpty()) {
                    Block.dropStack(world, villager.getBlockPos(), stack);
                }
            }
        }
    }

    private static void insert(Inventory inventory, ItemStack stack) {
        for (int i = 0; i < inventory.size() && !stack.isEmpty(); i++) {
            ItemStack slot = inventory.getStack(i);
            if (!slot.isEmpty() && ItemStack.canCombine(slot, stack)) {
                int move = Math.min(stack.getCount(), slot.getMaxCount() - slot.getCount());
                if (move > 0) {
                    slot.increment(move);
                    stack.decrement(move);
                    inventory.markDirty();
                }
            }
        }
        for (int i = 0; i < inventory.size() && !stack.isEmpty(); i++) {
            if (inventory.getStack(i).isEmpty()) {
                inventory.setStack(i, stack.copy());
                stack.setCount(0);
                inventory.markDirty();
            }
        }
    }

    /**
     * 家属名单每轮重算：床就在这栋房里的村民才算家属（必须同住）。
     * 家属能进出，但没有房权。旧存档 legacy 区域若还没有房主，按现住床的村民补一个房主。
     */
    private void refreshHouseFamilies(ServerWorld world) {
        HouseRegions regions = HouseRegions.get(world);
        for (HouseRegions.Region region : regions.regions()) {
            region.clearFamily();
        }
        boolean dirty = false;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            BlockPos home = villager.getResidency().getHome()
                    .filter(p -> p.getDimension() == world.getRegistryKey())
                    .map(GlobalPos::getPos).orElse(null);
            if (home == null) {
                continue;
            }
            HouseRegions.Region region = regions.regionAt(home);
            if (region == null) {
                continue;
            }
            region.addFamily(villager.getUuid());
            dirty = true;
            // 旧档区域没有房主：按真正睡在这里的村民补一个房主（补上后升级成新规则）
            if (region.isLegacy() && region.getOwner() == null) {
                region.setOwner(villager.getUuid());
                region.clearLegacy();
            }
        }
        // chs.106：房子容量 = 床数（婴儿/幼儿跟父母睡不占名额）。
        // 超编的**成年人**要搬出去 —— 不赶未成年人，否则小孩会无处可去。
        for (HouseRegions.Region region : regions.regions()) {
            int capacity = HouseRegions.bedCount(world, region);
            int living = HouseRegions.residentCount(world, region);
            if (living <= capacity) {
                continue;
            }
            java.util.List<VillagerEntityMCA> adults = HouseRegions.occupants(world, region).stream()
                    .filter(VillageUpkeep::isAdultVillager)
                    .filter(v -> !v.getUuid().equals(region.getOwner()))
                    .sorted(Comparator.comparingDouble((VillagerEntityMCA occupant) -> occupant.squaredDistanceTo(
                            region.getCenter().getX(), region.getCenter().getY(), region.getCenter().getZ())))
                    .toList();
            int over = living - capacity;
            for (int i = 0; i < Math.min(over, adults.size()); i++) {
                VillagerEntityMCA leaving = adults.get(i);
                evictHome(world, leaving);
                dirty = true;
                net.mca.MCA.LOGGER.info("[MCA/House] {} 的房子只有 {} 张床（住了 {} 人），{} 搬出去找新房",
                        region.getOwner() == null ? "无主" : "该", capacity, living, leaving.getName().getString());
            }
        }
        if (dirty) {
            regions.markDirty();
        }
    }

    /** chs.106：这栋房子（按床的位置定位区域）还有没有空床。没有区域的房子不限制。 */
    private boolean houseHasRoom(ServerWorld world, BlockPos bedPos) {
        HouseRegions.Region region = HouseRegions.get(world).regionAt(bedPos);
        if (region == null) {
            return true;
        }
        return HouseRegions.bedCount(world, region) > HouseRegions.residentCount(world, region);
    }
    /** 让村民搬走：清 HOME 记忆 + 归还 POI 票（下一轮会被派空房或自己盖房）。 */
    private void evictHome(ServerWorld world, VillagerEntityMCA villager) {
        villager.getBrain().getOptionalMemory(MemoryModuleType.HOME).ifPresent(old -> {
            villager.releaseTicketFor(MemoryModuleType.HOME);
            villager.getBrain().forget(MemoryModuleType.HOME);
        });
    }

    /**
     * 空房统一规则：房主 UUID 已经不在村民列表里（死亡、搬走、旧存档残留）→ 这栋房按空房处理。
     * 每 10 秒扫一次，地图/房屋设置打开前后都不会再显示“幽灵房主”。
     */
    private void clearVacantHouseOwners(ServerWorld world) {
        HouseRegions regions = HouseRegions.get(world);
        boolean changed = false;
        for (HouseRegions.Region region : regions.regions()) {
            java.util.UUID owner = region.getOwner();
            if (owner == null) continue;
            Village village = VillageManager.get(world)
                    .findNearestVillage(region.getCenter(), Village.BORDER_MARGIN).orElse(null);
            boolean stillResident = village != null && village.hasResident(owner);
            boolean stillEntity = world.getEntity(owner) instanceof VillagerEntityMCA;
            // chs.116：玩家房主不是村民实体、也不在 residentNames 里，别把玩家自己的房子判成空房
            boolean ownerIsPlayer = world.getPlayerByUuid(owner) != null
                    || FamilyTree.get(world).getOrEmpty(owner).map(FamilyTreeNode::isPlayer).orElse(false);
            // chs.115 修复（用户反馈）：房主已经死了也要清 —— 原来只看"还在不在居民名单/实体在不在"，
            // 死人可能还留在 residentNames 里，于是房子被永久占着，活人永远分不到。
            boolean deceased = FamilyTree.get(world).getOrEmpty(owner)
                    .map(FamilyTreeNode::isDeceased).orElse(false);
            if (deceased || (!ownerIsPlayer && !stillResident && !stillEntity)) {
                region.setOwner(null);
                changed = true;
            }
        }
        if (changed) regions.markDirty();
    }

    /**
     * 住房自动补位：
     * ⓪ 先统一判空（房主不在村民名单/实体不存在 → 清空）；
     * ① 空房 = 区域没有房主；
     * ② 只从**本村、成年、还活着、没有家**且**有住房资格**的村民里选，最近的优先；
     * ③ 必须先真正搬进这栋房（认到床），成功后才把被补位人设为房主。
     */
    private void autoAssignHouses(ServerWorld world) {
        HouseRegions regions = HouseRegions.get(world);
        clearVacantHouseOwners(world); // 先判空：幽灵房主不算房主
        for (Village village : VillageManager.get(world)) {
            java.util.Set<UUID> assigned = new java.util.HashSet<>();
            // chs.115：house 和 big_house 都算住房（原来只遍历 "house"，大房子的床永远空着）
            for (Building building : village.getBuildings().values().stream()
                    .filter(b -> isHouseType(b.getType())).toList()) {
                if (!building.isComplete()) {
                    continue;
                }
                HouseRegions.Region region = regionForBuilding(regions, building);
                if (region == null || region.getOwner() != null) {
                    continue; // 不是空房
                }
                VillagerEntityMCA candidate = pickHousingCandidate(world, village, region, assigned);
                if (candidate == null) {
                    continue;
                }
                // 先搬进去（认床），成功后才设房主
                if (!HouseRegions.moveVillagerIn(world, region, candidate)) {
                    continue;
                }
                region.setOwner(candidate.getUuid());
                region.addMember(candidate.getUuid());
                assigned.add(candidate.getUuid());
                regions.markDirty();
            }
        }
        regions.markDirty();
    }

    /** chs.126：在工地占地范围内找一个"两格空气 + 脚下实心"的落脚点（把人送进半成品房子内部）。 */
    private static BlockPos findInteriorSpot(ServerWorld world, Build build) {
        if (build.maxX <= build.minX || build.maxZ <= build.minZ) {
            return null;
        }
        for (int y = build.maxY; y >= build.minY - 1; y--) {
            for (int x = build.minX; x <= build.maxX; x++) {
                for (int z = build.minZ; z <= build.maxZ; z++) {
                    if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    BlockPos feet = new BlockPos(x, y, z);
                    if (!world.getBlockState(feet).isAir() || !world.getBlockState(feet.up()).isAir()) {
                        continue;
                    }
                    BlockPos below = feet.down();
                    if (!world.getBlockState(below).isSolidBlock(world, below)) {
                        continue;
                    }
                    return feet;
                }
            }
        }
        return null;
    }

    /** chs.116：这个房主是不是玩家（玩家不是村民实体、也不在 residentNames 里）。 */
    private static boolean isPlayerOwner(ServerWorld world, java.util.UUID owner) {
        return owner != null && (world.getPlayerByUuid(owner) != null
                || FamilyTree.get(world).getOrEmpty(owner).map(FamilyTreeNode::isPlayer).orElse(false));
    }

    /** chs.115：能住人的建筑类型。原来只认 "house"，big_house 的床永远没人认领。 */
    private static boolean isHouseType(String type) {
        return "house".equals(type) || "big_house".equals(type);
    }

    /** 建筑对应的房屋区域：按 X/Z 范围重叠匹配（Y 不同也能对上），没有才新建。 */
    private HouseRegions.Region regionForBuilding(HouseRegions regions, Building building) {        BlockPos p0 = building.getRawPos0();
        BlockPos p1 = building.getRawPos1();
        HouseRegions.Region found = null;
        for (HouseRegions.Region region : regions.regions()) {
            if (region.getMin().getX() <= p1.getX() && p0.getX() <= region.getMax().getX()
                    && region.getMin().getZ() <= p1.getZ() && p0.getZ() <= region.getMax().getZ()) {
                if (found == null || region.getCenter().getSquaredDistance(building.getCenter())
                        < found.getCenter().getSquaredDistance(building.getCenter())) {
                    found = region;
                }
            }
        }
        return found != null ? found : regions.mark(p0, p1, null);
    }

    /** 补位候选：本村、成年、活着、没有家、不是别的房主、有住房资格；按距离取最近。 */
    private VillagerEntityMCA pickHousingCandidate(ServerWorld world, Village village,
                                                    HouseRegions.Region region, java.util.Set<UUID> assigned) {
        VillagerEntityMCA best = null;
        double bestDist = Double.MAX_VALUE;
        BlockPos center = region.getCenter();
        for (VillagerEntityMCA villager : village.getResidents(world)) {
            // chs.115：房主必须是成年（原来只排除 isBaby，TEEN 也能当房主）
            if (!villager.isAlive() || !isAdultVillager(villager) || !villager.requiresHome()) {
                continue;
            }
            // 0：房主必须是没有房子的成年村民
            if (!villager.getResidency().getHome().isEmpty()) {
                continue;
            }
            if (assigned.contains(villager.getUuid())) {
                continue;
            }
            if (!net.mca.network.c2s.HouseRegionRequest.canOwn(villager, region)) {
                continue;
            }
            double dist = villager.getBlockPos().getSquaredDistance(center);
            if (dist < bestDist) {
                bestDist = dist;
                best = villager;
            }
        }
        return best;
    }

    /**
     * 医生治病（chs.44），每 10 秒：村庄里只要有一个在岗的医生（DOCTOR、成年），
     * 这个村里正在感染的村民每 10 秒降 0.05 感染度（比自然增长快得多），到 0 就痊愈。
     * 医生本身不会被“失去无意义工作”任务清职（isProfessionImportant 已放行所有手动职业）。
     */
    private void doctorHealing(ServerWorld world) {
        Set<Integer> villagesWithDoctor = new HashSet<>();
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (entity instanceof VillagerEntityMCA villager
                    && villager.isAlive()
                    && !villager.isBaby()
                    && villager.getProfession() == net.mca.ProfessionsMCA.DOCTOR.get()) {
                villager.getResidency().getHomeVillage()
                        .map(Village::getId)
                        .ifPresent(villagesWithDoctor::add);
            }
        }
        if (villagesWithDoctor.isEmpty()) {
            return;
        }
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            if (villager.getInfectionProgress() <= 0.0f) {
                continue;
            }
            boolean healedByVillage = villager.getResidency().getHomeVillage()
                    .map(village -> villagesWithDoctor.contains(village.getId()))
                    .orElse(false);
            if (!healedByVillage) {
                continue;
            }
            float progress = Math.max(0.0f, villager.getInfectionProgress() - 0.05f);
            villager.setInfectionProgress(progress);
            if (progress <= 0.0f) {
                villager.setInfected(false);
            }
        }
    }

    /**
     * 年龄数据纠错（chs.43），每 10 秒：
     * 族谱里有孩子（= 已经是别人的父母/祖辈）的村民却还是未成年状态——旧档年龄数据矛盾
     * （典型表现：“爷爷”被当成青少年，求婚直接被 isBaby 拦掉）。这种一律校正为成年。
     * 真正的小孩（族谱里没有孩子）不动。
     */
    private void fixInconsistentAges(ServerWorld world) {
        FamilyTree tree = FamilyTree.get(world);
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            // chs.80：① 年龄段和真实成长值对不上（成年却记着 CHILD → 身体/衣服停在小孩）→ 按成长值校正
            net.mca.entity.ai.relationship.AgeState derived =
                    net.mca.entity.ai.relationship.AgeState.byCurrentAge(villager.getGrowthAmountForRepair());
            if (derived != net.mca.entity.ai.relationship.AgeState.UNASSIGNED
                    && derived != villager.getAgeState()) {
                villager.setAgeState(derived);
            }
            // ② 年龄段没错但衣服是小时候那批 → 换成当前年龄段的
            villager.refreshClothesForAge();

            // ③ 未成年却带着职业（婴儿被分配了工作）→ 清成"无业"，成年后由 assignJobs 重新分配
            if (!isAdultVillager(villager) && villager.getProfession() != VillagerProfession.NONE) {
                net.minecraft.village.VillagerProfession old = villager.getProfession();
                villager.setProfession(VillagerProfession.NONE);
                villager.getBrain().forget(net.minecraft.entity.ai.brain.MemoryModuleType.JOB_SITE);
                net.mca.MCA.LOGGER.info("[MCA/Age] {} 还是 {}，把他的职业 {} 清掉了",
                        villager.getName().getString(), villager.getAgeState(),
                        net.minecraft.registry.Registries.VILLAGER_PROFESSION.getId(old));
            }

            if (villager.getAgeState() == net.mca.entity.ai.relationship.AgeState.ADULT) {
                continue;
            }
            boolean hasChildren = tree.getOrEmpty(villager.getUuid())
                    .map(node -> !node.children().isEmpty())
                    .orElse(false);
            if (hasChildren) {
                villager.setBreedingAge(0);
                villager.setAgeState(net.mca.entity.ai.relationship.AgeState.ADULT);
            }
        }
    }

    /**
     * 居住权巡查（chs.39），每 10 秒：
     * 1) 床落在「自己没有权限」的房屋区域里的村民 → **驱逐**（清 HOME 记忆）——限权立刻生效，
     *    他不会再溜回去，也会被当成无房村民参与新房分配；
     * 2) 区域的**屋主校验**：屋主已加载但床不在本区域（死了/搬走了/没房了）→ 换成实际住在这里的村民，
     *    没有住户就清空——地图和住房设置里不会再把“没房子的村民”显示成屋主。
     */
    private void enforceResidency(ServerWorld world) {
        HouseRegions regions = HouseRegions.get(world);

        // 驱逐没权限的“住户”，并顺手统计每个区域的真实住户
        Map<HouseRegions.Region, List<VillagerEntityMCA>> residentsByRegion = new HashMap<>();
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            BlockPos home = villager.getResidency().getHome()
                    .filter(p -> p.getDimension() == world.getRegistryKey())
                    .map(GlobalPos::getPos).orElse(null);
            if (home == null) {
                continue;
            }
            HouseRegions.Region region = regions.regionAt(home);
            if (region == null) {
                continue;
            }
            if (region.permits(villager.getUuid(), home)) {
                residentsByRegion.computeIfAbsent(region, r -> new ArrayList<>()).add(villager);
            } else {
                // 限权生效：把床位清掉，让他真正搬走
                villager.releaseTicketFor(MemoryModuleType.HOME);
                villager.getBrain().forget(MemoryModuleType.HOME);
                villager.getResidency().seekHome();
            }
        }

        // 屋主校验：不住在这里的屋主清空为空房（不再自动换成别的住户，避免系统悄悄改房主）
        boolean dirty = false;
        for (HouseRegions.Region region : regions.regions()) {
            if (region.isLegacy() || region.getOwner() == null) {
                continue;
            }
            VillagerEntityMCA owner = world.getEntity(region.getOwner()) instanceof VillagerEntityMCA villager ? villager : null;
            if (owner == null) {
                continue; // 没加载/不在附近：验证不了，保守跳过
            }
            BlockPos ownerHome = owner.getResidency().getHome()
                    .filter(p -> p.getDimension() == world.getRegistryKey())
                    .map(GlobalPos::getPos).orElse(null);
            if (ownerHome != null && region.contains(ownerHome)) {
                continue; // 还真住这儿
            }
            region.setOwner(null);
            dirty = true;
        }
        if (dirty) {
            regions.markDirty();
        }
    }

    /**
     * 让一个“没房子的成年村民”认这张床：直接写 HOME 记忆 + 认领床的 POI，不用等 AI 自己慢慢找。
     * 返回认到床的村民，没有合适的就返回 null。
     */
    /** chs.102：缺床的提示（每村只打一条，避免刷屏）。 */
    private static final Set<Integer> MISSING_BED_WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * chs.102：给**空着又没床**的房子补一张村民自己合出来的床（每村每轮最多一栋）。
     *
     * <p>建房那一刻补床可能失败（村民不在场、附近没羊毛、材料不够），这里每 10 秒重试：
     * 派最近的**无房村民**先走到房子，再合成 + 亲手放床，然后认床。
     */
    private void ensureBedsInEmptyHouses(ServerWorld world) {
        HouseRegions regions = HouseRegions.get(world);
        for (Village village : VillageManager.get(world)) {
            // chs.115：补床的人也要从**本村**无家可归者里选（原来不筛村庄，可能让外村人住进来）
            VillagerEntityMCA worker = nearestHomeless(world, new BlockPos(village.getCenter()), village);
            if (worker == null) {
                continue; // 没人无房就不用补
            }
            // chs.115：house / big_house 都补床
            for (Building building : village.getBuildings().values().stream()
                    .filter(b -> isHouseType(b.getType())).toList()) {
                if (!building.isComplete()) {
                    continue;
                }
                BlockPos origin = building.getRawPos0();
                if (!WorldUtils.isChunkLoaded(world, origin)) {
                    continue;
                }
                HouseRegions.Region region = regionForBuilding(regions, building);
                if (region != null && region.getOwner() != null) {
                    continue; // 有房主了
                }
                int[] fp = BuildingFiles.sizeOf(building.getType());
                if (findExistingBed(world, origin, fp[0], HOUSE_Y, fp[1]) != null) {
                    continue; // 已经有床（等 autoAssignHouses 分房）
                }
                if (!walkTo(worker, origin, 4.0)) {
                    break; // 先走过去，下一轮再补
                }
                if (placeCraftedBed(world, village, worker, origin)) {
                    assignBed(world, origin, village, fp);
                }
                return; // 每轮只补一栋，别在一个 tick 里扫全村的房子
            }
        }
    }
    /**
     * chs.105：清理「未成年却已婚/订婚」的旧数据。
     *
     * <p>以前的判断用的是 {@code isBaby()}（看 breedingAge），而 MCA 的外观/年龄在 {@code AgeState} 上，
     * 旧存档或强制成长之后两者会不一致 —— 于是"看着是小孩"的村民结了婚。修好判断之后，
     * 已经结下的关系还得清掉：解未成年这一端，并把对方那端的引用一起删干净。
     */
    private void dissolveMinorMarriages(ServerWorld world) {
        FamilyTree tree = FamilyTree.get(world);
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            if (villager.getAgeState() == net.mca.entity.ai.relationship.AgeState.ADULT) {
                continue;
            }
            FamilyTreeNode node = villager.getRelationships().getFamilyEntry();
            if (node.partners().isEmpty()) {
                continue;
            }
            for (UUID partner : new ArrayList<>(node.partners())) {
                node.removePartner(partner);
                tree.getOrEmpty(partner).ifPresent(other -> other.removePartner(villager.getUuid()));
            }
            villager.getRelationships().endRelationShip(net.mca.entity.ai.relationship.RelationshipState.SINGLE);
            net.mca.MCA.LOGGER.info("[MCA/Age] 解除未成年的婚姻关系：{}（年龄状态 {}）",
                    villager.getName().getString(), villager.getAgeState());
        }
    }
    /** chs.102：村庄里能当"仓库"的容器（农库优先，其次税库/肉铺/渔屋/石匠铺/织造坊）。 */
    java.util.List<BlockPos> villageContainers(ServerWorld world, Village village) {
        java.util.List<BlockPos> list = new ArrayList<>();
        for (String type : new String[]{"farm_storage", "storage", "butcher", "fishermans_hut", "mason", "weaving_mill"}) {
            BlockPos pos = buildingChest(world, village, type);
            if (pos != null && !list.contains(pos) && world.getBlockEntity(pos) instanceof Inventory) {
                list.add(pos);
            }
        }
        return list;
    }

    /**
     * chs.102：让村民**自己合一张床**放进刚盖好的房子。
     *
     * <p>为什么必须做：{@code house.nbt} 里没有床（NBT 解析实测，palette 无任何 {@code *_bed}）。
     * 没床 → {@code findExistingBed} 为空 → {@code assignBed} 返回 null → {@code autoAssignHouses} 的
     * {@code moveVillagerIn} 也拿不到床 → 房子空着、村民继续无房，无限循环。
     *
     * @return true = 床已经放好（之后 assignBed 就能认）
     */
    private boolean placeCraftedBed(ServerWorld world, Village village, VillagerEntityMCA worker, BlockPos origin) {
        if (worker == null || !worker.isAlive()) {
            return false;
        }
        Item bedItem = Items.RED_BED;
        if (!VillageCraft.ensure(world, village, worker, bedItem, 1)) {
            if (!VillageCraft.ensure(world, village, worker, Items.WHITE_BED, 1)) {
                if (MISSING_BED_WARNED.add(village.getId())) {
                    net.mca.MCA.LOGGER.info("[MCA/Craft] 村庄 {} 暂时做不出床（缺木板/羊毛/剪刀），新房先空着等材料",
                            village.getName());
                }
                return false;
            }
            bedItem = Items.WHITE_BED;
        }
        BlockPos foot = findBedSpot(world, origin);
        if (foot == null) {
            return false;
        }
        BlockPos head = foot.south();
        BlockState headOld = world.getBlockState(head);
        if (!headOld.isAir() && !headOld.isReplaceable()) {
            return false;
        }
        if (!(bedItem instanceof net.minecraft.item.BlockItem blockItem)) {
            return false;
        }
        BlockState footState = blockItem.getBlock().getDefaultState()
                .with(BedBlock.FACING, Direction.SOUTH)
                .with(BedBlock.PART, BedPart.FOOT);
        BlockState headState = blockItem.getBlock().getDefaultState()
                .with(BedBlock.FACING, Direction.SOUTH)
                .with(BedBlock.PART, BedPart.HEAD);
        // 第零规则：床也必须由这个村民亲手放
        if (!VillageWork.place(world, worker, foot, footState, false)) {
            return false;
        }
        if (!VillageWork.place(world, worker, head, headState, false)) {
            world.setBlockState(foot, Blocks.AIR.getDefaultState()); // 不留半张床
            return false;
        }
        consumeItem(worker.getInventory(), bedItem, 1); // 这张床是从他身上出的，放下就消耗
        return true;
    }

    /**
     * chs.102：材料可以在农库里找 —— 先从仓库拿现成的木材/石料，拿不到才去村外砍挖。
     * 原木、木板算木材；圆石/石头/深板岩/安山岩/闪长岩/花岗岩算石料。
     */
    private VillagerEntityMCA assignBed(ServerWorld world, BlockPos origin, Village village, int[] footprint) {
        BlockPos bed = findExistingBed(world, origin, footprint[0], HOUSE_Y, footprint[1]);
        if (bed == null) {
            return null;
        }
        VillagerEntityMCA villager = nearestHomeless(world, origin, village);
        if (villager == null) {
            return null;
        }

        PointOfInterestStorage poi = world.getPointOfInterestStorage();
        poi.getPosition(type -> type.matchesKey(PointOfInterestTypes.HOME), (a, b) -> true, bed, 1);
        villager.getBrain().getOptionalMemory(MemoryModuleType.HOME).ifPresent(old -> {
            villager.releaseTicketFor(MemoryModuleType.HOME);
            villager.getBrain().forget(MemoryModuleType.HOME);
        });
        villager.getBrain().remember(MemoryModuleType.HOME, GlobalPos.create(world.getRegistryKey(), bed));
        villager.getResidency().seekHome();
        return villager;
    }

    /** 结构自带的床（取床头那半格）。 */
    private BlockPos findExistingBed(ServerWorld world, BlockPos origin) {
        return findExistingBed(world, origin, HOUSE_X, HOUSE_Y, HOUSE_Z);
    }

    private BlockPos findExistingBed(ServerWorld world, BlockPos origin, int sx, int sy, int sz) {
        for (int dx = 0; dx < sx; dx++) {
            for (int dy = 0; dy < sy; dy++) {
                for (int dz = 0; dz < sz; dz++) {
                    BlockPos p = origin.add(dx, dy, dz);
                    BlockState state = world.getBlockState(p);
                    if (state.getBlock() instanceof BedBlock
                            && state.contains(BedBlock.PART)
                            && state.get(BedBlock.PART) == BedPart.HEAD) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    /** 离新房最近、还没有床的成年村民（exclude 里的人已经在别的工地干活）。 */
    private VillagerEntityMCA nearestHomeless(ServerWorld world, BlockPos origin) {
        return nearestHomeless(world, origin, Set.of());
    }

    /**
     * chs.115：优先从**本村**无家可归的村民里挑（原来不筛村庄，隔壁村的无家村民会抢走这栋房，
     * 本村的人继续没房住）。
     */
    private VillagerEntityMCA nearestHomeless(ServerWorld world, BlockPos origin, Village village) {
        VillagerEntityMCA best = null;
        double bestDist = Double.MAX_VALUE;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || villager.isBaby()
                    || !villager.isAlive() || !villager.requiresHome()) {
                continue;
            }
            if (villager.getResidency().getHome().isPresent()) {
                continue;
            }
            if (village != null) {
                boolean belongs = villager.getResidency().getHomeVillage()
                        .map(v -> v.getId() == village.getId()).orElse(false);
                if (!belongs && !village.isWithinBorder(villager.getBlockPos(), 0)) {
                    continue;
                }
            }
            double dist = villager.getBlockPos().getSquaredDistance(origin);
            if (dist < bestDist && dist < 96 * 96) {
                bestDist = dist;
                best = villager;
            }
        }
        return best;
    }

    private VillagerEntityMCA nearestHomeless(ServerWorld world, BlockPos origin, Set<UUID> exclude) {
        VillagerEntityMCA best = null;
        double bestDist = Double.MAX_VALUE;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive() || !villager.requiresHome()) {
                continue;
            }
            if (villager.getResidency().getHome().isPresent()) {
                continue;
            }
            if (exclude.contains(villager.getUuid())) {
                continue;
            }
            double dist = villager.getBlockPos().getSquaredDistance(origin);
            if (dist < bestDist && dist < 96 * 96) {
                bestDist = dist;
                best = villager;
            }
        }
        return best;
    }

    /** 在刚盖好的房子里面（结构范围内、地面层）找一块能放床的地方，别把床摆到屋顶或墙外。 */
    private BlockPos findBedSpot(ServerWorld world, BlockPos origin) {
        for (int dy = 1; dy <= 3; dy++) {
            for (int dx = 1; dx <= HOUSE_X - 2; dx++) {
                for (int dz = 1; dz <= HOUSE_Z - 2; dz++) {
                    BlockPos p = origin.add(dx, dy, dz);
                    if (canPlaceBed(world, p)) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    private boolean canPlaceBed(ServerWorld world, BlockPos p) {
        BlockPos head = p.south();
        return world.getBlockState(p).isAir()
                && world.getBlockState(head).isAir()
                && world.getBlockState(p.up()).isAir()
                && world.getBlockState(head.up()).isAir()
                && world.getBlockState(p.down()).isSolidBlock(world, p.down())
                && world.getBlockState(head.down()).isSolidBlock(world, head.down());
    }

    /** 从村中心由近到远找一块能放下整栋 house.nbt（13×17×15）、且不贴着别人房子的地。 */
    private BlockPos findSite(ServerWorld world, Village village) {
        // chs.102：优先在村界**外面**找地（村庄靠新房长大），找不到再退回界内
        BlockPos outside = findSiteRing(world, village, true);
        return outside != null ? outside : findSiteRing(world, village, false);
    }

    /**
     * 按圈找地。
     *
     * @param outsideOnly true = 必须是村界外、且离村界不超过 {@link Village#BORDER_MARGIN} 格（"不要太远"）
     */
    private BlockPos findSiteRing(ServerWorld world, Village village, boolean outsideOnly) {
        BlockPos center = new BlockPos(village.getCenter());
        // 半径到 64：村界跟着建筑群长大以后，40 格内常常已经没有平地了
        for (int r = 8; r <= 64; r += 4) {
            for (int dx = -r; dx <= r; dx += 4) {
                for (int dz = -r; dz <= r; dz += 4) {
                    // 只扫这一圈的周长：旧写法把整块面积都扫一遍，r=64 时多出十几倍的
                    // 高度图/方块查询（单村单次可到 10^5~10^6 次）
                    if (Math.abs(dx) != r && Math.abs(dz) != r) {
                        continue;
                    }
                    BlockPos site = siteAt(world, center.getX() + dx, center.getZ() + dz);
                    if (site == null) {
                        continue;
                    }
                    if (outsideOnly && (village.isWithinBorder(site, 0) || !village.isWithinBorder(site, Village.BORDER_MARGIN))) {
                        continue; // 界内不合适；离得太远也算了（新建筑得挂到这个村名下）
                    }
                    if (farFromBuildings(village, site) && farFromKnownHouses(world, site)) {
                        return site;
                    }
                }
            }
        }
        return null;
    }

    /** 与村里已有的建筑（玩家盖的、扫描到的建筑）保持至少 HOUSE_GAP 格。 */
    private boolean farFromBuildings(Village village, BlockPos site) {
        int maxX = site.getX() + HOUSE_X - 1;
        int maxZ = site.getZ() + HOUSE_Z - 1;
        for (Building building : village) {
            int gapX = Math.max(0, Math.max(building.getPos0().getX() - maxX, site.getX() - building.getPos1().getX()));
            int gapZ = Math.max(0, Math.max(building.getPos0().getZ() - maxZ, site.getZ() - building.getPos1().getZ()));
            if (gapX < HOUSE_GAP && gapZ < HOUSE_GAP) {
                return false;
            }
        }
        return true;
    }

    /**
     * 与“已经登记过的房子”保持至少 HOUSE_GAP 格：村民自己盖过的房（跟着存档走的永久记录）
     * + 所有房屋划分区域（含玩家手划的）。
     * 这条是防“在别人房子里/屋顶上再盖一栋”的关键——只比原点会漏，必须比整块 11×9 的范围。
     */
    private boolean farFromKnownHouses(ServerWorld world, BlockPos site) {
        int maxX = site.getX() + HOUSE_X - 1;
        int maxZ = site.getZ() + HOUSE_Z - 1;

        for (long packed : houseSites) {
            BlockPos min = BlockPos.fromLong(packed);
            int gapX = Math.max(0, Math.max(min.getX() - maxX, site.getX() - (min.getX() + HOUSE_X - 1)));
            int gapZ = Math.max(0, Math.max(min.getZ() - maxZ, site.getZ() - (min.getZ() + HOUSE_Z - 1)));
            if (gapX < HOUSE_GAP && gapZ < HOUSE_GAP) {
                return false;
            }
        }

        for (HouseRegions.Region region : HouseRegions.get(world).regions()) {
            int gapX = Math.max(0, Math.max(region.getMin().getX() - maxX, site.getX() - region.getMax().getX()));
            int gapZ = Math.max(0, Math.max(region.getMin().getZ() - maxZ, site.getZ() - region.getMax().getZ()));
            if (gapX < HOUSE_GAP && gapZ < HOUSE_GAP) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断 (x,z) 能不能放下整座房子，能就返回房屋原点。
     * 要求：房子占地内严格平（高差 0）、外扩 2 格高差 ≤1、再外扩到 4 格高差 ≤2（挡树和高地）、
     *       四角下方两格实心、体积里只有空气/草花/雪（树叶原木都算障碍）。
     */
    private BlockPos siteAt(ServerWorld world, int x, int z) {
        // 未加载的区块不参与选址：getTopY/getBlockState 会同步加载（甚至现场生成）远端区块
        int maxX = x + HOUSE_X - 1;
        int maxZ = z + HOUSE_Z - 1;
        if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)
                || !world.getChunkManager().isChunkLoaded(maxX >> 4, maxZ >> 4)) {
            return null;
        }
        // 以房子中心列的顶面作为基准高度
        int baseY = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x + HOUSE_X / 2, z + HOUSE_Z / 2);

        if (!flatWithin(world, x, z, 0, baseY, 0)) {
            return null;
        }
        if (!flatWithin(world, x, z, CLEAR_MARGIN, baseY, 1)) {
            return null;
        }
        if (!flatWithin(world, x, z, TREE_MARGIN, baseY, 2)) {
            return null;
        }

        BlockPos base = new BlockPos(x, baseY, z);
        for (int[] corner : new int[][]{{0, 0}, {HOUSE_X - 1, 0}, {0, HOUSE_Z - 1}, {HOUSE_X - 1, HOUSE_Z - 1}}) {
            BlockPos ground = base.add(corner[0], -1, corner[1]);
            if (!world.getBlockState(ground).isSolidBlock(world, ground)) {
                return null;
            }
            // 往下两格还得是实心的：屋顶/悬空平台下面都是空气，不能在上面盖房
            BlockPos sub = ground.down();
            if (!world.getBlockState(sub).isSolidBlock(world, sub)) {
                return null;
            }
        }

        for (int dx = 0; dx < HOUSE_X; dx++) {
            for (int dz = 0; dz < HOUSE_Z; dz++) {
                for (int dy = 0; dy < HOUSE_Y; dy++) {
                    BlockState state = world.getBlockState(base.add(dx, dy, dz));
                    // 树叶、原木一律算障碍：房子不能顶着一棵树盖
                    if (!state.isAir() && !(state.getBlock() instanceof PlantBlock) && !state.isOf(Blocks.SNOW)) {
                        return null;
                    }
                }
            }
        }
        return base;
    }

    /** 房子占地外扩 margin 格这一圈，地面高度与基准的高差不能超过 tolerance。 */
    private boolean flatWithin(ServerWorld world, int x, int z, int margin, int baseY, int tolerance) {
        for (int dx = -margin; dx < HOUSE_X + margin; dx++) {
            for (int dz = -margin; dz < HOUSE_Z + margin; dz++) {
                int top = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x + dx, z + dz);
                if (Math.abs(top - baseY) > tolerance) {
                    return false;
                }
            }
        }
        return true;
    }
}
