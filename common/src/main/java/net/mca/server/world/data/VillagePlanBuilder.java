package net.mca.server.world.data;

import net.mca.entity.VillagerEntityMCA;
import net.minecraft.block.BlockState;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.Map;

/**
 * 按离线脚手架方案施工（chs.112）。
 *
 * <p>和反应式 {@link VillageBuilder} 的区别：顺序是离线验证过的，
 * 脚手架先搭外部螺旋/连接臂，工人永远有退路；结构块按方案替换，
 * 蓝图块占着的脚手架先拆再放，最后逆序拆光临时块。
 */
final class VillagePlanBuilder {
    private static final double REACH_SQ = VillageWork.MAX_REACH * VillageWork.MAX_REACH;

    private VillagePlanBuilder() {}

    static VillageBuilder.Result tick(ServerWorld world, Village village, VillageUpkeep.Build build, VillagerEntityMCA worker) {
        BuildPlan plan = build.plan;
        if (plan == null) return VillageBuilder.Result.BROKEN;

        // chs.204：方案阶段也必须先把图纸载入。
        // route.search() 靠 build.minX/maxX 生成"可站的格子"，而这两个值只有 loadPlan() 会设置；
        // 不载入 → 站位图是空的 → walk() 找不到任何站位 → 建造工永远站在工地外不动。
        // 实测：3 个工地 placed 恒 0/0，每个建造工 12 小时只有一个位置取值。
        if (build.pendingPos == null && !VillageBuilder.loadPlan(world, build)) {
            return VillageBuilder.Result.WAITING;
        }

        if (build.planPhase == 3) return dismantle(world, village, build, worker, plan);

        // 阶段 2：脚手架+方案结构步完成后，用反应式 builder 放完剩余结构块
        // （方案只列了需要脚手架/洞的块，其余块用普通逐块放置即可）。
        if (build.planPhase == 2) {
            VillageBuilder.Result r = VillageBuilder.tick(world, village, build, worker);
            if (r == VillageBuilder.Result.DONE) {
                build.planPhase = 3;
                return VillageBuilder.Result.WAITING;
            }
            return r;
        }

        int index = build.planCursor;
        if (index >= plan.steps.size()) {
            build.planPhase = 2;
            return VillageBuilder.Result.WAITING;
        }
        BuildPlan.Step step = plan.steps.get(index);
        BlockPos pos = step.pos();
        BlockState target = targetAt(build, pos);
        if (step.kind() == BuildPlan.Kind.STRUCTURE && (target == null || plan.holes.contains(pos.asLong()))) {
            // 洞最后补
            build.planCursor++;
            return VillageBuilder.Result.PROGRESS;
        }

        long now = world.getTime();
        // 段间转场：下一步比工人低很多（多段螺旋的段首），直接朝它走过去；
        // 施工接管的防摔保护会让工人安全落地，不需要逐级拆塔。
        int drop = worker.getBlockY() - pos.getY();
        if (drop >= 3 && step.kind() == BuildPlan.Kind.SCAFFOLD) {
            double dist = worker.getPos().squaredDistanceTo(Vec3d.ofCenter(pos));
            if (dist > 1.5 || !worker.isOnGround()) {
                if (worker.isOnGround()) {
                    // 用真实 BFS 规划到段起点（直线 forceStep 会被自己搭的脚手架挡住）
                    BuilderRoute.Search search = build.route.search(world, build, worker);
                    for (Vec3d stand : search.stands()) {
                        if (stand.squaredDistanceTo(Vec3d.ofCenter(pos)) <= 2.25) {
                            build.route.follow(search, stand);
                            build.route.travel(worker, now);
                            build.nextAction = now + 3;
                            return VillageBuilder.Result.WAITING;
                        }
                    }
                }
                build.route.forceStep(worker, Vec3d.ofBottomCenter(pos), false);
                build.route.travel(worker, now);
                build.nextAction = now + 3;
                return VillageBuilder.Result.WAITING;
            }
        }
        if (build.route.travel(worker, now) || !worker.isOnGround() || now < build.nextAction) return VillageBuilder.Result.WAITING;

        BlockState current = world.getBlockState(pos);
        boolean done = step.kind() == BuildPlan.Kind.SCAFFOLD
                ? isScaffoldOwned(build, pos, current)
                : (target != null && VillageBuilder.sameStructureState(current, target));
        if (done) {
            build.planCursor++;
            build.stallTicks = 0;
            build.route.reset();  // 方案步变了，清掉上一步残留路径，避免被带向旧目标
            return VillageBuilder.Result.PROGRESS;
        }

        // 目标格被占：结构格必须先由本人挖掉（不是自己的脚手架/正式块才动）。
        if (!current.isAir() && !current.isReplaceable()) {
            if (step.kind() == BuildPlan.Kind.STRUCTURE && isScaffoldOwned(build, pos, current)) {
                if (!reach(worker, pos)) return walk(world, village, build, worker, pos, now);
                ItemStack refund = build.steps.remove(pos);
                if (VillageWork.remove(world, worker, pos, false, true) && village != null && refund != null) {
                    VillageMaterials.deposit(world, village, worker.getBlockPos(), refund);
                }
                build.nextAction = now + 3;
                return VillageBuilder.Result.PROGRESS;
            }
            if (step.kind() == BuildPlan.Kind.STRUCTURE && !isTemplateBlock(build, pos, current)) {
                if (!reach(worker, pos)) return walk(world, village, build, worker, pos, now);
                if (VillageBreak.mine(world, worker, pos)) {
                    build.nextAction = now + 3;
                    return VillageBuilder.Result.PROGRESS;
                }
                return VillageBuilder.Result.WAITING;
            }
        }

        if (!reach(worker, pos)) return walk(world, village, build, worker, pos, now);
        // 绝不能把方块放进工人身体格（会闷死）；先走到安全站位再放。
        if (worker.getBoundingBox().intersects(new Box(pos))) {
            return walk(world, village, build, worker, pos, now);
        }
        // chs.112：高塔块必须先爬到"站得上去"的高度再放，否则工人放完自己上不去。
        // 差 ≥2 格时先在脚边 pillar up 一级（由下面的 climb 逻辑处理）。
        if (step.kind() == BuildPlan.Kind.SCAFFOLD && pos.getY() - worker.getBlockY() >= 2) {
            return climbOne(world, village, build, worker, pos, now);
        }

        if (step.kind() == BuildPlan.Kind.SCAFFOLD) {
            ItemStack item = VillageMaterials.withdraw(world, village, worker, Items.COBBLESTONE);
            if (item.isEmpty()) item = VillageMaterials.withdraw(world, village, worker, Items.DIRT);
            if (item.isEmpty()) item = VillageMaterials.withdraw(world, village, worker, Items.OAK_PLANKS);
            if (item.isEmpty()) {
                // chs.118：拿不到脚手架方块就正式"报料"，让 VillageBuildSupply 去仓库/现做/出村采
                return VillageBuilder.request(build, Items.COBBLESTONE, 4, 1, now);
            }
            if (!(item.getItem() instanceof BlockItem block)) {
                VillageMaterials.deposit(world, village, worker.getBlockPos(), item);
                return VillageBuilder.Result.BROKEN;
            }
            if (VillageWork.place(world, worker, pos, block.getBlock().getDefaultState(), false, true)) {
                build.steps.put(pos, item);
                build.planCursor++;
                build.nextAction = now + 3;
                build.route.changedBlocks();
                return VillageBuilder.Result.PROGRESS;
            }
            VillageMaterials.deposit(world, village, worker.getBlockPos(), item);
            return VillageBuilder.Result.WAITING;
        }

        // 结构块：精确物品从村库→背包→扣 1，按 NBT 状态亲手放。
        Item required = MaterialItem.required(target);
        ItemStack item = VillageMaterials.withdraw(world, village, worker, required);
        if (item.isEmpty()) {
            // chs.118：拿不到就正式"报料"——VillageBuildSupply 会去仓库取、现做，或出村挖
            return VillageBuilder.request(build, required, 1, 1, now);
        }
        // 材料按"精确物品优先、同类兜底"取；真正的方块类型由 target(NBT) 决定。
        worker.getLookControl().lookAt(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        if (VillageWork.place(world, worker, pos, target, false, true)) {
            build.placedFlags[indexOf(build, pos)] = true;
            build.maxPlaceDistance = Math.max(build.maxPlaceDistance, Math.sqrt(worker.getPos().squaredDistanceTo(Vec3d.ofCenter(pos))));
            build.planCursor++;
            build.nextAction = now + 3;
            build.route.changedBlocks();
            return VillageBuilder.Result.PROGRESS;
        }
        VillageMaterials.deposit(world, village, worker.getBlockPos(), item);
        return VillageBuilder.Result.WAITING;
    }

    /** 逆序拆临时脚手架（从高到低、后来先拆），本人亲手、材料归还。 */
    private static VillageBuilder.Result dismantle(ServerWorld world, Village village, VillageUpkeep.Build build,
                                    VillagerEntityMCA worker, BuildPlan plan) {
        // 先补洞（方案里标成 holes 的结构块）
        for (var entry : build.steps.entrySet()) {
            // 洞由下面的循环统一处理，这里只拆脚手架
            break;
        }
        for (long holeLong : plan.holes) {
            if (!build.holeDone.add(holeLong)) continue;
            BlockPos pos = BlockPos.fromLong(holeLong);
            BlockState target = targetAt(build, pos);
            if (target == null) continue;
            if (!VillageBuilder.sameStructureState(world.getBlockState(pos), target)) {
                if (!reach(worker, pos)) return walk(world, village, build, worker, pos, world.getTime());
                ItemStack item = VillageMaterials.withdraw(world, village, worker, MaterialItem.required(target));
                if (item.isEmpty()) return VillageBuilder.Result.WAITING_MATERIALS;
                VillageWork.place(world, worker, pos, target, false, true);
                build.nextAction = world.getTime() + 3;
                return VillageBuilder.Result.PROGRESS;
            }
        }
        if (build.steps.isEmpty()) return VillageBuilder.Result.DONE;
        BlockPos pos = null;
        for (BlockPos step : build.steps.keySet()) pos = step;
        ItemStack item = build.steps.get(pos);
        BlockState current = world.getBlockState(pos);
        if (!(item.getItem() instanceof BlockItem block)
                || !current.isOf(block.getBlock())) {
            build.steps.remove(pos);
            return VillageBuilder.Result.PROGRESS;
        }
        if (!reach(worker, pos)) return walk(world, village, build, worker, pos, world.getTime());
        if (VillageWork.remove(world, worker, pos, false, true)) {
            build.steps.remove(pos);
            VillageMaterials.deposit(world, village, worker.getBlockPos(), item);
            build.route.changedBlocks();
            build.nextAction = world.getTime() + 3;
            return VillageBuilder.Result.PROGRESS;
        }
        return VillageBuilder.Result.WAITING;
    }

    private static boolean reach(VillagerEntityMCA worker, BlockPos pos) {
        return worker.getPos().squaredDistanceTo(Vec3d.ofCenter(pos)) <= REACH_SQ;
    }

    private static VillageBuilder.Result walk(ServerWorld world, Village village, VillageUpkeep.Build build, VillagerEntityMCA worker,
                               BlockPos pos, long now) {
        // 目标明显高于工人时，直接往上爬，不要 BFS 找地面站位（那会把工人带向低处）
        if (pos.getY() - worker.getBlockY() >= 2) {
            return climbOne(world, village, build, worker, pos, now);
        }
        BuilderRoute.Search search = build.route.search(world, build, worker);
        Box body = worker.getBoundingBox().offset(-worker.getX(), -worker.getY(), -worker.getZ());
        for (Vec3d stand : search.stands()) {
            if (stand.squaredDistanceTo(worker.getPos()) < 0.015) continue;
            if (stand.squaredDistanceTo(Vec3d.ofCenter(pos)) > REACH_SQ) continue;
            build.route.follow(search, stand);
            build.route.travel(worker, now);
            return VillageBuilder.Result.WAITING;
        }
        // 够不到：先走到能搭辅助台阶的位置，再亲手放一块可攀爬的临时方块。
        BuilderRoute.Scaffold step = search.scaffold(java.util.List.of(pos));
        if (step != null) {
            if (step.stand().squaredDistanceTo(worker.getPos()) > 0.025) {
                build.route.follow(search, step.stand());
                build.route.travel(worker, now);
                return VillageBuilder.Result.WAITING;
            }
            if (VillageWork.canBuild(world, worker, step.pos()) && world.getBlockState(step.pos()).isAir()) {
                ItemStack item = VillageMaterials.withdraw(world, village, worker, net.minecraft.item.Items.COBBLESTONE);
                if (item.isEmpty()) item = VillageMaterials.withdraw(world, village, worker, net.minecraft.item.Items.DIRT);
                if (item.isEmpty()) return VillageBuilder.Result.WAITING_MATERIALS;
                if (item.getItem() instanceof net.minecraft.item.BlockItem block) {
                    if (VillageWork.place(world, worker, step.pos(), block.getBlock().getDefaultState(), false, true)) {
                        build.steps.put(step.pos(), item);
                        build.route.changedBlocks();
                        build.nextAction = now + 3;
                        return VillageBuilder.Result.PROGRESS;
                    }
                }
                VillageMaterials.deposit(world, village, worker.getBlockPos(), item);
            }
        }
        if (pos.getY() - worker.getBlockY() >= 1) return climbOne(world, village, build, worker, pos, now);
        build.nextAction = now + 10;
        return VillageBuilder.Result.WAITING;
    }

    /**
     * 逐级爬高：在工人脚边（优先朝目标方向相邻格）放一块脚手架，
     * 然后用 constructionMoveTo(jump=true) 让工人跳上柱顶。每块记账，收工逆序拆。
     */
    private static VillageBuilder.Result climbOne(ServerWorld world, Village village, VillageUpkeep.Build build,
                                                   VillagerEntityMCA worker, BlockPos goal, long now) {
        if (village == null || !worker.isOnGround()) {
            build.nextAction = now + 5;
            return VillageBuilder.Result.WAITING;
        }
        // 目标柱顶：在工人脚边相邻格放块，站上去后脚高 +1
        double ddx = goal.getX() + 0.5 - worker.getX(), ddz = goal.getZ() + 0.5 - worker.getZ();
        net.minecraft.util.math.Direction dir = Math.abs(ddx) >= Math.abs(ddz)
                ? (ddx >= 0 ? net.minecraft.util.math.Direction.EAST : net.minecraft.util.math.Direction.WEST)
                : (ddz >= 0 ? net.minecraft.util.math.Direction.SOUTH : net.minecraft.util.math.Direction.NORTH);
        // 朝目标方向优先，被占就按 N/E/S/W 找一个脚边空气格。
        // 关键：绝不能把块放进工人自己的包围盒（否则村民会被闷死）。
        Box workerBox = worker.getBoundingBox();
        BlockPos pillar = worker.getBlockPos().offset(dir);
        if (!climbSpot(world, worker, build, pillar, workerBox)) {
            pillar = null;
            for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
                BlockPos alt = worker.getBlockPos().offset(d);
                if (climbSpot(world, worker, build, alt, workerBox)) {
                    pillar = alt;
                    break;
                }
            }
        }
        if (pillar == null) {
            build.nextAction = now + 5;
            return VillageBuilder.Result.WAITING;
        }
        if (!build.steps.containsKey(pillar) && world.getBlockState(pillar).isAir()
                && VillageWork.canBuild(world, worker, pillar)) {
            ItemStack item = VillageMaterials.withdraw(world, village, worker, net.minecraft.item.Items.COBBLESTONE);
            if (item.isEmpty()) item = VillageMaterials.withdraw(world, village, worker, net.minecraft.item.Items.DIRT);
            if (item.isEmpty()) {
                build.nextAction = now + 20;
                return VillageBuilder.Result.WAITING_MATERIALS;
            }
            if (item.getItem() instanceof net.minecraft.item.BlockItem block
                    && VillageWork.place(world, worker, pillar, block.getBlock().getDefaultState(), false, true)) {
                build.steps.put(pillar, item);
                build.route.changedBlocks();
                // 走上柱顶：stepHeight 已临时提高到 1.05，工人能自动跨上 1 格块
                Vec3d stand = Vec3d.ofBottomCenter(pillar.up());
                build.route.forceStep(worker, stand, false);
                build.route.travel(worker, now);
                build.nextAction = now + 6;
                return VillageBuilder.Result.PROGRESS;
            }
            VillageMaterials.deposit(world, village, worker.getBlockPos(), item);
        }
        build.nextAction = now + 5;
        return VillageBuilder.Result.WAITING;
    }

