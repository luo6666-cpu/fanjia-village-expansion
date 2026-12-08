package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.network.s2c.HouseListData;
import net.mca.server.world.data.HouseRegions;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockBox;
import net.minecraft.util.math.BlockPos;

import java.io.Serial;
import java.util.ArrayList;
import java.util.List;

/** 客户端：请求本村所有已划分房屋的列表（村庄蓝图 → 高级 → 住房设置）。 */
public class HouseListRequest implements Message {
    @Serial
    private static final long serialVersionUID = 6617553021149924513L;

    @Override
    public void receive(ServerPlayerEntity player) {
        ServerWorld world = player.getServerWorld();
        Village village = VillageManager.get(world).findNearestVillage(player).orElse(null);
        if (village == null) {
            NetworkHandler.sendToPlayer(new HouseListData(new long[0], new String[0], new String[0],
                    new long[0], new long[0], new String[0], new long[0], new long[0], new long[0],
                    new String[0], new String[0][], new String[0], ""), player);
            return;
        }

        // 外扩一圈再查：村界要等房子登记成 MCA 建筑才会长，刚盖好的房可能还落在界外
        BlockBox box = village.getBox().expand(64);
        BlockPos min = new BlockPos(box.getMinX(), box.getMinY(), box.getMinZ());
        BlockPos max = new BlockPos(box.getMaxX(), box.getMaxY(), box.getMaxZ());
        List<HouseRegions.Region> regions = HouseRegions.get(world).within(min, max);

        long[] positions = new long[regions.size()];
        String[] labels = new String[regions.size()];
        String[] owners = new String[regions.size()];
        long[] mins = new long[regions.size()];
        long[] maxs = new long[regions.size()];
        String[] ownerNames = new String[regions.size()];
        for (int i = 0; i < regions.size(); i++) {
            HouseRegions.Region region = regions.get(i);
            positions[i] = region.getCenter().asLong();
            mins[i] = region.getMin().asLong();
            maxs[i] = region.getMax().asLong();
            String owner = region.getOwner() == null
                    ? Text.translatable("gui.mca.house_region.no_owner").getString()
                    : ownerName(world, region.getOwner());
            owners[i] = region.getOwner() == null ? "" : region.getOwner().toString();
            ownerNames[i] = region.getOwner() == null ? "" : owner;
            labels[i] = (region.getMax().getX() - region.getMin().getX() + 1) + "×"
                    + (region.getMax().getY() - region.getMin().getY() + 1) + "×"
                    + (region.getMax().getZ() - region.getMin().getZ() + 1)
                    + " · " + Text.translatable("gui.mca.house_region.owner", owner).getString()
                    + " · " + Text.translatable(region.isBlacklist()
                    ? "gui.mca.house_region.mode_black" : "gui.mca.house_region.mode_white").getString();
        }
        // 所有已完工建筑都带上（不只是住房）：改过建筑类型后地图上仍要能显示类型和村庄名
        List<net.mca.server.world.data.Building> houses = village.isAutoScan()
                ? village.getBuildings().values().stream().filter(net.mca.server.world.data.Building::isComplete).toList()
                : List.of();
        long[] buildingMins = new long[houses.size()];
        long[] buildingMaxs = new long[houses.size()];
        long[] buildingPositions = new long[houses.size()];
        String[] buildingOwners = new String[houses.size()];
        String[][] buildingFamilies = new String[houses.size()][];
        String[] buildingTypes = new String[houses.size()];
        List<HouseRegions.Region> allRegions = HouseRegions.get(world).regions();
        var familyTree = net.mca.server.world.data.FamilyTree.get(world);
        for (int i = 0; i < houses.size(); i++) {
            var house = houses.get(i);
            BlockPos p0 = house.getRawPos0(), p1 = house.getRawPos1();
            buildingMins[i] = p0.asLong();
            buildingMaxs[i] = p1.asLong();
            buildingPositions[i] = house.getCenter().asLong();
            HouseRegions.Region region = allRegions.stream()
                    .filter(r -> r.getMin().getX() <= p1.getX() && p0.getX() <= r.getMax().getX()
                            && r.getMin().getZ() <= p1.getZ() && p0.getZ() <= r.getMax().getZ())
                    .min(java.util.Comparator.comparingDouble(r -> r.getCenter().getSquaredDistance(house.getCenter())))
                    // 修复（只读请求写世界）：原来 orElseGet(() -> regions.mark(p0, p1, null)) ——
                    // 打开一次住房列表就会为每栋没有区域的建筑新建一块区域，而 mark() 会 absorb
                    // 掉所有重叠的已有区域并从列表里 remove（别人的房屋区域被吞并/撑大，
                    // 还会清掉 legacy 标记）。列表页是只读的，查询不到就返回 null 跳过。
                    .orElse(null);
            if (region == null) {
                buildingMins[i] = p0.asLong();
                buildingMaxs[i] = p1.asLong();
                buildingPositions[i] = house.getCenter().asLong();
                buildingOwners[i] = "未设置";
                buildingTypes[i] = house.getType();
                buildingFamilies[i] = new String[0];
                continue;
            }
            // 房主不在村民列表里（死亡/搬走/旧档残留）→ 这栋房按空房显示。
            // 修复：原来这里 setOwner(null) 之后**没有 markDirty()**，改动永远不落盘，
            // 内存与存档永久不一致；而且这是写操作，要过权限门。
            if (region.getOwner() != null && !village.hasResident(region.getOwner())
                    && !(world.getEntity(region.getOwner()) instanceof net.mca.entity.VillagerEntityMCA)
                    && HouseRegionRequest.canEdit(player, world, region)) {
                region.setOwner(null);
                HouseRegions.get(world).markDirty();
            }
            java.util.Set<java.util.UUID> family = new java.util.LinkedHashSet<>();
            // 家属 = 床就在这栋房子里的村民（必须与房主同住），不再拿“进入名单/族谱亲属”充数
            for (var resident : village.getResidents(world)) {
                resident.getResidency().getHome().map(net.minecraft.util.math.GlobalPos::getPos)
                        .filter(region::contains).ifPresent(pos -> family.add(resident.getUuid()));
            }
            if (region.getOwner() != null) family.add(region.getOwner());
            boolean isHouse = "house".equals(house.getType());
            buildingOwners[i] = !isHouse || region.getOwner() == null ? "未设置" : ownerName(world, region.getOwner());
            buildingTypes[i] = house.getType();
            buildingFamilies[i] = !isHouse ? new String[0]
                    : family.stream().filter(id -> !id.equals(region.getOwner()))
                    .filter(id -> familyTree.getOrEmpty(id).map(node -> !node.isDeceased()).orElse(true))
                    .map(id -> ownerName(world, id)).toArray(String[]::new);
        }
        NetworkHandler.sendToPlayer(new HouseListData(positions, labels, owners, mins, maxs, ownerNames,
                buildingMins, buildingMaxs, buildingPositions, buildingOwners, buildingFamilies,
                buildingTypes, village.getName()), player);
    }

    private static String ownerName(ServerWorld world, java.util.UUID uuid) {
        var entity = world.getEntity(uuid);
        if (entity != null && entity instanceof net.mca.entity.VillagerEntityMCA villager) {
            return villager.getName().getString();
        }
        var player = world.getServer().getPlayerManager().getPlayer(uuid);
        if (player != null) return player.getName().getString();
        return net.mca.server.world.data.FamilyTree.get(world).getOrEmpty(uuid)
                .map(node -> node.getName() + (node.isDeceased() ? "（已故）" : ""))
                .orElse("未知居民");
    }
}
