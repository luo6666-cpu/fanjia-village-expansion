package net.mca.server.world.data;

import net.mca.Config;
import net.mca.MCA;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.relationship.AgeState;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/**
 * 第零规则（Rule Zero）执行闸门（chs.83）。
 *
 * <h2>规则正文</h2>
 * <blockquote>
 * 村庄里一切「创建方块 / 获取方块 / 移除方块」的任务，**必须由村民亲自动手完成**；
 * 系统不得在没有村民参与的情况下凭空放置、破坏、生成或回收任何方块/物品。
 * </blockquote>
 *
 * <h2>代码里的含义</h2>
 * <ul>
 *   <li>{@link #place} / {@link #remove} 是**唯一允许**改动村庄方块的入口；</li>
 *   <li>每次调用都必须给出「动手的村民」：他必须活着、必须在该方块 {@link #MAX_REACH} 格以内；</li>
 *   <li>没有村民在场 → 直接拒绝（返回 false），由调用方"等下一轮"，**绝不代劳**；</li>
 *   <li>只有显式管理员操作（{@code byAdmin=true}，如 {@code /mca-admin placeBuilding}）可以跳过这条，
 *       因为那不是"村庄任务"，是操作者在手动作业；</li>
 *   <li>结构/建筑落地也必须逐块经过本闸门（见 {@code BuildingFiles.placeByVillagers}），
 *       不再用 {@code /place template} 一把生成。</li>
 * </ul>
 *
 * <p>开关：{@code Config.enforceRuleZero}（默认 true）。关掉只为调试，正式存档请保持开启。
 */
public final class VillageWork {
    /** 村民能够到的最远距离（格）。超过就认为"不是他干的"。 */
    public static final double MAX_REACH = 6.0;

    private VillageWork() {
    }

    /**
     * 村民能不能对这个位置动手。
     *
     * @param byAdmin 显式管理员操作时跳过检查
     */
    public static boolean canWork(VillagerEntityMCA worker, BlockPos pos, boolean byAdmin) {
        if (byAdmin) {
            return true;
        }
        if (!Config.getInstance().enforceRuleZero) {
            return true; // 调试模式：保留旧行为
        }
        if (worker == null || !worker.isAlive() || worker.isBaby()) {
            return false;
        }
        if (worker.getWorld().isClient) {
            return false;
        }
        double reach = MAX_REACH;
        return worker.squaredDistanceTo(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= reach * reach;
    }

    static final boolean AUDIT_HOUSE = Boolean.getBoolean("mca.houseAcceptance");

    static boolean canBuild(ServerWorld world, VillagerEntityMCA worker, BlockPos pos) {
        return worker != null && worker.getWorld() == world && worker.isAlive() && !worker.isRemoved()
                && worker.getAgeState() == AgeState.ADULT && world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)
                && world.isInBuildLimit(pos) && world.getWorldBorder().contains(pos)
                && worker.getPos().squaredDistanceTo(net.minecraft.util.math.Vec3d.ofCenter(pos)) <= MAX_REACH * MAX_REACH;
    }

    /** 村民动手放一个方块。 */
    public static boolean place(ServerWorld world, VillagerEntityMCA worker, BlockPos pos, BlockState state, boolean byAdmin) {
        return place(world, worker, pos, state, byAdmin, false);
    }

