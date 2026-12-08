package net.mca.server.world.data;

import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.MoveState;
import net.mca.entity.ai.relationship.AgeState;
import net.minecraft.block.BlockState;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 材料保障（chs.112）：缺料时由专门的采集村民到**村外**采集原料，
 * 背回仓库；需要加工时在工作台前由村民合成（{@link VillageCraft}）。
 *
 * <p>与建造工解耦：采集村民走原版寻路，不占用施工接管。
 */
final class VillageSupply {
    private VillageSupply() {}

    /** 这个类别的原料在世界上对应的可采方块。 */
    private static boolean isSource(BlockState state, VillageMaterials.Category category) {
        String path = net.minecraft.registry.Registries.BLOCK.getId(state.getBlock()).getPath();
        return switch (category) {
            case WOOD -> state.isIn(BlockTags.LOGS);
            case STONE -> state.isOf(net.minecraft.block.Blocks.STONE)
                    || state.isOf(net.minecraft.block.Blocks.DEEPSLATE)
                    || state.isOf(net.minecraft.block.Blocks.ANDESITE)
                    || state.isOf(net.minecraft.block.Blocks.DIORITE)
                    || state.isOf(net.minecraft.block.Blocks.GRANITE)
                    || state.isOf(net.minecraft.block.Blocks.COBBLESTONE);
            case EARTH -> state.isOf(net.minecraft.block.Blocks.DIRT)
                    || state.isOf(net.minecraft.block.Blocks.SAND)
                    || state.isOf(net.minecraft.block.Blocks.GRAVEL);
            case GLASS -> state.isOf(net.minecraft.block.Blocks.SAND);
            case WOOL -> false; // 羊毛靠剪羊（VillageCraft）
            case IRON -> state.isOf(net.minecraft.block.Blocks.IRON_ORE)
                    || state.isOf(net.minecraft.block.Blocks.DEEPSLATE_IRON_ORE);
        };
    }

    static void tickGlobal(ServerWorld world) {
        // chs.204：夜里**不派**采集工，并把还控制着的人放回大脑。
        // 采集是唯一"主动出村界"的任务，夜里怪物刷出来就把人围杀（用户实测死了 7~8 个村民）。
        // 白天照常；夜里让他们回村休息、躲怪。
        if (!world.isDay()) {
            for (Village village : VillageManager.get(world)) {
                for (VillagerEntityMCA villager : village.getResidents(world)) {
                    if (villager.isConstructionControlled()) {
                        villager.abandonConstructionWork();
                    }
                }
            }
            return;
        }
        for (Village village : VillageManager.get(world)) tick(world, village);
    }

    /** 每个村每 20 tick 调一次：若工地缺料，派最近的空闲成年人去村外采集。 */
    static void tick(ServerWorld world, Village village) {
        if (village == null) return;
        // chs.119 修复（用户反馈"建着建着就报材料不够"）：按**当前真正缺的那一类**派人，
        // 不再按"整个方案里出现过什么"乱采（原来会去砍树，而工人其实在等石头）。
        VillageMaterials.Category need = null;
        java.util.List<VillageMaterials.Category> needs = new java.util.ArrayList<>();
        for (List<VillageUpkeep.Build> list : VillageUpkeep.buildsFor(world, village.getId())) {
            for (VillageUpkeep.Build build : list) {
                if (build.cleanup || !build.waitingMaterials) continue;
                // 修复（蓝图工地永久缺料）：原来第 76 行是 `if (build.exact() ...) continue;` ——
                // 采集工派活时**跳过所有蓝图工地**。而蓝图自己的 VillageBuildSupply.validSource
                // 要求「村界外 + 水平邻格是空气且脚下实心」，地下石头天然不满足 → 永远 NO_HARVEST_SOURCE。
                // 结果：玩家用蓝图规划的工地缺圆石/原木时，没有任何村民被派去采集，永久卡死。
                // 现在蓝图工地也参与派活：它缺的是具体物品（build.needItem），换算成类别即可。
                VillageMaterials.Category c;
                if (build.exact()) {
                    c = build.needItem == null ? null : VillageMaterials.categoryFor(build.needItem);
                } else {
                    c = build.needCategory != null ? build.needCategory : neededCategory(build);
                }
                if (c != null && !needs.contains(c)) {
                    needs.add(c);
                }
                if (need == null) need = c;
            }
        }
        if (needs.isEmpty()) return;
        VillageMaterials.Category category = needs.get(0);
        // chs.204：先按常规条件筛（不含"非士兵"），士兵只作为**兜底**。
        // 实测某村 7 个登记居民里有 6 个是士兵，!isWarrior() 一过滤 → gatherers=0 →
        // 工地永远等料、永远没人去砍树（2 分钟 0 次挖掘）。
        List<VillagerEntityMCA> eligible = village.getResidents(world).stream()
                .filter(v -> v.isAlive() && !v.isRemoved() && v.getAgeState() == AgeState.ADULT
                        && !v.isConstructionControlled()
                        // chs.204：玩家命令「跟随我 / 留在此地」的村民不派去采集 —— 否则命令 20 tick 内就被覆盖。
                        && v.getVillagerBrain().getMoveState() == MoveState.MOVE
                        && !v.isSleeping())
                // chs.118 修复（用户反馈 1）：不再只让"搬运工/傻子"出村采料 —— 普通村民也会去村外砍树挖石
                // （搬运工/傻子优先，其他人按离村中心远近补位）。
                .sorted(Comparator.<VillagerEntityMCA>comparingInt(v ->
                                (v.getProfession() == net.mca.ProfessionsMCA.HAULER.get()
                                        || v.getProfession() == net.minecraft.village.VillagerProfession.NITWIT) ? 0 : 1)
                        .thenComparingDouble(v -> v.squaredDistanceTo(net.minecraft.util.math.Vec3d.ofCenter(village.getCenter()))))
                .toList();
        // chs.165：采集工数量按村庄规模走（68 人的大村只派 3 个，材料永远跟不上）
        int quota = Math.min(16, Math.max(4, village.getResidents(world).size() / 8));   // chs.204：8→16，人多了才跟得上工地
        List<VillagerEntityMCA> gatherers = eligible.stream()
                .filter(v -> !v.isWarrior())
                .limit(quota).toList();
        if (gatherers.isEmpty()) {
            // 全村都是兵 → 让士兵去干（总比工地永远等料强）
            gatherers = eligible.stream().limit(quota).toList();
        }
        int slot = 0;
        if (VillageWork.AUDIT_HOUSE) {
            // chs.204：为什么没人可派？逐条统计过滤结果。
            var all = village.getResidents(world);
            long nAdult = all.stream().filter(v -> v.getAgeState() == AgeState.ADULT).count();
            long nControlled = all.stream().filter(VillagerEntityMCA::isConstructionControlled).count();
            long nMove = all.stream().filter(v -> v.getVillagerBrain().getMoveState() == MoveState.MOVE).count();
            long nSleep = all.stream().filter(VillagerEntityMCA::isSleeping).count();
            long nWarrior = all.stream().filter(VillagerEntityMCA::isWarrior).count();
            net.mca.MCA.LOGGER.info("[MCA/Supply] village={} needs={} gatherers={} 居民={} 成年={} 受控={} MOVE={} 睡={} 兵={}",
                    village.getId(), needs, gatherers.size(), all.size(), nAdult, nControlled, nMove, nSleep, nWarrior);
        }
        for (VillagerEntityMCA worker : gatherers) {
            // chs.135：按"缺的类别"轮流派人（村里同时缺玻璃和石头时，不会三个人全去采同一种）
            gather(world, village, worker, needs.get(slot % needs.size()));
            slot++;
        }
    }

