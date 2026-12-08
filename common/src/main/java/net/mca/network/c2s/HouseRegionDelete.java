package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.server.world.data.HouseRegions;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.io.Serial;

/** 客户端：删除房屋区域（白名单界面里的「删除区域」按钮）。 */
public class HouseRegionDelete implements Message {
    @Serial
    private static final long serialVersionUID = -6615522690134817720L;

    private final long pos;

    public HouseRegionDelete(BlockPos pos) {
        this.pos = pos.asLong();
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        HouseRegions regions = HouseRegions.get(player.getServerWorld());
        HouseRegions.Region region = regions.regionAt(BlockPos.fromLong(pos));
        if (region == null) {
            return;
        }
        if (!HouseRegionRequest.canEdit(player, player.getServerWorld(), region)) {
            player.sendMessage(Text.translatable("item.mca.house_marker.nopermission"), true);
            return;
        }
        regions.removeAt(BlockPos.fromLong(pos));
        player.sendMessage(Text.translatable("item.mca.house_marker.removed"), true);
    }
}