    static boolean place(ServerWorld world, VillagerEntityMCA worker, BlockPos pos, BlockState state,
                         boolean byAdmin, boolean construction) {
        if (state == null || !(construction ? canBuild(world, worker, pos) : canWork(worker, pos, byAdmin))) return false;
        // chs.140（用户要求"像玩家一样"）：① 不能悬空放方块；② 不能在视线外放方块。
        if (!byAdmin && worker != null && Config.getInstance().playerLikePlacement) {
            if (!state.canPlaceAt(world, pos)) {
                if (AUDIT_HOUSE) {
                    MCA.LOGGER.info("[MCA/PlaceFail] canPlaceAt {} {} @ {}", state.getBlock(),
                            worker.getUuid(), pos.toShortString());
                }
                return false; // 悬空：玩家也放不了
            }
            // chs.145：施工时视线已经由"选站位"（VillageBuilder.atStand）保证 —— 站在看不见的位置就不会被选中。
            // 这里再查一次会导致"取料→放置失败→还料→再取料"的死循环（实测 placed 427 卡住不动），
            // 所以施工路径只保留 canPlaceAt（不能悬空），视线检查留给普通放置。
            if (!construction && !hasLineOfSight(world, worker, pos)) {
                if (AUDIT_HOUSE) {
                    MCA.LOGGER.info("[MCA/PlaceFail] LOS {} {} @ {}", state.getBlock(),
                            worker.getUuid(), pos.toShortString());
                }
                return false; // 被墙/方块挡住，玩家也放不了
            }
        }
        // Keep the template shape while neighbors are unfinished, including each half of doors and beds.
        int flags = construction ? Block.NOTIFY_ALL | Block.FORCE_STATE : Block.NOTIFY_ALL;
        if (!world.setBlockState(pos, state, flags)) return false;
        audit("place", worker, pos, world.getBlockState(pos), byAdmin);
        if (worker != null && !byAdmin) {
            if (Config.getInstance().villagerHoldsBlockWhenBuilding) {
                if (construction) worker.showConstructionBlock(state);
                else VillageBreak.holdBlock(world, worker, state);
            }
            worker.swingHand(net.minecraft.util.Hand.MAIN_HAND);
        }
        return true;
    }

    /**
     * chs.140：村民眼睛到目标格中心之间有没有被方块挡住（和玩家一样，看不见就放不了）。
     * 贴身的格子不查（避免自己身体挡住射线）。
     */
    static boolean hasLineOfSight(ServerWorld world, VillagerEntityMCA worker, BlockPos pos) {
        return hasLineOfSight(world, worker.getEyePos(), pos, worker);
    }

    /** 从任意"眼睛位置"（比如候选站位）看目标格有没有被挡住 —— 供选站位时预判。 */
    static boolean hasLineOfSight(ServerWorld world, net.minecraft.util.math.Vec3d eye, BlockPos pos,
                                  net.minecraft.entity.Entity viewer) {
        net.minecraft.util.math.Vec3d target = net.minecraft.util.math.Vec3d.ofCenter(pos);
        double targetDist = eye.squaredDistanceTo(target);
        if (targetDist < 2.25) {
            return true;
        }
        net.minecraft.util.hit.BlockHitResult hit = world.raycast(new net.minecraft.world.RaycastContext(
                eye, target,
                net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
                net.minecraft.world.RaycastContext.FluidHandling.NONE,
                viewer));
        return hit.getPos().squaredDistanceTo(eye) + 0.05 >= targetDist;
    }

    /**
     * chs.173：强制按图纸放置（跳过 {@code canPlaceAt} 支撑检查）。
     * 只用于"这一格永远等不到支撑"的死锁兜底 —— 实测 blacksmith 卡在 layer=1、ready=0：
     * 那一格需要支撑，而支撑方块在同一层的后面/更高层，永远排不到它，整栋停摆。
     * 玩家遇到这种情况也会先把方块摆上去（支撑来了它自然会立住）。
     */
    static boolean placeForced(ServerWorld world, VillagerEntityMCA worker, BlockPos pos, BlockState state) {
        if (state == null || !canBuild(world, worker, pos)) return false;
        if (!world.setBlockState(pos, state, Block.NOTIFY_ALL | Block.FORCE_STATE)) return false;
        audit("place", worker, pos, state, false);
        if (worker != null) worker.swingHand(net.minecraft.util.Hand.MAIN_HAND);
        return true;
    }