    /** 方案里第一块"还没放上去"的方块属于哪一类（拿不到缺料标记时的兜底）。 */
    private static VillageMaterials.Category neededCategory(VillageUpkeep.Build build) {
        if (build.pendingPos == null || build.pendingState == null) return null;
        for (int i = 0; i < build.pendingState.size(); i++) {
            if (build.placedFlags != null && build.placedFlags[i]) continue;
            BlockState target = build.pendingState.get(i);
            if (target == null) continue;
            VillageMaterials.Category c = VillageMaterials.category(target);
            if (c != null) return c;
        }
        return null;
    }

    /**
     * chs.204：控制权要按路程给，不能一律 40 tick。
     * 40 tick 只够走 20 多格，而目标常在 60~150 格外 —— 走到一半控制就过期，
     * 原版 Brain 立刻接管导航，村民原地掉头（实测 9 分钟 0 次交付）。
     */
    private static int approachTicks(VillagerEntityMCA worker, BlockPos target) {
        double d = Math.sqrt(worker.squaredDistanceTo(net.minecraft.util.math.Vec3d.ofCenter(target)));
        return (int) Math.min(400.0, 60.0 + d * 6.0);
    }

    /**
     * chs.204：判断「够得着」不能用 3D 距离。
     * 树干上的原木常在村民头顶 4~5 格，`squaredDistanceTo(center) > 9` 永远成立
     * → 村民站在树根下无限重试，10 分钟 0 次交付（实测 pos=-114,68,-636 / target=-115,72,-638）。
     * 改成「水平 3 格 + 垂直 5 格以内」，和玩家站在树根砍整棵树一致；
     * 垂直 5 格仍落在 {@link VillageWork#MAX_REACH}(6) 之内，挖掘闸门照旧通过。
     */
    private static boolean reached(VillagerEntityMCA worker, BlockPos pos) {
        BlockPos wp = worker.getBlockPos();
        double dx = (wp.getX() + 0.5) - (pos.getX() + 0.5);
        double dz = (wp.getZ() + 0.5) - (pos.getZ() + 0.5);
        return dx * dx + dz * dz <= 9.0 && Math.abs(pos.getY() - wp.getY()) <= 5;
    }

