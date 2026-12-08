package net.mca.server.world.data;

import net.mca.entity.VillagerEntityMCA;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.recipe.AbstractCookingRecipe;
import net.minecraft.recipe.CraftingRecipe;
import net.minecraft.recipe.Ingredient;
import net.minecraft.recipe.RecipeManager;
import net.minecraft.recipe.RecipeType;
import net.minecraft.recipe.StonecuttingRecipe;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * chs.141（P1）：村民的**通用合成** —— 不再写死配方表，直接查原版 {@link RecipeManager}，
 * 所以"注册表里任何可合成物"村民都能做。
 *
 * <h2>玩家式规则</h2>
 * <ul>
 *   <li>2×2 以内（≤4 个原料）可以徒手合成；超过 4 个原料必须站在**工作台**旁；</li>
 *   <li>熔炼必须在**熔炉/高炉/烟熏炉**旁，且要消耗燃料（煤/木炭/木头…按原版燃料表）；</li>
 *   <li>切石必须在**切石机**旁；</li>
 *   <li>缺中间产物（木板/木棍/砖…）时递归合成（最多 3 层）。</li>
 * </ul>
 */
final class VillageWorkstations {
    private VillageWorkstations() {
    }

    // —————————————————— 工作站 ——————————————————

    enum Station {
        CRAFTING_TABLE(Blocks.CRAFTING_TABLE),
        FURNACE(Blocks.FURNACE, Blocks.BLAST_FURNACE, Blocks.SMOKER),
        STONECUTTER(Blocks.STONECUTTER),
        SMITHING_TABLE(Blocks.SMITHING_TABLE),
        ANVIL(Blocks.ANVIL, Blocks.CHIPPED_ANVIL, Blocks.DAMAGED_ANVIL),
        ENCHANTING_TABLE(Blocks.ENCHANTING_TABLE),
        LOOM(Blocks.LOOM),
        CARTOGRAPHY_TABLE(Blocks.CARTOGRAPHY_TABLE),
        FLETCHING_TABLE(Blocks.FLETCHING_TABLE),
        BREWING_STAND(Blocks.BREWING_STAND),
        GRINDSTONE(Blocks.GRINDSTONE);

        final Block[] blocks;

        Station(Block... blocks) {
            this.blocks = blocks;
        }

        boolean matches(BlockState state) {
            for (Block b : blocks) {
                if (state.isOf(b)) return true;
            }
            return false;
        }
    }

    /** 村庄 → 工作站位置缓存（60 秒有效）。 */
    private record Scan(long at, Map<Station, BlockPos> found) {}

