package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.entity.VillagerEntityMCA;
import net.mca.network.s2c.HouseRegionData;
import net.mca.server.world.data.HouseRegions;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.GlobalPos;

import java.io.Serial;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 客户端：请求某个房屋区域的数据（村里全部村民 + 身份 + 名单状态 + 主人 + 模式）。 */
public class HouseRegionRequest implements Message {
    @Serial
    private static final long serialVersionUID = -2238917465102384511L;

    /** 点击时用的那一格（用来定位是哪个区域）。 */
    private final long pos;

    public HouseRegionRequest(BlockPos pos) {
        this.pos = pos.asLong();
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        ServerWorld world = player.getServerWorld();
        HouseRegions regions = HouseRegions.get(world);
        BlockPos clicked = BlockPos.fromLong(pos);
        HouseRegions.Region region = regions.regionAt(clicked);
        net.mca.server.world.data.Building matched = null;

        // chs.73：地图点击只带 X/Z，区域判定含 Y 容易对不上——按 X/Z 找建筑，没有区域就自动补一块
        if (region == null) {
            Village village = VillageManager.get(world)
                    .findNearestVillage(clicked, Village.BORDER_MARGIN).orElse(null);
            if (village != null) {
                for (net.mca.server.world.data.Building building : village.getBuildings().values()) {
                    if (!building.isComplete()) continue;
                    BlockPos p0 = building.getRawPos0();
                    BlockPos p1 = building.getRawPos1();
                    if (clicked.getX() >= p0.getX() && clicked.getX() <= p1.getX()
                            && clicked.getZ() >= p0.getZ() && clicked.getZ() <= p1.getZ()) {
                        matched = building;
                        region = regions.overlapping(p0, p1);
                        // 修复（只读请求写世界）：原来没有区域就 regions.mark(p0, p1, null) 新建一块。
                        // 而 mark() 会把**所有重叠的已有区域 absorb 掉并从列表里 remove**
                        // —— 任何玩家点一下地图就可能把别人的房屋区域吞并/撑大，
                        // 触发 absorb 还会清掉 legacy 标记（老存档的"床在里面就能进"规则失效）。
                        // 这是一个「打开界面看一眼」的只读包，不该改世界：只查询，不新建。
                        // 区域由真正的写路径（地界桩 / 村民盖完房 / 管理员）创建。
                        break;
                    }
                }
            }
        }
        if (region == null) {
            player.sendMessage(Text.translatable("item.mca.house_marker.none"), true);
            return;
        }

        // 房主 UUID 已经不在本村居民名单里（死亡/搬走/旧存档残留）→ 统一视为空房
        Village ownerVillage = VillageManager.get(world)
                .findNearestVillage(region.getCenter(), Village.BORDER_MARGIN).orElse(null);
        if (region.getOwner() != null) {
            java.util.UUID ownerId = region.getOwner();
            boolean deceased = net.mca.server.world.data.FamilyTree.get(world).getOrEmpty(ownerId)
                    .map(node -> node.isDeceased()).orElse(false);
            boolean notResident = ownerVillage == null || !ownerVillage.hasResident(ownerId);
            BlockPos center = region.getCenter();
            // 必须先确认区块已加载：没加载时 getEntity 必然返回 null，会把活着的房主误清成空房
            boolean loaded = world.getChunkManager().isChunkLoaded(center.getX() >> 4, center.getZ() >> 4);
            // chs.116：玩家房主也要保住 —— 玩家不是 VillagerEntityMCA，也不在 residentNames 里，
            // 原来会被当成"实体不存在 + 不是居民"直接清掉。
            boolean ownerIsPlayer = world.getPlayerByUuid(ownerId) != null
                    || net.mca.server.world.data.FamilyTree.get(world).getOrEmpty(ownerId)
                    .map(node -> node.isPlayer()).orElse(false);
            boolean entityGone = loaded && !(world.getEntity(ownerId) instanceof VillagerEntityMCA)
                    && !ownerIsPlayer;
            if (deceased || (!ownerIsPlayer && notResident && entityGone)) {
                // 修复（只读请求写世界）：这是一个「打开房屋设置看一眼」的包，
                // 原来任何玩家都能触发清房主并落盘 —— 房主数据是别人的东西。
                // 写操作必须过权限门（村长 / OP）；VillageUpkeep 的 10 秒巡查本来就会做同样的清理，
                // 所以这里只影响「谁能让它立刻生效」，不影响最终结果。
                if (canEdit(player, world, region)) {
                    region.setOwner(null);
                    regions.markDirty();
                }
            }
        }

        List<VillagerEntityMCA> villagers = nearbyVillagers(world, region);
        // 玩家也算住户候选：否则配偶是玩家时，房屋列表里根本看不到他的名字
        List<net.minecraft.server.network.ServerPlayerEntity> players = new ArrayList<>();
        for (net.minecraft.server.network.ServerPlayerEntity p : world.getPlayers()) {
            if (p.getBlockPos().getSquaredDistance(region.getCenter()) <= 64 * 64) {
                players.add(p);
            }
        }
        int total = villagers.size() + players.size();
        String[] uuids = new String[total];
        String[] names = new String[total];
        String[] professions = new String[total];
        boolean[] listed = new boolean[total];
        boolean[] hasHome = new boolean[total];
        boolean[] eligibleOwner = new boolean[total];
        boolean[] bedHere = new boolean[total];
        for (int i = 0; i < villagers.size(); i++) {
            VillagerEntityMCA villager = villagers.get(i);
            uuids[i] = villager.getUuid().toString();
            names[i] = villager.getName().getString();
            professions[i] = "entity.minecraft.villager." + villager.getProfessionName();
            listed[i] = region.isMember(villager.getUuid());
            hasHome[i] = villager.getResidency().getHome().isPresent();
            bedHere[i] = villager.getResidency().getHome().map(GlobalPos::getPos)
                    .filter(region::contains).isPresent();
            eligibleOwner[i] = canOwn(villager, region);
        }
        for (int j = 0; j < players.size(); j++) {
            int i = villagers.size() + j;
            var playerEntry = players.get(j);
            uuids[i] = playerEntry.getUuid().toString();
            names[i] = playerEntry.getName().getString();
            professions[i] = "gui.mca.house_region.player";
            listed[i] = region.isMember(playerEntry.getUuid());
            hasHome[i] = false;
            bedHere[i] = false;
            // chs.116 修复（用户反馈）：玩家也能被设为房主。原来这里写死 false，
            // 界面就永远显示"无资格"，玩家只能当住户。
            eligibleOwner[i] = !playerEntry.isSpectator();
        }

        // chs.71：顺便把建筑类型带上（住房弹窗里显示）
        String buildingType = "";
        if (matched != null) {
            buildingType = matched.getType();
        } else {
            Village nearest = VillageManager.get(world).findNearestVillage(region.getCenter(), Village.BORDER_MARGIN).orElse(null);
            if (nearest != null) {
                net.mca.server.world.data.Building building = nearest.getBuildingAt(region.getCenter()).orElse(null);
                if (building != null) {
                    buildingType = building.getType();
                }
            }
        }

        final java.util.UUID regionOwner = region.getOwner();
        final HouseRegions.Region regionRef = region;
        String[] familyNames = regionRef.family().stream()
                .filter(id -> regionOwner == null || !id.equals(regionOwner))
                .map(id -> ownerNameSafe(world, id)).toArray(String[]::new);

        NetworkHandler.sendToPlayer(new HouseRegionData(region.getMin().asLong(), region.getMax().asLong(),
                uuids, names, professions, listed, hasHome, eligibleOwner, bedHere,
                region.getOwner() == null ? "" : region.getOwner().toString(),
                region.isBlacklist(), canEdit(player, world, region), buildingType, familyNames), player);
    }

