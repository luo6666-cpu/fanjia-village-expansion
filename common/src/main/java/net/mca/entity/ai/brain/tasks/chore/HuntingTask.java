package net.mca.entity.ai.brain.tasks.chore;

import com.google.common.collect.ImmutableMap;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.Chore;
import net.mca.util.InventoryUtils;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.ai.brain.MemoryModuleState;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.entity.passive.AnimalEntity;
import net.minecraft.entity.passive.TameableEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.SwordItem;
import net.minecraft.server.world.ServerWorld;

import java.util.Comparator;

public class HuntingTask extends AbstractChoreTask {
    private int ticks = 0;
    private int nextAction = 0;
    private AnimalEntity target = null;

    public HuntingTask() {
        super(ImmutableMap.of(MemoryModuleType.LOOK_TARGET, MemoryModuleState.VALUE_ABSENT, MemoryModuleType.WALK_TARGET, MemoryModuleState.VALUE_ABSENT));
    }

    @Override
    protected boolean shouldRun(ServerWorld world, VillagerEntityMCA villager) {
        return villager.getVillagerBrain().getCurrentJob() == Chore.HUNT && super.shouldRun(world, villager);
    }

    @Override
    protected boolean shouldKeepRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        return shouldRun(world, villager);
    }

    @Override
    protected void finishRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        // chs.113 修复：原来无条件清空主手（手里的东西直接蒸发）。先放回背包，塞不下就掉脚边。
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
            int i = InventoryUtils.getFirstSlotContainingItem(villager.getInventory(), stack -> stack.getItem() instanceof SwordItem);
            if (i == -1) {
                abandonJobWithMessage("chore.hunting.nosword");
            } else {
                // chs.113：先从背包移除再上手（原来引用共享 → 存档/死亡时复制）
                ItemStack stack = villager.getInventory().removeStack(i, 1);
                villager.setStackInHand(villager.getDominantHand(), stack);
            }
        }
    }

    @Override
    protected void keepRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        super.keepRunning(world, villager, time);

        if (!InventoryUtils.contains(villager.getInventory(), SwordItem.class) && !villager.hasStackEquipped(villager.getDominantSlot())) {
            abandonJobWithMessage("chore.hunting.nosword");
        } else if (!villager.hasStackEquipped(villager.getDominantSlot())) {
            int i = InventoryUtils.getFirstSlotContainingItem(villager.getInventory(), stack -> stack.getItem() instanceof SwordItem);
            // chs.113：先从背包移除再上手
            ItemStack stack = villager.getInventory().removeStack(i, 1);
            villager.setStackInHand(villager.getDominantHand(), stack);
        }

        if (target == null) {
            ticks++;

            if (ticks >= nextAction) {
                ticks = 0;
                if (villager.getWorld().random.nextFloat() >= 0.0D) {
                    villager.getWorld().getNonSpectatingEntities(AnimalEntity.class, villager.getBoundingBox().expand(15, 3, 15)).stream()
                            .filter(a -> !(a instanceof TameableEntity))
                            .filter(a -> !a.isBaby())
                            .min(Comparator.comparingDouble(villager::squaredDistanceTo))
                            .ifPresent(animal -> {
                                target = animal;
                                villager.moveTowards(target.getBlockPos(), 1.0f);
                            });
                }

                nextAction = 50;

                if (target == null) {
                    failedTicks = FAILED_COOLDOWN;
                }
            }
        } else {
            villager.moveTowards(target.getBlockPos());

            if (target.isDead()) {
                // search for EntityItems around the target and grab them
                villager.getWorld().getNonSpectatingEntities(ItemEntity.class, villager.getBoundingBox().expand(15, 3, 15)).forEach(item -> {
                    // chs.113 修复：背包满时 addStack 的余量原来被忽略，紧接着 discard 把地面物品删掉 —— 物品凭空消失。
                    ItemStack rest = villager.getInventory().addStack(item.getStack());
                    if (rest.isEmpty()) {
                        item.discard();
                    } else {
                        item.setStack(rest);
                    }
                });
                target = null;
            } else if (villager.squaredDistanceTo(target) <= 12.25F) {
                villager.moveTowards(target.getBlockPos());
                villager.swingHand(villager.getDominantHand());
                target.damage(world.getDamageSources().mobAttack(villager), 6.0F);
                villager.getMainHandStack().damage(1, villager, e -> e.sendEquipmentBreakStatus(e.getDominantSlot()));
            }
        }
    }
}