    private static final Map<Integer, Scan> CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 找村里某个工作站（缓存 60 秒）。扫描村中心 ±40 格、上下 16 格内的已加载区块。
     *
     * <p>chs.207：缓存 30 秒 → 60 秒，并加耗时统计。原来的扫描是 81×81×25 ≈ 16.4 万次
     * {@code getBlockState}，每个村每 30 秒一次；工位（工作台/熔炉/切石机）不会凭空消失，
     * 60 秒完全够用。真正的失效场景是玩家把工作台拆了，代价是村民多等 30 秒。
     */
    static BlockPos station(ServerWorld world, Village village, Station station) {
        Scan cached = CACHE.get(village.getId());
        if (cached != null && world.getTime() - cached.at() < 1200) {
            return cached.found().get(station);
        }
        long t0 = VillagePerf.start();
        Map<Station, BlockPos> found = new EnumMap<>(Station.class);
        BlockPos center = new BlockPos(village.getCenter());
        BlockPos.Mutable mut = new BlockPos.Mutable();
        for (int dx = -40; dx <= 40; dx++) {
            for (int dz = -40; dz <= 40; dz++) {
                int x = center.getX() + dx;
                int z = center.getZ() + dz;
                if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int dy = -8; dy <= 16; dy++) {
                    int y = center.getY() + dy;
                    if (y < world.getBottomY() || y > world.getTopY()) continue;
                    BlockState st = world.getBlockState(mut.set(x, y, z));
                    if (st.isAir()) continue;
                    for (Station s : Station.values()) {
                        if (!found.containsKey(s) && s.matches(st)) {
                            found.put(s, new BlockPos(x, y, z));
                        }
                    }
                }
            }
        }
        CACHE.put(village.getId(), new Scan(world.getTime(), found));
        VillagePerf.end("stationScan", t0);
        return found.get(station);
    }

    private static void animate(ServerWorld world, Village village, VillagerEntityMCA worker, Station station) {
        BlockPos pos = village == null ? null : station(world, village, station);
        if (pos == null) return;
        worker.getLookControl().lookAt(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        worker.swingHand(net.minecraft.util.Hand.MAIN_HAND);
    }

    // —————————————————— 对外入口 ——————————————————

    /** 村民合成前先看一眼背包有没有现成的（省掉一整轮 Stock 构建）。 */
    static boolean alreadyCarries(VillagerEntityMCA worker, Item item) {
        if (worker == null || item == null) return false;
        for (int i = 0; i < worker.getInventory().size(); i++) {
            if (worker.getInventory().getStack(i).isOf(item)) return true;
        }
        return false;
    }

    /** chs.207：同一 tick、同一村民复用同一个 {@link Stock}（见 {@link #craft}）。 */
    private static final ThreadLocal<Stock> TICK_STOCK = new ThreadLocal<>();

    /** chs.150：配方索引缓存（RecipeManager 一次遍历建好，避免每放一格都全表扫描）。 */
    private record Recipes(Map<Item, List<CraftingRecipe>> crafting,
                           Map<Item, List<AbstractCookingRecipe>> cooking,
                           Map<Item, List<StonecuttingRecipe>> stonecutting) {}

    private static final java.util.Map<RecipeManager, Recipes> RECIPE_CACHE = new java.util.WeakHashMap<>();

    private static Recipes recipes(ServerWorld world) {
        RecipeManager manager = world.getRecipeManager();
        Recipes cached = RECIPE_CACHE.get(manager);
        if (cached != null) return cached;
        Map<Item, List<CraftingRecipe>> crafting = new java.util.HashMap<>();
        for (CraftingRecipe recipe : manager.listAllOfType(RecipeType.CRAFTING)) {
            try {
                ItemStack out = recipe.getOutput(world.getRegistryManager());
                if (!out.isEmpty()) crafting.computeIfAbsent(out.getItem(), k -> new ArrayList<>()).add(recipe);
            } catch (Exception ignored) {
            }
        }
        Map<Item, List<AbstractCookingRecipe>> cooking = new java.util.HashMap<>();
        for (RecipeType<? extends AbstractCookingRecipe> type :
                List.of(RecipeType.SMELTING, RecipeType.BLASTING, RecipeType.SMOKING)) {
            for (AbstractCookingRecipe recipe : manager.listAllOfType(type)) {
                try {
                    ItemStack out = recipe.getOutput(world.getRegistryManager());
                    if (!out.isEmpty()) cooking.computeIfAbsent(out.getItem(), k -> new ArrayList<>()).add(recipe);
                } catch (Exception ignored) {
                }
            }
        }
        Map<Item, List<StonecuttingRecipe>> stonecutting = new java.util.HashMap<>();
        for (StonecuttingRecipe recipe : manager.listAllOfType(RecipeType.STONECUTTING)) {
            try {
                ItemStack out = recipe.getOutput(world.getRegistryManager());
                if (!out.isEmpty()) stonecutting.computeIfAbsent(out.getItem(), k -> new ArrayList<>()).add(recipe);
            } catch (Exception ignored) {
            }
        }
        Recipes built = new Recipes(crafting, cooking, stonecutting);
        RECIPE_CACHE.put(manager, built);
        if (VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/CraftIdx] crafting={} cooking={} stonecutting={}",
                    crafting.size(), cooking.size(), stonecutting.size());
        }
        return built;
    }

    /** 让村民合成 count 个 target（材料来自村民背包 + 村库）。 */
    static boolean craft(ServerWorld world, Village village, VillagerEntityMCA worker, Item target, int count) {
        return craft(world, village, worker, target, count, 0);
    }

    private static boolean craft(ServerWorld world, Village village, VillagerEntityMCA worker,
                                 Item target, int count, int depth) {
        if (count <= 0 || target == null || target == Items.AIR || worker == null) return false;
        if (depth > 3) return false;
        // chs.207：非精确模式每放一块都调一次 craft(…,1)，而每次都新建 Stock
        // （24 格内实体查询 + 全部村库容器）并对所有背包做快照。
        // 改成同一 tick 内复用同一个 Stock：扣料语义不变（take 本来就是按需扣），
        // 只是省掉重复的实体查询与容器遍历。
        Stock stock = TICK_STOCK.get();
        if (stock == null || stock.worker != worker || stock.world != world || stock.tick != world.getTime()) {
            stock = new Stock(world, village, worker);
            TICK_STOCK.set(stock);
        }
        Recipes index = recipes(world);

        // ① 工作台配方（含无序/有序，按原料数量判断需不需要工作台）
        for (CraftingRecipe recipe : index.crafting().getOrDefault(target, List.of())) {
            ItemStack out;
            try {
                out = recipe.getOutput(world.getRegistryManager());
            } catch (Exception ignored) {
                continue;
            }
            if (out.isEmpty() || !out.isOf(target)) continue;
            List<Ingredient> ingredients = recipe.getIngredients().stream().filter(i -> !i.isEmpty()).toList();
            if (ingredients.isEmpty()) continue;
            int per = Math.max(1, out.getCount());
            int times = (count + per - 1) / per;
            if (ingredients.size() > 4 && station(world, village, Station.CRAFTING_TABLE) == null) {
                continue; // 玩家也得有工作台才能做 3×3
            }
            // 修复（物品凭空消失）：pay() 逐个扣减，中途失败不退回；递归合成的中间产物也已 give 进背包。
            // 整段快照 + 失败回滚，把「本次配方」的所有扣减变成原子的：
            // 要么原料全扣、产物产出；要么一个都不动。
            Map<Inventory, ItemStack[]> before = stock.snapshot();
            if (!pay(world, village, worker, stock, ingredients, times, depth)) {
                stock.rollback(before);
                if (VillageWork.AUDIT_HOUSE && depth == 0) {
                    net.mca.MCA.LOGGER.info("[MCA/CraftFail] {} 缺原料（{} 种）", net.minecraft.registry.Registries.ITEM.getId(target), ingredients.size());
                }
                continue;
            }
            give(worker, new ItemStack(target, per * times));
            animate(world, village, worker, Station.CRAFTING_TABLE);
            if (VillageWork.AUDIT_HOUSE) {
                net.mca.MCA.LOGGER.info("[MCA/Craft] {} 合成 {} x{}（工作台）", worker.getUuid(),
                        net.minecraft.registry.Registries.ITEM.getId(target), per * times);
            }
            return true;
        }

        // ② 熔炼类（熔炉/高炉/烟熏炉）+ 燃料
        if (station(world, village, Station.FURNACE) != null) {
            {
                for (AbstractCookingRecipe recipe : index.cooking().getOrDefault(target, List.of())) {
                    ItemStack out;
                    try {
                        out = recipe.getOutput(world.getRegistryManager());
                    } catch (Exception ignored) {
                        continue;
                    }
                    if (out.isEmpty() || !out.isOf(target)) continue;
                    List<Ingredient> ingredients = recipe.getIngredients().stream().filter(i -> !i.isEmpty()).toList();
                    if (ingredients.isEmpty()) continue;
                    int per = Math.max(1, out.getCount());
                    int times = (count + per - 1) / per;
                    // 燃料：每炼 1 次消耗 1 个燃料。
                    // 修复：燃料在 pay() 之前就扣了，原料不够时燃料白烧 —— 两条都放进同一个快照里。
                    Map<Inventory, ItemStack[]> before = stock.snapshot();
                    if (!payFuel(stock, times) || !pay(world, village, worker, stock, ingredients, times, depth)) {
                        stock.rollback(before);
                        continue;
                    }
                    give(worker, new ItemStack(target, per * times));
                    animate(world, village, worker, Station.FURNACE);
                    return true;
                }
            }
        }

        // ③ 切石机
        if (station(world, village, Station.STONECUTTER) != null) {
            for (StonecuttingRecipe recipe : index.stonecutting().getOrDefault(target, List.of())) {
                ItemStack out;
                try {
                    out = recipe.getOutput(world.getRegistryManager());
                } catch (Exception ignored) {
                    continue;
                }
                if (out.isEmpty() || !out.isOf(target)) continue;
                List<Ingredient> ingredients = recipe.getIngredients().stream().filter(i -> !i.isEmpty()).toList();
                if (ingredients.isEmpty()) continue;
                int per = Math.max(1, out.getCount());
                int times = (count + per - 1) / per;
                Map<Inventory, ItemStack[]> before = stock.snapshot();
                if (!pay(world, village, worker, stock, ingredients, times, depth)) {
                    stock.rollback(before);
                    continue;
                }
                give(worker, new ItemStack(target, per * times));
                animate(world, village, worker, Station.STONECUTTER);
                return true;
            }
        }
        if (VillageWork.AUDIT_HOUSE && depth == 0) {
            net.mca.MCA.LOGGER.info("[MCA/CraftFail] {} 没有可用配方/工位", net.minecraft.registry.Registries.ITEM.getId(target));
        }
        return false;
    }

    /** 支付一组原料（每次 times 份）；缺中间产物时递归合成。 */
    private static boolean pay(ServerWorld world, Village village, VillagerEntityMCA worker, Stock stock,
                               List<Ingredient> ingredients, int times, int depth) {
        for (int round = 0; round < times; round++) {
            for (Ingredient ingredient : ingredients) {
                if (!takeOne(world, village, worker, stock, ingredient, depth)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 从库存里取 1 个匹配原料；没有就尝试现做（递归）。 */
    private static boolean takeOne(ServerWorld world, Village village, VillagerEntityMCA worker, Stock stock,
                                   Ingredient ingredient, int depth) {
        Predicate<ItemStack> match = stack -> !stack.isEmpty() && ingredient.test(stack);
        if (stock.take(match, 1)) return true;
        if (depth >= 3) return false;
        // 递归：把这种原料的某个候选物品现做出来
        for (ItemStack candidate : ingredient.getMatchingStacks()) {
            Item item = candidate.getItem();
            if (item == Items.AIR) continue;
            if (craft(world, village, worker, item, 1, depth + 1)) {
                // chs.207：递归合成用的是同一个（已按 tick 缓存的）Stock，重新 take 一次即可，
                // 不必再新建一个（那会重新做 24 格实体查询 + 容器遍历）。
                if (stock.take(match, 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 消耗燃料：按原版燃料表（煤/木炭/木头/木板/树苗…）。 */
    private static boolean payFuel(Stock stock, int smelts) {
        if (smelts <= 0) return true;
        for (Map.Entry<Item, Integer> fuel : FUEL.entrySet()) {
            int perItem = Math.max(1, fuel.getValue() / 200); // 200 tick = 炼 1 个
            int need = (smelts + perItem - 1) / perItem;
            if (stock.count(stack -> stack.isOf(fuel.getKey())) >= need) {
                return stock.take(stack -> stack.isOf(fuel.getKey()), need);
            }
        }
        return false;
    }

    /** 原版燃料表（只取 Item→燃烧时间）。 */
    private static final Map<Item, Integer> FUEL = buildFuel();

    private static Map<Item, Integer> buildFuel() {
        Map<Item, Integer> map = new java.util.HashMap<>();
        try {
            map.putAll(net.minecraft.block.entity.AbstractFurnaceBlockEntity.createFuelTimeMap());
        } catch (Throwable ignored) {
        }
        if (map.isEmpty()) {
            map.put(Items.COAL, 1600);
            map.put(Items.CHARCOAL, 1600);
            map.put(Items.OAK_LOG, 300);
            map.put(Items.OAK_PLANKS, 300);
            map.put(Items.STICK, 100);
        }
        return map;
    }

    private static void give(VillagerEntityMCA worker, ItemStack stack) {
        if (stack.isEmpty()) return;
        ItemStack rest = worker.getInventory().addStack(stack);
        if (!rest.isEmpty()) {
            net.minecraft.util.ItemScatterer.spawn(worker.getWorld(), worker.getX(), worker.getY() + 0.5, worker.getZ(), rest);
        }
    }

    // —————————————————— 库存 ——————————————————

    /** 库存视图：村民背包 + 24 格内其他村民背包 + 村库容器。 */
    private static final class Stock {
        private final List<Inventory> inventories = new ArrayList<>();
        /** chs.207：复用标识（哪个村民、哪个世界、哪一 tick）。 */
        final VillagerEntityMCA worker;
        final ServerWorld world;
        final long tick;

        Stock(ServerWorld world, Village village, VillagerEntityMCA worker) {
            this.worker = worker;
            this.world = world;
            this.tick = world == null ? 0L : world.getTime();
            inventories.add(worker.getInventory());
            // chs.152 修复（实测：chs.150 的"先合成"从未成功过 —— 建造工背包是空的，
            // 原料都在附近采集工身上，而 Stock 只看了背包+村库）：
            // 把 24 格内的村民背包也算进原料来源，和 chs.144 的"向附近村民要料"保持一致。
            if (world != null) {
                for (VillagerEntityMCA other : world.getEntitiesByClass(VillagerEntityMCA.class,
                        worker.getBoundingBox().expand(24.0), v -> v != worker && v.isAlive() && !v.isRemoved())) {
                    inventories.add(other.getInventory());
                }
            }
            if (village != null) {
                for (BlockPos pos : VillageMaterials.containers(world, village)) {
                    if (world.getBlockEntity(pos) instanceof Inventory inventory && !inventories.contains(inventory)) {
                        inventories.add(inventory);
                    }
                }
            }
        }

        /**
         * 记下当前所有槽位的内容，供 {@link #rollback} 还原。
         *
         * <p>修复（物品凭空消失）：pay() 是逐个原料扣减的，配方有 5 种原料、缺第 3 种时直接
         * return false —— 前两种已经从背包/村库/**别人背包**里扣掉且永不退回；
         * payFuel() 更糟，燃料在 pay() 之前就被扣掉。现在一次合成先 snapshot，
         * 失败就 rollback，一次合成里的所有扣减变成原子的。
         *
         * <p>按 Inventory 的身份（而不是列表下标）记录：takeOne() 里会
         * {@code stock.replaceWith(again)} 换掉整个 inventories 列表，按下标回滚会错位。
         */
        Map<Inventory, ItemStack[]> snapshot() {
            Map<Inventory, ItemStack[]> copy = new java.util.IdentityHashMap<>();
            for (Inventory inv : inventories) {
                ItemStack[] slots = new ItemStack[inv.size()];
                for (int i = 0; i < inv.size(); i++) {
                    slots[i] = inv.getStack(i).copy();
                }
                copy.put(inv, slots);
            }
            return copy;
        }

        void rollback(Map<Inventory, ItemStack[]> snapshot) {
            for (Map.Entry<Inventory, ItemStack[]> e : snapshot.entrySet()) {
                Inventory inv = e.getKey();
                ItemStack[] slots = e.getValue();
                for (int i = 0; i < inv.size() && i < slots.length; i++) {
                    inv.setStack(i, slots[i]);
                }
                inv.markDirty();
            }
        }

        int count(Predicate<ItemStack> match) {
            int n = 0;
            for (Inventory inv : inventories) {
                for (int i = 0; i < inv.size(); i++) {
                    ItemStack stack = inv.getStack(i);
                    if (!stack.isEmpty() && match.test(stack)) n += stack.getCount();
                }
            }
            return n;
        }

        boolean take(Predicate<ItemStack> match, int need) {
            int left = need;
            for (Inventory inv : inventories) {
                for (int i = 0; i < inv.size() && left > 0; i++) {
                    ItemStack stack = inv.getStack(i);
                    if (stack.isEmpty() || !match.test(stack)) continue;
                    int take = Math.min(left, stack.getCount());
                    stack.decrement(take);
                    left -= take;
                }
                inv.markDirty();
            }
            return left <= 0;
        }

        void replaceWith(Stock other) {
            inventories.clear();
            inventories.addAll(other.inventories);
        }
    }
    /**
     * chs.155：同类替代品 —— 图纸要 spruce_planks，但村民砍回来的是 oak_log，
     * 原版配方是"按木材种类"区分的，硬做做不出来。放下去的方块状态由图纸决定，
     * 材料只是记账，所以这里换成同族的通用款（橡木/白色羊毛）来合成。
     * 返回 {@link Items#AIR} 表示没有合适的替代品。
     */
    static Item substitute(Item needed) {
        String path = net.minecraft.registry.Registries.ITEM.getId(needed).getPath();
        if (path.endsWith("_planks")) return Items.OAK_PLANKS;
        if (path.endsWith("_slab")) return Items.OAK_SLAB;
        if (path.endsWith("_stairs")) return Items.OAK_STAIRS;
        if (path.endsWith("_fence_gate")) return Items.OAK_FENCE_GATE;
        if (path.endsWith("_fence")) return Items.OAK_FENCE;
        if (path.endsWith("_trapdoor")) return Items.OAK_TRAPDOOR;
        if (path.endsWith("_door")) return Items.OAK_DOOR;
        if (path.endsWith("_sign")) return Items.OAK_SIGN;
        if (path.endsWith("_button")) return Items.OAK_BUTTON;
        if (path.endsWith("_pressure_plate")) return Items.OAK_PRESSURE_PLATE;
        if (path.endsWith("_wool")) return Items.WHITE_WOOL;
        if (path.endsWith("glass_pane")) return Items.GLASS_PANE;
        if (path.endsWith("_carpet")) return Items.WHITE_CARPET;
        return Items.AIR;
    }

    /** 这个物品是不是"可合成物"（配方表里能查到产出）。 */
    static boolean isCraftable(ServerWorld world, Item item) {
        if (item == null || item == Items.AIR) return false;
        RecipeManager manager = world.getRecipeManager();
        for (CraftingRecipe r : manager.listAllOfType(RecipeType.CRAFTING)) {
            try {
                if (r.getOutput(world.getRegistryManager()).isOf(item)) return true;
            } catch (Exception ignored) {
            }
        }
        for (AbstractCookingRecipe r : manager.listAllOfType(RecipeType.SMELTING)) {
            try {
                if (r.getOutput(world.getRegistryManager()).isOf(item)) return true;
            } catch (Exception ignored) {
            }
        }
        for (StonecuttingRecipe r : manager.listAllOfType(RecipeType.STONECUTTING)) {
            try {
                if (r.getOutput(world.getRegistryManager()).isOf(item)) return true;
            } catch (Exception ignored) {
            }
        }
        return false;
    }
}