    /**
     * 房主资格：**未成年没有资格；已经有别的家的村民没有资格**（床必须就在本区域）。
     * 已婚的还要求配偶能住进来（配偶是玩家，或配偶没有别处床位 / 床位也在这块区域）。
     */
    public static boolean canOwn(VillagerEntityMCA villager, HouseRegions.Region region) {
        if (villager.isBaby()) {
            return false;
        }
        boolean bedHere = villager.getResidency().getHome()
                .map(GlobalPos::getPos).filter(region::contains).isPresent();
        // 已经在别处安家的不能当这栋房的房主；无家可归或就住在这里才有资格
        if (villager.getResidency().getHome().isPresent() && !bedHere) {
            return false;
        }
        if (!villager.getRelationships().isMarried()) {
            return true;
        }
        return villager.getRelationships().getPartner()
                .map(spouse -> {
                    if (spouse instanceof net.minecraft.entity.player.PlayerEntity) {
                        return true;
                    }
                    if (spouse instanceof VillagerEntityMCA other) {
                        return other.getResidency().getHome().isEmpty()
                                || other.getResidency().getHome().map(GlobalPos::getPos)
                                .filter(region::contains).isPresent();
                    }
                    return false;
                })
                .orElse(true);
    }

    /** 村长可以改房屋设置；村子还没有村长时**只有管理员**能改。 */
    static boolean canEdit(ServerPlayerEntity player, ServerWorld world, HouseRegions.Region region) {
        if (player.hasPermissionLevel(2)) {
            return true;
        }
        // 用区域中心 + 村界余量来找村：用 min 角常常落在村界外，会把"有村的房子"误判成"无主之地"
        Village village = VillageManager.get(world)
                .findNearestVillage(region.getCenter(), Village.BORDER_MARGIN).orElse(null);
        if (village == null) {
            // chs.81：原来这里 `return true` —— 村外的房子"人人可改"（改主人/黑名单/删除）。
            // 村外区域没有村长可以授权，就只允许 OP。
            return false;
        }
        // 修复（越权）：原来是 orElse(true) —— 村里**还没选出村长**时（新村、村长刚死），
        // 任何玩家都能打开任意房屋的设置并把房主改成自己、改黑名单、删区域。
        // 授权来源只能是"村长"，没有村长就没有人可授权，保守拒绝。
        return village.getMayor().map(uuid -> uuid.equals(player.getUuid())).orElse(false);
    }

    private static String ownerNameSafe(ServerWorld world, java.util.UUID uuid) {
        return net.mca.server.world.data.FamilyTree.get(world).getOrEmpty(uuid)
                .map(node -> node.getName() + (node.isDeceased() ? "（已故）" : ""))
                .orElseGet(() -> world.getEntity(uuid) instanceof VillagerEntityMCA villager
                        ? villager.getName().getString() : "未知居民");
    }

    /** 区域附近 64 格内的 MCA 村民，按名字排序（当成“这个村的全部村民”）。 */
    private static List<VillagerEntityMCA> nearbyVillagers(ServerWorld world, HouseRegions.Region region) {
        BlockPos center = region.getCenter();
        List<VillagerEntityMCA> result = new ArrayList<>();
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (entity instanceof VillagerEntityMCA villager && villager.getBlockPos().getSquaredDistance(center) <= 64 * 64) {
                result.add(villager);
            }
        }
        result.sort(Comparator.comparing(v -> v.getName().getString()));
        return result;
    }
}
