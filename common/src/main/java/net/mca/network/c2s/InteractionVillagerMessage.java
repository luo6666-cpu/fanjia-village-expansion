package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.entity.VillagerLike;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.Serial;
import java.util.UUID;

public class InteractionVillagerMessage implements Message {
    @Serial
    private static final long serialVersionUID = 2563941495766992462L;

    private final String command;
    private final UUID villagerUUID;

    public InteractionVillagerMessage(String command, UUID villagerUUID) {
        this.command = command.replace("gui.button.", "");
        this.villagerUUID = villagerUUID;
    }

    /** 隔着多远还能对村民下命令（格）。原版交互距离是 4~6 格，这里留到 8 格兼容"站在门口点村民"。 */
    private static final double MAX_DISTANCE = 8.0;

    @Override
    public void receive(ServerPlayerEntity player) {
        Entity v = player.getServerWorld().getEntity(villagerUUID);
        if (v instanceof VillagerLike<?> villager) {
            // 修复（越权）：原来这个包只带「命令字符串 + 村民 UUID」，服务端不查距离、不查是谁在交互 ——
            // 任何客户端都能对**全服任意村民**执行 inventory（打开背包搬空）/ adopt（把自己写成父母）/
            // divorcePapers（凭空发离婚证）/ execute（设为逃犯）/ hire（白拿装备）。
            // 现在必须：① 村民活着且在 8 格内；② 这个村民当前的交互对象就是发包的人。
            if (!villager.asEntity().isAlive()
                    || !villager.asEntity().getBlockPos().isWithinDistance(player.getBlockPos(), MAX_DISTANCE)) {
                return;
            }
            if (!villager.getInteractions().isInteractingWith(player)) {
                return;
            }
            if (villager.getInteractions().handle(player, command)) {
                villager.getInteractions().stopInteracting();
            }
        }
    }
}
