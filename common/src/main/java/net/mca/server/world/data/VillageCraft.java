package net.mca.server.world.data;

import net.mca.entity.VillagerEntityMCA;
import net.minecraft.entity.passive.SheepEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.util.ArrayList;
import java.util.List;

/**
 * 村民合成（chs.102）：村民不只会砍树挖石，还会**用材料把东西做出来**。
 *
 * <h2>为什么需要</h2>
 * 自建住房用的是 {@code data/mca/structures/house.nbt}，而这份结构里**没有床**（已用 NBT 解析确认：
 * palette 里没有任何 {@code *_bed}）。原来是 {@code findExistingBed} 找不到床 → {@code assignBed} 返回 null →
 * 房子盖好了也没人搬进去，村民永远无家可归。所以必须让村民自己造一张床。
 *
 * <h2>配方（够用就好，不追求全表）</h2>
 * <ul>
 *   <li>木板：1 原木 → 4（任何 {@code #logs}）</li>
 *   <li>木棍：2 木板 → 4</li>
 *   <li>箱子：8 木板</li>
 *   <li>床：3 木板 + 3 羊毛（羊毛颜色决定床的颜色）</li>
 *   <li>剪刀：2 铁锭（没羊毛时用来剪羊毛）</li>
 * </ul>
 *
 * <p>取料顺序：**手里/背包 → 村庄容器（农库优先，其次税库/肉铺/渔屋/石匠铺）→ 现场剪羊毛 → 合成**。
 * 容器一律经过 {@link VillageContainer#open}（够得到才开盖）。
 */
public final class VillageCraft {
    private VillageCraft() {
    }

    // —————————————————— 对外入口 ——————————————————

    /**
     * 保证这个村民手上/背包里凑够 {@code item × count}：有就拿、没有就去村里箱子拿、再没有就现做。
     *
     * @return true = 凑够了（东西已经在村民背包里）
     */
    public static boolean ensure(ServerWorld world, Village village, VillagerEntityMCA worker, Item item, int count) {
        if (worker == null || village == null || item == null || count <= 0) {
            return false;
        }
        if (!net.mca.Config.getInstance().villagerCraftsItems) {
            return false; // 关掉合成：只保留"拿现成的"路径由调用方自行处理
        }
        if (countIn(worker.getInventory(), s -> s.isOf(item)) >= count) {
            return true;
        }
        List<BlockPos> containers = containers(world, village);
        takeFromContainers(world, worker, containers, s -> s.isOf(item), count, true);

        int shortfall = count - countIn(worker.getInventory(), s -> s.isOf(item));
        if (shortfall <= 0) {
            return true;
        }
        // 现做：一次只做一种，中间品递归
        craft(world, village, worker, item, shortfall);
        return countIn(worker.getInventory(), s -> s.isOf(item)) >= count;
    }

    /** 村里有没有这种材料（背包 + 容器 + 能现做）。 */
    public static int available(ServerWorld world, Village village, VillagerEntityMCA worker, Item item) {
        int n = countIn(worker.getInventory(), s -> s.isOf(item));
        for (BlockPos pos : containers(world, village)) {
            n += countIn(inventoryAt(world, pos), s -> s.isOf(item));
        }
        return n;
    }

    // —————————————————— 配方 ——————————————————

    /** 对外暴露的"合成 n 个"（建造器按精确物品调用）。 */
    static boolean craft(ServerWorld world, Village village, VillagerEntityMCA worker, Item item, int count) {
        if (worker == null || village == null || item == null || count <= 0) return false;
        if (!net.mca.Config.getInstance().villagerCraftsItems) return false;
        return craft(world, village, worker, item, count, true);
    }

    // —————————————————— 工作台/工位（chs.120） ——————————————————

