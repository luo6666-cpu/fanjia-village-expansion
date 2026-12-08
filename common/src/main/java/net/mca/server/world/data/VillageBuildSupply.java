package net.mca.server.world.data;

import net.mca.Config;
import net.mca.MCA;
import net.mca.entity.VillagerEntityMCA;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.ChestBlockEntity;
import net.minecraft.entity.ai.pathing.Path;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.util.ItemScatterer;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameRules;
import net.minecraft.world.RaycastContext;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** One worker owns a blueprint's material request. Inventory is rechecked before every transfer or craft. */
final class VillageBuildSupply {
    private static final double STAND_REACH_SQ = 2.45 * 2.45;
    // Vanilla navigation may finish half a block short of each horizontal coordinate.
    private static final double SERVICE_REACH_SQ = 3.25 * 3.25;
    private static final String WAREHOUSE = "MCA Warehouse";
    private VillageRecipes recipes;
    private BlockPos workbench;
    private BlockPos source;
    private Item gathering;
    private BlockPos destination;
    private long travelUntil;
    private long surveyAt;
    private long retryAt;
    private final Map<BlockPos, Long> unreachable = new HashMap<>();
    private final Map<Item, Long> absentSources = new HashMap<>();

    static boolean plain(ItemStack stack) { return !stack.isEmpty() && !stack.hasNbt(); }

    static ItemStack takeExact(Inventory inventory, Item item, int count) {
        Predicate<ItemStack> matches = stack -> plain(stack) && stack.isOf(item);
        if (VillageCraft.countIn(inventory, matches) < count) return ItemStack.EMPTY;
        int remaining = count;
        for (int i = 0; i < inventory.size() && remaining > 0; i++) {
            if (matches.test(inventory.getStack(i))) remaining -= inventory.removeStack(i, remaining).getCount();
        }
        inventory.markDirty();
        return new ItemStack(item, count);
    }

    private boolean hasRecipe(ServerWorld world, Item item) {
        if (recipes == null || recipes.manager != world.getRecipeManager()) recipes = new VillageRecipes(world);
        return recipes.hasRecipe(item);
    }

    void tick(ServerWorld world, Village village, VillageUpkeep.Build build, VillagerEntityMCA worker) {
        long now = world.getTime();
        if (now < retryAt) return;
        worker.prepareConstructionSupplies();
        Item requested = build.needItem;
        if (requested == null) return;
        Predicate<ItemStack> exact = stack -> plain(stack) && stack.isOf(requested);
        Inventory bag = worker.getInventory();
        int carried = VillageCraft.countIn(bag, exact);
        if (carried >= build.needMinimum) {
            finish(build, worker);
            return;
        }
        hasRecipe(world, requested); // Reloads the index when data packs are replaced.
        unreachable.values().removeIf(expiry -> expiry <= now);
        List<BlockPos> warehouses = warehouses(world, village, worker);
        // chs.207：一次取料从 16 提到 64（按背包空位封顶）。
        // 原来每趟最多 16 个，3075 块的 library 要跑近 200 趟；实测每趟来回几十格，
        // 取料时间远大于放块时间。背包 27 格，一趟搬 64 个够用。
        int batch = Math.max(build.needMinimum, Math.min(64, build.needCount));
        if (fetch(world, worker, warehouses, exact, batch - carried)) {
            build.status = "FETCH " + id(requested);
            return;
        }
        if (!Config.getInstance().villagerCraftsItems) {
            pause(build, worker, now, "CRAFTING_DISABLED " + id(requested));
            return;
        }
        Map<Item, Integer> stock = new HashMap<>();
        count(bag, stock);
        for (BlockPos pos : warehouses) {
            if (!unreachable.containsKey(pos)) count(inventory(world, pos), stock);
        }
        // If the next placement can be paid from stock, do not send the worker mining for a later batch.
        VillageRecipes.Plan plan = recipes.plan(requested, build.needMinimum, stock, item -> false);
        if (!plan.reachable()) {
            Predicate<Item> mayGather = item -> isRaw(item) && absentSources.getOrDefault(item, 0L) <= now;
            plan = recipes.plan(requested, batch, stock, mayGather);
            if (!plan.reachable() && batch != build.needMinimum) {
                plan = recipes.plan(requested, build.needMinimum, stock, mayGather);
            }
        }
        if (!plan.reachable()) {
            pause(build, worker, now, (plan.limitReached() ? "RECIPE_SEARCH_LIMIT " : "MISSING_INGREDIENT ") + id(requested));
            return;
        }
        build.status = "NEED " + build.needCount + " " + id(requested) + " raw=" + plan.rawMissing();
        if (plan.first() instanceof VillageRecipes.Gather raw) {
            gathering = raw.item();
            gather(world, village, build, worker, warehouses, raw.item());
        } else if (plan.first() instanceof VillageRecipes.Craft craft) {
            craft(world, village, build, worker, warehouses, craft);
        } else {
            pause(build, worker, now, "WAREHOUSE_UNREACHABLE " + id(requested));
        }
    }

