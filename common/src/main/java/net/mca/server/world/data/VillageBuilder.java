package net.mca.server.world.data;

import net.mca.Config;
import net.mca.MCA;
import net.mca.entity.VillagerEntityMCA;
import net.minecraft.block.BlockState;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.LanternBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** A construction site advances only through actions of its assigned villager. */
final class VillageBuilder {
    enum Result { PROGRESS, WAITING, WAITING_MATERIALS, DONE, BROKEN }

    private static final double REACH_SQ = VillageWork.MAX_REACH * VillageWork.MAX_REACH;
    /** chs.207：整层连续这么久一件都放不上，才认定"有方块永远立不住"。 */
    private static final long STALL_LAYER_TICKS = 600L;
    /**
     * chs.207 **实测教训（已回滚）**：站位候选的评估预算与"站上位放不了就立刻重选"。
     *
     * <p>第一版我给选站位循环加了 48 的预算、给站位黏性加了"站上位却放不了就立刻重选"，
     * 理由都是"省掉白等"。**A/B 实测结果是灾难性回退**：
     * <ul>
     *   <li>旧 jar TPS≈75.5 → 改后 TPS≈14.2，{@code standPick} 单次 11.99ms（吃满整 tick 预算）；</li>
     *   <li>站位图有 751 个候选时，48 的预算永远扫不到那个能放的站位 → 三个建造工
     *       4659 个采样里净位移 0.0 格，atStand 恒为 -1；</li>
     *   <li>这一层真的没有可放站位时（atStand=-1 占 99%），旧代码 200 tick 才重扫一次，
     *       改后每 5 tick 全扫一遍 —— 扫描次数 ×40。</li>
     * </ul>
     *
     * <p>结论：**200 tick 的站位黏性不只是防抖，它同时是限流阀**；候选必须全扫。
     * 这两个常量保留下来只是为了让"为什么不能这么改"留在代码里，不再被任何人重试。
     */
    @SuppressWarnings("unused")
    private static final int STAND_BUDGET = 1024;
    @SuppressWarnings("unused")
    private static final long STAND_SETTLE_TICKS = 20L;

    private VillageBuilder() {}