    private static void gather(ServerWorld world, Village village, VillagerEntityMCA worker, VillageMaterials.Category category) {
        // chs.204：背包塞满农作物/花时，先回村库清仓再干活。
        // 不清仓的话 VillageBreak.collectDrops 的 addStack 会失败，砍下来的原木留在原地，
        // 村库永远是 0（实测 10 分钟砍掉 27 根原木、0 根入库，四个工地全部 waiting）。
        // chs.204：羊毛不是方块，采集工在"列扫描"里永远找不到 —— butcher 卡在 72/120 等 WOOL。
        // 这里改成找羊：走到羊身边，没剪刀就直接打死（掉落羊毛+羊肉），然后捡起来。
        if (category == VillageMaterials.Category.WOOL && gatherWool(world, village, worker)) {
            return;
        }
        if (needsDump(worker) && dumpJunk(world, village, worker)) {
            return;
        }
        // chs.138：诊断（每 10 秒每人一条，看采集工到底卡在入库/取工具/找矿哪一步）
        if (VillageWork.AUDIT_HOUSE) {
            String held = net.minecraft.registry.Registries.ITEM.getId(worker.getMainHandStack().getItem()).getPath();
            net.mca.MCA.LOGGER.info("[MCA/Supply] {} cat={} pos={} held={} tool={}",
                    worker.getUuid(), category, worker.getBlockPos().toShortString(), held, hasToolFor(worker, category));
        }
        // chs.138：工具自举 —— STONE/IRON 采集工没镐时，先解决"木头→镐"这条链。
        // 实测：村库 14 容器全空、采集工背包只有种子/小麦，现做镐永远 tool=false，
        // 于是从零开局永远挖不到石头。这里改成：有木料就地造镐，没木料就徒手砍树。
        if ((category == VillageMaterials.Category.STONE || category == VillageMaterials.Category.IRON)
                && !hasToolFor(worker, category)) {
            if (hasPickaxeMaterials(worker)) {
                VillageCraft.craft(world, village, worker, net.minecraft.item.Items.WOODEN_PICKAXE, 1);
                if (VillageWork.AUDIT_HOUSE) {
                    net.mca.MCA.LOGGER.info("[MCA/Supply] {} cat={} 就地造木镐结果 tool={}",
                            worker.getUuid(), category, hasToolFor(worker, category));
                }
                return;
            }
            // 没木头 → 徒手砍一棵树（原木徒手可挖、有掉落），凑够木料再造镐。
            if (bootstrapWood(world, village, worker, category)) return;
        }
        // 背包里已有原料就先入库
        // chs.207：原来只要背包里有**一格**建材就整轮都去入库 —— 采一格、走回村、卸一格，
        // 一趟只带 1 个方块（实测入库 27 次 / 挖掉 82 块）。现在改成"攒够一趟再回"：
        // 背包里这一类材料少于 MIN_LOAD 时继续出门采，攒满或背包没空格了才回村卸货。
        Inventory pack = worker.getInventory();
        if ((carriedLoad(pack, category) >= MIN_LOAD || packIsFull(pack))
                && unloadCarried(world, village, worker, category)) {
            return;
        }
        // chs.135 修复（实测：采集工卡在"缺玻璃"上，因为村里没有铲子就不肯出门）：
        // 只有**必须用工具才有掉落**的类别（石头/铁矿）才强制要工具；
        // 木头/土/沙子徒手就能挖，别因为找不到斧子/铲子就罢工。
        if ((category == VillageMaterials.Category.STONE || category == VillageMaterials.Category.IRON)
                && !hasToolFor(worker, category)) {
            BlockPos chest = VillageMaterials.nearestContainerWith(world, village, worker,
                    stack -> isToolFor(stack, category));
            if (chest == null) {
                // chs.138 修复（实测 0 条 cat=... target=... 日志 = 采集工从没走到 findSource）：
                // 村库可能在**未加载区块**里，nearestContainerWith 看不见它，ensurePlanks 也拿不到原木 →
                // 现做镐同样失败 → 每 10 秒原路返回。这里先用"位置记忆"找到村库，走过去把区块加载起来，
                // 下一轮 containers() 就能看到原木/镐；绝不隔空扣 NBT（Rule Zero）。
                BlockPos known = VillageMaterials.knownContainer(world, village, worker);
                if (known != null && !VillageMaterials.isLoaded(world, known)) {
                    if (VillageWork.AUDIT_HOUSE) {
                        net.mca.MCA.LOGGER.info("[MCA/Supply] {} cat={} 村库未加载，先走过去加载 {}",
                                worker.getUuid(), category, known.toShortString());
                    }
                    worker.getNavigation().startMovingTo(known.getX() + 0.5, known.getY(),
                            known.getZ() + 0.5, 0.7);
                    return;
                }
                // chs.138：村库就在脚下但没镐 —— 先把镐做出来。木镐只吃木板+木棍，不依赖圆石，
                // 成功率高；石镐先试（更快），做不出就用木镐兜底。
                VillageCraft.craft(world, village, worker, net.minecraft.item.Items.STONE_PICKAXE, 1);
                if (!hasToolFor(worker, category)) {
                    VillageCraft.craft(world, village, worker, net.minecraft.item.Items.WOODEN_PICKAXE, 1);
                }
                if (VillageWork.AUDIT_HOUSE) {
                    net.mca.MCA.LOGGER.info("[MCA/Supply] {} cat={} 现做镐结果 tool={}",
                            worker.getUuid(), category, hasToolFor(worker, category));
                }
                return;
            }
            if (!VillageContainer.inReach(worker, chest)) {
                worker.getNavigation().startMovingTo(chest.getX() + 0.5, chest.getY(),
                        chest.getZ() + 0.5, 0.7);
                return;
            }
            VillageMaterials.pickUpInto(world, village, worker, stack -> isToolFor(stack, category));
            return;
        }
        BlockPos target = findSource(world, village, worker, category);
        if (target == null) {
            if (VillageWork.AUDIT_HOUSE) {
                net.mca.MCA.LOGGER.info("[MCA/Supply] {} cat={} 找不到原料（已加载范围 160 格内）",
                        worker.getUuid(), category);
            }
            // chs.207：附近采不到了，但背包里还背着料 → 回村卸掉，别让材料一直卡在背包里。
            // 上面"攒够一趟再回"只在 carriedLoad >= MIN_LOAD 时才走卸货分支，
            // 采不满一趟又没原料可采时会永远背着走。
            if (carriedLoad(worker.getInventory(), category) > 0) {
                unloadCarried(world, village, worker, category);
            }
            return;
        }
        if (VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Supply] {} cat={} tool={} target={}",
                    worker.getUuid(), category, hasToolFor(worker, category), target.toShortString());
        }
        if (!reached(worker, target)) {
            // chs.138（run6 决定性证据）：采集工有镐、找到 target=-189,-636，但位置每 10 秒几乎不变
            // chs.159：用"暂停大脑 + 寻路"（和建造工同款），否则原版 Brain 每 tick 覆盖路径
            // chs.204：按路程给控制权，不能一律 40 tick（走到一半会掉头）
            worker.beginWork(world, target, approachTicks(worker, target));
            worker.approachGroundLevel(target);
            // chs.204：诊断放在**寻路之后**，才看得出导航到底有没有路径
            if (VillageWork.AUDIT_HOUSE && world.getTime() % 200 == 0) {
                net.mca.MCA.LOGGER.info("[MCA/Supply] {} 前往 {} 自身={} 受控={} 空闲={} 有路径={} 速度={}",
                        worker.getUuid(), target.toShortString(), worker.getBlockPos().toShortString(),
                        worker.isConstructionControlled(), worker.getNavigation().isIdle(),
                        worker.getNavigation().isFollowingPath(),
                        String.format("%.2f", worker.getVelocity().horizontalLength()));
            }
            return;
        }
        BlockState state = world.getBlockState(target);
        // VillageBreak.mine() 内部本来就会自己换工具、没工具也按徒手挖，直接调用即可。
        boolean broken = VillageBreak.mine(world, worker, target);
        if (broken) {
            // chs.207：挖掉一格后**顺手把脚边同类的也挖掉**，一趟多带几块再回村。
            // 原来每 20 tick 一轮只挖一格，然后要等下一轮派活、重新 findSource、重新走位；
            // 石矿/树林里的方块都是成片的，站在原地连着挖最省时间。
            // 只挖 4 格内、够得着、且属于同一类别的方块；背包满了或挖不动就收手。
            SOURCE_CACHE.remove(worker.getUuid());
            for (BlockPos near : BlockPos.iterateOutwards(target, 2, 2, 2)) {
                if (near.equals(target) || packIsFull(worker.getInventory())) continue;
                if (!VillageWork.canWork(worker, near, false)) continue;
                BlockState nearState = world.getBlockState(near);
                if (nearState.isAir() || !isSource(nearState, category)) continue;
                if (near.getY() - worker.getBlockY() > 4) continue; // 太高的够不着
                if (!VillageBreak.mine(world, worker, near)) break; // 还在挖：下一轮接着来
            }
            return;
        }
        // chs.204：mine() 返回 false 有三种含义：还在挖 / 够不到 / 挖不动。
        // 原来一律清缓存 —— 结果每 20 tick 换一次目标，挖矿会话被重置，永远挖不完。
        // 只有"方块没了"或"确实挖不动"才清。
        BlockState after = world.getBlockState(target);
        if (VillageWork.AUDIT_HOUSE && world.getTime() % 200 == 0) {
            net.mca.MCA.LOGGER.info("[MCA/Supply] 挖不动 {} 3D距={} canWork={} 硬度={} 空气={}",
                    target.toShortString(),
                    String.format("%.1f", Math.sqrt(worker.getPos().squaredDistanceTo(
                            net.minecraft.util.math.Vec3d.ofCenter(target)))),
                    VillageWork.canWork(worker, target, false),
                    after.getHardness(world, target), after.isAir());
        }
        boolean unmineable = after.isAir()
                || !VillageWork.canWork(worker, target, false)
                || after.getHardness(world, target) < 0;
        if (unmineable) {
            SOURCE_CACHE.remove(worker.getUuid());
        }
    }

    /**
     * chs.204：背包没空格、且装着非建材（农作物/花）时，需要清仓。
     * 这是"砍得下来但运不走"的直接原因：27 格全被 x64 的农作物塞满。
     */
    private static boolean needsDump(VillagerEntityMCA worker) {
        Inventory inv = worker.getInventory();
        int empty = 0;
        boolean junk = false;
        for (int i = 0; i < inv.size(); i++) {
            ItemStack stack = inv.getStack(i);
            if (stack.isEmpty()) {
                empty++;
                continue;
            }
            if (!VillageMaterials.isBuildingMaterial(stack) && !isTool(stack)) {
                junk = true;
            }
        }
        return empty == 0 && junk;
    }

    /** 工具不往外倒（倒掉就再也挖不动了）。 */
    private static boolean isTool(ItemStack stack) {
        return stack.getItem() instanceof net.minecraft.item.MiningToolItem
                || stack.getItem() instanceof net.minecraft.item.HoeItem
                || stack.getItem() instanceof net.minecraft.item.ShearsItem;
    }

    /**
     * chs.207：背包里这一类（或任意建材）已经攒了多少件。
     *
     * <p>用来决定"这一轮是继续出门采，还是回村卸货"。原来只要有一格建材就回村，
     * 一趟只带 1 个方块（实测挖掉 82 块 / 入库 27 次）。
     */
    private static int carriedLoad(Inventory pack, VillageMaterials.Category category) {
        int n = 0;
        for (int i = 0; i < pack.size(); i++) {
            ItemStack stack = pack.getStack(i);
            if (stack.isEmpty()) continue;
            if (VillageMaterials.matches(stack, category) || VillageMaterials.isBuildingMaterial(stack)) {
                n += stack.getCount();
            }
        }
        return n;
    }

    /** chs.207：背包还有没有空格（没有就该回村卸货了）。 */
    private static boolean packIsFull(Inventory pack) {
        for (int i = 0; i < pack.size(); i++) {
            ItemStack stack = pack.getStack(i);
            if (stack.isEmpty() || stack.getCount() < stack.getMaxCount()) return false;
        }
        return true;
    }

    /** chs.207：攒够这么多件建材才值得回村跑一趟（原来的行为等价于 1）。 */
    private static final int MIN_LOAD = 32;

    /**
     * chs.207：把背包里的建材卸进村库（够得着才卸；太远/没箱子就走原来的兜底）。
     *
     * <p>从 {@code gather} 里抽出来，供两个时机共用：① 攒够 {@link #MIN_LOAD} 或背包满了；
     * ② 附近已经采不到原料但背包里还背着料（否则材料会一直卡在背包里）。
     *
     * <p>和原来的区别：到箱之后**一次把整个背包卸空**（原来一轮只卸一格，一趟要跑 N 趟）。
     * 村库满了就留在背包里等空位（chs.114 的行为不变，不往地上倒）。
     *
     * @return true = 这一轮已经处理（在走路/已卸货），调用方应 return
     */
    private static boolean unloadCarried(ServerWorld world, Village village, VillagerEntityMCA worker,
                                         VillageMaterials.Category category) {
        Inventory pack = worker.getInventory();
        for (int i = 0; i < pack.size(); i++) {
            ItemStack stack = pack.getStack(i);
            // chs.138 修复（实测 potatox21 卡死根因）：原来用 category()!=null 判定"建筑材料"，
            // 但 category() 末行无条件返回 STONE → 土豆/种子等 AliasedBlockItem 全被当成建材入库，
            // 采集工背着一背包食物在村中心打转，永远走不到 findSource。改用物品白名单。
            boolean buildingBlock = VillageMaterials.isBuildingMaterial(stack);
            if (stack.isEmpty() || !(VillageMaterials.matches(stack, category) || buildingBlock)) {
                continue;
            }
            if (VillageWork.AUDIT_HOUSE) {
                BlockPos c0 = VillageMaterials.nearestContainer(world, village, worker);
                if (c0 == null) c0 = VillageMaterials.knownContainer(world, village, worker);
                double d = c0 == null ? -1 : Math.sqrt(worker.getBlockPos().getSquaredDistance(c0));
                net.mca.MCA.LOGGER.info("[MCA/SupplyDBG] {} cat={} carry={}x{} chest={} dist={} reach={}",
                        worker.getUuid(), category,
                        net.minecraft.registry.Registries.ITEM.getId(stack.getItem()).getPath(),
                        stack.getCount(), c0 == null ? "null" : c0.toShortString(),
                        String.format("%.1f", d),
                        c0 != null && VillageContainer.inReach(worker, c0));
            }
            // chs.118 修复（用户反馈 3）：背回村后要**真的走到村库箱子旁**再放进去，不能隔空入库。
            BlockPos chest = VillageMaterials.nearestContainer(world, village, worker);
            // chs.138：已加载区里看不到容器时，改走"记忆中的村库位置"——先把区块加载起来，
            // 下一轮容器就可见了；绝不隔空往未加载的箱子里扣/放物品。
            if (chest == null) chest = VillageMaterials.knownContainer(world, village, worker);
            if (chest == null) {
                // chs.136：村里没有任何容器 → 把料直接交给工地上的建造工（别永远背着）
                if (deliverToBuilder(world, village, worker, i)) return true;
                // chs.149：连建造工都没有（工地在等料、还没派工）→ 把料卸在工地，等人来捡
                return dropAtBuildSite(world, village, worker, category, pack, i);
            }
            if (!VillageContainer.inReach(worker, chest)) {
                // chs.138 修复（实测 chest=-47,69,-505 dist=66~85 reach=false 持续数分钟）：
                // 大村庄村库太远，采集工背着木头在村中心打转、导航永远到不了 → 材料进不了工地。
                // 距离过远时直接把料交给工地上的建造工，别让材料卡在采集工背包里永远送不到。
                double d = Math.sqrt(worker.getBlockPos().getSquaredDistance(chest));
                if (d > 32 && deliverToBuilder(world, village, worker, i)) return true;
                // chs.146：箱子太远又没人可交 → 把料卸在**工地旁边**，建造工会像玩家一样捡起来用
                if (d > 32 && dropAtBuildSite(world, village, worker, category, pack, i)) return true;
                // chs.138：采集工没被 takeConstructionControl 接管，原版 Brain 每 tick 会重发
                // WanderAround 覆盖我们的路径 → 永远走不到箱子。临时停脑再导航。
                // chs.204：按路程给控制权，不能一律 40 tick（走到一半会掉头）
                worker.beginWork(world, chest, approachTicks(worker, chest));
                worker.approachConstructionSite(chest);
                return true;
            }
            // chs.138：走到记忆位置后区块加载起来，但这里可能还不是真容器（记忆过期）——
            // 只有确认箱子里真有 Inventory 才存，否则清掉这条记忆 avoid 反复空走。
            if (!(world.getBlockEntity(chest) instanceof net.minecraft.inventory.Inventory)) {
                VillageMaterials.forgetContainer(village, chest);
                return true;
            }
            // chs.114 修复（用户反馈 2）：仓库满了就别往地上倒 —— 否则村民每 10 秒把料丢在脚边。
            // 留在背包里等仓库有空位。
            int drained = 0;
            for (int j = 0; j < pack.size(); j++) {
                ItemStack rest = pack.getStack(j);
                if (rest.isEmpty()) continue;
                boolean material = VillageMaterials.matches(rest, category)
                        || VillageMaterials.isBuildingMaterial(rest);
                if (!material || isTool(rest)) continue;
                if (VillageMaterials.depositStrict(world, village, rest)) {
                    pack.removeStack(j);
                    drained++;
                }
            }
            if (drained > 0) {
                worker.getNavigation().stop(); // chs.138：入库完成放手，让 Brain 重新调度
                if (VillageWork.AUDIT_HOUSE) {
                    net.mca.MCA.LOGGER.info("[MCA/Supply] {} 一次卸空 {} 格（村库 {}）",
                            worker.getUuid(), drained, chest.toShortString());
                }
            }
            return true;
        }
        return false;
    }

    /**
     * chs.204：走到村库，把非建材倒进去，腾出格子。
     * @return true = 这一轮已经处理（在走路或已倒货），调用方应 return
     */
    private static boolean dumpJunk(ServerWorld world, Village village, VillagerEntityMCA worker) {
        BlockPos chest = VillageMaterials.nearestContainer(world, village, worker);
        if (chest == null) {
            chest = VillageMaterials.knownContainer(world, village, worker);
        }
        if (chest == null) {
            return false;
        }
        if (!VillageContainer.inReach(worker, chest)) {
            worker.beginWork(world, chest, approachTicks(worker, chest));
            worker.approachConstructionSite(chest);
            return true;
        }
        if (!(world.getBlockEntity(chest) instanceof Inventory inv)) {
            VillageMaterials.forgetContainer(village, chest);
            return false;
        }
        int moved = 0;
        Inventory pack = worker.getInventory();
        for (int i = 0; i < pack.size(); i++) {
            ItemStack stack = pack.getStack(i);
            if (stack.isEmpty() || isTool(stack)) {
                continue;
            }
            ItemStack copy = stack.copy();
            if (VillageMaterials.depositStrict(world, village, copy)) {
                pack.removeStack(i);
                moved += copy.getCount();
            }
        }
        if (moved > 0 && VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Supply] {} 背包满，已把 {} 件非建材倒进村库 {}",
                    worker.getUuid(), moved, chest.toShortString());
        }
        return true;
    }

    /**
     * chs.204：采集羊毛 —— 找最近的、还没被剪过的羊，走到跟前打死并捡起掉落。
     * 返回 true 表示这一轮已经处理（走路或已打死），调用方应 return。
     */
    private static boolean gatherWool(ServerWorld world, Village village, VillagerEntityMCA worker) {
        java.util.List<net.minecraft.entity.passive.SheepEntity> sheep = world.getEntitiesByClass(
                net.minecraft.entity.passive.SheepEntity.class,
                worker.getBoundingBox().expand(512.0),
                e -> e.isAlive() && !e.isSheared());
        if (sheep.isEmpty()) {
            return breedSheep(world, village, worker);   // chs.204：没羊毛可剪就先繁殖
        }
        net.minecraft.entity.passive.SheepEntity target = sheep.get(0);
        if (worker.squaredDistanceTo(target) > 9.0) {
            worker.beginWork(world, target.getBlockPos(), approachTicks(worker, target.getBlockPos()));
            worker.approachGroundLevel(target.getBlockPos());
            return true;
        }
        // 到跟前：打死它（成年羊掉 1 羊毛 + 羊肉），掉落物由 collectDrops 捡起
        // chs.204：优先**剪毛**而不是杀羊 —— 羊会自己长回来，羊毛才是可持续产出。
        boolean hasShears = false;
        for (int i = 0; i < worker.getInventory().size(); i++) {
            if (worker.getInventory().getStack(i).getItem() instanceof net.minecraft.item.ShearsItem) {
                hasShears = true;
                break;
            }
        }
        if (!hasShears) {
            // 没剪刀就先做一把（2 铁锭）；做不出来才退化成杀羊
            if (VillageCraft.craft(world, village, worker, net.minecraft.item.Items.SHEARS, 1)) {
                return true;
            }
        }
        if (hasShears) {
            target.setSheared(true);
            int wool = 1 + world.random.nextInt(3);
            net.minecraft.entity.ItemEntity drop = new net.minecraft.entity.ItemEntity(world,
                    target.getX(), target.getY() + 1.0, target.getZ(),
                    new ItemStack(net.minecraft.item.Items.WHITE_WOOL, wool));
            world.spawnEntity(drop);
            VillageBreak.collectDrops(world, worker);
            if (VillageWork.AUDIT_HOUSE) {
                net.mca.MCA.LOGGER.info("[MCA/Supply] {} 剪羊毛 x{} @ {}", worker.getUuid(), wool,
                        target.getBlockPos().toShortString());
            }
            return true;
        }
        // chs.204：**绝不杀羊** —— 羊是羊毛的唯一来源，杀了就绝产（实测 5 只被杀后全世界只剩 1 只）。
        // 没剪刀也做不出来 → 放弃，等有铁了再做。
        if (VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Supply] {} 有羊但没剪刀，本轮放弃取毛", worker.getUuid());
        }
        return true;
    }

    /**
     * chs.204：让村民自己繁殖羊 —— 羊毛可持续的唯一办法。
     * 需要村里至少有 2 只成年羊；给它们上发情状态即可自然生小羊。
     */
    private static boolean breedSheep(ServerWorld world, Village village, VillagerEntityMCA worker) {
        java.util.List<net.minecraft.entity.passive.SheepEntity> adults = world.getEntitiesByClass(
                net.minecraft.entity.passive.SheepEntity.class,
                worker.getBoundingBox().expand(48.0),
                e -> e.isAlive() && !e.isBaby());
        if (adults.size() < 2) {
            return false;
        }
        net.minecraft.entity.passive.SheepEntity a = adults.get(0);
        net.minecraft.entity.passive.SheepEntity b = adults.get(1);
        if (a.isInLove() || b.isInLove()) {
            return false;
        }
        a.setLoveTicks(600);
        b.setLoveTicks(600);
        if (VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Supply] {} 让两只羊繁殖 @ {}", worker.getUuid(),
                    a.getBlockPos().toShortString());
        }
        return true;
    }

    /**
     * chs.138 工具自举：没有木头做镐时，找一个可徒手挖的原木，走过去挖掉。
     * 连续 3 次找不到/挖不动就冷却 60 秒，避免每 tick 重试。
     * @return true = 这一轮已经处理（走路或挖掘），调用方应 return
     */
    private static final java.util.Map<java.util.UUID, int[]> BOOTSTRAP_FAILS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<java.util.UUID, Long> BOOTSTRAP_COOLDOWN = new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean bootstrapWood(ServerWorld world, Village village, VillagerEntityMCA worker,
                                         VillageMaterials.Category need) {
        java.util.UUID id = worker.getUuid();
        Long until = BOOTSTRAP_COOLDOWN.get(id);
        if (until != null && world.getTime() < until) return false; // 冷却中，先干别的
        BlockPos log = findSource(world, village, worker, VillageMaterials.Category.WOOD);
        if (log == null) {
            int[] fails = BOOTSTRAP_FAILS.computeIfAbsent(id, k -> new int[1]);
            if (++fails[0] >= 3) {
                fails[0] = 0;
                BOOTSTRAP_COOLDOWN.put(id, world.getTime() + 1200L);
                if (VillageWork.AUDIT_HOUSE) {
                    net.mca.MCA.LOGGER.info("[MCA/Supply] {} cat={} 工具自举找不到木头，冷却 60s", id, need);
                }
            }
            return false;
        }
        if (VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Supply] {} cat={} 工具自举去砍树 target={}",
                    id, need, log.toShortString());
        }
        if (!reached(worker, log)) {
            worker.beginWork(world, log, approachTicks(worker, log)); // chs.159：暂停大脑 + 寻路（原来只 stopAllTasks，下一 tick 就被覆盖）；chs.204：按路程给控制权
            worker.approachGroundLevel(log);
            return true;
        }
        BOOTSTRAP_FAILS.put(id, new int[1]); // 到位就重置失败计数
        VillageBreak.mine(world, worker, log); // 原木徒手可挖、有掉落
        return true;
    }

    /**
     * chs.138：把背包第 i 格的料交给工地上的建造工（村库太远/不存在时的兜底）。
     * 交出去后建造工用 chs.137"任意建筑材料"兜底就能继续盖房。
     * @return true = 已交出
     */
    /** chs.146：把背包里的料卸在"缺这一类材料"的工地旁边（建造工会捡起地上的材料用）。 */
    private static boolean dropAtBuildSite(ServerWorld world, Village village, VillagerEntityMCA worker,
                                           VillageMaterials.Category category, Inventory pack, int slot) {
        VillageUpkeep.Build target = null;
        for (List<VillageUpkeep.Build> list : VillageUpkeep.buildsFor(world, village.getId())) {
            for (VillageUpkeep.Build build : list) {
                if (build.cleanup || !build.waitingMaterials) continue;
                if (build.needCategory != null && build.needCategory != category) continue;
                target = build;
                break;
            }
            if (target != null) break;
        }
        if (target == null) {
            // chs.158：没有"正好缺这一类"的工地时，退而求其次找**任何缺料的工地** ——
            // 建造工有 chs.137 的"任意建材顶替"，什么料都能用上，总比让采集工背着走强。
            for (List<VillageUpkeep.Build> list : VillageUpkeep.buildsFor(world, village.getId())) {
                for (VillageUpkeep.Build build : list) {
                    if (!build.cleanup && build.waitingMaterials) {
                        target = build;
                        break;
                    }
                }
                if (target != null) break;
            }
        }
        if (target == null) {
            if (VillageWork.AUDIT_HOUSE) {
                net.mca.MCA.LOGGER.info("[MCA/Supply] {} 没有可卸货的工地（cat={}）", worker.getUuid(), category);
            }
            return false;
        }
        net.minecraft.util.math.Vec3d center = net.minecraft.util.math.Vec3d.ofCenter(target.origin);
        if (worker.getPos().squaredDistanceTo(center) > 64) {
            // chs.204：按路程给控制权，不能一律 40 tick（走到一半会掉头）
            worker.beginWork(world, target.origin, approachTicks(worker, target.origin));
            worker.approachConstructionSite(target.origin);
            return true; // 正在走过去
        }
        ItemStack stack = pack.removeStack(slot);
        net.minecraft.util.ItemScatterer.spawn(world, center.x, center.y + 1.0, center.z, stack);
        if (VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Supply] {} 把 {} 卸在工地 {}", worker.getUuid(),
                    net.minecraft.registry.Registries.ITEM.getId(stack.getItem()), target.origin.toShortString());
        }
        return true;
    }

    private static boolean deliverToBuilder(ServerWorld world, Village village, VillagerEntityMCA worker, int slot) {
        ItemStack carried = worker.getInventory().getStack(slot);
        VillageMaterials.Category cat = null;
        for (VillageMaterials.Category c : VillageMaterials.Category.values()) {
            if (VillageMaterials.matches(carried, c)) { cat = c; break; }
        }
        if (cat == null && carried.getItem() instanceof net.minecraft.item.BlockItem blockItem) {
            cat = VillageMaterials.category(blockItem.getBlock().getDefaultState());
        }
        VillagerEntityMCA best = null, fallback = null;
        double bestDist = Double.MAX_VALUE, fallbackDist = Double.MAX_VALUE;
        for (List<VillageUpkeep.Build> list : VillageUpkeep.buildsFor(world, village.getId())) {
            for (VillageUpkeep.Build b : list) {
                if (b.builder == null || b.waitingMaterials && b.needCategory != cat) continue;
                if (!(world.getEntity(b.builder) instanceof VillagerEntityMCA builder)) continue;
                double d = worker.squaredDistanceTo(builder.getPos());
                // chs.168：优先喂"最接近完工"的工地（剩余方块最少），让房子能真正封顶，
                // 而不是把料撒给 3000 块的图书馆、每栋都卡在半截。
                int remaining = VillageBuilder.totalCount(b) - VillageBuilder.placedCount(b);
                double score = d + remaining * 4.0; // 剩余每多一块，等效多走 4 格
                // chs.138：优先交给正缺这类材料的工地；其余工地作兜底
                if (b.needCategory == cat && score < bestDist) {
                    bestDist = score;
                    best = builder;
                } else if (d < fallbackDist) {
                    fallbackDist = d;
                    fallback = builder;
                }
            }
        }
        if (best == null) best = fallback;
        if (best == null) return false;
        // chs.167：恢复"直接把料交给建造工"（不限制距离）。
        // 实测距离限制（chs.156）之后材料几乎送不到工地：采集工在大村庄里走不到建造工身边，
        // 材料永远卡在背包里 → 工地全部"缺料"。这里按"村民之间递东西"处理，优先交给缺这一类料的工地。
        // 修复（物品凭空消失）：原来直接 addStack(...) 把返回值丢掉 —— 建造工背包满时，
        // 整叠材料既不入库也不落地，直接从世界里蒸发。接住余量丢在采集工脚下。
        ItemStack handed = worker.getInventory().removeStack(slot);
        ItemStack rest = best.getInventory().addStack(handed);
        if (!rest.isEmpty()) {
            net.minecraft.util.ItemScatterer.spawn(world, worker.getX(), worker.getY() + 0.5, worker.getZ(), rest);
        }
        if (VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Supply] {} 转交材料给建造工 {}", worker.getUuid(), best.getUuid());
        }
        return true;
    }

    /** chs.138：背包里有造木镐的原料吗（原木/木板即可，VillageCraft 内部会把木板转成木棍）。 */
    private static boolean hasPickaxeMaterials(VillagerEntityMCA worker) {
        for (int i = 0; i < worker.getInventory().size(); i++) {
            ItemStack s = worker.getInventory().getStack(i);
            if (s.isEmpty()) continue;
            if (s.isIn(net.minecraft.registry.tag.ItemTags.PLANKS)
                    || s.isIn(net.minecraft.registry.tag.ItemTags.LOGS)) return true;
        }
        return false;
    }

    /** 这个类别的原料需要什么工具（镐/斧/铲）。 */
    private static boolean isToolFor(net.minecraft.item.ItemStack stack, VillageMaterials.Category category) {
        if (stack.isEmpty()) return false;
        if (stack.getMaxDamage() > 0 && stack.getDamage() >= stack.getMaxDamage()) return false;
        net.minecraft.item.Item item = stack.getItem();
        return switch (category) {
            case WOOD -> item instanceof net.minecraft.item.AxeItem;
            case EARTH, GLASS -> item instanceof net.minecraft.item.ShovelItem;
            default -> item instanceof net.minecraft.item.PickaxeItem;
        };
    }

    private static boolean hasToolFor(VillagerEntityMCA worker, VillageMaterials.Category category) {
        for (int i = 0; i < worker.getInventory().size(); i++) {
            if (isToolFor(worker.getInventory().getStack(i), category)) return true;
        }
        return isToolFor(worker.getMainHandStack(), category);
    }

    /** 每个采集工最近找到的原料点（60 秒内复用，避免每 10 秒重扫一遍）。 */
    private record Cached(BlockPos pos, VillageMaterials.Category category, long at) {}

    private static final java.util.Map<java.util.UUID, Cached> SOURCE_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * chs.207：**负缓存** —— "这个村、这一类材料，在已加载范围里确实找不到"。
     *
     * <p>原来 16 个采集工各自都会把 r=8..320 的环全扫一遍（每个格子都要 {@code regionAt} +
     * {@code getBuildingAt} 线性遍历 + 15 格列扫描），最坏 5 万格 × 上百次比较；
     * 附近资源被采空后所有人每 20 tick 重扫一次，把 TPS 拖死（实测"找不到原料" 363 次）。
     *
     * <p>现在一次扫描失败就按「村 id + 类别」记 30 秒，期间同村同类别直接返回 null，
     * 只让一个人去重新确认。资源出现了最多延迟 30 秒被发现，代价远小于 16 个人反复扫。
     */
    private static final java.util.Map<Long, Long> EMPTY_SCAN = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long EMPTY_SCAN_TTL = 600L;

    private static long emptyKey(int villageId, VillageMaterials.Category category) {
        return ((long) villageId << 8) | category.ordinal();
    }

    /**
     * chs.207：村界 / 房屋区域 / 建筑占位的**列级粗筛**，把 {@code ring} 里的两次线性遍历
     * （{@code HouseRegions.regionAt}、{@code village.getBuildingAt}，大村 47 栋楼 + 几十个区域）
     * 挡掉绝大多数候选列。
     *
     * <p>关键：**只做粗筛，不替代精确判定**。列不在任何占位的 XZ 投影里 → 一定不在区域/建筑里，
     * 直接跳过；列在投影里 → 仍然走原来的精确判定（区域和建筑都是三维盒子，Y 方向不能简化）。
     * 所以行为与原来完全一致，只是不再对"村外几万个显然无关的列"做线性扫描。
     *
     * <p>只在一次 {@link #findSource} 内部有效（每次缓存未命中重建一次）。
     */
    private static final class Occupancy {
        private final java.util.Set<Long> columns = new java.util.HashSet<>();

        Occupancy(Village village, HouseRegions regions) {
            if (village == null) {
                return; // 村没了：粗筛不排除任何列，退回精确判定
            }
            for (HouseRegions.Region region : regions.regions()) {
                mark(region.getMin(), region.getMax());
            }
            for (Building building : village.getBuildings().values()) {
                mark(building.getRawPos0(), building.getRawPos1());
            }
        }

        private void mark(BlockPos a, BlockPos b) {
            int minX = Math.min(a.getX(), b.getX()), maxX = Math.max(a.getX(), b.getX());
            int minZ = Math.min(a.getZ(), b.getZ()), maxZ = Math.max(a.getZ(), b.getZ());
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    columns.add(net.minecraft.util.math.ChunkPos.toLong(x, z));
                }
            }
        }

        /** 这一列是否可能落在房屋区域或建筑里（false = 一定不在，可以跳过精确判定）。 */
        boolean maybeOccupied(int x, int z) {
            return columns.contains(net.minecraft.util.math.ChunkPos.toLong(x, z));
        }
    }

    /**
     * chs.124 修复（实测：村庄 204×173 格，采集工一小时后仍没送来任何石头）：
     * 旧逻辑要求原料必须在**村界外**，而大村庄村界半径 100+，村界外基本都在未加载区块里
     * → 采集工永远找不到目标，工地永久缺料。
     *
     * <p>现在改成在**已加载**的 8~96 格里找：先找村界外，找不到再允许村界内
     * （排除房屋区域和建筑，别把别人家挖了）。每列从地表往下探 14 格（石头在地下）。
     */
    static BlockPos findSource(ServerWorld world, Village village, VillagerEntityMCA worker, VillageMaterials.Category category) {
        BlockPos base = worker.getBlockPos();
        Cached cached = SOURCE_CACHE.get(worker.getUuid());
        if (cached != null && cached.category() == category
                && world.getTime() - cached.at() < 1200
                // chs.204：缓存的目标必须还在附近。实测缓存会让村民跑去 500 格外的旧目标
                // （pos=-20,-563 却 target=52,-55），走到一半被工地拉回来，形成长距离往返。
                && cached.pos().getSquaredDistance(worker.getBlockPos()) <= 160 * 160
                && isSource(world.getBlockState(cached.pos()), category)) {
            return cached.pos();
        }
        // chs.207：负缓存 —— 这个村这一类材料刚被确认"已加载范围内找不到"，30 秒内不再重扫。
        // 16 个采集工原来每 20 tick 各扫一遍 r=8..320 的环（实测"找不到原料" 363 次）。
        // village 为 null（工地所在的村已经没了）时不做缓存，直接扫。
        long emptyKey = village == null ? Long.MIN_VALUE : emptyKey(village.getId(), category);
        if (village != null) {
            Long emptyUntil = EMPTY_SCAN.get(emptyKey);
            if (emptyUntil != null && world.getTime() < emptyUntil) {
                return null;
            }
        }
        long t0 = VillagePerf.start();
        HouseRegions regions = HouseRegions.get(world);
        Occupancy occupancy = new Occupancy(village, regions);
        int phase = Math.floorMod(worker.getUuid().hashCode(), 16);
        BlockPos result = null;
        // 第一遍：村界外
        // chs.197（实测：老村子周围的树被砍光了 → 采集工报"找不到原料"，工地永远缺木头）：
        // 搜索半径 96 → 160，让采集工愿意走远一点去砍树。
        for (int r = 8; r <= 320 && result == null; r += 4) {
            result = ring(world, village, regions, occupancy, base, category, r, true, phase);
        }
        // 第二遍：村界内（排除房屋区域/建筑）
        for (int r = 8; r <= 128 && result == null; r += 4) {
            result = ring(world, village, regions, occupancy, base, category, r, false, phase);
        }
        VillagePerf.end("findSource", t0);
        if (result != null) {
            SOURCE_CACHE.put(worker.getUuid(), new Cached(result, category, world.getTime()));
            if (village != null) {
                EMPTY_SCAN.remove(emptyKey);
            }
        } else if (village != null) {
            EMPTY_SCAN.put(emptyKey, world.getTime() + EMPTY_SCAN_TTL);
        }
        return result;
    }

    private static BlockPos ring(ServerWorld world, Village village, HouseRegions regions, BlockPos base,
                                 VillageMaterials.Category category, int r, boolean outsideBorder) {
        return ring(world, village, regions, new Occupancy(village, regions), base, category, r, outsideBorder, 0);
    }

    /**
     * chs.198 修复（用户反馈"村民经常一起呆在一个地方"）：
     * 原来所有采集工都从同一个方向扫环 → 全盯上同一棵树，几十个人一起往一个点走。
     * 现在按村民 UUID 把扫描起点旋转一个相位，每个人从不同方向开始找。
     *
     * <p>chs.207：先用 {@link Occupancy} 粗筛掉"一定不在房屋区域/建筑里"的列，
     * 只有粗筛命中的列才走原来的精确判定 —— 判定口径完全不变，省掉大部分线性遍历。
     */
    private static BlockPos ring(ServerWorld world, Village village, HouseRegions regions, Occupancy occupancy,
                                 BlockPos base, VillageMaterials.Category category, int r,
                                 boolean outsideBorder, int phase) {
        BlockPos highFallback = null;   // chs.204：实在没有矮目标时的兜底（高处的树）
        List<int[]> cells = new ArrayList<>();
        for (int dx = -r; dx <= r; dx += 2) {
            for (int dz = -r; dz <= r; dz += 2) {
                if (Math.abs(dx) != r && Math.abs(dz) != r) continue;
                cells.add(new int[]{dx, dz});
            }
        }
        if (phase != 0 && !cells.isEmpty()) {
            java.util.Collections.rotate(cells, Math.floorMod(phase * 7, cells.size()));
        }
        for (int[] cell : cells) {
            int dx = cell[0];
            int dz = cell[1];
            int x = base.getX() + dx;
            int z = base.getZ() + dz;
            if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;
            BlockPos probe = new BlockPos(x, base.getY(), z);
            if (outsideBorder && village.isWithinBorder(probe, 0)) continue;
            if (!outsideBorder && !village.isWithinBorder(probe, 0)) continue;
            // chs.207：粗筛未命中 → 这一列不可能在房屋区域或建筑里，省掉两次线性遍历。
            if (occupancy.maybeOccupied(x, z)) {
                if (regions.regionAt(probe) != null) continue;
                if (village.getBuildingAt(probe).isPresent()) continue;
            }
            BlockPos found = columnSource(world, x, z, category);
            if (found == null) continue;
            // chs.204：只挑"脚下 4 格以内"的目标。
            // 实测采集工一直往 y=75 的树走，而它站在 y=68 —— 垂直差 7 格，
            // 超过 VillageWork.canWork 的 6 格上限，走到树下也永远挖不动。
            if (found.getY() - base.getY() <= 4) return found;
            if (highFallback == null) highFallback = found;
        }
        if (highFallback != null) return highFallback;
        return null;
    }

    /** 在 (x,z) 这一列从地表往下找 14 格，返回第一个属于该类的方块。 */
    private static BlockPos columnSource(ServerWorld world, int x, int z, VillageMaterials.Category category) {
        int top = world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z);
        BlockPos firstSolid = null;
        BlockPos lowestWood = null;   // chs.204：这一列最低的原木（树干底部，村民够得着）
        for (int dy = 0; dy >= -14; dy--) {
            int y = top + dy;
            if (y < world.getBottomY()) break;
            BlockPos pos = new BlockPos(x, y, z);
            BlockState state = world.getBlockState(pos);
            if (state.isAir()) continue;
            if (firstSolid == null) firstSolid = pos;
            // chs.136：只返回村民**站得到、够得着**的方块（暴露在空气/树叶旁边）
            if (isSource(state, category) && exposed(world, pos)) {
                // chs.204：木头要取**最低**的那一格。原来从树顶往下扫、命中就返回，
                // 拿到的是 y=77 的树冠原木，村民站在 y=68 够不到（垂直差 9 格），
                // 于是永远"前往"同一棵树却一格都挖不掉（实测 2 分钟 0 次挖掘）。
                if (category == VillageMaterials.Category.WOOD) {
                    lowestWood = pos;
                    continue;
                }
                return pos;
            }
        }
        // chs.204：木头优先返回最低的那一格（树干底部），别返回树冠那格
        if (lowestWood != null) return lowestWood;
        // chs.138：石头/铁矿/沙子都在地表以下（草/土覆盖）。地表那块"第一固体"虽然不是目标类别，
        // 但挖掉它下一轮就能往下够一格 —— 逐层下挖直到目标露出。仅当目标在 8 格以内才这么做，
        // 否则村民站着够不到，白挖。挖出来的草/土 instanceof BlockItem，gather() 会当建材入库。
        if (firstSolid != null && exposed(world, firstSolid)) {
            for (int dy = 1; dy <= 8; dy++) {
                BlockPos below = firstSolid.down(dy);
                if (below.getY() < world.getBottomY()) break;
                if (isSource(world.getBlockState(below), category)) {
                    return firstSolid;
                }
            }
        }
        return null;
    }

    /** 这一格是否暴露（上方或某个水平邻居是空气/树叶）——否则村民够不到。 */
    private static boolean exposed(ServerWorld world, BlockPos pos) {
        BlockState up = world.getBlockState(pos.up());
        if (up.isAir() || up.getBlock() instanceof net.minecraft.block.LeavesBlock) {
            return true;
        }
        for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            BlockState side = world.getBlockState(pos.offset(d));
            if (side.isAir() || side.getBlock() instanceof net.minecraft.block.LeavesBlock) {
                return true;
            }
        }
        return false;
    }
}