    private static void finish(VillageUpkeep.Build build, VillagerEntityMCA worker) {
        build.needItem = null;
        build.needCount = 0;
        build.needMinimum = 0;
        build.waitingMaterials = false;
        build.returningToSite = true;
        build.status = "RETURNING_TO_SITE";
        worker.constructionMoveTo(null, false);
        build.route.reset();
    }

    private void pause(VillageUpkeep.Build build, VillagerEntityMCA worker, long now, String status) {
        build.status = status;
        retryAt = now + 60;
        worker.constructionMoveTo(null, false);
        destination = null;
    }

    private void craft(ServerWorld world, Village village, VillageUpkeep.Build build, VillagerEntityMCA worker,
                       List<BlockPos> warehouses, VillageRecipes.Craft craft) {
        var bag = worker.getInventory();
        for (var entry : VillageRecipes.counts(craft.grid()).entrySet()) {
            Predicate<ItemStack> material = stack -> plain(stack) && stack.isOf(entry.getKey());
            int missing = entry.getValue() - VillageCraft.countIn(bag, material);
            if (missing > 0) {
                if (!fetch(world, worker, warehouses, material, missing)) {
                    pause(build, worker, world.getTime(), "INGREDIENT_UNREACHABLE " + id(entry.getKey()));
                }
                return;
            }
        }
        if (workbench == null || !loaded(world, workbench) || !world.getBlockState(workbench).isOf(Blocks.CRAFTING_TABLE)
                || unreachable.getOrDefault(workbench, 0L) > world.getTime()) {
            workbench = findWorkbench(world, village, worker);
        }
        if (workbench == null) {
            pause(build, worker, world.getTime(), "NO_CRAFTING_TABLE " + id(craft.item()));
            return;
        }
        if (!arrive(world, worker, workbench)) return;
        var input = VillageRecipes.grid(craft);
        if (!VillageWork.canBuild(world, worker, workbench) || !craft.recipe().matches(input, world)) return;
        ItemStack output = craft.recipe().craft(input, world.getRegistryManager());
        if (!plain(output) || !output.isOf(craft.item())) return;
        var remainder = craft.recipe().getRemainder(input);
        // Plan against a copied bag; do not lose inputs if the output or a bucket cannot fit.
        var after = new net.minecraft.inventory.SimpleInventory(bag.size());
        for (int i = 0; i < bag.size(); i++) after.setStack(i, bag.getStack(i).copy());
        for (var entry : VillageRecipes.counts(craft.grid()).entrySet()) {
            int left = entry.getValue();
            for (int i = 0; i < after.size() && left > 0; i++) {
                ItemStack stack = after.getStack(i);
                if (plain(stack) && stack.isOf(entry.getKey())) left -= after.removeStack(i, left).getCount();
            }
            if (left != 0) return;
        }
        for (ItemStack rest : remainder) {
            if (!rest.isEmpty() && !after.addStack(rest.copy()).isEmpty()) {
                pause(build, worker, world.getTime(), "BACKPACK_FULL");
                return;
            }
        }
        if (!after.addStack(output.copy()).isEmpty()) {
            pause(build, worker, world.getTime(), "BACKPACK_FULL");
            return;
        }
        for (int i = 0; i < bag.size(); i++) bag.setStack(i, after.getStack(i));
        bag.markDirty();
        lookAt(worker, workbench);
        worker.swingHand(Hand.MAIN_HAND);
        build.status = "CRAFT " + id(output.getItem());
        if (VillageWork.AUDIT_HOUSE) {
            var needs = new java.util.TreeMap<String, Integer>();
            VillageRecipes.counts(craft.grid()).forEach((item, n) -> needs.put(id(item), n));
            MCA.LOGGER.info("[MCA/BuildCraft] worker={} table={} recipe={} item={} count={} inputs={}",
                    worker.getUuid(), workbench.toShortString(), craft.recipe().getId(), id(output.getItem()), output.getCount(), needs);
        }
    }

