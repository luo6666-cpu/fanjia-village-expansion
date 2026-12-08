package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.entity.VillagerEntityMCA;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.Serial;
import java.util.UUID;

public class CallToPlayerMessage implements Message {
    @Serial
    private static final long serialVersionUID = 2556280539773400447L;

    private final UUID uuid;

    public CallToPlayerMessage(UUID uuid) {
        this.uuid = uuid;
    }

    /** 吹哨叫人的最大作用距离（格）。 */
    private static final double MAX_DISTANCE = 64.0;

    @Override
    public void receive(ServerPlayerEntity player) {
        Entity e = player.getServerWorld().getEntity(uuid);
        if (e instanceof VillagerEntityMCA v) {
            // 修复（越权）：原来不查距离、不查归属 —— 任何玩家都能把**全服任意村民**
            // （包括别的村正在施工、被 takeConstructionControl 控制的建造工）凭空拽到自己脚下，
            // 配合 InteractionVillagerMessage 的 inventory 命令就是一条完整的隔空掠夺链。
            if (!v.isAlive() || !v.getBlockPos().isWithinDistance(player.getBlockPos(), MAX_DISTANCE)) {
                return;
            }
            if (v.isSleeping()) {
                v.wakeUp();
            }
            v.stopRiding();
            v.setPosition(player.getX(), player.getY(), player.getZ());
        }
    }
}