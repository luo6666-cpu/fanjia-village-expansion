package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.network.s2c.BuildListData;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.mca.server.world.data.VillageUpkeep;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;

import java.io.Serial;

/** chs.180：客户端请求本村正在施工的工地列表（蓝图 → 工地页）。 */
public class BuildListRequest implements Message {
    @Serial
    private static final long serialVersionUID = -7712045566381973211L;

    @Override
    public void receive(ServerPlayerEntity player) {
        ServerWorld world = player.getServerWorld();
        Village village = VillageManager.get(world).findNearestVillage(player).orElse(null);
        if (village == null) {
            NetworkHandler.sendToPlayer(new BuildListData(new long[0], new String[0], new int[0], new int[0],
                    new boolean[0], new String[0], new int[0], new int[0], new int[0], new int[0],
                    new int[0]), player); // chs.204：waitTicks 空数组
            return;
        }
        net.mca.network.s2c.BuildListData data = VillageUpkeep.buildListData(world, village.getId());
        net.mca.MCA.LOGGER.info("[MCA/Site] {} 请求工地列表 -> {} 个工地", player.getName().getString(), data.origins.length);
        NetworkHandler.sendToPlayer(data, player);
    }
}