    private void gather(ServerWorld world, Village village, VillageUpkeep.Build build, VillagerEntityMCA worker,
                        List<BlockPos> warehouses, Item item) {
        long now = world.getTime();
        if (source == null || !validSource(world, village, build, source, item)
                || unreachable.getOrDefault(source, 0L) > now) {
            source = null;
            if (now < surveyAt) return;
            surveyAt = now + 60;
            long t0 = VillagePerf.start();
            // chs.207：原来用 iterateOutwards(pos, 36, 10, 36) —— 73×21×73 ≈ 11.2 万个探测点，
            // 每个都要跑 validSource（含线性 regionAt + 遍历所有工地）。
            // 现在 XZ/Y 各按 2 格步长粗扫（约 1/8 的探测点），命中后再用精确判定确认。
            // 粗扫只会漏掉"孤立的单格方块"，而 validSource 本身要求上方或侧邻是空气，
            // 这种孤立方块在矿脉/树林里几乎不存在。
            outer:
            for (BlockPos probe : BlockPos.iterateOutwards(worker.getBlockPos(), 36, 10, 36)) {
                if ((probe.getX() & 1) != 0 || (probe.getZ() & 1) != 0 || (probe.getY() & 1) != 0) continue;
                if (unreachable.getOrDefault(probe, 0L) <= now && validSource(world, village, build, probe, item)) {
                    source = probe.toImmutable();
                    break outer;
                }
            }
            VillagePerf.end("bpSurvey", t0);
        }
        if (source == null) {
            absentSources.put(item, now + 240);
            gathering = null;
            pause(build, worker, now, "NO_HARVEST_SOURCE " + id(item));
            return;
        }
        BlockState state = world.getBlockState(source);
        Predicate<ItemStack> tool = stack -> VillageBreak.isToolFor(stack, state)
                && (!state.isToolRequired() || stack.isSuitableFor(state)) && !silkDropsWrong(item, state, stack);
        if (!tool.test(worker.getMainHandStack())) {
            if (!VillageBreak.equipForBlueprint(world, worker, tool)) {
                if (!fetch(world, worker, warehouses, tool, 1)) {
                    pause(build, worker, now, "MISSING_TOOL " + id(item));
                }
                return;
            }
        }
        build.status = "GATHER " + id(item) + " @ " + source.toShortString();
        if (!arrive(world, worker, source)) return;
        int before = VillageCraft.countIn(worker.getInventory(), stack -> stack.isOf(item));
        String toolId = id(worker.getMainHandStack().getItem());
        lookAt(worker, source);
        if (VillageBreak.mineForBlueprint(world, worker, source)) {
            int gained = VillageCraft.countIn(worker.getInventory(), stack -> stack.isOf(item)) - before;
            if (VillageWork.AUDIT_HOUSE) {
                MCA.LOGGER.info("[MCA/BuildGather] worker={} block={} pos={} tool={} item={} count={}",
                        worker.getUuid(), Registries.BLOCK.getId(state.getBlock()), source.toShortString(), toolId, id(item), gained);
            }
            source = null;
            gathering = null;
        }
    }

    private static boolean silkDropsWrong(Item item, BlockState state, ItemStack tool) {
        return item != state.getBlock().asItem() && net.minecraft.enchantment.EnchantmentHelper.getLevel(
                net.minecraft.enchantment.Enchantments.SILK_TOUCH, tool) > 0;
    }

    private boolean fetch(ServerWorld world, VillagerEntityMCA worker, List<BlockPos> warehouses,
                          Predicate<ItemStack> predicate, int want) {
        for (BlockPos pos : warehouses) {
            if (unreachable.getOrDefault(pos, 0L) > world.getTime()) continue;
            Inventory storage = inventory(world, pos);
            if (storage == null || VillageCraft.countIn(storage, predicate) == 0) continue;
            if (!arrive(world, worker, pos)) return true;
            VillageContainer.open(world, worker, pos);
            for (int i = 0; i < storage.size() && want > 0; i++) {
                ItemStack stack = storage.getStack(i);
                if (!predicate.test(stack)) continue;
                int move = Math.min(want, stack.getCount());
                ItemStack rest = worker.getInventory().addStack(stack.copyWithCount(move));
                int accepted = move - rest.getCount();
                if (accepted > 0) {
                    storage.removeStack(i, accepted);
                    storage.markDirty();
                    want -= accepted;
                }
            }
            return true;
        }
        return false;
    }

