package net.mca.entity.ai.brain.tasks;

import com.google.common.collect.ImmutableMap;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.ConversationManager;
import net.mca.entity.ai.MemoryModuleTypeMCA;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.ai.brain.MemoryModuleState;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.entity.ai.brain.task.LookTargetUtil;
import net.minecraft.entity.ai.brain.task.MultiTickTask;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Vec3d;

import java.util.Optional;

public class DeliverMessageTask extends MultiTickTask<VillagerEntityMCA> {
    private static final int TALKING_TIME_MIN = 100;
    private static final int TALKING_TIME_MAX = 500;
    private static final long MIN_TIME_BETWEEN_SOUND = 20 * 60 * 5;

    private ConversationManager.Message message = null;
    private Entity receiver = null;

    private int talked;

    private long lastInteraction = Long.MIN_VALUE;
    private Vec3d lastInteractionPos;

    public DeliverMessageTask() {
        super(ImmutableMap.of(
                MemoryModuleType.WALK_TARGET, MemoryModuleState.REGISTERED,
                MemoryModuleType.LOOK_TARGET, MemoryModuleState.REGISTERED,
                MemoryModuleType.INTERACTION_TARGET, MemoryModuleState.REGISTERED
        ), 600);
    }

    @Override
    protected boolean shouldRun(ServerWorld world, VillagerEntityMCA villager) {
        if (villager.getBrain().getOptionalMemory(MemoryModuleType.ATTACK_TARGET).isPresent()) {
            return false;
        }

        // Get potential message
        Optional<ConversationManager.Message> optionalMessage = getMessage(villager);
        // Set new message if it exists
        optionalMessage.ifPresent((m) -> {
            message = m;
            receiver = message.getReceiver();
        });

        // We only run if a message exists and the villager can see the player
        return optionalMessage.isPresent() && isWithinSeeRange(villager, receiver);
    }

    @Override
    protected void run(ServerWorld world, VillagerEntityMCA villager, long time) {
        talked = 0;
    }

    @Override
    protected boolean shouldKeepRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        return  message != null
                && talked < getMaxTalkingTime()
                && villager.getBrain().getOptionalMemory(MemoryModuleType.ATTACK_TARGET).isEmpty()
                && !villager.getVillagerBrain().isPanicking()
                && !villager.isSleeping();
    }

    private int getMaxTalkingTime() {
        if (lastInteractionPos != null) {
            Vec3d pos = receiver.getPos();
            if (lastInteractionPos.isInRange(pos, 1.0)) {
                return TALKING_TIME_MAX;
            }
        }
        return TALKING_TIME_MIN;
    }

    @Override
    protected void keepRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        // Look at the Receiver
        if (receiver instanceof LivingEntity e) {
            villager.getBrain().remember(MemoryModuleType.INTERACTION_TARGET, e);
            LookTargetUtil.lookAt(villager, e);
        }

        // Walk towards receiver
        LookTargetUtil.walkTowards(villager, receiver, 0.5F, 2);

        // Wait until the next talk cycle if receiver changed
        if (message.getReceiver() != receiver) {
            return;
        }

        // If our message is still valid and we're next to the receiver, deliver it
        if (message.stillValid() && isWithinRange(villager, receiver)) {
            if (time - lastInteraction > MIN_TIME_BETWEEN_SOUND) {
                villager.playWelcomeSound();
            }
            lastInteraction = time;
            lastInteractionPos = receiver.getPos();
            if (receiver instanceof VillagerEntityMCA other) {
                net.mca.server.world.data.Village.findNearest(villager)
                        .filter(v -> v.getResidents(world).stream().anyMatch(resident -> resident.getUuid().equals(other.getUuid())))
                        .filter(v -> v.rewardConversation(villager.getUuid(), other.getUuid(), world.getTime()))
                        .ifPresent(v -> tryMarryByMutualFavor(world, villager, other, v));
            } else if (receiver instanceof net.minecraft.server.network.ServerPlayerEntity player) {
                net.mca.server.world.data.Village.findNearest(villager)
                        .filter(v -> v.hasResident(villager.getUuid()))
                        .filter(v -> v.rewardConversation(villager.getUuid(), player.getUuid(), world.getTime()))
                        .ifPresent(v -> tryMarryByMutualFavor(world, villager, player, v));
            }
            message.deliver();
        } else if (!message.stillValid() && isWithinRange(villager, receiver)) {
            // Increase reply time timer
            talked++;
            // Message no longer valid. Get new one
            // Get potential new message
            Optional<ConversationManager.Message> optionalMessage = getMessage(villager);
            // Set new message if it exists. Don't set new receiver, so we can check it against the old one
            optionalMessage.ifPresent((m) -> {
                message = m;
                // Reset conversation timer if same receiver
                if (m.getReceiver() == receiver) {
                    talked = 0;
                }
            });
        }
    }

    @Override
    protected void finishRunning(ServerWorld world, VillagerEntityMCA villager, long time) {
        message = null;
        receiver = null;
        villager.getBrain().forget(MemoryModuleType.INTERACTION_TARGET);
        villager.getBrain().forget(MemoryModuleType.WALK_TARGET);
        villager.getBrain().forget(MemoryModuleType.LOOK_TARGET);
    }

    private static Optional<ConversationManager.Message> getMessage(VillagerEntityMCA villager) {
        return villager.conversationManager.getCurrentMessage();
    }

    private static void tryMarryByMutualFavor(ServerWorld world, VillagerEntityMCA first, Entity second,
                                               net.mca.server.world.data.Village village) {
        if (village.getResidentFavor(first.getUuid(), second.getUuid()) < 100
                || village.getResidentFavor(second.getUuid(), first.getUuid()) < 100) return;
        // chs.105：未成年不得结婚（情书这条路以前完全不看年龄）
        if (first.getAgeState() != net.mca.entity.ai.relationship.AgeState.ADULT) return;
        if (second instanceof VillagerEntityMCA other
                && other.getAgeState() != net.mca.entity.ai.relationship.AgeState.ADULT) return;
        var firstRelation = first.getRelationships();
        var secondRelation = net.mca.entity.ai.relationship.EntityRelationship.of(second).orElse(null);
        boolean playerMayKeepOtherSpouses = second instanceof net.minecraft.entity.player.PlayerEntity;
        if (secondRelation == null || firstRelation.isMarried() || firstRelation.isEngaged() || firstRelation.isPromised()
                || (!playerMayKeepOtherSpouses && secondRelation.isMarried())
                || secondRelation.isEngaged() || secondRelation.isPromised()) return;
        firstRelation.marry(second);
        secondRelation.marry(first);
        if (second instanceof net.minecraft.server.network.ServerPlayerEntity player) {
            player.sendMessage(net.minecraft.text.Text.literal(first.getName().getString() + " 与你结为伴侣。"), false);
        } else if (second instanceof VillagerEntityMCA villager) {
            first.sendChatToAllAround(net.minecraft.text.Text.literal(first.getName().getString() + " 与 "
                    + villager.getName().getString() + " 结为伴侣。"));
        }
    }

    private static boolean isWithinRange(VillagerEntityMCA villager, Entity player) {
        // Staying villagers can't reach you
        if (villager.getBrain().getOptionalMemory(MemoryModuleTypeMCA.STAYING.get()).isPresent()) {
            return true;
        }
        return villager.getBlockPos().isWithinDistance(player.getBlockPos(), 3);
    }

    private static boolean isWithinSeeRange(VillagerEntityMCA villager, Entity player) {
        return villager.getBlockPos().isWithinDistance(player.getBlockPos(), 64);
    }
}