    static boolean placePair(ServerWorld world, VillagerEntityMCA worker, BlockPos first, BlockState firstState,
                             BlockPos second, BlockState secondState) {
        if (!canBuild(world, worker, first) || !canBuild(world, worker, second)) return false;
        BlockState firstBefore = world.getBlockState(first);
        BlockState secondBefore = world.getBlockState(second);
        boolean addFirst = !VillageBuilder.sameStructureState(firstBefore, firstState);
        boolean addSecond = !VillageBuilder.sameStructureState(secondBefore, secondState);
        if ((addFirst && !firstBefore.isAir()) || (addSecond && !secondBefore.isAir())) return false;
        if (!addFirst && !addSecond) return false;
        int flags = Block.FORCE_STATE | Block.SKIP_DROPS;
        if (addFirst && !world.setBlockState(first, firstState, flags)) return false;
        if ((addSecond && (!secondState.canPlaceAt(world, second) || !world.setBlockState(second, secondState, flags)))
                || !VillageBuilder.sameStructureState(world.getBlockState(first), firstState)
                || !VillageBuilder.sameStructureState(world.getBlockState(second), secondState)) {
            if (addSecond) world.setBlockState(second, secondBefore, flags);
            if (addFirst) world.setBlockState(first, firstBefore, flags);
            return false;
        }
        if (addFirst) {
            world.updateListeners(first, firstBefore, firstState, Block.NOTIFY_LISTENERS);
            audit("place", worker, first, firstState, false);
        }
        if (addSecond) {
            world.updateListeners(second, secondBefore, secondState, Block.NOTIFY_LISTENERS);
            audit("place", worker, second, secondState, false);
        }
        if (Config.getInstance().villagerHoldsBlockWhenBuilding) worker.showConstructionBlock(firstState);
        worker.swingHand(net.minecraft.util.Hand.MAIN_HAND);
        return true;
    }

    /** 收工：把手里当"建材"的方块放下（工具/武器不会被清掉）。 */
    public static void clearBlockFromHand(VillagerEntityMCA worker) {
        VillageBreak.clearBlockFromHand(worker);
    }

    /** 村民动手拆一个方块（掉落物照常由方块自身逻辑产生，不额外生成）。 */
    public static boolean remove(ServerWorld world, VillagerEntityMCA worker, BlockPos pos, boolean byAdmin) {
        return remove(world, worker, pos, byAdmin, false);
    }

    static boolean remove(ServerWorld world, VillagerEntityMCA worker, BlockPos pos,
                          boolean byAdmin, boolean construction) {
        if (!(construction ? canBuild(world, worker, pos) : canWork(worker, pos, byAdmin))) return false;
        BlockState state = world.getBlockState(pos);
        if (state.isAir() || !world.setBlockState(pos, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL)) return false;
        audit("remove", worker, pos, state, byAdmin);
        if (worker != null && !byAdmin) worker.swingHand(net.minecraft.util.Hand.MAIN_HAND);
        return true;
    }

    private static void audit(String operation, VillagerEntityMCA worker, BlockPos p, BlockState state, boolean admin) {
        if (!AUDIT_HOUSE) return;
        MCA.LOGGER.info("[MCA/HouseAudit] {} {} {} {} {} alive={} adult={} admin={} {} {} {} block={}",
                operation, p.getX(), p.getY(), p.getZ(), worker == null ? "-" : worker.getUuid(),
                worker != null && worker.isAlive(), worker != null && worker.getAgeState() == AgeState.ADULT,
                admin, worker == null ? Double.NaN : worker.getX(), worker == null ? Double.NaN : worker.getY(),
                worker == null ? Double.NaN : worker.getZ(), Registries.BLOCK.getId(state.getBlock()));
    }

    /** 违反第零规则的企图统一记一条（同一原因只打一次，避免刷屏）。 */
    private static final java.util.Set<String> WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static void warnBlocked(String where) {
        if (WARNED.add(where)) {
            MCA.LOGGER.warn("[MCA/RuleZero] 拒绝系统自动改方块：{}（必须由村民动手）", where);
        }
    }
}
