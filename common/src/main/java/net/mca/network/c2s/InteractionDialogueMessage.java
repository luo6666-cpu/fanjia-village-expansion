package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.entity.VillagerEntityMCA;
import net.mca.resources.Dialogues;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.Serial;
import java.util.UUID;

public class InteractionDialogueMessage implements Message {
    @Serial
    private static final long serialVersionUID = 1462101145658166706L;

    private final UUID villagerUUID;
    private final String question;
    private final String answer;

    public InteractionDialogueMessage(UUID uuid, String question, String answer) {
        villagerUUID = uuid;
        this.question = question;
        this.answer = answer;
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        Entity v = player.getServerWorld().getEntity(villagerUUID);
        if (v instanceof VillagerEntityMCA villager && villager.isAlive()
                && villager.getBlockPos().isWithinDistance(player.getBlockPos(), 6)) {
            Dialogues.getInstance().selectAnswer(villager, player, question, answer);
            net.mca.server.world.data.Village.findNearest(villager)
                    .filter(village -> village.hasResident(villager.getUuid())
                            && village.isWithinBorder(player.getBlockPos(), net.mca.server.world.data.Village.PLAYER_BORDER_MARGIN))
                    .ifPresent(village -> village.rewardConversation(villager.getUuid(), player.getUuid(),
                            player.getServerWorld().getTime()));
        }
    }
}
