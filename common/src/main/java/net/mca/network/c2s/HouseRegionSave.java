package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.entity.VillagerEntityMCA;
import net.mca.server.world.data.HouseRegions;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.io.Serial;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/** 客户端：保存房屋设置（住户 + 白名单/黑名单 + 名单）。 */
public class HouseRegionSave implements Message {
    @Serial
    private static final long serialVersionUID = 7788224510394120045L;

    private final long pos;
    private final String[] uuids;
    private final String owner;
    private final boolean blacklist;

    public HouseRegionSave(BlockPos pos, String[] uuids, String owner, boolean blacklist) {
        this.pos = pos.asLong();
        this.uuids = uuids;
        this.owner = owner;
        this.blacklist = blacklist;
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

        Set<UUID> list = new LinkedHashSet<>();
        if (uuids != null) {
            for (String uuid : uuids) {
                if (uuid == null) {
                    continue;
                }
                try {
                    list.add(UUID.fromString(uuid));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        // 住户：只能指定“还没有房子”的村民，并且真的把那栋房里的床分给他
        UUID newOwner = null;
        if (owner != null && !owner.isEmpty()) {
            try {
                newOwner = UUID.fromString(owner);
            } catch (IllegalArgumentException ignored) {
            }
        }

        if (newOwner != null && !newOwner.equals(region.getOwner())) {
            net.minecraft.entity.player.PlayerEntity ownerPlayer = player.getServerWorld().getPlayerByUuid(newOwner);
            if (ownerPlayer != null) {
                // chs.116 修复（用户反馈）：玩家也能当房主。
                // 原来只认 VillagerEntityMCA，玩家 UUID 一律走 else → "找不到该居民"，界面上也是"无资格"。
                region.setOwner(newOwner);
                region.addMember(newOwner);
                player.sendMessage(Text.translatable("item.mca.house_marker.moved_in",
                        ownerPlayer.getName().getString()), true);
            } else if (player.getServerWorld().getEntity(newOwner) instanceof VillagerEntityMCA villager) {
                if (!HouseRegionRequest.canOwn(villager, region)) {
                    // chs.45：未成年、或配偶住在别处 → 没有房主资格
                    player.sendMessage(Text.translatable("gui.mca.house_region.owner_ineligible",
                            villager.getName().getString()), true);
                    return;
                }
                if (villager.getResidency().getHome().isPresent()) {
                    // 床就在本区域的村民本来就是这栋房的住户：允许直接设为主人，不再报“已经有房”
                    boolean bedHere = villager.getResidency().getHome()
                            .map(net.minecraft.util.math.GlobalPos::getPos)
                            .filter(region::contains).isPresent();
                    if (!bedHere) {
                        player.sendMessage(Text.translatable("item.mca.house_marker.already_home", villager.getName().getString()), true);
                    } else {
                        region.setOwner(newOwner);
                        region.addMember(newOwner);
                        player.sendMessage(Text.translatable("item.mca.house_marker.moved_in", villager.getName().getString()), true);
                    }
                } else if (!HouseRegions.moveVillagerIn(player.getServerWorld(), region, villager)) {
                    player.sendMessage(Text.translatable("item.mca.house_marker.no_bed"), true);
                } else {
                    region.setOwner(newOwner);
                    region.addMember(newOwner);
                    player.sendMessage(Text.translatable("item.mca.house_marker.moved_in", villager.getName().getString()), true);
                }
            } else {
                player.sendMessage(Text.translatable("item.mca.house_marker.missing_villager"), true);
            }
        } else if (newOwner == null) {
            region.setOwner(null);
        }

        // 名单放在住户校验之后落盘：住户不合格时不要留下“名单变了但没换人”的半套状态
        region.setMembers(list);
        region.setBlacklist(blacklist);
        regions.markDirty();
        player.sendMessage(Text.translatable(blacklist
                ? "item.mca.house_marker.saved_black"
                : "item.mca.house_marker.saved_white", list.size()), true);
    }
}