    /** 这个格子能不能作为攀爬柱：空气、够得到、且不与工人身体相交。 */
    private static boolean climbSpot(ServerWorld world, VillagerEntityMCA worker, VillageUpkeep.Build build,
                                     BlockPos pos, Box workerBox) {
        if (build.steps.containsKey(pos) || !world.getBlockState(pos).isAir()
                || !VillageWork.canBuild(world, worker, pos)) return false;
        Box blockBox = new Box(pos);
        // 留一点余量：工人脚所在格的正上方也不能放（会闷住头）
        return !workerBox.intersects(blockBox);
    }

    private static boolean isScaffoldOwned(VillageUpkeep.Build build, BlockPos pos, BlockState state) {
        return build.steps.containsKey(pos) && VillageMaterials.isScaffold(state);
    }

    private static boolean isTemplateBlock(VillageUpkeep.Build build, BlockPos pos, BlockState current) {
        BlockState target = targetAt(build, pos);
        return target != null && VillageBuilder.sameStructureState(current, target);
    }

    private static BlockState targetAt(VillageUpkeep.Build build, BlockPos pos) {
        for (int i = 0; i < build.pendingPos.size(); i++) {
            if (build.pendingPos.get(i).equals(pos)) return build.pendingState.get(i);
        }
        return null;
    }

    private static int indexOf(VillageUpkeep.Build build, BlockPos pos) {
        for (int i = 0; i < build.pendingPos.size(); i++) {
            if (build.pendingPos.get(i).equals(pos)) return i;
        }
        return -1;
    }
}
