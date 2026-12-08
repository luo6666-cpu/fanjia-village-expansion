package net.mca.entity.ai.brain.tasks.chore;

import com.google.common.collect.ImmutableMap;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.Chore;
import net.mca.entity.ai.TaskUtils;
import net.mca.util.InventoryUtils;
import net.minecraft.block.*;
import net.minecraft.entity.ai.brain.MemoryModuleState;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.BlockItem;
import net.minecraft.item.BoneMealItem;
import net.minecraft.item.HoeItem;
import net.minecraft.item.ItemStack;
import net.minecraft.loot.context.LootContextParameterSet;
import net.minecraft.loot.context.LootContextParameters;
import net.minecraft.loot.context.LootContextTypes;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

public class HarvestingTask extends AbstractChoreTask {
    /** chs.179：和施工审计同一个开关，方便一起看日志。 */
    private static final boolean FARM_LOG = Boolean.getBoolean("mca.houseAcceptance");

    private static final int ITEM_READY = 0;
    private static final int ITEM_FOUND = 1;
    private static final int ITEM_MISSING = 2;

    private final List<BlockPos> plantable = new ArrayList<>();
    private final List<BlockPos> harvestable = new ArrayList<>();
    private final List<BlockPos> bonemealable = new ArrayList<>();
    /** chs.179：可以用锄头耕成耕地的土块（水周围 4 格内）。 */
    private final List<BlockPos> tillable = new ArrayList<>();

    private int lastLandScan = -1200;
    private int lastCropScan = -1200;
    private int workingTick = 0;
    /** chs.189：走过去太久（够不着/被围住）就放弃这一格，避免卡死在不可达目标上。 */
    private int walkTick = 0;

    private BlockPos currentPos;

    public HarvestingTask() {
        super(ImmutableMap.of(
                MemoryModuleType.LOOK_TARGET, MemoryModuleState.VALUE_ABSENT,
                MemoryModuleType.WALK_TARGET, MemoryModuleState.VALUE_ABSENT
        ));
    }

    @Override
    protected boolean shouldRun(ServerWorld world, VillagerEntityMCA villager) {
        return villager.getVillagerBrain().getCurrentJob() == Chore.HARVEST && super.shouldRun(world, villager);
    }