    /**
     * chs.120 修复（用户反馈）：村民现在会**真的用村里的工位**做东西，而不是凭空合成。
     *
     * <ul>
     *   <li>{@link #CRAFTING_TABLE}：木板、木棍、箱子、床、剪刀、火把、梯子、门、活板门、栅栏、玻璃板、石砖</li>
     *   <li>{@link #FURNACE}（熔炉/高炉/烟熏炉）：沙子→玻璃、圆石→石头、石头→平滑石、原木→木炭、粗铁→铁锭</li>
     *   <li>{@link #STONECUTTER}：石头→石砖/石台阶/石楼梯、圆石→圆石台阶/楼梯/墙、安山岩/闪长岩/花岗岩→磨制</li>
     * </ul>
     *
     * <p>村里**没有**对应工位时仍然允许合成（否则工地会永久缺料），但会优先/优先使用存在的那一种。
     */
    private enum Station {
        CRAFTING_TABLE(net.minecraft.block.Blocks.CRAFTING_TABLE),
        FURNACE(net.minecraft.block.Blocks.FURNACE, net.minecraft.block.Blocks.BLAST_FURNACE,
                net.minecraft.block.Blocks.SMOKER),
        STONECUTTER(net.minecraft.block.Blocks.STONECUTTER),
        SMITHING_TABLE(net.minecraft.block.Blocks.SMITHING_TABLE);

        private final net.minecraft.block.Block[] blocks;

        Station(net.minecraft.block.Block... blocks) {
            this.blocks = blocks;
        }

        boolean matches(net.minecraft.block.BlockState state) {
            for (net.minecraft.block.Block block : blocks) {
                if (state.isOf(block)) return true;
            }
            return false;
        }
    }

    private record StationScan(long at, java.util.Map<Station, BlockPos> positions) {}

    private static final java.util.Map<Integer, StationScan> STATIONS = new java.util.concurrent.ConcurrentHashMap<>();

