package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.mca.server.world.data.VillageUpkeep;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.io.Serial;

/** 玩家在蓝图「高级 → 建造」里选好类型并在地图上点好位置后，请求村庄规划一次建造。 */
public class PlanBuildMessage implements Message {
    @Serial
    private static final long serialVersionUID = 5528671032418329910L;

    private final String type;
    private final long pos;

    public PlanBuildMessage(String type, BlockPos pos) {
        this.type = type;
        this.pos = pos.asLong();
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        Village village = VillageManager.get(player.getServerWorld()).findNearestVillage(player).orElse(null);
        if (village == null || !village.isMayor(player)) {
            player.sendMessage(Text.literal("只有本村村长可以规划建造。"), true);
            return;
        }
        String name = Text.translatable("buildingType." + type).getString();
        // 类型必须在服务端建筑表里：否则村民会备料/施工 90 秒后才发现放不出来
        if (type == null || !net.mca.resources.BuildingTypes.getInstance().getServerBuildingTypes().containsKey(type)) {
            player.sendMessage(Text.literal("建筑类型无效。"), true);
            return;
        }
        if (VillageUpkeep.get(player.getServerWorld()).planBuild(player.getServerWorld(), village, type, BlockPos.fromLong(pos))) {
            player.sendMessage(Text.literal("已规划建造：" + name + "。5 名村民备料、5 名村民施工。"), true);
        } else {
            player.sendMessage(Text.literal("这里不能建造（越界、太近或类型无效）。"), true);
        }
    }
}
