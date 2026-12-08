package net.mca.server.world.data;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/**
 * 存档修复（chs.75）：把**悬空的建筑**下方补实土地基。
 * 早期版本在转换结构时误删了底层，导致房子悬空；这里逐列检查建筑底部，
 * 若最低的非空气方块下方还有空气，就向下最多 8 格找到地面并用泥土填满。
 */
public final class SaveRepair {
    /** chs.81：单次调用最多扫多少列（进存档时是同步跑的，太多列会卡到看门狗）。 */
    private static final int MAX_COLUMNS_PER_RUN = 20_000;

    private SaveRepair() {
    }

    /** @return 修复的列数（0 表示没有悬空建筑）。 */
    public static int repairFloatingBuildings(ServerWorld world) {
        int repairedColumns = 0;
        // chs.113 性能修复：原来每列都 world.iterateEntities() 全量找一次工人（最多 2 万列），
        // 进档时是同步跑的，实体一多就是主线程卡顿。这里整轮只快照一次候选村民。
        java.util.List<net.mca.entity.VillagerEntityMCA> workerCandidates = new java.util.ArrayList<>();
        for (var entity : world.iterateEntities()) {
            if (entity instanceof net.mca.entity.VillagerEntityMCA villager && villager.isAlive() && !villager.isBaby()) {
                workerCandidates.add(villager);
            }
        }
        if (workerCandidates.isEmpty()) {
            return 0;
        }
        for (Village village : VillageManager.get(world)) {
            for (Building building : village.getBuildings().values()) {
                if (!building.isComplete()) {
                    continue;
                }
                // 只修“住房”。农库/税库等是系统整栋放置的结构，框底可能落在空气层上，
                // 在这里补地基会把整块底面填成泥土（重进游戏农库长一堆土就是这个原因）。
                if (!"house".equals(building.getType())) {
                    continue;
                }
                BlockPos p0 = building.getRawPos0();
                BlockPos p1 = building.getRawPos1();
                for (int x = p0.getX(); x <= p1.getX(); x++) {
                    for (int z = p0.getZ(); z <= p1.getZ(); z++) {
                        // 不碰未加载的区块：getBlockState/setBlockState 会同步加载甚至现场生成，
                        // 开档时对整个世界的住房做一遍就会卡到看门狗超时
                        if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
                            continue;
                        }
                        int bottomY = -1;
                        int limit = Math.min(p1.getY(), p0.getY() + 8);
                        for (int y = p0.getY(); y <= limit; y++) {
                            if (!world.getBlockState(new BlockPos(x, y, z)).isAir()) {
                                bottomY = y;
                                break;
                            }
                        }
                        if (bottomY < 0) {
                            continue;
                        }
                        int groundY = bottomY - 1;
                        int filled = 0;
                        while (groundY > bottomY - 9 && world.getBlockState(new BlockPos(x, groundY, z)).isAir()) {
                            groundY--;
                            filled++;
                        }
                        if (filled <= 0 || groundY < bottomY - 8) {
                            continue; // 不悬空，或底下是深渊（别乱填）
                        }
                        // chs.83 第零规则：补地基也必须由在场村民动手；没人就跳过（等下次有人再来）
                        net.mca.entity.VillagerEntityMCA worker = nearestWorker(workerCandidates, new BlockPos(x, bottomY, z));
                        if (worker == null) {
                            continue;
                        }
                        for (int y = groundY + 1; y < bottomY; y++) {
                            BlockPos pos = new BlockPos(x, y, z);
                            if (world.getBlockState(pos).isAir()) {
                                net.mca.server.world.data.VillageWork.place(world, worker, pos,
                                        Blocks.DIRT.getDefaultState(), false);
                            }
                        }
                        if (++repairedColumns >= MAX_COLUMNS_PER_RUN) {
                            // 剩下的交给下次进存档/手动 /mca-admin repairBuildings
                            return repairedColumns;
                        }
                    }
                }
            }
        }
        return repairedColumns;
    }

    /** 找 16 格内最近的在世成年人（第零规则：谁动手）。候选列表由调用方整轮快照一次。 */
    private static net.mca.entity.VillagerEntityMCA nearestWorker(
            java.util.List<net.mca.entity.VillagerEntityMCA> candidates, BlockPos pos) {
        net.mca.entity.VillagerEntityMCA best = null;
        double bestDistance = 16 * 16;
        for (net.mca.entity.VillagerEntityMCA villager : candidates) {
            if (!villager.isAlive() || villager.isBaby()) {
                continue;
            }
            double distance = villager.squaredDistanceTo(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = villager;
            }
        }
        return best;
    }

    /** 统计互相重叠的建筑对（同一村庄内），返回描述文本。 */
    public static int countOverlappingBuildings(ServerWorld world) {
        int overlaps = 0;
        for (Village village : VillageManager.get(world)) {
            java.util.List<Building> list = new java.util.ArrayList<>(village.getBuildings().values());
            for (int i = 0; i < list.size(); i++) {
                for (int j = i + 1; j < list.size(); j++) {
                    Building a = list.get(i);
                    Building b = list.get(j);
                    if (!a.isComplete() || !b.isComplete()) {
                        continue;
                    }
                    BlockPos a0 = a.getRawPos0();
                    BlockPos a1 = a.getRawPos1();
                    BlockPos b0 = b.getRawPos0();
                    BlockPos b1 = b.getRawPos1();
                    if (a0.getX() <= b1.getX() && b0.getX() <= a1.getX()
                            && a0.getZ() <= b1.getZ() && b0.getZ() <= a1.getZ()) {
                        overlaps++;
                    }
                }
            }
        }
        return overlaps;
    }
}
