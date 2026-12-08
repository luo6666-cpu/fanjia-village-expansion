package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.entity.VillagerEntityMCA;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.Serial;
import java.util.UUID;

public class InteractionCloseRequest implements Message {
    @Serial
    private static final long serialVersionUID = 5410526074172819931L;

    private final UUID villagerUUID;

    public InteractionCloseRequest(UUID uuid) {
        villagerUUID = uuid;
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        Entity v = player.getServerWorld().getEntity(villagerUUID);
        if (v instanceof VillagerEntityMCA villager) {
            // 修复（越权）：原来零校验 —— 任何玩家都能让任意村民 stopInteracting()，
            // 而它会 closeHandledScreen() 关掉**当前正在和那个村民交互的别人**的界面。
            // 只有正在交互的那个人自己才能关。
            if (!villager.getInteractions().isInteractingWith(player)) {
                return;
            }
            villager.getInteractions().stopInteracting();
        }
    }
}