    @Override
    protected boolean shouldKeepRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        return currentPos != null && shouldRun(world, villager);
    }

    @Override
    protected void finishRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        // chs.113 修复：原来无条件清空主手（村民手里的东西直接蒸发）。先放回背包，塞不下就掉脚边。
        ItemStack stack = villager.getStackInHand(villager.getDominantHand());
        if (!stack.isEmpty()) {
            villager.setStackInHand(villager.getDominantHand(), ItemStack.EMPTY);
            ItemStack rest = villager.getInventory().addStack(stack);
            if (!rest.isEmpty()) {
                net.minecraft.block.Block.dropStack(world, villager.getBlockPos(), rest);
            }
        }

        if (currentPos != null) {
            plantable.remove(currentPos);
            harvestable.remove(currentPos);
            bonemealable.remove(currentPos);
            tillable.remove(currentPos);
            currentPos = null;
        }
    }

    @Override
    protected void run(ServerWorld world, VillagerEntityMCA villager, long time) {
        super.run(world, villager, time);

        if (!villager.hasStackEquipped(villager.getDominantSlot())) {
            int i = InventoryUtils.getFirstSlotContainingItem(villager.getInventory(), stack -> stack.getItem() instanceof HoeItem);
            if (i == -1) {
                abandonJobWithMessage("chore.harvesting.nohoe");
            } else {
                // chs.113：先从背包移除再上手，避免同一件物品同时存在于两个槽（存档/死亡时复制）
                ItemStack stack = villager.getInventory().removeStack(i, 1);
                villager.setStackInHand(villager.getDominantHand(), stack);
            }
        }

        if (this.villager == null) {
            this.villager = villager;
        }

        // equip hoe
        if (!InventoryUtils.contains(villager.getInventory(), HoeItem.class) && !villager.hasStackEquipped(villager.getDominantSlot())) {
            abandonJobWithMessage("chore.harvesting.nohoe");
        } else if (!villager.hasStackEquipped(villager.getDominantSlot())) {
            int i = InventoryUtils.getFirstSlotContainingItem(villager.getInventory(), stack -> stack.getItem() instanceof HoeItem);
            ItemStack stack = villager.getInventory().removeStack(i, 1);
            villager.setStackInHand(villager.getDominantHand(), stack);
        }

        // chs.179：扫描更勤（原来 60 秒才扫一次，地里的活根本干不完），且列表空了立刻重扫
        if ((plantable.isEmpty() || tillable.isEmpty()) && villager.age - lastLandScan > 200) {
            searchUnusedFarmLand(32, 8);
            lastLandScan = villager.age;
        }

        if (harvestable.isEmpty() && villager.age - lastCropScan > 200) {
            searchCrop(32, 8);
            lastCropScan = villager.age;
        }

        // chs.179 修复（用户反馈"不去收获成熟的小麦"）：原来**永远优先种地**，
        // 只要还有空耕地就一直在种，成熟的小麦排不上号。现在改成：
        // 收割 > 补种 > 耕地（新）> 骨粉，并且从最近的 5 个目标里随机挑一个，
        // 避免几个村民挤在同一格上（用户反馈"经常一起呆在一个地方"）。
        // chs.194：实测"可耕=38 却一次没耕过"——收割队列永远是满的，耕地永远排不上。
        // 给耕地固定 25% 的份额（像玩家顺手开荒一样），保证扩地一定会发生。
        currentPos = null;
        if (!tillable.isEmpty() && villager.getRandom().nextInt(4) == 0) {
            currentPos = pickSpread(villager, tillable);
            if (currentPos != null && FARM_LOG) {
                net.mca.MCA.LOGGER.info("[MCA/Farm] {} 优先耕地 {} dist={}", villager.getUuid(),
                        currentPos.toShortString(),
                        String.format("%.1f", Math.sqrt(villager.squaredDistanceTo(Vec3d.ofBottomCenter(currentPos)))));
            }
        }
        if (currentPos == null) {
            currentPos = TaskUtils.getNearestPoint(villager.getBlockPos(), harvestable);
        }
        if (currentPos == null) {
            // chs.192 修复（实测：可种=5 一直不清零，村民永远轮不到耕地）：
            // 只要还有"空耕地"就一直在补种，耕地的分支永远走不到。
            // 现在 1/3 概率优先耕地（没种子时 100% 先耕地），保证扩地一定会发生。
            boolean canPlant = hasSeeds(villager) && !plantable.isEmpty();
            boolean canTill = !tillable.isEmpty();
            boolean tillFirst = canTill && (!canPlant || villager.getRandom().nextInt(3) == 0);
            if (tillFirst) {
                currentPos = pickSpread(villager, tillable);
            }
            if (currentPos == null && canPlant) {
                currentPos = pickSpread(villager, plantable);
            }
            if (currentPos == null && canTill) {
                currentPos = pickSpread(villager, tillable);
            }
            if (currentPos != null && tillable.contains(currentPos) && FARM_LOG) {
                net.mca.MCA.LOGGER.info("[MCA/Farm] {} 选中耕地目标 {} tillable={} dist={}",
                        villager.getUuid(), currentPos.toShortString(), isTillable(currentPos),
                        String.format("%.1f", Math.sqrt(villager.squaredDistanceTo(Vec3d.ofBottomCenter(currentPos)))));
            }
        }
        if (currentPos == null) {
            currentPos = pickSpread(villager, bonemealable);
            if (currentPos != null) {
                swapItem(stack -> stack.getItem() instanceof BoneMealItem);
            }
        }
    }

    private boolean isValidFarmland(BlockPos pos) {
        BlockState state = villager.getWorld().getBlockState(pos);
        return state.getBlock() instanceof FarmlandBlock
                && state.canPlaceAt(villager.getWorld(), pos)
                && villager.getWorld().getBlockState(pos.up()).isAir();
    }

    private boolean isValidMature(BlockPos pos) {
        BlockState state = villager.getWorld().getBlockState(pos);
        return (state.getBlock() instanceof CropBlock crop && crop.isMature(state))
                || state.getBlock() instanceof GourdBlock;
    }

    private boolean isValidImmature(BlockPos pos) {
        BlockState state = villager.getWorld().getBlockState(pos);
        return (state.getBlock() instanceof CropBlock crop && !crop.isMature(state));
    }

    private void searchCrop(int rangeX, int rangeY) {
        List<BlockPos> nearbyCrops = TaskUtils.getNearbyBlocks(villager.getBlockPos(), villager.getWorld(),
                blockState -> blockState.getBlock() instanceof CropBlock || blockState.getBlock() instanceof GourdBlock, rangeX, rangeY);

        harvestable.addAll(nearbyCrops.stream().filter(this::isValidMature).toList());

        if (hasBoneMeal()) {
            bonemealable.addAll(nearbyCrops.stream().filter(this::isValidImmature).toList());
        } else {
            bonemealable.clear();
        }
    }

    /** chs.183：背包里有没有可以种下去的种子/作物。 */
    private boolean hasSeeds(VillagerEntityMCA villager) {
        return InventoryUtils.stream(villager.getInventory()).anyMatch(stack -> !stack.isEmpty()
                && stack.getItem() instanceof BlockItem blockItem
                && blockItem.getBlock() instanceof CropBlock);
    }

    private boolean hasBoneMeal() {
        return InventoryUtils.contains(villager.getInventory(), BoneMealItem.class);
    }

    private void searchUnusedFarmLand(int rangeX, int rangeY) {
        plantable.clear();
        tillable.clear();
        plantable.addAll(TaskUtils.getNearbyBlocks(villager.getBlockPos(), villager.getWorld(),
                        blockState -> blockState.isOf(Blocks.FARMLAND), rangeX, rangeY)
                .stream()
                .filter(this::isValidFarmland)
                .toList());
        // chs.179：可灌溉的土块（水周围 4 格内）→ 用锄头耕成耕地
        tillable.addAll(TaskUtils.getNearbyBlocks(villager.getBlockPos(), villager.getWorld(),
                        blockState -> blockState.isOf(Blocks.DIRT) || blockState.isOf(Blocks.GRASS_BLOCK)
                                || blockState.isOf(Blocks.DIRT_PATH), rangeX, rangeY)
                .stream()
                .filter(this::isTillable)
                .toList());
        if (FARM_LOG) {
            net.mca.MCA.LOGGER.info("[MCA/Farm] {} 扫描: 可种={} 可耕={} 可收={}",
                    villager.getUuid(), plantable.size(), tillable.size(), harvestable.size());
        }
    }

    /** chs.179：这一格土能不能耕成耕地（上方是空气 + 水平 4 格内有水源，上下不算）。 */
    private boolean isTillable(BlockPos pos) {
        var world = villager.getWorld();
        // chs.191 修复（实测：村民一直在追"可耕地"，却一次都没耕到）：
        // 扫描范围是 ±8 格，把**地下的**泥土（洞穴里旁边正好有水）也算成了可耕地，
        // 村民走不过去、永远到不了 → 现在只认"和自己差不多高"的地面。
        if (Math.abs(pos.getY() - villager.getBlockY()) > 3) {
            return false;
        }
        if (!world.getBlockState(pos.up()).isAir() || !world.getBlockState(pos.up(2)).isAir()) {
            return false;
        }
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                BlockPos water = pos.add(dx, 0, dz);
                if (world.getBlockState(water).getFluidState().isIn(net.minecraft.registry.tag.FluidTags.WATER)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** chs.179：从最近的 5 个目标里随机挑一个，避免所有村民挤在同一格。 */
    private BlockPos pickSpread(VillagerEntityMCA villager, List<BlockPos> list) {
        if (list.isEmpty()) {
            return null;
        }
        List<BlockPos> sorted = new ArrayList<>(list);
        sorted.sort(java.util.Comparator.comparingDouble(p -> villager.squaredDistanceTo(Vec3d.ofCenter(p))));
        int n = Math.min(5, sorted.size());
        return sorted.get(villager.getRandom().nextInt(n));
    }

    @Override
    protected void keepRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        villager.moveTowards(currentPos);

        // chs.189 修复（实测：扫描出 76 个可耕地，却一次都没耕 —— 村民卡在够不着的目标上）：
        // 走过去超过 12 秒还没到就放弃这一格，换下一个。
        if (villager.squaredDistanceTo(Vec3d.ofBottomCenter(currentPos)) > 20) {
            if (++walkTick > 600) {
                plantable.remove(currentPos);
                harvestable.remove(currentPos);
                bonemealable.remove(currentPos);
                tillable.remove(currentPos);
                currentPos = null;
                walkTick = 0;
                workingTick = 0;
                return;
            }
        } else {
            walkTick = 0;
        }

        // work
        if (villager.squaredDistanceTo(Vec3d.ofBottomCenter(currentPos)) <= 20) {
            workingTick++;
            if (workingTick % 5 == 0) {
                villager.swingHand(villager.getDominantHand());
            }
            // chs.179：40 tick（2 秒）一格太慢，改成 12 tick；并且耕过的地立刻加入可种植列表
            if (workingTick > 12) {
                plantable.remove(currentPos);
                harvestable.remove(currentPos);
                bonemealable.remove(currentPos);
                tillable.remove(currentPos);

                if (FARM_LOG) {
                    net.mca.MCA.LOGGER.info("[MCA/Farm] {} 到达 {} farmland={} tillable={} mature={}",
                            villager.getUuid(), currentPos.toShortString(),
                            isValidFarmland(currentPos), isTillable(currentPos), isValidMature(currentPos));
                }
                if (isValidFarmland(currentPos)) {
                    if (FARM_LOG) {
                        net.mca.MCA.LOGGER.info("[MCA/Farm] {} 补种 @ {}", villager.getUuid(), currentPos.toShortString());
                    }
                    plantSeeds(world, villager, currentPos.up(), null);
                } else if (isTillable(currentPos)) {
                    // chs.179：用锄头把可灌溉的土块耕成耕地，耕完立刻可以补种
                    world.setBlockState(currentPos, Blocks.FARMLAND.getDefaultState(), Block.NOTIFY_ALL);
                    villager.swingHand(villager.getDominantHand());
                    ItemStack hoe = villager.getMainHandStack();
                    if (hoe.getItem() instanceof HoeItem) {
                        hoe.damage(1, villager, v -> { });
                    }
                    plantable.add(currentPos);
                    if (FARM_LOG) {
                        net.mca.MCA.LOGGER.info("[MCA/Farm] {} 耕地 @ {}", villager.getUuid(), currentPos.toShortString());
                    }
                } else if (isValidMature(currentPos)) {
                    BlockState state = world.getBlockState(currentPos);
                    if (state.getBlock() instanceof GourdBlock) {
                        harvestCrops(world, currentPos);
                    } else {
                        if (FARM_LOG) {
                            net.mca.MCA.LOGGER.info("[MCA/Farm] {} 收割 @ {}", villager.getUuid(), currentPos.toShortString());
                        }
                        harvestCrops(world, currentPos);
                        plantSeeds(world, villager, currentPos, state.getBlock());
                    }
                } else if (isValidImmature(currentPos)) {
                    bonemealCrop(world, villager, currentPos);

                    if (!hasBoneMeal()) {
                        bonemealable.clear();
                    }
                }

                workingTick = 0;
                walkTick = 0;
                currentPos = null;
            }
        }
    }

    /**
     * Finds a matching item and places it in the villager's main hand slot.
     */
    private int swapItem(Predicate<ItemStack> find) {
        ItemStack stack = villager.getMainHandStack();
        if (find.test(stack)) {
            return ITEM_READY;
        }
        Inventory inventory = villager.getInventory();
        int slot = InventoryUtils.getFirstSlotContainingItem(inventory, find);
        if (slot < 0) {
            return ITEM_MISSING;
        }
        // chs.113：从背包移除再上手（原来只是把引用塞进手，物品会同时在两个槽里）
        villager.setStackInHand(villager.getDominantHand(), inventory.removeStack(slot, 1));
        return ITEM_FOUND;
    }

    private void plantSeeds(ServerWorld world, VillagerEntityMCA villager, BlockPos target, Block block) {
        BlockHitResult hitResult = new BlockHitResult(
                Vec3d.ofBottomCenter(target),
                Direction.DOWN,
                target,
                true
        );

        Optional<ItemStack> stack = InventoryUtils.stream(villager.getInventory())
                .filter(s -> !s.isEmpty() && s.getItem() instanceof BlockItem blockItem && blockItem.getBlock() == block)
                .findAny();

        if (stack.isEmpty()) {
            stack = InventoryUtils.stream(villager.getInventory())
                    .filter(s -> !s.isEmpty() && s.getItem() instanceof BlockItem blockItem && blockItem.getBlock() instanceof CropBlock)
                    .findAny();
        }

        stack.ifPresentOrElse(s -> {
            world.setBlockState(hitResult.getBlockPos(), ((BlockItem) s.getItem()).getBlock().getDefaultState(), Block.NOTIFY_ALL);
            s.decrement(1);
            villager.swingHand(villager.getDominantHand());
            bonemealable.add(target);
        }, () -> {
            getAssigningPlayer().ifPresent(p -> villager.sendChatMessage(p, "chore.harvesting.noseed"));
        });
    }

    private void bonemealCrop(ServerWorld world, VillagerEntityMCA villager, BlockPos pos) {
        if (swapItem(stack -> stack.getItem() instanceof BoneMealItem) == ITEM_READY && BoneMealItem.useOnFertilizable(villager.getEquippedStack(villager.getDominantSlot()), world, pos)) {
            villager.swingHand(villager.getDominantHand());
        }
    }

    private void harvestCrops(ServerWorld world, BlockPos pos) {
        // chs.100：走原版破坏（drop=true）——战利品表、作物特殊掉落（种子/额外产物）、经验全由原版算，
        // 不再"手动 generateLoot 再塞背包"。掉出来的东西由村民自己在原地捡。
        if (world.breakBlock(pos, true, villager)) {
            net.mca.server.world.data.VillageBreak.collectDrops(world, villager);
        }
    }
}