    /** 村内所有工位（缓存 30 秒）。只扫村中心 ±32 格、上下 24 格内的已加载区块。 */
    private static java.util.Map<Station, BlockPos> stations(ServerWorld world, Village village) {
        StationScan cached = STATIONS.get(village.getId());
        if (cached != null && world.getTime() - cached.at() < 600) {
            return cached.positions();
        }
        java.util.Map<Station, BlockPos> found = new java.util.EnumMap<>(Station.class);
        net.minecraft.util.math.Vec3i center = village.getCenter();
        BlockPos.Mutable mutable = new BlockPos.Mutable();
        for (int dx = -32; dx <= 32; dx++) {
            for (int dz = -32; dz <= 32; dz++) {
                int x = center.getX() + dx;
                int z = center.getZ() + dz;
                if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int dy = -8; dy <= 16; dy++) {
                    int y = center.getY() + dy;
                    if (y < world.getBottomY() || y > world.getTopY()) continue;
                    net.minecraft.block.BlockState state = world.getBlockState(mutable.set(x, y, z));
                    if (state.isAir()) continue;
                    for (Station station : Station.values()) {
                        if (!found.containsKey(station) && station.matches(state)) {
                            found.put(station, new BlockPos(x, y, z));
                        }
                    }
                    if (found.size() == Station.values().length) break;
                }
            }
        }
        STATIONS.put(village.getId(), new StationScan(world.getTime(), found));
        return found;
    }

    /** 村民"使用工位"的表现：看向工位并挥手（工位不存在就什么都不做）。 */
    private static void useStation(ServerWorld world, Village village, VillagerEntityMCA worker, Station station) {
        BlockPos pos = stations(world, village).get(station);
        if (pos == null) {
            return;
        }
        worker.getLookControl().lookAt(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        worker.swingHand(net.minecraft.util.Hand.MAIN_HAND);
    }

    private record Ingredient(java.util.function.Predicate<ItemStack> match, int count) {}

    private static Ingredient planks(int n) {
        return new Ingredient(s -> s.isIn(ItemTags.PLANKS), n);
    }

    /** 通用合成：凑原料 → 真扣 → 用工位 → 产出。 */
    private static boolean make(ServerWorld world, Village village, VillagerEntityMCA worker,
                                Station station, Item output, int outCount, Ingredient... inputs) {
        for (Ingredient in : inputs) {
            int have = countIn(worker.getInventory(), in.match);
            if (have < in.count) {
                takeFromContainers(world, worker, containers(world, village), in.match, in.count - have, true);
            }
            if (countIn(worker.getInventory(), in.match) < in.count) {
                return false;
            }
        }
        for (Ingredient in : inputs) {
            if (!consume(worker, in.match, in.count)) return false;
        }
        useStation(world, village, worker, station);
        give(worker, new ItemStack(output, outCount));
        return true;
    }

    /** 熔炼：n 个原料 → n 个产物（熔炉/高炉/烟熏炉）。 */
    private static boolean smelt(ServerWorld world, Village village, VillagerEntityMCA worker,
                                 java.util.function.Predicate<ItemStack> input, Item output, int count) {
        int have = countIn(worker.getInventory(), input);
        if (have < count) {
            takeFromContainers(world, worker, containers(world, village), input, count - have, true);
        }
        int got = countIn(worker.getInventory(), input);
        if (got <= 0) return false;
        int n = Math.min(got, count);
        if (!consume(worker, input, n)) return false;
        useStation(world, village, worker, Station.FURNACE);
        give(worker, new ItemStack(output, n));
        return true;
    }

    /** 切石：n 个原料 → n 个产物（切石机）。 */
    private static boolean stonecut(ServerWorld world, Village village, VillagerEntityMCA worker,
                                    java.util.function.Predicate<ItemStack> input, Item output, int count) {
        return smelt(world, village, worker, input, output, count);
    }

    private static boolean craft(ServerWorld world, Village village, VillagerEntityMCA worker, Item item, int count, boolean toWorker) {
        if (toWorker && countIn(worker.getInventory(), s -> s.isOf(item)) >= count) return true;
        if (item == Items.RED_BED || isBedItem(item)) {
            return craftBed(world, village, worker, item, count);
        }
        if (item == Items.CHEST) {
            int made = 0;
            while (made < count && ensurePlanks(world, village, worker, 8)) {
                // chs.112：真扣 8 木板再产出箱子，否则每合成一个白得 8 木板。
                if (!consume(worker, s -> s.isIn(ItemTags.PLANKS), 8)) break;
                useStation(world, village, worker, Station.CRAFTING_TABLE);
                give(worker, new ItemStack(Items.CHEST, 1));
                made++;
            }
            return made > 0;
        }
        if (item == Items.OAK_PLANKS) {
            return ensurePlanks(world, village, worker, count);
        }
        if (item == Items.STICK) {
            int need = (count + 3) / 4;          // 2 木板 → 4 木棍
            if (!ensurePlanks(world, village, worker, need * 2)) return false;
            if (!consume(worker, s -> s.isIn(ItemTags.PLANKS), need * 2)) return false;
            useStation(world, village, worker, Station.CRAFTING_TABLE);
            give(worker, new ItemStack(Items.STICK, need * 4));
            return true;
        }
        if (item == Items.SHEARS) {
            if (takeFromContainers(world, worker, containers(world, village), s -> s.isOf(Items.IRON_INGOT), 2, true) < 2) {
                return false;
            }
            if (!consume(worker, s -> s.isOf(Items.IRON_INGOT), 2)) return false;
            useStation(world, village, worker, Station.CRAFTING_TABLE);
            give(worker, new ItemStack(Items.SHEARS, 1));
            return true;
        }
        // chs.126：羊毛 → 现场剪羊（原来只有做床时才剪，工地要羊毛就永远缺料）
        if (Registries.ITEM.getId(item).getPath().endsWith("_wool")) {
            return shearWool(world, village, worker, count);
        }
        // —————— chs.136：工具（采集工挖石头必须有镐，村里没镐就现做一把）——————
        if (item == Items.WOODEN_PICKAXE) {
            if (!ensurePlanks(world, village, worker, 3)) return false;
            if (!ensureSticks(world, village, worker, 2)) return false;
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.WOODEN_PICKAXE, 1,
                    planks(3), new Ingredient(s -> s.isOf(Items.STICK), 2));
        }
        if (item == Items.STONE_PICKAXE) {
            if (!ensureSticks(world, village, worker, 2)) return false;
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.STONE_PICKAXE, 1,
                    new Ingredient(s -> s.isOf(Items.COBBLESTONE), 3),
                    new Ingredient(s -> s.isOf(Items.STICK), 2));
        }
        if (item == Items.IRON_PICKAXE) {
            if (!ensureSticks(world, village, worker, 2)) return false;
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.IRON_PICKAXE, 1,
                    new Ingredient(s -> s.isOf(Items.IRON_INGOT), 3),
                    new Ingredient(s -> s.isOf(Items.STICK), 2));
        }
        if (item == Items.WOODEN_AXE) {
            if (!ensurePlanks(world, village, worker, 3)) return false;
            if (!ensureSticks(world, village, worker, 2)) return false;
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.WOODEN_AXE, 1,
                    planks(3), new Ingredient(s -> s.isOf(Items.STICK), 2));
        }
        if (item == Items.STONE_AXE) {
            if (!ensureSticks(world, village, worker, 2)) return false;
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.STONE_AXE, 1,
                    new Ingredient(s -> s.isOf(Items.COBBLESTONE), 3),
                    new Ingredient(s -> s.isOf(Items.STICK), 2));
        }
        if (item == Items.WOODEN_SHOVEL || item == Items.STONE_SHOVEL) {
            if (item == Items.WOODEN_SHOVEL && !ensurePlanks(world, village, worker, 1)) return false;
            if (!ensureSticks(world, village, worker, 2)) return false;
            return make(world, village, worker, Station.CRAFTING_TABLE, item, 1,
                    new Ingredient(s -> s.isOf(item == Items.WOODEN_SHOVEL ? Items.OAK_PLANKS : Items.COBBLESTONE), 1),
                    new Ingredient(s -> s.isOf(Items.STICK), 2));
        }
        // —————— chs.120：工作台类（木头/杂项）——————
        if (item == Items.CRAFTING_TABLE) {
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.CRAFTING_TABLE, 1, planks(4));
        }
        if (item == Items.TORCH) {
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.TORCH, count,
                    new Ingredient(s -> s.isOf(Items.STICK), count),
                    new Ingredient(s -> s.isOf(Items.COAL) || s.isOf(Items.CHARCOAL), count));
        }
        if (item == Items.LADDER) {
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.LADDER, count,
                    new Ingredient(s -> s.isOf(Items.STICK), count * 7));
        }
        if (item == Items.GLASS_PANE) {
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.GLASS_PANE, count * 16,
                    new Ingredient(s -> s.isOf(Items.GLASS), count * 6));
        }
        if (item == Items.OAK_DOOR) {
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.OAK_DOOR, count * 3, planks(count * 6));
        }
        if (item == Items.OAK_TRAPDOOR) {
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.OAK_TRAPDOOR, count * 2, planks(count * 6));
        }
        if (item == Items.OAK_FENCE) {
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.OAK_FENCE, count * 3,
                    planks(count * 4), new Ingredient(s -> s.isOf(Items.STICK), count * 2));
        }
        if (item == Items.STONE_BRICKS) {
            // 有切石机就切，没有就用工作台 4 石 → 4 石砖
            if (stations(world, village).containsKey(Station.STONECUTTER)) {
                return stonecut(world, village, worker,
                        s -> s.isOf(Items.STONE) || s.isOf(Items.COBBLESTONE), Items.STONE_BRICKS, count);
            }
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.STONE_BRICKS, count * 4,
                    new Ingredient(s -> s.isOf(Items.STONE), count * 4));
        }
        if (item == Items.BRICKS) {
            return make(world, village, worker, Station.CRAFTING_TABLE, Items.BRICKS, count,
                    new Ingredient(s -> s.isOf(Items.BRICK), count * 4));
        }
        // —————— 熔炉类 ——————
        if (item == Items.GLASS) {
            return smelt(world, village, worker, s -> s.isOf(Items.SAND), Items.GLASS, count);
        }
        if (item == Items.STONE) {
            return smelt(world, village, worker, s -> s.isOf(Items.COBBLESTONE), Items.STONE, count);
        }
        if (item == Items.SMOOTH_STONE) {
            return smelt(world, village, worker, s -> s.isOf(Items.STONE), Items.SMOOTH_STONE, count);
        }
        if (item == Items.CHARCOAL) {
            return smelt(world, village, worker, s -> s.isIn(ItemTags.LOGS), Items.CHARCOAL, count);
        }
        if (item == Items.IRON_INGOT) {
            return smelt(world, village, worker,
                    s -> s.isOf(Items.RAW_IRON) || s.isOf(Items.IRON_ORE) || s.isOf(Items.DEEPSLATE_IRON_ORE),
                    Items.IRON_INGOT, count);
        }
        // —————— 切石机类 ——————
        if (item == Items.STONE_BRICK_SLAB) {
            return stonecut(world, village, worker, s -> s.isOf(Items.STONE_BRICKS), Items.STONE_BRICK_SLAB, count * 2);
        }
        if (item == Items.STONE_BRICK_STAIRS) {
            return stonecut(world, village, worker, s -> s.isOf(Items.STONE_BRICKS), Items.STONE_BRICK_STAIRS, count);
        }
        if (item == Items.COBBLESTONE_STAIRS) {
            return stonecut(world, village, worker, s -> s.isOf(Items.COBBLESTONE), Items.COBBLESTONE_STAIRS, count);
        }
        if (item == Items.COBBLESTONE_SLAB) {
            return stonecut(world, village, worker, s -> s.isOf(Items.COBBLESTONE), Items.COBBLESTONE_SLAB, count * 2);
        }
        if (item == Items.COBBLESTONE_WALL) {
            return stonecut(world, village, worker, s -> s.isOf(Items.COBBLESTONE), Items.COBBLESTONE_WALL, count);
        }
        if (item == Items.POLISHED_ANDESITE) {
            return stonecut(world, village, worker, s -> s.isOf(Items.ANDESITE), Items.POLISHED_ANDESITE, count);
        }
        if (item == Items.POLISHED_DIORITE) {
            return stonecut(world, village, worker, s -> s.isOf(Items.DIORITE), Items.POLISHED_DIORITE, count);
        }
        if (item == Items.POLISHED_GRANITE) {
            return stonecut(world, village, worker, s -> s.isOf(Items.GRANITE), Items.POLISHED_GRANITE, count);
        }
        return false; // 其余物品不做（不做全配方表，够用就好）
    }

    /** chs.136：凑够 n 个木棍（2 木板 → 4 木棍）。 */
    private static boolean ensureSticks(ServerWorld world, Village village, VillagerEntityMCA worker, int need) {
        if (countIn(worker.getInventory(), s -> s.isOf(Items.STICK)) >= need) return true;
        takeFromContainers(world, worker, containers(world, village), s -> s.isOf(Items.STICK), need, true);
        if (countIn(worker.getInventory(), s -> s.isOf(Items.STICK)) >= need) return true;
        int missing = need - countIn(worker.getInventory(), s -> s.isOf(Items.STICK));
        int pairs = (missing + 3) / 4;
        if (!ensurePlanks(world, village, worker, pairs * 2)) return false;
        if (!consume(worker, s -> s.isIn(ItemTags.PLANKS), pairs * 2)) return false;
        give(worker, new ItemStack(Items.STICK, pairs * 4));
        return countIn(worker.getInventory(), s -> s.isOf(Items.STICK)) >= need;
    }

    /** 从村民背包真扣 n 个匹配物品（合成必须消耗原料）。 */
    private static boolean consume(VillagerEntityMCA worker, java.util.function.Predicate<ItemStack> predicate, int need) {
        Inventory inv = worker.getInventory();
        int left = need;
        for (int i = 0; i < inv.size() && left > 0; i++) {
            ItemStack stack = inv.getStack(i);
            if (stack.isEmpty() || !predicate.test(stack)) continue;
            int take = Math.min(left, stack.getCount());
            stack.decrement(take);
            left -= take;
        }
        inv.markDirty();
        return left <= 0;
    }

    /** 木板：先用现成木板，不够就砍/取出原木现锯。 */
    private static boolean ensurePlanks(ServerWorld world, Village village, VillagerEntityMCA worker, int need) {
        List<BlockPos> containers = containers(world, village);
        takeFromContainers(world, worker, containers, s -> s.isOf(Items.OAK_PLANKS), need, true);
        int have = countIn(worker.getInventory(), s -> s.isOf(Items.OAK_PLANKS));
        if (have >= need) {
            return true;
        }
        int missing = need - have;
        int logs = (missing + 3) / 4;
        int got = takeFromContainers(world, worker, containers, s -> s.isIn(ItemTags.LOGS), logs, false);
        if (got < logs) {
            return false;
        }
        // chs.120：锯木板也要"用工作台"（有工作台时看向它并挥手）
        useStation(world, village, worker, Station.CRAFTING_TABLE);
        give(worker, new ItemStack(Items.OAK_PLANKS, got * 4));
        return countIn(worker.getInventory(), s -> s.isOf(Items.OAK_PLANKS)) >= need;
    }

    /** 床：3 木板 + 3 羊毛；没羊毛就去剪羊。 */
    private static boolean craftBed(ServerWorld world, Village village, VillagerEntityMCA worker, Item bedItem, int count) {
        int made = 0;
        while (made < count) {
            if (!ensurePlanks(world, village, worker, 3)) {
                break;
            }
            Item wool = woolFor(bedItem);
            if (takeFromContainers(world, worker, containers(world, village), s -> s.isOf(wool), 3, true) < 3) {
                if (takeFromContainers(world, worker, containers(world, village), s -> s.isIn(ItemTags.WOOL), 3, true) >= 3) {
                    // 有什么颜色的羊毛就用什么颜色（床按实际羊毛颜色出）
                    Item actual = firstWoolIn(worker);
                    if (actual != null) {
                        bedItem = bedFromWool(actual);
                    }
                } else if (!shearWool(world, village, worker, 3)) {
                    return made > 0;
                }
            }
            // 修复（物品凭空消失）：原来是「先 consume 3 木板，再 consume 3 羊毛，羊毛不够就 break」——
            // 木板已经扣了、床却没做出来，直接蒸发。改成两个原料都先确认够，再一起扣。
            if (countIn(worker.getInventory(), s -> s.isIn(ItemTags.PLANKS)) < 3) {
                break;
            }
            Item actualWool = firstWoolIn(worker);
            if (actualWool == null || countIn(worker.getInventory(), s -> s.isOf(actualWool)) < 3) {
                break;
            }
            if (!consume(worker, s -> s.isIn(ItemTags.PLANKS), 3)) break;
            if (!consume(worker, s -> s.isOf(actualWool), 3)) break;
            give(worker, new ItemStack(bedItem, 1));
            made++;
        }
        return made > 0;
    }

    // —————————————————— 羊毛 ——————————————————

    /** 现场剪羊毛：先保证有剪刀，再找一只没剪过的羊。 */
    private static boolean shearWool(ServerWorld world, Village village, VillagerEntityMCA worker, int need) {
        if (!ensure(world, village, worker, Items.SHEARS, 1)) {
            return false; // 没剪刀、也没铁锭做剪刀：这次做不了
        }
        Box box = new Box(worker.getBlockPos()).expand(24);
        int got = 0;
        for (SheepEntity sheep : world.getEntitiesByClass(SheepEntity.class, box, s -> s.isAlive() && !s.isSheared())) {
            sheep.setSheared(true);
            Item wool = woolOf(sheep);
            give(worker, new ItemStack(wool, 1 + world.random.nextInt(3)));
            got++;
            if (got >= (need + 2) / 3) {
                break;
            }
        }
        if (got > 0) {
            // 剪刀掉 1 点耐久（原版剪羊毛的代价）
            ItemStack shears = mainOrInventory(worker, Items.SHEARS);
            if (shears != null && shears.getMaxDamage() > 0) {
                shears.damage(1, worker, e -> {
                });
            }
        }
        return got > 0;
    }

    private static Item woolOf(SheepEntity sheep) {
        String color = sheep.getColor().getName();
        Item item = Registries.ITEM.get(new Identifier(color + "_wool"));
        return item == Items.AIR ? Items.WHITE_WOOL : item;
    }

    private static Item woolFor(Item bedItem) {
        Identifier id = Registries.ITEM.getId(bedItem);
        if (id.getPath().endsWith("_bed")) {
            Item item = Registries.ITEM.get(new Identifier(id.getPath().replace("_bed", "_wool")));
            if (item != Items.AIR) {
                return item;
            }
        }
        return Items.WHITE_WOOL;
    }

    private static Item bedFromWool(Item wool) {
        Identifier id = Registries.ITEM.getId(wool);
        if (id.getPath().endsWith("_wool")) {
            Item bed = Registries.ITEM.get(new Identifier(id.getPath().replace("_wool", "_bed")));
            if (bed != Items.AIR) {
                return bed;
            }
        }
        return Items.RED_BED;
    }

    private static boolean isBedItem(Item item) {
        return Registries.ITEM.getId(item).getPath().endsWith("_bed");
    }

    private static Item firstWoolIn(VillagerEntityMCA worker) {
        for (int i = 0; i < worker.getInventory().size(); i++) {
            ItemStack stack = worker.getInventory().getStack(i);
            if (!stack.isEmpty() && stack.isIn(ItemTags.WOOL)) {
                return stack.getItem();
            }
        }
        return null;
    }

    // —————————————————— 取放工具 ——————————————————

    static int countIn(Inventory inventory, java.util.function.Predicate<ItemStack> predicate) {
        if (inventory == null) {
            return 0;
        }
        int n = 0;
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isEmpty() && predicate.test(stack)) {
                n += stack.getCount();
            }
        }
        return n;
    }

    /**
     * 从村民背包（及村庄容器）凑 n 个材料。
     *
     * @param toWorker true = 搬进村民背包（准备放置/继续用）；false = **就地吃掉**（合成消耗的中间品）
     */
    private static int takeFromContainers(ServerWorld world, VillagerEntityMCA worker, List<BlockPos> containers,
                                         java.util.function.Predicate<ItemStack> predicate, int need, boolean toWorker) {
        Inventory inv = worker.getInventory();
        if (!toWorker) {
            // 修复（物品凭空消失）：toWorker=false 是"就地消耗"语义（合成要真扣原料），
            // 原来是边扫边扣：背包扣完不够、再扫容器也不够时，调用方（如 ensurePlanks 第 421 行）
            // 判 got < need 直接 return false —— 已经扣掉的原木/木板再也回不来。
            // 现在改成"先数够、再一次性扣"：不够就一个都不动。
            int available = countIn(inv, predicate);
            for (BlockPos pos : containers) {
                if (available >= need) {
                    break;
                }
                Inventory chest = inventoryAt(world, pos);
                if (chest != null) {
                    available += countIn(chest, predicate);
                }
            }
            if (available < need) {
                return 0;
            }
            int left = need;
            for (int i = 0; i < inv.size() && left > 0; i++) {
                ItemStack stack = inv.getStack(i);
                if (stack.isEmpty() || !predicate.test(stack)) {
                    continue;
                }
                int take = Math.min(left, stack.getCount());
                stack.decrement(take);
                left -= take;
            }
            inv.markDirty();
            for (BlockPos pos : containers) {
                if (left <= 0) {
                    break;
                }
                Inventory chest = inventoryAt(world, pos);
                if (chest == null) {
                    continue;
                }
                VillageContainer.open(world, worker, pos);
                for (int i = 0; i < chest.size() && left > 0; i++) {
                    ItemStack stack = chest.getStack(i);
                    if (stack.isEmpty() || !predicate.test(stack)) {
                        continue;
                    }
                    int take = Math.min(left, stack.getCount());
                    stack.decrement(take);
                    left -= take;
                }
                chest.markDirty();
            }
            return need;
        }

        int got = 0;
        // chs.112 修复守恒：不管搬给村民还是就地合成，背包里的原料都必须真扣，
        // 否则"背包里已有木板"时合成会凭空多出产物。
        for (int i = 0; i < inv.size() && got < need; i++) {
            ItemStack stack = inv.getStack(i);
            if (stack.isEmpty() || !predicate.test(stack)) {
                continue;
            }
            // 搬给村民：先计数，产物随后 give 回来；这里不预扣，
            // 避免"把料搬进背包"和"give 产物"重复记账。
            got += Math.min(need - got, stack.getCount());
        }
        if (got >= need) {
            return got;
        }
        for (BlockPos pos : containers) {
            Inventory chest = inventoryAt(world, pos);
            if (chest == null) {
                continue;
            }
            VillageContainer.open(world, worker, pos);
            for (int i = 0; i < chest.size() && got < need; i++) {
                ItemStack stack = chest.getStack(i);
                if (stack.isEmpty() || !predicate.test(stack)) {
                    continue;
                }
                int take = Math.min(need - got, stack.getCount());
                ItemStack moved = stack.split(take);
                chest.markDirty();
                if (toWorker) {
                    give(worker, moved);
                }
                got += take;
            }
            if (got >= need) {
                break;
            }
        }
        return got;
    }

    private static void give(VillagerEntityMCA worker, ItemStack stack) {
        if (stack.isEmpty()) {
            return;
        }
        ItemStack rest = worker.getInventory().addStack(stack);
        if (!rest.isEmpty()) {
            net.minecraft.util.ItemScatterer.spawn(worker.getWorld(),
                    worker.getX(), worker.getY() + 0.5, worker.getZ(), rest);
        }
    }

    private static ItemStack mainOrInventory(VillagerEntityMCA worker, Item item) {
        if (worker.getMainHandStack().isOf(item)) {
            return worker.getMainHandStack();
        }
        for (int i = 0; i < worker.getInventory().size(); i++) {
            if (worker.getInventory().getStack(i).isOf(item)) {
                return worker.getInventory().getStack(i);
            }
        }
        return null;
    }

    private static Inventory inventoryAt(ServerWorld world, BlockPos pos) {
        if (pos == null) {
            return null;
        }
        return world.getBlockEntity(pos) instanceof Inventory inventory ? inventory : null;
    }

    /** 合成/取料用的容器：农库优先，其次税库、肉铺、渔屋、石匠铺。 */
    static List<BlockPos> containers(ServerWorld world, Village village) {
        List<BlockPos> list = new ArrayList<>();
        VillageUpkeep upkeep = VillageUpkeep.get(world);
        for (BlockPos pos : upkeep.villageContainers(world, village)) {
            if (!list.contains(pos)) {
                list.add(pos);
            }
        }
        // chs.111：村里还没有农库/税库时，按"村界内任意容器"兜底 —— 与材料池同一口径，
        // 否则小村庄/测试村永远找不到原料，村民看起来"不会合成"。
        for (BlockPos pos : VillageMaterials.containers(world, village)) {
            if (!list.contains(pos)) {
                list.add(pos);
            }
        }
        return list;
    }
}