    private static List<BlockPos> warehouses(ServerWorld world, Village village, VillagerEntityMCA worker) {
        Set<BlockPos> registered = new HashSet<>(VillageUpkeep.get(world).villageContainers(world, village));
        List<BlockPos> result = new ArrayList<>();
        for (BlockPos pos : VillageMaterials.containers(world, village)) {
            var be = world.getBlockEntity(pos);
            if (!(be instanceof ChestBlockEntity || be instanceof BarrelBlockEntity)) continue;
            if (!registered.contains(pos) && (!(be instanceof net.minecraft.util.Nameable named)
                    || !named.hasCustomName() || !WAREHOUSE.equals(named.getCustomName().getString()))) continue;
            result.add(pos);
        }
        result.sort(Comparator.comparingDouble(pos -> worker.getPos().squaredDistanceTo(Vec3d.ofCenter(pos))));
        return result;
    }

    private static Inventory inventory(ServerWorld world, BlockPos pos) {
        return loaded(world, pos) && world.getBlockEntity(pos) instanceof Inventory inv ? inv : null;
    }

    private static void count(Inventory inventory, Map<Item, Integer> stock) {
        if (inventory == null) return;
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (plain(stack)) stock.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }
    }

    private BlockPos findWorkbench(ServerWorld world, Village village, VillagerEntityMCA worker) {
        for (BlockPos p : BlockPos.iterateOutwards(new BlockPos(village.getCenter()), 24, 8, 24)) {
            if (loaded(world, p) && village.isWithinBorder(p, 8) && unreachable.getOrDefault(p, 0L) <= world.getTime()
                    && world.getBlockState(p).isOf(Blocks.CRAFTING_TABLE)) return p.toImmutable();
        }
        return null;
    }

    private boolean arrive(ServerWorld world, VillagerEntityMCA worker, BlockPos pos) {
        if (VillageWork.canBuild(world, worker, pos) && worker.getPos().squaredDistanceTo(Vec3d.ofCenter(pos)) <= SERVICE_REACH_SQ
                && visible(world, worker, pos, worker.getEyePos())) {
            worker.constructionMoveTo(null, false);
            destination = null;
            return true;
        }
        long now = world.getTime();
        if (pos.equals(destination)) {
            if (now < travelUntil && !worker.getNavigation().isIdle()) return false;
            unreachable.put(pos, now + 160);
            worker.constructionMoveTo(null, false);
            destination = null;
            return false;
        }
        Set<BlockPos> stands = new HashSet<>();
        for (BlockPos feet : BlockPos.iterateOutwards(pos, 2, 2, 2)) {
            if (!loaded(world, feet) || feet.equals(pos) || feet.down().equals(pos)) continue;
            Vec3d center = Vec3d.ofBottomCenter(feet);
            if (center.squaredDistanceTo(Vec3d.ofCenter(pos)) > STAND_REACH_SQ
                    || !world.getBlockState(feet.down()).isSideSolidFullSquare(world, feet.down(), Direction.UP)
                    || !world.getFluidState(feet).isEmpty()) continue;
            var body = worker.getBoundingBox().offset(center.subtract(worker.getPos())).offset(0, 0.001, 0);
            if (!world.getBlockCollisions(worker, body).iterator().hasNext()
                    && visible(world, worker, pos, center.add(0, worker.getEyeY() - worker.getY(), 0))) {
                stands.add(feet.toImmutable());
            }
        }
        Path path = stands.isEmpty() ? null : worker.getNavigation().findPathTo(stands, 0);
        if (path != null && path.reachesTarget() && worker.followConstructionSupplyPath(path)) {
            destination = pos.toImmutable();
            travelUntil = now + 180;
        } else {
            unreachable.put(pos.toImmutable(), now + 160);
        }
        return false;
    }

    private static boolean loaded(ServerWorld world, BlockPos pos) {
        return world.isInBuildLimit(pos) && world.getWorldBorder().contains(pos)
                && world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4);
    }

    private static boolean visible(ServerWorld world, VillagerEntityMCA worker, BlockPos pos, Vec3d from) {
        var hit = world.raycast(new RaycastContext(from, Vec3d.ofCenter(pos), RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE, worker));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(pos);
    }

    private static boolean isRaw(Item item) {
        String name = Registries.ITEM.getId(item).getPath();
        return (name.endsWith("_log") || name.endsWith("_stem")) && item.getDefaultStack().isIn(ItemTags.LOGS)
                || item == Items.COBBLESTONE || item == Items.COBBLED_DEEPSLATE || item == Items.DIRT
                || item == Items.SAND || item == Items.RED_SAND || item == Items.GRAVEL || item == Items.CLAY_BALL
                || item == Items.RAW_IRON || item == Items.RAW_COPPER || item == Items.RAW_GOLD || item == Items.COAL;
    }

    private static boolean validSource(ServerWorld world, Village village, VillageUpkeep.Build build, BlockPos pos, Item item) {
        if (!loaded(world, pos) || village.isWithinBorder(pos, 0)) return false;
        BlockState state = world.getBlockState(pos);
        if (!sourceOf(state, item) || state.hasBlockEntity() || !world.getFluidState(pos).isEmpty()) return false;
        if (pos.getX() >= build.minX - 2 && pos.getX() <= build.maxX + 2
                && pos.getZ() >= build.minZ - 2 && pos.getZ() <= build.maxZ + 2) return false;
        if (HouseRegions.get(world).regionAt(pos) != null || VillageUpkeep.get(world).isActiveBuildColumn(pos)) return false;
        for (Village other : VillageManager.get(world)) if (other.isWithinBorder(pos, 0)) return false;
        if (!world.getGameRules().getBoolean(GameRules.DO_TILE_DROPS)) return false;
        // 修复（蓝图工地永远找不到原料）：原来只认「水平邻格是空气 + 脚下实心」这一种站位，
        // 而石头/矿石几乎全在地下 —— 上面是土、四周也是石头，这个条件天然不成立，
        // 于是每个 blueprint 工地都永久停在 NO_HARVEST_SOURCE。
        // 现在也接受「正上方两格是空气」：村民站在目标正上方的地表往下挖，和玩家一样。
        BlockPos above = pos.up();
        if (loaded(world, above) && loaded(world, above.up())
                && world.getBlockState(above).isAir() && world.getBlockState(above.up()).isAir()) {
            return true;
        }
        for (Direction direction : Direction.Type.HORIZONTAL) {
            BlockPos side = pos.offset(direction);
            if (loaded(world, side) && loaded(world, side.up()) && loaded(world, side.down())
                    && world.getBlockState(side).isAir() && world.getBlockState(side.up()).isAir()
                    && world.getBlockState(side.down()).isSideSolidFullSquare(world, side.down(), Direction.UP)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sourceOf(BlockState state, Item item) {
        if (state.isAir()) return false;
        if (item == Items.COBBLESTONE) return state.isOf(Blocks.STONE) || state.isOf(Blocks.COBBLESTONE);
        if (item == Items.COBBLED_DEEPSLATE) return state.isOf(Blocks.DEEPSLATE) || state.isOf(Blocks.COBBLED_DEEPSLATE);
        if (item == Items.CLAY_BALL) return state.isOf(Blocks.CLAY);
        if (item == Items.COAL) return state.isOf(Blocks.COAL_ORE) || state.isOf(Blocks.DEEPSLATE_COAL_ORE);
        if (item == Items.RAW_IRON) return state.isOf(Blocks.IRON_ORE) || state.isOf(Blocks.DEEPSLATE_IRON_ORE);
        if (item == Items.RAW_COPPER) return state.isOf(Blocks.COPPER_ORE) || state.isOf(Blocks.DEEPSLATE_COPPER_ORE);
        if (item == Items.RAW_GOLD) return state.isOf(Blocks.GOLD_ORE) || state.isOf(Blocks.DEEPSLATE_GOLD_ORE);
        return state.getBlock().asItem() == item;
    }

    static void giveBack(ServerWorld world, VillagerEntityMCA worker, ItemStack item) {
        if (item.isEmpty()) return;
        ItemStack rest = worker.getInventory().addStack(item);
        if (!rest.isEmpty()) ItemScatterer.spawn(world, worker.getX(), worker.getY(), worker.getZ(), rest);
    }

    private static void lookAt(VillagerEntityMCA worker, BlockPos pos) {
        worker.getLookControl().lookAt(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    private static String id(Item item) { return Registries.ITEM.getId(item).toString(); }
}
