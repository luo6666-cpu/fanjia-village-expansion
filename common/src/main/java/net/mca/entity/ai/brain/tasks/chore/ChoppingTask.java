package net.mca.entity.ai.brain.tasks.chore;

import com.google.common.collect.ImmutableMap;
import com.google.gson.JsonSyntaxException;
import net.mca.Config;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.Chore;
import net.mca.entity.ai.TaskUtils;
import net.mca.util.InventoryUtils;
import net.mca.util.RegistryHelper;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.entity.ai.brain.MemoryModuleState;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.item.AxeItem;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class ChoppingTask extends AbstractChoreTask {
    private int chopTicks, targetTreeTicks;
    private BlockPos targetTree;

    public ChoppingTask() {
        super(ImmutableMap.of(MemoryModuleType.LOOK_TARGET, MemoryModuleState.VALUE_ABSENT, MemoryModuleType.WALK_TARGET, MemoryModuleState.VALUE_ABSENT));
    }

    @Override
    protected boolean shouldRun(ServerWorld world, VillagerEntityMCA villager) {
        return villager.getVillagerBrain().getCurrentJob() == Chore.CHOP && super.shouldRun(world, villager);
    }

    @Override
    protected boolean shouldKeepRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        return shouldRun(world, villager);
    }

    @Override
    protected void finishRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        // chs.113 修复：原来无条件清空主手 —— 村民手里原本拿的东西（玩家给的装备/工具）直接蒸发。
        // 现在先放回背包，塞不下就掉在脚边。
        ItemStack stack = villager.getStackInHand(villager.getDominantHand());
        if (!stack.isEmpty()) {
            villager.setStackInHand(villager.getDominantHand(), ItemStack.EMPTY);
            ItemStack rest = villager.getInventory().addStack(stack);
            if (!rest.isEmpty()) {
                net.minecraft.block.Block.dropStack(world, villager.getBlockPos(), rest);
            }
        }
    }

    @Override
    protected void run(ServerWorld world, VillagerEntityMCA villager, long time) {
        super.run(world, villager, time);

        if (!villager.hasStackEquipped(villager.getDominantSlot())) {
            int i = InventoryUtils.getFirstSlotContainingItem(villager.getInventory(), stack -> stack.getItem() instanceof AxeItem);
            if (i == -1) {
                abandonJobWithMessage("chore.chopping.noaxe");
            } else {
                // chs.113 修复：原来直接把手里的引用塞进装备槽，物品同时存在于背包和手上 → 存档/死亡时复制。
                // 必须先从背包移除。
                ItemStack picked = villager.getInventory().removeStack(i, 1);
                villager.setStackInHand(villager.getDominantHand(), picked);
            }
        }
    }

    @Override
    protected void keepRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        if (this.villager == null) this.villager = villager;

        if (!InventoryUtils.contains(villager.getInventory(), AxeItem.class) && !villager.hasStackEquipped(villager.getDominantSlot())) {
            abandonJobWithMessage("chore.chopping.noaxe");
        } else if (!villager.hasStackEquipped(villager.getDominantSlot())) {
            int i = InventoryUtils.getFirstSlotContainingItem(villager.getInventory(), stack -> stack.getItem() instanceof AxeItem);
            // chs.113：同样必须从背包移除，避免同一件物品同时挂在手上和背包里
            ItemStack stack = villager.getInventory().removeStack(i, 1);
            villager.setStackInHand(villager.getDominantHand(), stack);
        }

        if (targetTree == null) {
            List<BlockPos> nearbyLogs = TaskUtils.getNearbyBlocks(villager.getBlockPos(), world, (blockState -> blockState.isIn(BlockTags.LOGS)), 15, 5);
            List<BlockPos> nearbyTrees = new ArrayList<>();

            // valid "trees" are logs on the ground with leaves around them
            nearbyLogs.stream()
                    .filter(log -> isTreeStartLog(world, log))
                    .forEach(nearbyTrees::add);
            targetTree = TaskUtils.getNearestPoint(villager.getBlockPos(), nearbyTrees);

            if (targetTree != null) {
                ItemStack stack = villager.getStackInHand(villager.getDominantHand());
                BlockPos pos = targetTree;
                BlockState state;
                while ((state = world.getBlockState(pos)).isIn(BlockTags.LOGS)) {
                    targetTreeTicks += getTicksFor(state, 60) / stack.getMiningSpeedMultiplier(state);
                    pos = pos.add(0, 1, 0);
                }
            }

            failedTicks = FAILED_COOLDOWN;
            return;
        }

        villager.moveTowards(targetTree);

        BlockState state = world.getBlockState(targetTree);
        if (state.isIn(BlockTags.LOGS)) {
            villager.swingHand(villager.getDominantHand());
            chopTicks++;

            // cut down a tree every few seconds, dependent on config + the mining speed multiplier
            if (chopTicks >= targetTreeTicks) {
                chopTicks = 0;

                destroyTree(world, targetTree);
            }
        } else {
            targetTree = null;
            targetTreeTicks = 0;
        }
        super.keepRunning(world, villager, time);
    }

    /**
     * Returns trues if origin is bottom point of tree.
     */
    private boolean isTreeStartLog(ServerWorld world, BlockPos origin) {
        if (!world.getBlockState(origin).isIn(BlockTags.LOGS)) {
            return false;
        }

        // ensure we're looking at a valid tree before continuing
        if (!isValidTree(world, origin.down())) {
            return false;
        }

        // check upside continues and valid leaves exist.
        BlockPos.Mutable posUp = origin.mutableCopy(); // copy as mutable for reduce resources
        for (int y = 0; y < Config.getInstance().maxTreeHeight; y++) {
            BlockState up = world.getBlockState(posUp.setY(posUp.getY() + 1)); // use set directly instead of "pos_up.move(Direction.UP)" (set is faster)
            if (up.isIn(BlockTags.LOGS)) {continue;} else return up.isIn(BlockTags.LEAVES);
        }
        return false;
    }

    private void destroyTree(ServerWorld world, BlockPos origin) {
        ItemStack stack = villager.getStackInHand(villager.getDominantHand());
        BlockPos pos = origin;
        BlockState state;

        while ((state = world.getBlockState(pos)).isIn(BlockTags.LOGS)) {
            // chs.100：drop=true → 原版战利品表（原木/树苗/苹果等）、方块实体、经验全部走原版；
            // 掉出来的东西由村民自己在原地捡（不再手动 new ItemStack(block, 1)）。
            if (world.breakBlock(pos, true, villager)) {
                pos = pos.add(0, 1, 0);
                net.mca.server.world.data.VillageBreak.collectDrops(world, villager);
                if (!stack.isEmpty() && stack.getMaxDamage() > 0) {
                    stack.damage(1, villager, e -> e.sendEquipmentBreakStatus(e.getDominantSlot()));
                }
            } else {
                break;
            }
        }
    }

    private boolean isValidTree(ServerWorld world, Vec3d pos) {
        return isValidTree(world, BlockPos.ofFloored(pos));
    }

    private boolean isValidTree(ServerWorld world, BlockPos pos) {
        // Similar logic to WanderOrTeleportToTargetTask#isAreaSafe
        final BlockState state = world.getBlockState(pos);
        final Identifier stateId = Registries.BLOCK.getId(state.getBlock());
        for (String blockId : Config.getInstance().validTreeSources) {
            // chs.113：配置里可能有空串，charAt(0) 会越界
            if (blockId == null || blockId.isEmpty()) {
                continue;
            }
            if (blockId.equals(stateId.toString())) {
                return true;
            } else if (blockId.charAt(0) == '#') {
                // chs.113：原来用 new Identifier(...) + throw JsonSyntaxException —— 配置写错就从 AI tick 抛穿崩服。
                // 现在只记一条日志并跳过。
                Identifier identifier = Identifier.tryParse(blockId.substring(1));
                if (identifier == null) {
                    continue;
                }
                TagKey<Block> tag = TagKey.of(RegistryKeys.BLOCK, identifier);
                if (tag != null && !RegistryHelper.isTagEmpty(tag)) {
                    if (state.isIn(tag)) {
                        return true;
                    }
                } else {
                    net.mca.MCA.LOGGER.warn("[MCA] validTreeSources 里有未知方块标签，已跳过：{}", identifier);
                }
            }
        }
        return false;
    }

    private int getTicksFor(BlockState state, int fallback) {
        // Similar logic to WanderOrTeleportToTargetTask#isAreaSafe
        final Map<String, Integer> sources = Config.getInstance().maxTreeTicks;
        final Identifier stateId = Registries.BLOCK.getId(state.getBlock());
        for (String blockId : sources.keySet()) {
            if (blockId == null || blockId.isEmpty()) {
                continue;
            }
            if (blockId.equals(stateId.toString())) {
                return sources.get(blockId);
            } else if (blockId.charAt(0) == '#') {
                Identifier identifier = Identifier.tryParse(blockId.substring(1));
                if (identifier == null) {
                    continue;
                }
                TagKey<Block> tag = TagKey.of(RegistryKeys.BLOCK, identifier);
                if (tag != null && !RegistryHelper.isTagEmpty(tag)) {
                    if (state.isIn(tag)) {
                        return sources.get(blockId);
                    }
                } else {
                    net.mca.MCA.LOGGER.warn("[MCA] maxTreeTicks 里有未知方块标签，已跳过：{}", identifier);
                }
            }
        }
        return fallback;
    }
}