    static Result tick(ServerWorld world, Village village, VillageUpkeep.Build build, VillagerEntityMCA worker) {
        long now = world.getTime();
        if (build.cleanup) return cleanup(world, village, build, worker, now);
        if (build.pendingPos == null && !loadPlan(world, build)) return Result.BROKEN;
        if (build.structureMissing) return Result.BROKEN;
        int actionTicks = Math.max(2, VillageUpkeep.buildSeconds(village) * 20 / Math.max(1, totalCount(build)));
        boolean traveling = build.route.travel(worker, now);
        if (VillageWork.AUDIT_HOUSE && now % 20 == 0) {
            net.mca.MCA.LOGGER.info("[MCA/BuildTick] {} traveling={} onGround={} nextIn={} pos={} dest={} approach={} controlled={} route={}",
                    build.type == null ? "house" : build.type, traveling, worker.isOnGround(),
                    build.nextAction - now, worker.getBlockPos().toShortString(),
                    worker.constructionDestinationForLog(), worker.constructionApproachForLog(),
                    worker.isConstructionControlled(), build.route.next());
        }
        // chs.147 修复（实测：建造工在 stand 之间无限打转，traveling=true 但坐标每 tick 不变）：
        // 连续 100 tick 位置几乎不变 → 判定卡在墙里/被方块卡住，挪到工地外的安全落脚点再继续。
        // chs.207：改走带冷却的版本（原来每 100 tick 就能传一次，同一个人可以被无限传）。
        if (build.builderLastPos != null
                && worker.getPos().squaredDistanceTo(build.builderLastPos) < 0.0004) {
            if (build.builderLastMoveAt == 0) {
                build.builderLastMoveAt = now;
            } else if (now - build.builderLastMoveAt > 100) {
                VillageUpkeep.unstuckWorkerThrottled(world, build, worker);
                build.builderLastMoveAt = now;
                build.builderLastPos = worker.getPos();
                return Result.WAITING;
            }
        } else {
            build.builderLastPos = worker.getPos();
            build.builderLastMoveAt = 0;
        }
        if (traveling || !worker.isOnGround() || now < build.nextAction) return Result.WAITING;

        // 与 chs.111 稳定版逐行一致：layer 空时直接 cleanup。
        List<Integer> layer = currentLayer(world, build);
        if (VillageWork.AUDIT_HOUSE && now % 20 == 0) {
            net.mca.MCA.LOGGER.info("[MCA/BuildTick2] {} layer={} placed={}/{}", build.type, layer.size(),
                    placedCount(build), totalCount(build));
        }
        if (layer.isEmpty()) {
            
            return cleanup(world, village, build, worker, now);
        }
        // 稳定版：还有临时台阶时，门/活板门这类 closure 要等台阶拆完再放。
        if (!build.exact() && !build.steps.isEmpty() && isClosure(build.pendingState.get(layer.get(0)))) {
            return cleanup(world, village, build, worker, now);
        }
        List<Integer> ready = new ArrayList<>();
        for (int i : layer) {
            if (targetReady(world, build, i)) ready.add(i);
        }
        if (ready.isEmpty()) {
            // chs.207：整层一件都放不上、也没有挡路方块可挖时，先记一次"这层卡住了"。
            // 连续卡够久就把"格子是空的、但方块永远立不住"的那几格记进 build.unsupported，
            // 让 currentLayer / structureComplete 跳过它们 —— 否则一格放不住的装饰块
            // （缺支撑的灯笼/火把/花）会让整栋楼永远 DONE 不了，最后被 timeoutBuild 撤掉。
            noteStalledLayer(world, build, layer);
            // chs.143 修复（实测 blacksmith 卡在 layer=1 / ready=0，placed 恒为 222）：
            // 最底层那一格被"不该在那里的方块"占着（地形/上一版图纸留下的草方块/玩家放的方块），
            // targetReady 永远 false → 整栋楼停摆。玩家遇到这种情况会**先把挡路的方块挖掉**，村民也照做。
            if (!build.exact()) {
                for (int i : layer) {
                    BlockPos pos = build.pendingPos.get(i);
                    if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) continue;
                    BlockState current = world.getBlockState(pos);
                    if (current.isAir() || current.isReplaceable()) continue;
                    if (sameStructureState(current, build.pendingState.get(i))) continue;
                    // chs.148 修复（实测：村民把活塞放上去→被红石激活→状态变了→被当成"挡路方块"挖掉→再放，无限循环）：
                    // 方块**类型**对得上就认为已经是它了，别因为连接/朝向/激活状态漂移把自己刚放的方块挖掉。
                    if (current.getBlock() == build.pendingState.get(i).getBlock()) {
                        // chs.171 修复（实测 blacksmith 卡在 layer=1、ready=0、placed 恒 329）：
                        // 类型对但**状态**不对（活塞被激活/楼梯朝向变了）→ targetReady 永远 false、
                        // 又因为类型相同不挖 → 整栋永远停摆。这里按图纸**重放一次**把状态修正过来。
                        if (VillageWork.canBuild(world, worker, pos)
                                && VillageWork.place(world, worker, pos, build.pendingState.get(i), false, true)) {
                            build.layerDirty = true;
                            if (VillageWork.AUDIT_HOUSE) {
                                net.mca.MCA.LOGGER.info("[MCA/Build] 修正方块状态 {} @ {}",
                                        build.pendingState.get(i).getBlock(), pos.toShortString());
                            }
                            build.nextAction = now + 4;
                            build.route.changedBlocks();
                            return VillageBuilder.Result.PROGRESS;
                        }
                        continue;
                    }
                    if (VillageWork.canBuild(world, worker, pos)) {
                        if (VillageWork.remove(world, worker, pos, false, true)) {
                            if (VillageWork.AUDIT_HOUSE) {
                                net.mca.MCA.LOGGER.info("[MCA/Build] 挡路方块已挖掉 {} {} @ {}",
                                        current.getBlock(), build.type, pos.toShortString());
                            }
                            build.nextAction = now + 4;
                            build.route.changedBlocks();
                            return VillageBuilder.Result.PROGRESS;
                        }
                    } else {
                        // 够不着就先走过去（像玩家一样走到能挖的位置）
                        build.route.forceStep(worker, net.minecraft.util.math.Vec3d.ofBottomCenter(pos.up()), false);
                        build.route.travel(worker, now);
                        build.nextAction = now + 5;
                        return VillageBuilder.Result.WAITING;
                    }
                }
            }
            // chs.173：所有候选都不 ready、也没有可挖的挡路方块 → 死锁。
            // 像玩家一样"先把方块摆上去"（跳过支撑检查），让这一层推进下去。
            if (!build.exact()) {
                for (int i : layer) {
                    BlockPos pos = build.pendingPos.get(i);
                    if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) continue;
                    BlockState current = world.getBlockState(pos);
                    // 同类型的方块（状态漂移/被红石激活）也允许强制重放，否则会永远卡在这一格
                    boolean sameType = current.getBlock() == build.pendingState.get(i).getBlock();
                    if (!current.isAir() && !current.isReplaceable() && !sameType) continue;
                    // chs.175 修复（实测：ready=0 的兜底分支直接 return WAITING，**从来不走过去**，
                    // 人站在 10 格外够不着 → 每 10 tick 重试一次、永远放不上）：先走到够得着的位置。
                    if (!VillageWork.canBuild(world, worker, pos)) {
                        build.route.forceStep(worker,
                                net.minecraft.util.math.Vec3d.ofBottomCenter(pos.up()), false);
                        build.route.travel(worker, now);
                        build.nextAction = now + 4;
                        return VillageBuilder.Result.WAITING;
                    }
                    if (VillageWork.placeForced(world, worker, pos, build.pendingState.get(i))) {
                        build.placedFlags[i] = true;
                        build.layerDirty = true;
                        if (VillageWork.AUDIT_HOUSE) {
                            net.mca.MCA.LOGGER.info("[MCA/Build] 强制放置（等不到支撑）{} @ {}",
                                    build.pendingState.get(i).getBlock(), pos.toShortString());
                        }
                        build.nextAction = now + 4;
                        build.route.changedBlocks();
                        return VillageBuilder.Result.PROGRESS;
                    }
                }
            }
            // chs.207：这层已经卡了很久，兜底也都试过了 → 把"格子空着、但方块立不住"的
            // 那些格子记进 build.unsupported，让 currentLayer / structureComplete 跳过它们。
            // 没有这一步，一格永远放不上的装饰块（缺支撑的灯笼/火把/花）会让整栋楼
            // 永远 DONE 不了，最后被 timeoutBuild 连撤三次把快盖好的楼拆掉。
            if (build.stallLayerAt != 0 && now - build.stallLayerAt >= STALL_LAYER_TICKS) {
                int marked = markUnsupported(world, build, layer);
                build.stallLayerAt = now;
                if (marked > 0) {
                    build.route.changedBlocks();
                    return VillageBuilder.Result.WAITING; // 下一轮 currentLayer 会跳过它们
                }
            }
            if (build.exact()) build.status = "WAITING_FOR_TARGET_OR_SUPPORT " + build.pendingPos.get(layer.get(0)).toShortString();
            build.nextAction = now + 4;
            return VillageBuilder.Result.WAITING;
        }
        build.stallLayerAt = 0;
        // chs.111 稳定排序：按离工人距离（house 600/600、church 1170 的最佳成绩都用它）。
        ready.sort(Comparator.comparingDouble(i -> distance(worker.getPos(), build.pendingPos.get(i))));
        // chs.164（P4 最优路线）：像玩家一样**顺着已经盖好的墙根继续盖** ——
        // 在最近的 8 个候选里，优先挑"六个邻居里已经有方块"的那一格，
        // 这样人只在一个站位附近连续放，不用为了一个远格子来回跑。
        if (ready.size() > 1) {
            int limit = Math.min(8, ready.size());
            List<Integer> head = new ArrayList<>(ready.subList(0, limit));
            head.sort(Comparator.comparingInt(i -> -solidNeighbors(world, build.pendingPos.get(i))));
            List<Integer> merged = new ArrayList<>(head);
            merged.addAll(ready.subList(limit, ready.size()));
            ready = merged;
        }
        // chs.204：目标要"钉住"。上面两步都是按"离村民当前位置"重排的，
        // 村民走到两块距离相近的方块中间时，第一名每 tick 翻一次 → 路线来回改 → 原地往返。
        // 只要钉住的那一格还在 ready 里就一直用它；放完/不可达了才换。
        if (build.targetIndex >= 0 && ready.contains(build.targetIndex)) {
            ready.remove(Integer.valueOf(build.targetIndex));
            ready.add(0, build.targetIndex);
        } else {
            build.targetIndex = ready.isEmpty() ? -1 : ready.get(0);
        }

        BuilderRoute.Search search = build.route.searchCached(world, build, worker);
        Vec3d feet = worker.getPos();
        Box body = worker.getBoundingBox();
        int index = atStand(world, build, worker, search, ready, feet, body);
        if (VillageWork.AUDIT_HOUSE && now % 20 == 0) {
            net.mca.MCA.LOGGER.info("[MCA/BuildTick3] {} ready={} stands={} atStand={}", build.type,
                    ready.size(), search.stands() == null ? -1 : countStands(search), index);
        }
        if (index >= 0) {
            BlockPos pos = build.pendingPos.get(index);
            BlockState state = build.pendingState.get(index);
            int partner = partner(build, index);
            if (VillageWork.canBuild(world, worker, pos) && !occupiesBlock(world, pos, state)) {
                if (village == null) return Result.WAITING;
                ItemStack item = ItemStack.EMPTY;
                if (build.exact()) {
                    var required = state.getBlock().asItem();
                    int minimum = materialCount(build, index);
                    if (minimum > 0) {
                        item = VillageBuildSupply.takeExact(worker.getInventory(), required, minimum);
                        if (item.isEmpty()) {
                            int count = 0;
                            for (int i = 0; i < build.pendingState.size(); i++) {
                                if (build.pendingState.get(i).getBlock().asItem() == required) count += materialCount(build, i);
                            }
                            return request(build, required, count, minimum, now);
                        }
                    }
                } else {
                    VillageMaterials.Category category = VillageMaterials.category(state);
                    // chs.119 修复（用户反馈"建着建着就报材料不够"）：先吃背包里的料 —— 背包满不影响
                    // 用已有材料放方块（取走一格就腾出位置）。原来先查 hasBagRoom，背包一满就报缺料。
                    // chs.150（P1 收口）：先按原版配方表**真做**这一格要的方块
                    // （原木→木板→台阶/楼梯、沙子→玻璃、圆石→石砖、羊毛→床…），
                    // 做不出来才退回"按类别取现成材料 / 任意建材顶替"。
                    net.minecraft.item.Item needed = state.getBlock().asItem();
                    item = ItemStack.EMPTY;
                    // chs.207：背包里已经有现成的就别每块都进一遍合成流程
                    // （craft 每次都要建 Stock、查 24 格内村民、扫全部村库容器）。
                    if (needed != net.minecraft.item.Items.AIR
                            && !VillageWorkstations.alreadyCarries(worker, needed)
                            && VillageWorkstations.craft(world, village, worker, needed, 1)) {
                        item = VillageMaterials.takeFromWorker(worker,
                                stack -> VillageMaterials.matches(stack, category));
                    }
                    if (item.isEmpty()) {
                        // chs.154 修复（实测 CraftFail 126 条：合成时原料根本不在背包里，
                        // 原料是"取料兜底"从附近村民那里要来的，要到手就直接被当材料用掉了，永远轮不到合成）：
                        // 先把要来的料**放进背包**，再试一次"真做"（原木→木板→台阶/楼梯、圆石→石砖…）；
                        // 合成成功就用成品，失败才用这份料直接放（兜底行为不变）。
                        ItemStack fallback = VillageMaterials.takeOrCraft(world, village, worker, category);
                        if (!fallback.isEmpty()) {
                            ItemStack rest = worker.getInventory().addStack(fallback);
                            if (rest.isEmpty() && needed != net.minecraft.item.Items.AIR) {
                                boolean crafted = VillageWorkstations.craft(world, village, worker, needed, 1);
                                if (!crafted) {
                                    // chs.155：图纸要 spruce_planks、砍回来的是 oak_log —— 原版配方按木材种类区分，
                                    // 换成同族通用款（橡木/白色羊毛）合成，方块状态仍由图纸决定。
                                    net.minecraft.item.Item substitute = VillageWorkstations.substitute(needed);
                                    if (substitute != net.minecraft.item.Items.AIR) {
                                        crafted = VillageWorkstations.craft(world, village, worker, substitute, 1);
                                    }
                                }
                                if (crafted) {
                                    item = VillageMaterials.takeFromWorker(worker,
                                            stack -> VillageMaterials.matches(stack, category));
                                }
                            }
                            if (item.isEmpty()) {
                                item = rest.isEmpty()
                                        ? VillageMaterials.takeFromWorker(worker, VillageMaterials::isAnyBuildingMaterial)
                                        : rest;
                            }
                        }
                    }
                    if (item.isEmpty()) {
                        // chs.161：村里没料、背包也没有 —— 看看附近有没有**背着料的采集工**，
                        // 像玩家一样走过去拿（chs.144 只在 24 格内直接要，走远一点就取不到）。
                        VillagerEntityMCA carrier = nearestCarrier(world, worker, category);
                        if (carrier != null) {
                            build.route.forceStep(worker, carrier.getPos(), false);
                            build.route.travel(worker, now);
                            build.nextAction = now + 4;
                            return Result.WAITING;
                        }
                    }
                    if (item.isEmpty()) {
                        // 背包满了但没这种料：把用不上的料倒回村库腾位置，下一轮再来
                        if (!hasBagRoom(worker)) {
                            dumpUnrelatedMaterials(world, village, worker, category);
                            build.nextAction = now + 20;
                            return Result.WAITING;
                        }
                        // chs.118 修复（用户反馈 1/2/3）：村里有料但人不在箱子旁 → 先**真的走到村库**再拿；
                        // 村里压根没料 → 交给采集工出村采（VillageSupply 会派村民去村外挖）。
                        BlockPos chest = VillageMaterials.nearestContainerWith(world, village, worker,
                                stack -> VillageMaterials.matches(stack, category));
                        if (chest != null) {
                            build.fetchTarget = chest;
                            build.fetchCategory = category;
                            build.status = "FETCH";
                            build.nextAction = now + 4;
                            return Result.WAITING;
                        }
                        // chs.163（用户要求"村民会采集方块"）：村里彻底没料、附近也没人背料 →
                        // 建造工**自己出门采**（砍树/挖石头），采到再回来放，像玩家一样自给自足。
                        BlockPos source = VillageSupply.findSource(world, village, worker, category);
                        // chs.166：只采 24 格内的（走 90 格去砍树不如等采集工送，来回一趟太亏）
                        if (source != null
                                && worker.getBlockPos().getSquaredDistance(source) > 24 * 24) {
                            source = null;
                        }
                        if (source != null) {
                            if (worker.getBlockPos().getSquaredDistance(source) <= 9.0
                                    && VillageWork.canBuild(world, worker, source)) {
                                VillageBreak.mine(world, worker, source);
                                build.nextAction = now + 4;
                                return Result.WAITING;
                            }
                            build.route.forceStep(worker,
                                    net.minecraft.util.math.Vec3d.ofBottomCenter(source.up()), false);
                            build.route.travel(worker, now);
                            build.nextAction = now + 4;
                            return Result.WAITING;
                        }
                        // chs.119：把"这次到底缺哪一类"告诉采集工，别去采另一种材料
                        build.needCategory = category;
                        build.nextAction = now + 20;
                        return Result.WAITING_MATERIALS;
                    }
                }
                worker.getLookControl().lookAt(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
                BlockPos other = partner < 0 ? null : build.pendingPos.get(partner);
                boolean placed = other == null
                        ? VillageWork.place(world, worker, pos, state, false, true)
                        : VillageWork.placePair(world, worker, pos, state, other, build.pendingState.get(partner));
                if (placed) {
                    build.placedFlags[index] = true;
                    build.layerDirty = true;
                    if (VillageWork.AUDIT_HOUSE) {
                        net.mca.MCA.LOGGER.info("[MCA/HousePlace] {} {} {} placed={}/{}",
                                worker.getUuid(), pos.toShortString(),
                                state.getBlock().toString(), placedCount(build), totalCount(build));
                    }
                    double farthest = distance(worker.getPos(), pos);
                    if (partner >= 0) {
                        build.placedFlags[partner] = true;
                        farthest = Math.max(farthest, distance(worker.getPos(), other));
                    }
                    build.maxPlaceDistance = Math.max(build.maxPlaceDistance, Math.sqrt(farthest));
                    build.nextAction = now + actionTicks;
                    build.route.changedBlocks();
                    return Result.PROGRESS;
                }
                giveBack(world, village, build, worker, item);
                // chs.114：放置失败后给个冷却，避免"取料→失败→丢地→再取"每 tick 循环刷物品
                build.nextAction = now + 20;
                return Result.WAITING;
            }
        }

        // chs.204：站位要"黏住"。下面的循环每 tick 都重新挑一个**不是脚下**的站位，
        // 于是村民走到 B 就挑 A、走到 A 又挑 B —— 两点之间无限往返
        // （实测某建造工 1 小时反向 120~159 次、净位移只有 10~38 格，用户看到的就是这个）。
        // 选中一个站位后 200 tick 内不再改；没走到就继续走，走到了就原地等（放置逻辑在上面已试过）。
        //
        // chs.207 **实测教训（已回滚）**：我曾在这里加"站上位却放不了就立刻重选"，
        // 理由是省掉 10 秒空转。A/B 实测结果是**灾难性回退**：
        //   旧 jar TPS≈75.5 → 改后 TPS≈14.2，standPick 单次 11.99ms（吃满整 tick 预算）。
        // 根因：这一层**真的没有可放站位**时（atStand=-1 占 99%），旧代码 200 tick 才重扫一次，
        // 改后每 5 tick 就把 751~1024 个候选连同退路证明 BFS 全扫一遍 —— 扫描次数 ×40。
        // 结论：200 tick 的黏性不只是防抖，它同时是**限流阀**。保留原行为，一行不改。
        if (build.standTarget != null && now < build.standUntil) {
            if (worker.getPos().squaredDistanceTo(build.standTarget) > 1.0) {
                // chs.204：follow() 内部会 route.clear() 重建路径。行走途中每 tick 调用 = 路径每 tick 重算，
                // 第一步目标跟着抖，村民就在路上来回摆。只在"换了目标"时重建一次。
                if (build.routeGoal == null || !build.routeGoal.equals(build.standTarget)) {
                    build.route.follow(search, build.standTarget);
                    build.routeGoal = build.standTarget;
                }
                build.route.travel(worker, now);
            }
            return Result.WAITING;
        }
        // chs.169：先找 **16 格内** 的站位（图书馆 3075 块、1899 个站位，原来老往几十格外跑，
        // 一趟只放一块）；chs.170：本地没有可用的再退回"不限距离"，避免大建筑局部卡死。
        //
        // chs.207 实测教训（已回滚）：我曾给这个循环加 STAND_BUDGET 预算、并让"站上位放不了就立刻重选"，
        // 理由都是省掉白等。A/B 实测是灾难性回退：旧 jar TPS 75.5 -> 改后 14.2，standPick 单次 11.99ms；
        // 站位图有 751 个候选时 48 的预算永远扫不到能放的站位 -> 三个建造工净位移 0.0 格、atStand 恒 -1；
        // 这一层真的没有可放站位时，旧代码 200 tick 才重扫一次，改后每 5 tick 全扫一遍（扫描次数 x40）。
        // 结论：200 tick 的站位黏性同时是限流阀，候选必须全扫。这里只保留计时，判定逻辑一行不改。
        boolean localFound = false;
        long t0 = VillagePerf.start();
        for (int pass = 0; pass < 2 && !localFound; pass++) {
            for (Vec3d stand : search.stands()) {
                if (stand.squaredDistanceTo(feet) < 0.015) continue;
                boolean local = stand.squaredDistanceTo(feet) <= 16 * 16;
                if (pass == 0 && !local) continue;
                if (pass == 1 && local) continue;
                if (atStand(world, build, worker, search, ready, stand, body.offset(stand.subtract(feet))) >= 0) {
                    build.standTarget = stand;
                    build.standUntil = now + 200;
                    build.route.follow(search, stand);
                    build.routeGoal = stand;
                    build.route.travel(worker, now);
                    VillagePerf.end("standPick", t0);
                    return Result.WAITING;
                }
            }
            localFound = pass == 1;
        }
        VillagePerf.end("standPick", t0);

        // chs.162 修复（用户反馈"村民想建房子，但是上不去屋顶"）：
        // 村民砌墙时常常把自己关在房子里，四周墙一封就够不到屋顶、也出不来。
        // 卡在工地占地范围内 200 tick 没有任何进展 → 挪到工地**外侧**的安全落脚点再继续（和玩家绕到外面搭梯子一样）。
        if (now - Math.max(build.lastProgressAt, 1) > 200 && insideFootprint(build, worker)) {
            VillageUpkeep.unstuckWorkerThrottled(world, build, worker);
            build.nextAction = now + 4;
            return Result.WAITING;
        }

        // shortcut: add one reversible support at a time, within the local work area.
        List<BlockPos> goals = ready.stream().map(build.pendingPos::get).toList();
        BuilderRoute.Scaffold step = search.scaffold(goals);
        if (step != null && village != null) {
            
            if (step.stand().squaredDistanceTo(worker.getPos()) > 0.025) {
                build.route.follow(search, step.stand());
                build.route.travel(worker, now);
            } else if (VillageWork.canBuild(world, worker, step.pos()) && unoccupied(world, step.pos())
                    && search.hasRetreatAfterFullBlock(step.pos(), worker.getPos())) {
                ItemStack item;
                if (build.exact()) {
                    var material = net.minecraft.item.Items.COBBLESTONE;
                    item = VillageMaterials.takeFromWorker(worker, stack -> VillageBuildSupply.plain(stack) && stack.isOf(material));
                    if (item.isEmpty()) return request(build, material, 4, 1, now);
                } else {
                    // chs.119：先吃背包里已有的台阶方块
                    item = VillageMaterials.takeFromWorker(worker, VillageMaterials::isStep);
                    if (item.isEmpty()) {
                        item = VillageMaterials.take(world, village, worker, VillageMaterials::isStep);
                    }
                    if (item.isEmpty()) {
                        // chs.118：脚手架方块也得走到村库去拿，不能隔空取
                        BlockPos chest = VillageMaterials.nearestContainerWith(world, village, worker,
                                VillageMaterials::isStep);
                        if (chest != null) {
                            build.fetchTarget = chest;
                            build.fetchCategory = null;
                            build.status = "FETCH";
                            build.nextAction = now + 4;
                            return Result.WAITING;
                        }
                        item = VillageMaterials.takeFromWorker(worker, VillageMaterials::isStep);
                    }
                }
                if (!(item.getItem() instanceof BlockItem block)) {
                    build.nextAction = now + 20;
                    return Result.WAITING_MATERIALS;
                }
                if (VillageWork.place(world, worker, step.pos(), block.getBlock().getDefaultState(), false, true)) {
                    build.steps.put(step.pos(), item);
                    build.nextAction = now + actionTicks;
                    build.route.changedBlocks();
                    return Result.PROGRESS;
                }
                giveBack(world, village, build, worker, item);
                build.nextAction = now + 20;
                return Result.WAITING;
            }
        }
        if (build.exact()) build.status = "NO_REACHABLE_STAND";
        build.nextAction = now + 4;
        return Result.WAITING;
    }

    /**
     * chs.207：记一次"整层都放不上"，第一次记时间戳；之后每轮都续着（不清零），
     * 交给 tick() 里的 {@link #STALL_LAYER_TICKS} 判定。
     */
    private static void noteStalledLayer(ServerWorld world, VillageUpkeep.Build build, List<Integer> layer) {
        if (layer.isEmpty()) {
            return;
        }
        if (build.stallLayerAt == 0) {
            build.stallLayerAt = world.getTime();
        }
    }

    /**
     * chs.207：把这一层里"格子空着、但按图纸的方块永远立不住"的格子记进 {@code build.unsupported}。
     *
     * <p>只处理**目标格是空的**的情况（占着别的方块那种由上面的"挖掉挡路方块"分支负责），
     * 并且要求 {@code canPlaceAt} 在当前世界里为 false —— 也就是缺支撑，不是够不着。
     * 够不着会在下一轮走到位后重新尝试，不会被误标。
     *
     * @return 这一轮新标记的格数
     */
    private static int markUnsupported(ServerWorld world, VillageUpkeep.Build build, List<Integer> layer) {
        int marked = 0;
        for (int i : layer) {
            BlockPos pos = build.pendingPos.get(i);
            if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) continue;
            BlockState target = build.pendingState.get(i);
            BlockState current = world.getBlockState(pos);
            if (!current.isAir() && !current.isReplaceable()) continue; // 有东西挡着：不是"立不住"
            if (target.canPlaceAt(world, pos)) continue;                // 支撑在：只是这轮没排到
            if (!build.unsupported.add(pos.asLong())) continue;
            build.placedFlags[i] = true;
            build.skippedUnsupported++;
            build.layerDirty = true;
            marked++;
            if (VillageWork.AUDIT_HOUSE) {
                net.mca.MCA.LOGGER.info("[MCA/Build] {} @ {} 永远立不住（缺支撑），已跳过 {}",
                        target.getBlock(), pos.toShortString(), build.type);
            }
        }
        return marked;
    }

    private static boolean targetReady(ServerWorld world, VillageUpkeep.Build build, int index) {
        BlockPos pos = build.pendingPos.get(index);
        if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)
                || !world.getFluidState(pos).isEmpty()) return false;
        BlockState target = build.pendingState.get(index);
        BlockState current = world.getBlockState(pos);
        int partner = partner(build, index);
        if (partner >= 0) {
            BlockPos other = build.pendingPos.get(partner);
            if (!world.getChunkManager().isChunkLoaded(other.getX() >> 4, other.getZ() >> 4)
                    || !world.getFluidState(other).isEmpty() || build.steps.containsKey(pos)
                    || build.steps.containsKey(other)) return false;
            BlockState otherCurrent = world.getBlockState(other);
            return (current.isAir() || sameStructureState(current, target))
                    && (otherCurrent.isAir() || sameStructureState(otherCurrent, build.pendingState.get(partner)))
                    && target.canPlaceAt(world, pos);
        }
        if (build.exact() && target.getBlock() instanceof net.minecraft.block.FallingBlock
                && (build.steps.containsKey(pos.down())
                || net.minecraft.block.FallingBlock.canFallThrough(world.getBlockState(pos.down())))) return false;
        return (current.isAir() || current.isReplaceable()) && target.canPlaceAt(world, pos);
    }

    private static int partner(VillageUpkeep.Build build, int index) {
        return build.exact() ? build.blueprint.partner(index) : -1;
    }

    private static int materialCount(VillageUpkeep.Build build, int index) {
        BlockState state = build.pendingState.get(index);
        if (VillageBlueprint.isSecondHalf(state)) return 0;
        int partner = partner(build, index);
        if (build.placedFlags[index] && (partner < 0 || build.placedFlags[partner])) return 0;
        return VillageBlueprint.itemCount(state);
    }

    static Result request(VillageUpkeep.Build build, net.minecraft.item.Item item, int count, int minimum, long now) {
        build.needItem = item;
        build.needCount = count;
        build.needMinimum = minimum;
        build.status = "NEED " + count + " " + net.minecraft.registry.Registries.ITEM.getId(item);
        build.nextAction = now;
        return Result.WAITING_MATERIALS;
    }

    private static void giveBack(ServerWorld world, Village village, VillageUpkeep.Build build,
                                 VillagerEntityMCA worker, ItemStack item) {
        if (build.exact()) {
            VillageBuildSupply.giveBack(world, worker, item);
            return;
        }
        // chs.114：料是从村里取的，先还回村民背包（放得下就不会在地上生成物品实体）；
        // 只有背包也满了才退回村库。
        ItemStack rest = worker.getInventory().addStack(item);
        if (rest.isEmpty()) {
            return;
        }
        VillageMaterials.deposit(world, village, worker.getBlockPos(), rest);
    }

    /** chs.114：背包里有没有能装下一件物品的位置。 */
    private static boolean hasBagRoom(VillagerEntityMCA worker) {
        net.minecraft.inventory.Inventory bag = worker.getInventory();
        for (int i = 0; i < bag.size(); i++) {
            ItemStack stack = bag.getStack(i);
            if (stack.isEmpty() || stack.getCount() < stack.getMaxCount()) {
                return true;
            }
        }
        return false;
    }

    /**
     * chs.119：背包满、又缺另一种材料时，把**这次用不上的建筑材料**倒回村库腾位置。
     * 只倒"能被当作建筑材料"的方块（工具/食物/杂物不动）。
     */
    private static void dumpUnrelatedMaterials(ServerWorld world, Village village,
                                               VillagerEntityMCA worker, VillageMaterials.Category needed) {
        net.minecraft.inventory.Inventory bag = worker.getInventory();
        for (int i = 0; i < bag.size(); i++) {
            ItemStack stack = bag.getStack(i);
            if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem blockItem)) continue;
            VillageMaterials.Category cat = VillageMaterials.category(blockItem.getBlock().getDefaultState());
            if (cat == null || cat == needed) continue;
            if (VillageMaterials.depositStrict(world, village, stack)) {
                bag.removeStack(i);
                return; // 一次倒一格，下一轮继续
            }
            return; // 村库也满：留着，等有空位
        }
    }

    static void loadBlueprint(VillageUpkeep.Build build) {
        build.pendingPos = build.blueprint.cells().stream().map(build.placeAt::add).toList();
        build.pendingState = build.blueprint.states();
        build.placedFlags = new boolean[build.pendingPos.size()];
        build.targetPositions.addAll(build.pendingPos);
        build.cachedLayer = null;
        build.layerDirty = true;
        setBounds(build, build.pendingPos);
    }

    private static Result cleanup(ServerWorld world, Village village, VillageUpkeep.Build build,
                                  VillagerEntityMCA worker, long now) {
        // 修复（假完工）：原来 steps 一清空就 return DONE，而 cleanup 有两条进入路径
        // 并不代表"结构盖完了"：
        //   ① 层里只剩门/活板门/栅栏门（isClosure）且还有临时台阶 → 直接 cleanup（见 tick 第 75-77 行）；
        //   ② pendingPos 为 null 的兜底路径。
        // DONE 会让 VillageUpkeep 走 finishCompletedBuild —— 一栋没装门、甚至缺整层的楼
        // 被登记成正式建筑并移出工地，永远不会补完。这里要求真的一格不剩才算完。
        if (build.steps.isEmpty()) {
            if (!build.cleanup && !structureComplete(world, build)) {
                // 台阶拆完了但结构还没盖完：回到正常施工，下一轮重新选层/放块。
                build.nextAction = now + 4;
                build.route.changedBlocks();
                build.layerDirty = true;
                return Result.WAITING;
            }
            return Result.DONE;
        }
        if (build.route.travel(worker, now) || !worker.isOnGround() || now < build.nextAction) return Result.WAITING;
        BlockPos pos = null;
        for (BlockPos step : build.steps.keySet()) pos = step; // reverse placement order
        ItemStack item = build.steps.get(pos);
        if (!world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return Result.WAITING;
        if (!(item.getItem() instanceof BlockItem block) || !world.getBlockState(pos).equals(block.getBlock().getDefaultState())) {
            // It was removed or replaced by someone else. Do not destroy their block or refund twice.
            build.steps.remove(pos);
            return Result.PROGRESS;
        }
        if (build.pendingPos == null && build.exact()) setBounds(build, build.steps.keySet());
        BuilderRoute.Search search = build.exact() ? build.route.search(world, build, worker) : null;
        if (VillageWork.canBuild(world, worker, pos) && !standingOn(worker.getBoundingBox(), pos)
                && (search == null || search.canDismantle(pos, worker.getPos()))) {
            worker.getLookControl().lookAt(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            if (VillageWork.remove(world, worker, pos, false, true)) {
                build.steps.remove(pos);
                giveBack(world, village, build, worker, item);
                build.route.changedBlocks();
                build.nextAction = now + 3;
                return Result.PROGRESS;
            }
        }
        if (search == null) {
            if (build.pendingPos == null && !loadPlan(world, build)) {
                // A removed resource pack must not prevent retrieval of existing supports.
                setBounds(build, build.steps.keySet());
            }
            search = build.route.search(world, build, worker);
        }
        Box body = worker.getBoundingBox().offset(-worker.getX(), -worker.getY(), -worker.getZ());
        for (Vec3d stand : search.stands()) {
            if (distance(stand, pos) <= REACH_SQ && !standingOn(body.offset(stand), pos)
                    && (!build.exact() || search.canDismantle(pos, stand))) {
                build.route.follow(search, stand);
                build.route.travel(worker, now);
                return Result.WAITING;
            }
        }
        if (build.exact()) build.status = "NO_SAFE_SCAFFOLD_REMOVAL " + pos.toShortString();
        build.nextAction = now + 4;
        return Result.WAITING;
    }

    /**
     * 图纸里的方块是不是都已经在世界里了（按类型比对，和 currentLayer 同一口径）。
     *
     * <p>用于区分"脚手架拆完"和"真的盖完"：前者只是 steps 空了，不代表结构完成。
     * 读档后 pendingPos 会重建，但 placedFlags 需要一次全量扫描才可信，
     * 所以这里直接查世界，不依赖内存里的进度标记。
     */
    private static boolean structureComplete(ServerWorld world, VillageUpkeep.Build build) {
        if (build.pendingPos == null || build.pendingState == null) {
            // 图纸都没加载出来：不能判完工，让上层去走 BROKEN / 重载路径。
            return false;
        }
        // chs.207：空图纸不算完工。原来 pendingPos 为空时循环一次都不进、直接 return true，
        // 会把一栋"一块都没放"的空壳登记成正式建筑（chs.114 修过的假完工在这里漏回来）。
        if (build.pendingPos.isEmpty()) {
            return false;
        }
        int accounted = 0;
        for (int i = 0; i < build.pendingPos.size(); i++) {
            BlockPos pos = build.pendingPos.get(i);
            // chs.207：永远立不住的方块算"已放弃"，不阻塞完工判定。
            if (build.unsupported.contains(pos.asLong())) {
                accounted++;
                continue;
            }
            BlockState target = build.pendingState.get(i);
            if (target == null) {
                continue;
            }
            // 成对方块（门/床）只查第一半，第二半由第一半的放置逻辑保证。
            int pair = partner(build, i);
            if (pair >= 0 && VillageBlueprint.isSecondHalf(target)) {
                continue;
            }
            if (!matchesAt(world, build.pendingPos.get(i), target)) {
                return false;
            }
            accounted++;
        }
        // chs.207：全部方块都被标成 unsupported 也不能算完工 —— 那是"一栋没盖起来的楼"，
        // 登记成正式建筑会让村民以为有房、实际连墙都没有。至少要有真实落地的方块。
        return accounted > 0;
    }

    static boolean loadPlan(ServerWorld world, VillageUpkeep.Build build) {
        build.pendingPos = new ArrayList<>();
        build.pendingState = new ArrayList<>();
        String type = build.type == null ? "house" : build.type;
        build.structureMissing = !BuildingFiles.loadStructureForWork(world, type, build.placeAt,
                build.pendingPos, build.pendingState, null);
        build.placedFlags = new boolean[build.pendingPos.size()];
        for (int i = 0; i < build.pendingPos.size(); i++) {
            BlockPos pos = build.pendingPos.get(i);
            build.placedFlags[i] = world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)
                    && sameStructureState(world.getBlockState(pos), build.pendingState.get(i));
        }
        build.targetPositions.addAll(build.pendingPos);
        build.cachedLayer = null;
        build.layerDirty = true;
        setBounds(build, build.pendingPos);
        // chs.139：老版本把结构文件里混进来的草方块/泥土也砌到了建筑上，读档时清掉这些残留
        removeBakedInTerrain(world, build);
        return !build.structureMissing;
    }

    /**
     * chs.139：清理"结构文件自带的地形方块"残留。
     * 只删同时满足以下条件的方块：在工地范围内、不是图纸要放的方块、是纯地形方块、且紧邻某个图纸方块。
     * 这样不会把工地旁边的山坡/地面挖掉。
     */
    private static void removeBakedInTerrain(ServerWorld world, VillageUpkeep.Build build) {
        if (build.maxX <= build.minX || build.maxZ <= build.minZ) return;
        int removed = 0;
        for (int x = build.minX; x <= build.maxX; x++) {
            for (int z = build.minZ; z <= build.maxZ; z++) {
                if (!world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = build.minY; y <= build.maxY; y++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (build.targetPositions.contains(pos)) continue;
                    if (!BuildingFiles.isTerrainBlock(world.getBlockState(pos).getBlock())) continue;
                    boolean touchesPlan = false;
                    for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.values()) {
                        if (build.targetPositions.contains(pos.offset(d))) { touchesPlan = true; break; }
                    }
                    if (!touchesPlan) continue;
                    world.setBlockState(pos, net.minecraft.block.Blocks.AIR.getDefaultState(),
                            net.minecraft.block.Block.NOTIFY_ALL);
                    removed++;
                }
            }
        }
        if (removed > 0) {
            net.mca.MCA.LOGGER.info("[MCA/Build] 清理图纸自带地形方块 {} 个 @ {}", removed, build.origin.toShortString());
        }
    }

    static void setBounds(VillageUpkeep.Build build, Iterable<BlockPos> positions) {
        BlockPos origin = build.placeAt;
        build.minX = build.maxX = origin.getX();
        build.minY = build.maxY = origin.getY();
        build.minZ = build.maxZ = origin.getZ();
        for (BlockPos pos : positions) {
            build.minX = Math.min(build.minX, pos.getX());
            build.maxX = Math.max(build.maxX, pos.getX());
            build.minY = Math.min(build.minY, pos.getY());
            build.maxY = Math.max(build.maxY, pos.getY());
            build.minZ = Math.min(build.minZ, pos.getZ());
            build.maxZ = Math.max(build.maxZ, pos.getZ());
        }
    }

    /** chs.161：48 格内背着这一类材料（或任意建材）的村民。 */
    private static VillagerEntityMCA nearestCarrier(ServerWorld world, VillagerEntityMCA worker,
                                                     VillageMaterials.Category category) {
        VillagerEntityMCA best = null;
        double bestDist = Double.MAX_VALUE;
        for (VillagerEntityMCA other : world.getEntitiesByClass(VillagerEntityMCA.class,
                worker.getBoundingBox().expand(20.0), v -> v != worker && v.isAlive() && !v.isRemoved())) {
            boolean carries = false;
            for (int i = 0; i < other.getInventory().size(); i++) {
                net.minecraft.item.ItemStack stack = other.getInventory().getStack(i);
                if (stack.isEmpty()) continue;
                if (VillageMaterials.matches(stack, category) || VillageMaterials.isAnyBuildingMaterial(stack)) {
                    carries = true;
                    break;
                }
            }
            if (!carries) continue;
            double d = worker.squaredDistanceTo(other.getPos());
            if (d < bestDist) {
                bestDist = d;
                best = other;
            }
        }
        return best;
    }

    /** chs.162：村民是不是站在工地占地范围内（半成品房子内部）。 */
    private static boolean insideFootprint(VillageUpkeep.Build build, VillagerEntityMCA worker) {
        if (build.maxX <= build.minX || build.maxZ <= build.minZ) return false;
        BlockPos p = worker.getBlockPos();
        return p.getX() >= build.minX && p.getX() <= build.maxX
                && p.getZ() >= build.minZ && p.getZ() <= build.maxZ;
    }

    /** chs.164：这一格六个方向里已经有几个方块（用来"顺着墙根盖"）。 */
    private static int solidNeighbors(ServerWorld world, BlockPos pos) {
        int n = 0;
        for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.values()) {
            if (!world.getBlockState(pos.offset(d)).isAir()) n++;
        }
        return n;
    }

    private static int countStands(BuilderRoute.Search search) {
        int n = 0;
        for (Vec3d ignored : search.stands()) n++;
        return n;
    }

    private static int atStand(ServerWorld world, VillageUpkeep.Build build, VillagerEntityMCA worker,
                               BuilderRoute.Search search, List<Integer> targets, Vec3d stand, Box body) {
        boolean outside = stand.x < build.minX || stand.x >= build.maxX + 1
                || stand.z < build.minZ || stand.z >= build.maxZ + 1;
        for (int i : targets) {
            BlockPos pos = build.pendingPos.get(i);
            BlockState state = build.pendingState.get(i);
            // chs.100：开启的活板门允许从室内放置（教堂 z19/20 的室内活板门从室外够不到）。
            // 门、栅栏门、以及关闭的活板门仍必须从室外放；开着活板门仍要过下面的碰撞/退路/6格校验。
            boolean interiorOpenTrapdoor = state.getBlock() instanceof net.minecraft.block.TrapdoorBlock
                    && state.get(net.minecraft.block.TrapdoorBlock.OPEN);
            if ((!build.exact() && !outside && isClosure(state) && !interiorOpenTrapdoor) || distance(stand, pos) > REACH_SQ
                    || build.steps.containsKey(pos) || body.intersects(new Box(pos))
                    || occupiesOther(world, worker, pos, state)) continue;
            // chs.140：这个站位看不见目标（被墙挡住）就换目标/换站位，别对着墙硬放
            if (!VillageWork.hasLineOfSight(world, stand.add(0, 1.6, 0), pos, worker)) continue;
            int partner = partner(build, i);
            if (partner >= 0) {
                BlockPos other = build.pendingPos.get(partner);
                BlockState otherState = build.pendingState.get(partner);
                if (distance(stand, other) > REACH_SQ || body.intersects(new Box(other))
                        || occupiesOther(world, worker, other, otherState)) continue;
                if (search.hasRetreatAfterPair(pos, state, other, otherState, stand)) return i;
            } else if (search.hasRetreatAfter(pos, state, stand)) {
                return i;
            }
        }
        return -1;
    }

    /** 脱困方向：从工人朝目标的水平方向里，挑一个紧邻且空气、可站上去的格子。 */
    private static net.minecraft.util.math.Direction escapeDirection(VillagerEntityMCA worker, BlockPos target) {
        double dx = target.getX() + 0.5 - worker.getX();
        double dz = target.getZ() + 0.5 - worker.getZ();
        net.minecraft.util.math.Direction primary = Math.abs(dx) >= Math.abs(dz)
                ? (dx >= 0 ? net.minecraft.util.math.Direction.EAST : net.minecraft.util.math.Direction.WEST)
                : (dz >= 0 ? net.minecraft.util.math.Direction.SOUTH : net.minecraft.util.math.Direction.NORTH);
        net.minecraft.util.math.Direction secondary = Math.abs(dx) >= Math.abs(dz)
                ? (dz >= 0 ? net.minecraft.util.math.Direction.SOUTH : net.minecraft.util.math.Direction.NORTH)
                : (dx >= 0 ? net.minecraft.util.math.Direction.EAST : net.minecraft.util.math.Direction.WEST);
        return primary;
    }

    /** 找一个不与工人身体相交、可放脚手架的脚边格（朝目标方向优先）。 */
    private static BlockPos climbSpot(ServerWorld world, VillagerEntityMCA worker,
                                      VillageUpkeep.Build build, BlockPos goal) {
        Box box = worker.getBoundingBox();
        // 目标就在正上方：在工人脚下放一块把自己顶上去（脚下方不与身体相交）
        if (goal.getX() == worker.getBlockX() && goal.getZ() == worker.getBlockZ()) {
            BlockPos under = worker.getBlockPos().down();
            if (!build.steps.containsKey(under) && world.getBlockState(under).isAir()
                    && VillageWork.canBuild(world, worker, under)) return under;
        }
        double dx = goal.getX() + 0.5 - worker.getX(), dz = goal.getZ() + 0.5 - worker.getZ();
        net.minecraft.util.math.Direction dir = Math.abs(dx) >= Math.abs(dz)
                ? (dx >= 0 ? net.minecraft.util.math.Direction.EAST : net.minecraft.util.math.Direction.WEST)
                : (dz >= 0 ? net.minecraft.util.math.Direction.SOUTH : net.minecraft.util.math.Direction.NORTH);
        BlockPos p = worker.getBlockPos().offset(dir);
        if (okClimb(world, worker, build, p, box)) return p;
        for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            BlockPos alt = worker.getBlockPos().offset(d);
            if (okClimb(world, worker, build, alt, box)) return alt;
        }
        return null;
    }

    private static boolean okClimb(ServerWorld world, VillagerEntityMCA worker,
                                   VillageUpkeep.Build build, BlockPos p, Box box) {
        return !build.steps.containsKey(p) && world.getBlockState(p).isAir()
                && VillageWork.canBuild(world, worker, p) && !box.intersects(new Box(p));
    }

    private static boolean standingOn(Box body, BlockPos pos) {
        return body.expand(0.0, 0.05, 0.0).intersects(new Box(pos));
    }

    private static boolean unoccupied(ServerWorld world, BlockPos pos) {
        return world.getOtherEntities(null, new Box(pos), entity -> entity instanceof LivingEntity).isEmpty();
    }

    private static boolean occupiesBlock(ServerWorld world, BlockPos pos, BlockState state) {
        return !state.getCollisionShape(world, pos).isEmpty() && !unoccupied(world, pos);
    }

    private static boolean occupiesOther(ServerWorld world, VillagerEntityMCA worker, BlockPos pos, BlockState state) {
        return !state.getCollisionShape(world, pos).isEmpty()
                && !world.getOtherEntities(worker, new Box(pos), entity -> entity instanceof LivingEntity).isEmpty();
    }

    private static List<Integer> currentLayer(ServerWorld world, VillageUpkeep.Build build) {
        // chs.113 性能修复：原来每次进这个方法（每 2 tick × 每个在建工地）都把整张蓝图
        // 每格 getBlockState 扫一遍；library 这类大蓝图 + 8 个并行工地 = 每 tick 上万次方块查询。
        // 现在只在"首次"和每 100 tick（5 秒）做一次全量校验，其余时候信任 placedFlags
        // （放置成功时由 tick() 自己写），仍然保留玩家改动后自动修正的能力。
        boolean fullScan = build.placedFlags == null
                || build.layerScanAt == 0
                || world.getTime() - build.layerScanAt >= 100;
        if (fullScan) {
            build.layerScanAt = Math.max(1, world.getTime());
        }
        // chs.207：这一层在"放了一块 / 标了 unsupported / 做过全量校验"之后才算脏，
        // 其余 tick 直接复用上次的层 —— 原来每 tick 都要遍历全部 pendingPos（library 3075 块）
        // 来找最低的那一层，纯粹是白扫。
        if (!fullScan && build.cachedLayer != null && !build.layerDirty) {
            return build.cachedLayer;
        }
        List<Integer> layer = new ArrayList<>();
        int first = Integer.MAX_VALUE;
        for (int i = 0; i < build.pendingPos.size(); i++) {
            // chs.207：被判定"永远立不住"的格子不再追着放，否则整栋楼永远完工不了。
            if (build.unsupported.contains(build.pendingPos.get(i).asLong())) continue;
            BlockPos pos = build.pendingPos.get(i);
            BlockState state = build.pendingState.get(i);
            if (fullScan) {
                build.placedFlags[i] = matchesAt(world, pos, state);
            }
            int partner = partner(build, i);
            if (partner >= 0) {
                if (VillageBlueprint.isSecondHalf(state)) continue;
                if (build.placedFlags[i] && matchesAt(world, build.pendingPos.get(partner), build.pendingState.get(partner))) continue;
            } else if (build.placedFlags[i]) {
                continue;
            }
            int order = pos.getY() + (isClosure(state) ? world.getHeight() : 0);
            // A hanging lantern cannot be placed until the block above it is built.
            if (state.getBlock() instanceof LanternBlock && state.get(LanternBlock.HANGING)) order++;
            if (order > first) continue;
            if (order < first) layer.clear();
            layer.add(i);
            first = order;
        }
        build.cachedLayer = layer;
        build.layerDirty = false;
        return layer;
    }

    private static boolean matchesAt(ServerWorld world, BlockPos pos, BlockState state) {
        return world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)
                && sameStructureState(world.getBlockState(pos), state);
    }

    static boolean sameStructureState(BlockState actual, BlockState target) {
        if (!actual.isOf(target.getBlock())) return false;
        // Occupants can sleep in a finished bed before the roof is complete.
        if (target.contains(net.minecraft.block.BedBlock.OCCUPIED)) {
            actual = actual.with(net.minecraft.block.BedBlock.OCCUPIED, target.get(net.minecraft.block.BedBlock.OCCUPIED));
        }
        return actual.equals(target);
    }

    private static boolean isClosure(BlockState state) {
        return state.getBlock() instanceof DoorBlock || state.getBlock() instanceof TrapdoorBlock
                || state.getBlock() instanceof FenceGateBlock;
    }

    private static double distance(Vec3d feet, BlockPos pos) {
        return feet.squaredDistanceTo(Vec3d.ofCenter(pos));
    }

    static int totalCount(VillageUpkeep.Build build) {
        return build.pendingPos == null ? 0 : build.pendingPos.size();
    }

    static int placedCount(VillageUpkeep.Build build) {
        int count = 0;
        if (build.placedFlags != null) for (boolean placed : build.placedFlags) if (placed) count++;
        return count;
    }
}
