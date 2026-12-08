package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.network.s2c.GetVillageFailedResponse;
import net.mca.network.s2c.GetVillageResponse;
import net.mca.resources.Rank;
import net.mca.resources.Tasks;
import net.mca.server.world.data.GraveyardManager;
import net.mca.server.world.data.Village;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.Serial;
import java.util.Optional;
import java.util.Set;

public class GetVillageRequest implements Message {
    @Serial
    private static final long serialVersionUID = -1302412553466016247L;

    @Override
    public void receive(ServerPlayerEntity player) {
        // chs.151：诊断"蓝图界面一直等待"——看服务端到底找到村庄没有、有没有异常
        try {
            receive0(player);
        } catch (Throwable t) {
            net.mca.MCA.LOGGER.error("[MCA/Gui] GetVillageRequest 处理失败", t);
        }
    }

    private void receive0(ServerPlayerEntity player) {
        Optional<Village> village = Village.findNearest(player);
        net.mca.MCA.LOGGER.info("[MCA/Gui] GetVillageRequest from {} -> found={}", player.getName().getString(), village.isPresent());
        if (village.isPresent()) {
            GraveyardManager.get(player.getServerWorld()).reportToVillageManager(player);
            // chs.68：打开蓝图前先重算村界，避免地图框还是旧的小盒子
            village.get().calculateDimensions();
            village.get().updateMaxPopulation();
            int reputation = village.get().getReputation(player);
            boolean isVillage = village.get().isVillage();
            Rank rank = Tasks.getRank(village.get(), player);
            Set<String> ids = Tasks.getCompletedIds(village.get(), player);
            NetworkHandler.sendToPlayer(new GetVillageResponse(village.get(), rank, reputation, isVillage, ids), player);
        } else {
            NetworkHandler.sendToPlayer(new GetVillageFailedResponse(), player);
        }
    }
}
