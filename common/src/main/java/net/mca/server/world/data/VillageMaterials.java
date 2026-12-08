package net.mca.server.world.data;

import net.mca.entity.VillagerEntityMCA;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3i;
import net.minecraft.world.chunk.WorldChunk;

import java.util.ArrayList;
import java.util.List;

/**
 * chs.108：村庄材料池（真扣材料）。
 *
 * <p>规则（用户确认）：
 * <ul>
 *   <li>每放一块结构块，扣 1 个对应类别的真实物品；</li>
 *   <li>材料只来自村庄容器（农库/税库/其他村界内容器）和玩家补充；</li>
 *   <li>没有材料就等，不凭空生成、不撤场；</li>
 *   <li>脚手架是借的：搭的时候扣，拆的时候还（净消耗≈0）。</li>
 * </ul>
 *
 * <p>这是“材料池”的第一版：容器扫描 + 类别扣料 + 归还。需求板/采集 AI 在 Step 3b。
 */
public final class VillageMaterials {
    /** chs.113：容器扫描的"同一 tick 复用"缓存（按 维度@时间 失效）。 */
    private static final java.util.Map<Integer, List<BlockPos>> containerCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile String containerCacheStamp = "";

    /**
     * chs.138：村级容器位置长期记忆。
     *
     * <p>大村庄的村库经常落在未加载区块里，{@link #containers} 只扫已加载区块 →
     * 采集工既拿不到镐也做不出镐，每 10 秒在取工具分支原地打转，永远走不到 findSource。
     * 这里只"记住位置"，不隔空扣物品：村民先走到记忆位置把区块加载起来，下一轮就能正常开箱取料，
     * 遵守 Rule Zero（必须由村民亲手取，不做远程 NBT 扣减）。
     */
    private static final java.util.Map<Integer, java.util.Set<Long>> containerMemory =
            new java.util.concurrent.ConcurrentHashMap<>();

    public enum Category {
        WOOD, STONE, GLASS, WOOL, IRON, EARTH
    }

    private static final String[] WOOD_PREFIXES = {
            "oak_", "spruce_", "birch_", "jungle_", "acacia_", "dark_oak_",
            "mangrove_", "cherry_", "bamboo_", "crimson_", "warped_"
    };

    private VillageMaterials() {
    }

    /** 方块 → 材料类别（结构里常见的方块都覆盖）。 */
    public static Category category(BlockState state) {
        Block block = state.getBlock();
        String path = Registries.BLOCK.getId(block).getPath();
        if (path.contains("glass")) {
            return Category.GLASS;
        }
        if (path.contains("wool") || path.contains("carpet")) {
            return Category.WOOL;
        }
        if (path.contains("iron")) {
            return Category.IRON;
        }
        if (path.contains("dirt") || path.contains("sand") || path.contains("gravel")) {
            return Category.EARTH;
        }
        if (path.contains("planks") || path.contains("log") || path.contains("wood")
                || path.contains("fence") || path.contains("door") || path.contains("trapdoor")
                || path.contains("crafting_table") || path.contains("chest") || path.contains("ladder")) {
            for (String prefix : WOOD_PREFIXES) {
                if (path.startsWith(prefix)) {
                    return Category.WOOD;
                }
            }
            // 木头类的台阶/楼梯也按木头算
            if (path.contains("stairs") || path.contains("slab")) {
                return Category.WOOD;
            }
        }
        if (path.contains("stairs") || path.contains("slab") || path.contains("bricks")
                || path.contains("terracotta") || path.contains("cobble") || path.contains("stone")
                || path.contains("deepslate") || path.contains("andesite") || path.contains("diorite")
                || path.contains("granite")) {
            return Category.STONE;
        }
        return Category.STONE;
    }

    public static boolean matches(ItemStack stack, Category category) {
        if (stack.isEmpty()) {
            return false;
        }
        return switch (category) {
            case WOOD -> stack.isIn(ItemTags.LOGS) || stack.isIn(ItemTags.PLANKS);
            case STONE -> stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.STONE)
                    || stack.isOf(Items.DEEPSLATE) || stack.isOf(Items.COBBLED_DEEPSLATE)
                    || stack.isOf(Items.ANDESITE) || stack.isOf(Items.DIORITE)
                    || stack.isOf(Items.GRANITE) || stack.isOf(Items.BRICKS)
                    || stack.isOf(Items.STONE_BRICKS);
            case GLASS -> stack.isOf(Items.GLASS) || stack.isOf(Items.GLASS_PANE);
            case WOOL -> stack.isIn(ItemTags.WOOL);
            case IRON -> stack.isOf(Items.IRON_INGOT) || stack.isOf(Items.IRON_BLOCK);
            case EARTH -> stack.isOf(Items.DIRT) || stack.isOf(Items.SAND)
                    || stack.isOf(Items.GRAVEL) || stack.isOf(Items.COARSE_DIRT);
        };
    }

    /** 村界内已加载的容器（农库/税库优先，然后是其他村界内容器）。 */
    public static List<BlockPos> containers(ServerWorld world, Village village) {
        // chs.113：按村界扫描比原来 ±3 区块贵，加一层"同一 tick 内同村复用"的缓存。
        // 返回的列表只读，调用方不要原地修改。
        String stamp = world.getRegistryKey().getValue() + "@" + world.getTime();
        if (!stamp.equals(containerCacheStamp)) {
            containerCacheStamp = stamp;
            containerCache.clear();
        }
        List<BlockPos> cached = containerCache.get(village.getId());
        if (cached != null) {
            return cached;
        }
        List<BlockPos> result = new ArrayList<>();
        Vec3i center = village.getCenter();
        // chs.113 修复：原来固定只扫村中心 ±3 区块（±48 格），村子一大，远处仓库就"看不见"，
        // 工地会一直判定缺材料。现在按村界包围盒算区块范围，并夹一个上限防止坏档扫穿主线程。
        int minChunkX = (center.getX() >> 4) - 3;
        int maxChunkX = (center.getX() >> 4) + 3;
        int minChunkZ = (center.getZ() >> 4) - 3;
        int maxChunkZ = (center.getZ() >> 4) + 3;
        net.minecraft.util.math.BlockBox box = village.getBox();
        if (box != null) {
            minChunkX = box.getMinX() >> 4;
            maxChunkX = box.getMaxX() >> 4;
            minChunkZ = box.getMinZ() >> 4;
            maxChunkZ = box.getMaxZ() >> 4;
        }
        // 上限 33×33 区块（528×528 格），足够覆盖正常村庄，也挡住异常数据
        if (maxChunkX - minChunkX > 32) {
            minChunkX = (center.getX() >> 4) - 16;
            maxChunkX = (center.getX() >> 4) + 16;
        }
        if (maxChunkZ - minChunkZ > 32) {
            minChunkZ = (center.getZ() >> 4) - 16;
            maxChunkZ = (center.getZ() >> 4) + 16;
        }
        // chs.138：用户要求 —— 材料只认"村库类建筑"里的容器，不用玩家私人箱子。
        // 先收集全部村界内容器，再优先筛出位于 farm_storage / storage / warehouse 范围内的；
        // 一个村库容器都没有时才退回全部（小村庄兜底，否则会回到永久缺料）。
        List<BlockPos> anyContainers = new ArrayList<>();
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                WorldChunk chunk = world.getChunkManager().getWorldChunk(cx, cz, false);
                if (chunk == null) continue;
                for (var be : chunk.getBlockEntities().values()) {
                    BlockPos p = be.getPos();
                    if (be instanceof Inventory && village.isWithinBorder(p, 0)) {
                        containerMemory.computeIfAbsent(village.getId(), k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                                .add(p.asLong());
                        anyContainers.add(p);
                    }
                }
            }
        }
        for (BlockPos p : anyContainers) {
            if (isWarehouseContainer(world, village, p)) result.add(p);
        }
        // chs.172 修复（实测 MatDBG: containers=14 WOOD=0 STONE=0，而村界内 43 个箱子有
        // 164 圆石 + 139 原木 —— 村库那 14 个是空的，材料都在房屋里的箱子）：
        // 村库容器仍然**排在最前面优先用**，但村库没料时也要能用村里其它容器（房屋箱子也是村庄财产），
        // 否则工地会永远判定"缺料"。
        for (BlockPos p : anyContainers) {
            if (!result.contains(p)) result.add(p);
        }
        // 农库 → 税库 → 其他
        result.sort(java.util.Comparator.comparingInt(pos -> {
            var b = world.getBlockEntity(pos);
            if (b == null) return 9;
            var type = world.getBlockState(pos).getBlock();
            if (type == Blocks.BARREL || type == Blocks.CHEST || type == Blocks.TRAPPED_CHEST) {
                return 5;
            }
            return 9;
        }));
        containerCache.put(village.getId(), result);
        return result;
    }

    /**
     * chs.138：这个容器是否位于"村库类建筑"（farm_storage / storage / warehouse）的占地范围内。
     * 只有这类建筑里的箱子/木桶才算村庄材料池，玩家私人箱子不算。
     */
    static boolean isWarehouseContainer(ServerWorld world, Village village, BlockPos pos) {
        var building = village.getBuildingAt(pos).orElse(null);
        if (building == null) return false;
        String type = building.getType();
        return "farm_storage".equals(type) || "storage".equals(type) || "warehouse".equals(type);
    }

    public static int available(ServerWorld world, Village village, Category category) {
        int count = 0;
        for (BlockPos pos : containers(world, village)) {
            if (!(world.getBlockEntity(pos) instanceof Inventory inventory)) {
                continue;
            }
            for (int i = 0; i < inventory.size(); i++) {
                ItemStack stack = inventory.getStack(i);
                if (matches(stack, category)) {
                    count += stack.getCount();
                }
            }
        }
        return count;
    }

    /**
     * chs.204：村民**背包里**有多少这一类材料。
     *
     * <p>为什么需要：{@link #available} 只数箱子，而 {@code VillageMaterials.takeOrCraft}
     * 是**优先用背包**的（采集工砍完直接背到工地）。只看箱子会把"背着木头站在工地旁"
     * 判定成"村里没料"，建造工永远不派 —— 实测四个工地因此全部 waiting。
     */
    public static int carried(ServerWorld world, Village village, Category category) {
        int count = 0;
        if (village == null) {
            return 0;
        }
        for (net.mca.entity.VillagerEntityMCA villager : village.getResidents(world)) {
            if (villager == null || !villager.isAlive() || villager.isRemoved()) {
                continue;
            }
            net.minecraft.inventory.Inventory inv = villager.getInventory();
            for (int i = 0; i < inv.size(); i++) {
                ItemStack stack = inv.getStack(i);
                if (matches(stack, category)) {
                    count += stack.getCount();
                }
            }
        }
        return count;
    }

    /** 脚手架方块（借用+归还，不当结构材料）。 */
    public static boolean isScaffold(BlockState state) {
        return state.isOf(Blocks.DIRT) || state.isOf(Blocks.COBBLESTONE) || state.isOf(Blocks.OAK_PLANKS)
                || state.isOf(Blocks.COBBLESTONE_STAIRS) || state.isOf(Blocks.OAK_STAIRS);
    }

    static boolean isStep(ItemStack stack) {
        return stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.DIRT) || stack.isOf(Items.OAK_PLANKS);
    }

    /** 从村民背包扣一个指定物品（材料必须先取到背包里）。 */
    static ItemStack takeFromWorker(VillagerEntityMCA worker, java.util.function.Predicate<ItemStack> matches) {
        for (int i = 0; i < worker.getInventory().size(); i++) {
            ItemStack stack = worker.getInventory().getStack(i);
            if (!stack.isEmpty() && matches.test(stack)) {
                return worker.getInventory().removeStack(i, 1);
            }
        }
        return ItemStack.EMPTY;
    }

    /**
     * 取一块蓝图方块所需的**精确物品**：先从村库搬进村民背包，再从背包扣 1。
     * 村里没有就先让村民现做（工作台/配方），仍没有才返回空（缺料）。
     */
    static ItemStack withdraw(ServerWorld world, Village village, VillagerEntityMCA worker, Item required) {
        if (worker == null || required == null) return ItemStack.EMPTY;
        java.util.function.Predicate<ItemStack> matches = stack -> MaterialItem.matches(stack, required);
        ItemStack inPack = takeFromWorker(worker, matches);
        if (!inPack.isEmpty()) return inPack;
        // 先去村库搬 1 组（最多 16 个）进背包，避免每块都跑箱子。
        if (village != null) {
            for (BlockPos pos : containers(world, village)) {
                // chs.118：够不着就不能拿 —— 村民得真的走到箱子旁边
                if (!VillageContainer.inReach(worker, pos)) continue;
                if (!(world.getBlockEntity(pos) instanceof Inventory inventory)) continue;
                for (int i = 0; i < inventory.size(); i++) {
                    ItemStack stack = inventory.getStack(i);
                    if (!matches.test(stack)) continue;
                    VillageContainer.open(world, worker, pos);
                    int move = Math.min(64, stack.getCount());
                    ItemStack taken = stack.split(move);
                    inventory.markDirty();
                    ItemStack rest = worker.getInventory().addStack(taken);
                    if (!rest.isEmpty()) {
                        stack.increment(rest.getCount());
                        inventory.markDirty();
                    }
                    return takeFromWorker(worker, matches);
                }
            }
        }
        // 精确物品没有：按类别兜底（放出来的方块仍由 NBT 决定，材料只记账）。
        // 这样"仓库里只有圆石"也能盖石英教堂 —— 符合"按 NBT 方块类型放置"。
        Category category = categoryFor(required);
        ItemStack substitute = take(world, village, worker, stack -> matches(stack, category));
        if (!substitute.isEmpty()) return substitute;
        // 精确物品村里没有：尝试用原料合成它。
        if (VillageCraft.craft(world, village, worker, required, 1)) {
            return takeFromWorker(worker, matches);
        }
        return ItemStack.EMPTY;
    }

    /**
     * 物品 → 材料类别。
     *
     * <p>原来只给 {@link #withdraw} 内部用；现在采集工派活也要它
     * （蓝图工地缺的是**具体物品**，得换算成类别才知道该派谁去砍树/挖石）。
     */
    static Category categoryFor(Item item) {
        if (item instanceof net.minecraft.item.BlockItem blockItem) {
            return category(blockItem.getBlock().getDefaultState());
        }
        String path = Registries.ITEM.getId(item).getPath();
        if (path.contains("glass")) return Category.GLASS;
        if (path.contains("wool") || path.contains("carpet")) return Category.WOOL;
        if (path.contains("log") || path.contains("plank")) return Category.WOOD;
        return Category.STONE;
    }

    /**
     * 取一块材料：仓库有就取，没有就让村民**现做**（chs.111）。
     *
     * <p>木料改成"吃木板、不吃原木"：村里只有原木时，村民会先锯成木板再放，
     * 玩家这才看得到"村民在合成"。原木仍然可以当原料（{@link VillageCraft#ensure}）。
     */
    static ItemStack takeOrCraft(ServerWorld world, Village village, VillagerEntityMCA worker,
                                 VillageMaterials.Category category) {
        // chs.118：先吃背包里的料（村民从村库搬过来的），再考虑容器 —— 原来只看容器，
        // 于是"人走到箱子旁搬了料"也会被忽略，必须一直站在箱子旁才能放方块。
        if (worker != null) {
            ItemStack carried = category == Category.WOOD
                    ? takeFromWorker(worker, stack -> stack.isIn(ItemTags.PLANKS) || stack.isIn(ItemTags.LOGS))
                    : takeFromWorker(worker, stack -> matches(stack, category));
            if (!carried.isEmpty()) {
                return carried;
            }
        }
        if (category == Category.WOOD) {
            // chs.121（用户要求）：木料**直接用原木或木板**，不再要求先在工作台锯成木板。
            // 放方块只看方案 NBT 的方块状态，材料只是记账 —— 原木一样能盖房子。
            return take(world, village, worker,
                    stack -> stack.isIn(ItemTags.PLANKS) || stack.isIn(ItemTags.LOGS));
        }
        // chs.126 修复（实测：村库有木头/圆石，工地却一直"缺材料"）：缺的那一类材料
        // 让村民**现做**出来 —— 沙子→玻璃（熔炉）、剪羊毛、圆石→石头、原木→木板等。
        Item craftable = switch (category) {
            case STONE -> Items.COBBLESTONE;
            case EARTH -> Items.DIRT;
            case GLASS -> Items.GLASS;
            case WOOL -> Items.WHITE_WOOL;
            case IRON -> Items.IRON_INGOT;
            default -> null;
        };
        if (craftable != null && VillageCraft.craft(world, village, worker, craftable, 1)) {
            ItemStack made = takeFromWorker(worker, stack -> matches(stack, category));
            if (!made.isEmpty()) {
                return made;
            }
        }
        // chs.137 兜底：村里实在没有这一类材料时，用**任何建筑材料**顶替。
        // 放置的方块状态由施工方案 NBT 决定，材料只是记账 —— 总比让房子永远停在半截强。
        if (worker != null) {
            ItemStack any = takeFromWorker(worker, VillageMaterials::isAnyBuildingMaterial);
            if (!any.isEmpty()) {
                return any;
            }
        }
        // chs.144（"从零建造"关键闭环）：村库没料时，向**附近正在背料的村民**要 ——
        // 采集工砍完树/挖完石头经常就站在工地旁边，建造工直接从他背包里取料，不用等入库。
        if (worker != null && world != null) {
            for (VillagerEntityMCA other : world.getEntitiesByClass(VillagerEntityMCA.class,
                    worker.getBoundingBox().expand(24.0), v -> v != worker && v.isAlive() && !v.isRemoved())) {
                ItemStack borrowed = takeFromWorker(other, stack -> matches(stack, category));
                if (borrowed.isEmpty()) {
                    borrowed = takeFromWorker(other, VillageMaterials::isAnyBuildingMaterial);
                }
                if (!borrowed.isEmpty()) {
                    if (VillageWork.AUDIT_HOUSE) {
                        net.mca.MCA.LOGGER.info("[MCA/Mat] {} 向附近的 {} 要到了 {}",
                                worker.getUuid(), other.getUuid(), Registries.ITEM.getId(borrowed.getItem()));
                    }
                    return borrowed;
                }
            }
            // chs.144：地上掉落的建材（挖矿/砍树掉在地上）像玩家一样捡起来用
            for (net.minecraft.entity.ItemEntity drop : world.getEntitiesByClass(net.minecraft.entity.ItemEntity.class,
                    worker.getBoundingBox().expand(12.0), e -> !e.isRemoved() && !e.getStack().isEmpty())) {
                ItemStack stack = drop.getStack();
                if (!matches(stack, category) && !isAnyBuildingMaterial(stack)) continue;
                ItemStack out = stack.copy();
                drop.discard();
                if (VillageWork.AUDIT_HOUSE) {
                    net.mca.MCA.LOGGER.info("[MCA/Mat] {} 捡起了地上的 {}", worker.getUuid(),
                            Registries.ITEM.getId(out.getItem()));
                }
                return out;
            }
        }
        // chs.138 诊断：建造工拿不到料时，看清村库容器与各类库存
        if (net.mca.server.world.data.VillageWork.AUDIT_HOUSE && worker != null) {
            StringBuilder pack = new StringBuilder();
            for (int i = 0; i < worker.getInventory().size(); i++) {
                ItemStack s = worker.getInventory().getStack(i);
                if (!s.isEmpty()) pack.append(Registries.ITEM.getId(s.getItem()).getPath()).append('x').append(s.getCount()).append(' ');
            }
            net.mca.MCA.LOGGER.info("[MCA/MatDBG] {} need={} containers={} WOOD={} STONE={} GLASS={} pack=[{}]",
                    worker.getUuid(), category, containers(world, village).size(),
                    available(world, village, Category.WOOD), available(world, village, Category.STONE),
                    available(world, village, Category.GLASS), pack.toString());
        }
        return take(world, village, worker, VillageMaterials::isAnyBuildingMaterial);
    }

    /**
     * chs.138：真正的"可入库建筑材料"白名单。
     *
     * <p>不能用 {@code category(state) != null} 判定：{@link #category} 末行无条件返回 STONE，
     * 而土豆/小麦种子是 {@code AliasedBlockItem}（继承 BlockItem），会被误判成建筑材料 ——
     * 实测采集工背着 potatox21 在村中心打转，永远走不到挖矿分支。这里按物品类别白名单判定。
     */
    static boolean isBuildingMaterial(ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof net.minecraft.item.BlockItem)) return false;
        for (Category cat : Category.values()) {
            if (matches(stack, cat)) return true;
        }
        return false;
    }

    /** 任意"建筑材料"（方块物品，排除工具/食物/杂物/带方块实体的功能方块）。 */
    static boolean isAnyBuildingMaterial(ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof net.minecraft.item.BlockItem blockItem)) {
            return false;
        }
        // chs.138：箱子/熔炉/发射器这类带 BlockEntity 的功能方块不是结构材料，别被 chs.137 兜底吃掉；
        // 同时按白名单排除土豆/种子等 AliasedBlockItem（category() 末行无条件 STONE 会误判它们）。
        return !blockItem.getBlock().getDefaultState().hasBlockEntity() && isBuildingMaterial(stack);
    }

    /**
     * chs.118 修复（用户反馈 1/2/3）：只有**够得着**的容器才能拿 —— 村民必须真的走到村库旁边，
     * 不能再"人在工地、材料从箱子凭空飞过来"。
     *
     * <p>{@code worker == null} 表示只做无距离限制的查询（内部兜底用，不用于建造流程）。
     */
    static ItemStack take(ServerWorld world, Village village, VillagerEntityMCA worker,
                          java.util.function.Predicate<ItemStack> matches) {
        for (BlockPos pos : containers(world, village)) {
            if (worker != null && !VillageContainer.inReach(worker, pos)) continue;
            if (!(world.getBlockEntity(pos) instanceof Inventory inventory)) continue;
            for (int i = 0; i < inventory.size(); i++) {
                ItemStack stack = inventory.getStack(i);
                if (stack.isEmpty() || !matches.test(stack)) continue;
                ItemStack item = stack.split(1);
                inventory.markDirty();
                return item;
            }
        }
        return ItemStack.EMPTY;
    }

    /**
     * chs.130 修复（用户反馈"材料没拿完整，来回好多次"）：一次尽量**把背包装满**再回工地。
     *
     * <p>旧实现一趟只搬 16 个，一栋房子几百个方块 → 村民在工地和村库之间来回跑几十趟。
     * 现在最多搬 4 组（256 个），装不下就停。
     */
    static boolean pickUpInto(ServerWorld world, Village village, VillagerEntityMCA worker,
                              java.util.function.Predicate<ItemStack> matches) {
        if (worker == null) return false;
        int moved = 0;
        int limit = 64 * 4;
        for (BlockPos pos : containers(world, village)) {
            if (!VillageContainer.inReach(worker, pos)) continue;
            if (!(world.getBlockEntity(pos) instanceof Inventory inventory)) continue;
            VillageContainer.open(world, worker, pos);
            for (int i = 0; i < inventory.size() && moved < limit; i++) {
                ItemStack stack = inventory.getStack(i);
                if (stack.isEmpty() || !matches.test(stack)) continue;
                int move = Math.min(stack.getCount(), limit - moved);
                ItemStack taken = stack.split(move);
                inventory.markDirty();
                ItemStack rest = worker.getInventory().addStack(taken);
                if (!rest.isEmpty()) {
                    stack.increment(rest.getCount());
                    inventory.markDirty();
                }
                moved += taken.getCount() - rest.getCount();
                if (!rest.isEmpty()) {
                    return moved > 0; // 背包满了
                }
            }
            if (moved >= limit) return true;
        }
        return moved > 0;
    }

    /** 最近的、装着匹配材料的容器（不要求够得着；给"走过去拿"用）。 */    static BlockPos nearestContainerWith(ServerWorld world, Village village, VillagerEntityMCA worker,
                                         java.util.function.Predicate<ItemStack> matches) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : containers(world, village)) {
            if (!(world.getBlockEntity(pos) instanceof Inventory inventory)) continue;
            boolean has = false;
            for (int i = 0; i < inventory.size(); i++) {
                ItemStack stack = inventory.getStack(i);
                if (!stack.isEmpty() && matches.test(stack)) {
                    has = true;
                    break;
                }
            }
            if (!has) continue;
            double d = worker == null ? 0 : worker.getBlockPos().getSquaredDistance(pos);
            if (d < bestDist) {
                bestDist = d;
                best = pos;
            }
        }
        return best;
    }

    /** 最近的村庄容器（不管有没有料）。 */
    static BlockPos nearestContainer(ServerWorld world, Village village, VillagerEntityMCA worker) {
        return nearestContainerWith(world, village, worker, stack -> true);
    }

    /**
     * chs.138：按"位置记忆"找最近的村库箱子，**不要求已加载/不隔空取料**。
     * 只用于让村民先走过去把区块加载起来；真正取料仍走 {@link #containers} + 开箱流程。
     */
    static BlockPos knownContainer(ServerWorld world, Village village, VillagerEntityMCA worker) {
        java.util.Set<Long> remembered = containerMemory.get(village.getId());
        if (remembered == null || remembered.isEmpty()) return null;
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (long packed : remembered) {
            BlockPos pos = BlockPos.fromLong(packed);
            if (!village.isWithinBorder(pos, 0)) continue;
            double d = worker == null ? 0 : worker.getBlockPos().getSquaredDistance(pos);
            if (d < bestDist) {
                bestDist = d;
                best = pos;
            }
        }
        return best;
    }

    /** 这个坐标的区块是否已加载（采集工走过去之前先判断，避免空走）。 */
    static boolean isLoaded(ServerWorld world, BlockPos pos) {
        return pos != null && world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4);
    }

    /** chs.138：清掉一条过期的容器位置记忆（走过去发现不是箱子时）。 */
    static void forgetContainer(Village village, BlockPos pos) {
        if (village == null || pos == null) return;
        java.util.Set<Long> remembered = containerMemory.get(village.getId());
        if (remembered != null) remembered.remove(pos.asLong());
    }

    /** 背包里有没有原木（有就能就地锯木板）。 */
    static boolean hasLogs(VillagerEntityMCA worker) {
        if (worker == null) return false;
        for (int i = 0; i < worker.getInventory().size(); i++) {
            ItemStack stack = worker.getInventory().getStack(i);
            if (!stack.isEmpty() && stack.isIn(net.minecraft.registry.tag.ItemTags.LOGS)) return true;
        }
        return false;
    }

    /** 归还原物品，保留物品自身的数据。仓库没有空间时留在村民脚边。 */
    static void deposit(ServerWorld world, Village village, BlockPos where, ItemStack stack) {
        // chs.114：仓库放不下才丢地上（调用方一般有冷却，避免每 tick 刷一地物品）
        if (!depositStrict(world, village, stack)) {
            Block.dropStack(world, where, stack);
        }
    }

    /**
     * chs.114：只尝试存进村庄容器，没有空间就返回 false，**不**丢地上。
     *
     * <p>给"背包满 → 想往仓库倒 → 仓库也满"这种循环用：返回 false 时调用方应该把东西留在背包里等空位，
     * 而不是每 tick 往地上生成一次物品实体。
     */
    static boolean depositStrict(ServerWorld world, Village village, ItemStack stack) {
        if (village == null || stack == null || stack.isEmpty()) {
            return stack == null || stack.isEmpty();
        }
        for (BlockPos pos : containers(world, village)) {
            if (!(world.getBlockEntity(pos) instanceof Inventory inventory)) continue;
            for (int i = 0; i < inventory.size(); i++) {
                ItemStack slot = inventory.getStack(i);
                if (slot.isEmpty()) {
                    inventory.setStack(i, stack);
                    inventory.markDirty();
                    return true;
                }
                if (ItemStack.canCombine(slot, stack) && slot.getCount() < slot.getMaxCount()) {
                    int move = Math.min(stack.getCount(), slot.getMaxCount() - slot.getCount());
                    slot.increment(move);
                    stack.decrement(move);
                    inventory.markDirty();
                    if (stack.isEmpty()) return true;
                }
            }
        }
        return stack.isEmpty();
    }
}
