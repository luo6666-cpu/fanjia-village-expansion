package net.mca.server.world.data;

import net.mca.entity.VillagerEntityMCA;
import net.minecraft.block.BlockState;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Plans actual footsteps. All movement itself goes through the villager's vanilla travel/collisions. */
final class BuilderRoute {
    private static final Direction[] HORIZONTAL = {Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};
    private static final int MAX_VISITED = 3200;
    private static final double EPS = 1.0e-4;
    private static final double JUMP_RISE = 1.21;

    private record Edge(Vec3d from, Vec3d to) {}
    record Step(Vec3d from, Vec3d to) {}
    record Scaffold(Vec3d stand, BlockPos pos) {}

    private final ArrayDeque<Step> route = new ArrayDeque<>();
    private final Set<Edge> blocked = new HashSet<>();
    private long stepDeadline;
    private int failedRoutes;

    void follow(Search search, Vec3d goal) {
        route.clear();
        var reversed = new ArrayList<Step>();
        Vec3d end = goal;
        for (Vec3d previous; (previous = search.reached.get(end)) != null; end = previous) {
            reversed.add(new Step(previous, end));
        }
        if (search.worker.getPos().squaredDistanceTo(end) > 0.012) {
            reversed.add(new Step(search.worker.getPos(), end));
        }
        Collections.reverse(reversed);
        route.addAll(reversed);
        stepDeadline = 0;
    }

    boolean travel(VillagerEntityMCA worker, long now) {
        while (!route.isEmpty()) {
            Step next = route.peek();
            double dx = next.to.x - worker.getX(), dz = next.to.z - worker.getZ();
            if (dx * dx + dz * dz <= 0.012 && Math.abs(next.to.y - worker.getY()) < 0.06 && worker.isOnGround()) {
                route.remove();
                stepDeadline = 0;
            } else if (stepDeadline != 0 && now > stepDeadline) {
                blocked.add(new Edge(next.from, next.to));
                route.clear();
                if (++failedRoutes > 20) {
                    blocked.clear();
                    failedRoutes = 0;
                }
                break;
            } else {
                if (stepDeadline == 0) stepDeadline = now + 30;
                worker.constructionMoveTo(next.to, next.to.y - next.from.y > worker.getStepHeight() + EPS);
                return true;
            }
        }
        worker.constructionMoveTo(null, false);
        return false;
    }

    /** 强制一个单步（攀爬用）：直接把工人朝目标推进一步，支持起跳。 */
    void forceStep(VillagerEntityMCA worker, Vec3d to, boolean jump) {
        route.clear();
        route.add(new Step(worker.getPos(), to));
        stepDeadline = nowDeadline(worker);
    }

    private long nowDeadline(VillagerEntityMCA worker) {
        return worker.getWorld().getTime() + 60;
    }

    void changedBlocks() {
        blocked.clear();
        failedRoutes = 0;
        invalidate();
    }

    void reset() {
        route.clear();
        stepDeadline = 0;
        changedBlocks();
    }

    String next() {
        return route.isEmpty() ? "-" : route.peek().to.toString();
    }

    /** 同一 tick 内的站位图可复用（跨 tick 用 {@link #cached}）。 */
    Search search(ServerWorld world, VillageUpkeep.Build build, VillagerEntityMCA worker) {
        return new Search(world, build, worker, blocked);
    }

    /**
     * chs.207：站位图缓存。
     *
     * <p>原来每放一块就 {@link #search} 新建一次 {@link Search} → 全量 BFS（最多 3200 节点 × 4 方向
     * × 每边 5 个碰撞盒查询）+ 每个候选站位一条退路见证 BFS。library 这类 3075 块的工地，
     * 每 tick 几十万次方块查询，实测放置速率只有 12 块/分钟（代码允许的上限是 600 块/分钟）。
     *
     * <p>现在按"世界时间戳 + 工人所在格"复用：方块变了（{@link #changedBlocks}）、
     * 工人换格了、或者超过 {@link #CACHE_TTL} tick，就重算一次。
     */
    private Search cached;
    private long cachedAt = Long.MIN_VALUE;
    private BlockPos cachedFrom = BlockPos.ORIGIN;
    private long cachedStamp = Long.MIN_VALUE;
    /**
     * chs.207：站位图缓存多久（tick）。
     *
     * <p>实测教训：跨 tick 缓存（第一版 20 tick、第二版 4 tick）都会让路径按"几 tick 前的地形"
     * 规划，村民对着已经不存在的格子走。**1 = 只在同一 tick 内复用**：一次 tick 里
     * tick/选站位/脚手架/清理会多次调用 {@code search()}，省掉重复的 BFS，而跨 tick 永远重算，
     * 不存在过期问题。
     */
    private static final long CACHE_TTL = 1L;

    Search searchCached(ServerWorld world, VillageUpkeep.Build build, VillagerEntityMCA worker) {
        long now = world.getTime();
        BlockPos from = worker.getBlockPos();
        if (cached != null && cachedStamp == stamp
                && now - cachedAt < CACHE_TTL
                && cachedFrom.equals(from)) {
            return cached;
        }
        long t0 = VillagePerf.start();
        Search search = new Search(world, build, worker, blocked);
        cached = search;
        cachedAt = now;
        cachedFrom = from.toImmutable();
        cachedStamp = stamp;
        VillagePerf.end("routeSearch", t0);
        return search;
    }

    /** 方块变化计数：站位图与退路见证都要作废。 */
    private long stamp = 0L;

    private void invalidate() {
        stamp++;
        cached = null;
    }

    static final class Search {
        private static final List<Box> NO_OBSTACLES = Collections.emptyList();

        private final ServerWorld world;
        private final VillagerEntityMCA worker;
        private final VillageUpkeep.Build build;
        private final Box body;
        private final Set<Edge> blocked;
        private final Map<BlockPos, List<Vec3d>> columns = new HashMap<>();
        private final Map<Vec3d, Vec3d> reached = new LinkedHashMap<>();
        private final ArrayDeque<Vec3d> open = new ArrayDeque<>();
        // 按「拟站位」缓存当前世界到占地外的一条退路扫掠；null 值表示该站位当前世界无退路。
        // 只在同一次 Search（同一 tick）内复用，避免跨 tick 世界变化导致见证失效。
        private final Map<Vec3d, List<Box>> witnessSweep = new HashMap<>();

        Search(ServerWorld world, VillageUpkeep.Build build, VillagerEntityMCA worker, Set<Edge> blocked) {
            this.world = world;
            this.worker = worker;
            this.build = build;
            this.blocked = blocked;
            body = worker.getBoundingBox().offset(-worker.getX(), -worker.getY() + EPS, -worker.getZ());
            Vec3d start = nearestStand(worker.getPos(), NO_OBSTACLES);
            if (start != null) {
                reached.put(start, null);
                open.add(start);
            }
        }

        Iterable<Vec3d> stands() {
            while (!open.isEmpty() && reached.size() < MAX_VISITED) {
                Vec3d from = open.remove();
                for (Direction dir : HORIZONTAL) {
                    int x = (int) Math.floor(from.x) + dir.getOffsetX();
                    int z = (int) Math.floor(from.z) + dir.getOffsetZ();
                    // 段间转场要能走到建筑外圈的任意段起点（scaffold 坐标可能到 -1/W+1）
                    int margin = 6;
                    if (x < Math.min(build.minX, worker.getBlockX()) - margin
                            || x > Math.max(build.maxX, worker.getBlockX()) + margin
                            || z < Math.min(build.minZ, worker.getBlockZ()) - margin
                            || z > Math.max(build.maxZ, worker.getBlockZ()) + margin) continue;
                    for (Vec3d to : stands(x, z)) {
                        if (reached.containsKey(to) || blocked.contains(new Edge(from, to))
                                || !canWalk(from, to, NO_OBSTACLES)) continue;
                        reached.put(to, from);
                        open.add(to);
                    }
                }
            }
            return reached.keySet();
        }

        Scaffold scaffold(List<BlockPos> goals) {
            boolean exact = build.exact();
            // shortcut: one bounded scaffold network per job while routes are built one block at a time.
            if (exact && build.steps.size() >= 192) return null;
            Scaffold best = null;
            double bestScore = Double.POSITIVE_INFINITY;
            for (Vec3d from : stands()) {
                for (Direction dir : HORIZONTAL) {
                    BlockPos pos = BlockPos.ofFloored(from).offset(dir);
                    if (build.targetPositions.contains(pos) || build.steps.containsKey(pos)
                            || !world.isInBuildLimit(pos) || !world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)
                            || !world.getBlockState(pos).isAir() || !world.getFluidState(pos).isEmpty()) continue;
                    Vec3d to = Vec3d.ofBottomCenter(pos.up());
                    // 严格蓝图：把将放置的台阶当成虚拟实体方块，从选定的 from 站位
                    // （不是远处的 worker.getPos()）模拟走到 pos.up()；否则没有支撑/落点的
                    // 虚拟边会被误判为可走。旧房屋模式保持原判定以便回归。
                    if (!canWalk(from, to, exact ? Collections.singletonList(new Box(pos)) : NO_OBSTACLES)) continue;
                    // 严格蓝图：放上去还要能原路退回。反向复用同一 canWalk 与同一假想方块，
                    // 避免「上得去、下不来」的台阶（例如单侧抬升后无回落落点）。旧房屋模式不动。
                    if (exact && !canWalk(to, from, Collections.singletonList(new Box(pos)))) continue;
                    // 搜索备选时即过滤「放下去会封死退路」的候选：台阶按满方块算障碍，
                    // 工人站在 from 放块，所以从 from 起算退路。落点高度 = pos.y + 1。
                    if (!hasRetreatAfterFullBlock(pos, from)) continue;
                    // 取「全目标最近方向」的进展，不要求每个目标都满足高度门槛：
                    // 严格蓝图允许最高点高差 > 8，也允许为绕墙而暂时侧向移动的转弯。
                    double nearest = Double.POSITIVE_INFINITY;
                    for (BlockPos goal : goals) {
                        if (!exact) {
                            double gap = goal.getY() + 0.5 - from.y;
                            if (gap <= 0.65 || gap > 8 || to.y > goal.getY() + 1) continue;
                        }
                        double dx = to.x - goal.getX() - 0.5, dz = to.z - goal.getZ() - 0.5;
                        double dy = to.y - goal.getY() - 0.5;
                        double d = dx * dx + dz * dz + 2.2 * dy * dy;
                        if (d < nearest) nearest = d;
                    }
                    if (nearest == Double.POSITIVE_INFINITY) continue;
                    double score = nearest + 0.10 * from.squaredDistanceTo(worker.getPos());
                    if (score < bestScore) {
                        bestScore = score;
                        best = new Scaffold(from, pos);
                    }
                }
            }
            return best;
        }

        private List<Vec3d> stands(int x, int z) {
            BlockPos column = new BlockPos(x, 0, z);
            return columns.computeIfAbsent(column, key -> {
                List<Vec3d> result = new ArrayList<>();
                if (!world.getChunkManager().isChunkLoaded(column.getX() >> 4, column.getZ() >> 4)) return result;
                int bottom = Math.max(world.getBottomY(), Math.min(build.minY, worker.getBlockY()) - 3);
                int top = Math.min(world.getTopY() - 1, Math.max(build.maxY + 1, worker.getBlockY()));
                for (int y = bottom; y <= top; y++) {
                    BlockPos support = column.up(y);
                    if (!world.getFluidState(support).isEmpty()) continue;
                    var shape = world.getBlockState(support).getCollisionShape(world, support);
                    double peak = 0;
                    for (Box box : shape.getBoundingBoxes()) {
                        if (box.minX <= 0.5 && box.maxX >= 0.5 && box.minZ <= 0.5 && box.maxZ >= 0.5) {
                            peak = Math.max(peak, box.maxY);
                        }
                    }
                    if (peak == 0) continue;
                    Vec3d feet = new Vec3d(x + 0.5, y + peak, z + 0.5);
                    if (world.getFluidState(BlockPos.ofFloored(feet)).isEmpty() && clear(body.offset(feet))) result.add(feet);
                }
                return result;
            });
        }

        private boolean clear(Box box) {
            return !world.getBlockCollisions(worker, box).iterator().hasNext();
        }

        /**
         * 结构块退路证明：在「候选形状已落在 pos」的前提下，工人从 stand 是否仍能走到占地外。
         * 障碍是该方块 collision shape 的全局 Box 列表；空形状走快速路径（无障碍）。
         */
        boolean hasRetreatAfter(BlockPos pos, BlockState state, Vec3d stand) {
            return hasRetreatAfter(collisionBoxes(pos, state), stand);
        }

        boolean hasRetreatAfterPair(BlockPos first, BlockState firstState, BlockPos second,
                                    BlockState secondState, Vec3d stand) {
            List<Box> obstacles = new ArrayList<>(collisionBoxes(first, firstState));
            obstacles.addAll(collisionBoxes(second, secondState));
            return hasRetreatAfter(obstacles, stand);
        }

        /** 临时台阶退路证明：按满方块算障碍，从 stand 起算。 */
        boolean hasRetreatAfterFullBlock(BlockPos pos, Vec3d stand) {
            return hasRetreatAfter(Collections.singletonList(new Box(pos)), stand);
        }

        private List<Box> collisionBoxes(BlockPos pos, BlockState state) {
            var shape = state.getCollisionShape(world, pos);
            if (shape.isEmpty()) return NO_OBSTACLES; // 空形状快速路径：不构成障碍
            List<Box> result = new ArrayList<>();
            for (Box box : shape.getBoundingBoxes()) result.add(box.offset(pos));
            return result.isEmpty() ? NO_OBSTACLES : result;
        }

        /**
         * 统一退路判定。obstacles 为假想落块的全局碰撞盒（空表示无附加障碍，绝不传 null）。
         * 从拟站位 stand 起算，不依赖 worker 当前位置；复用当前世界从该站位出发的见证，
         * 只要见证扫掠不与假想块相交就零 BFS 通过，否则以假想块为障碍重跑限域 BFS。
         */
        private boolean hasRetreatAfter(List<Box> obstacles, Vec3d stand) {
            Box standBody = body.offset(stand.x, stand.y, stand.z);
            for (Box o : obstacles) if (standBody.intersects(o)) return false; // 硬否决：身体被压
            int ox = (int) Math.floor(stand.x), oz = (int) Math.floor(stand.z);
            if (ox < build.minX || ox > build.maxX || oz < build.minZ || oz > build.maxZ) return true;

            if (!witnessSweep.containsKey(stand)) witnessSweep.put(stand, findRetreatWitness(NO_OBSTACLES, stand));
            List<Box> witness = witnessSweep.get(stand);
            if (witness != null) {
                boolean clear = true;
                for (Box w : witness) {
                    for (Box o : obstacles) {
                        if (w.intersects(o)) { clear = false; break; }
                    }
                    if (!clear) break;
                }
                if (clear) return true;
            }
            return findRetreatWitness(obstacles, stand) != null;
        }

        /**
         * 求一条从 origin 到占地外的可走路径的完整扫掠盒集合；不存在返回 null。
         * 与 stands()/canWalk 共用 stepBoxes 模型，BFS 的每条边判定与见证盒完全一致。
         */
        private List<Box> findRetreatWitness(List<Box> obstacles, Vec3d origin) {
            Vec3d start = nearestStand(origin, obstacles);
            if (start == null) return null;
            Map<Vec3d, Vec3d> prev = new LinkedHashMap<>();
            ArrayDeque<Vec3d> openQ = new ArrayDeque<>();
            prev.put(start, null);
            openQ.add(start);
            int visited = 0;
            while (!openQ.isEmpty() && visited < MAX_VISITED) {
                Vec3d from = openQ.remove();
                visited++;
                int x = (int) Math.floor(from.x), z = (int) Math.floor(from.z);
                if (x < build.minX || x > build.maxX || z < build.minZ || z > build.maxZ) {
                    return sweep(prev, from, origin, start);
                }
                for (Direction dir : HORIZONTAL) {
                    int nx = x + dir.getOffsetX(), nz = z + dir.getOffsetZ();
                    if (nx < build.minX - 6 || nx > build.maxX + 6 || nz < build.minZ - 6 || nz > build.maxZ + 6) continue;
                    for (Vec3d to : stands(nx, nz)) {
                        if (prev.containsKey(to) || blocked.contains(new Edge(from, to))) continue;
                        if (!canWalk(from, to, obstacles)) continue;
                        prev.put(to, from);
                        openQ.add(to);
                    }
                }
            }
            return null;
        }

        /** 回溯路径，收集起始身体、origin→start 对齐移步、每一段的完整扫掠盒。 */
        private List<Box> sweep(Map<Vec3d, Vec3d> prev, Vec3d end, Vec3d origin, Vec3d start) {
            List<Vec3d> path = new ArrayList<>();
            for (Vec3d p = end; p != null; p = prev.get(p)) path.add(p);
            Collections.reverse(path); // start -> end
            List<Box> boxes = new ArrayList<>();
            boxes.add(body.offset(origin.x, origin.y, origin.z)); // 起始身体
            if (origin.squaredDistanceTo(start) > 0.012) boxes.addAll(stepBoxes(origin, start)); // 对齐移步
            for (int i = 1; i < path.size(); i++) boxes.addAll(stepBoxes(path.get(i - 1), path.get(i)));
            return boxes;
        }

        /**
         * 一段移动的完整碰撞扫掠：起始身体、水平对齐移步、落点身体，
         * 上跳的两段抬升盒、或下落的垂直落点扫掠。BFS 判定与见证缓存共用它。
         */
        private List<Box> stepBoxes(Vec3d from, Vec3d to) {
            double rise = to.y - from.y;
            double level = Math.max(from.y, to.y);
            List<Box> boxes = new ArrayList<>(5);
            boxes.add(body.offset(from.x, from.y, from.z));
            boxes.add(body.offset(from.x, level, from.z).stretch(to.x - from.x, 0, to.z - from.z));
            boxes.add(body.offset(to.x, to.y, to.z));
            if (rise > worker.getStepHeight() + EPS) {
                boxes.add(body.offset(from.x, from.y, from.z).stretch(0, JUMP_RISE, 0));
                boxes.add(body.offset(to.x, to.y, to.z).stretch(0, JUMP_RISE - rise, 0));
            } else if (rise < 0) {
                boxes.add(body.offset(to.x, to.y, to.z).stretch(0, -rise, 0)); // 下落落点扫掠
            }
            return boxes;
        }

        /** origin 邻域内最近、且含假想障碍仍可走的站（从 origin 起算，与构造器同规则）。 */
        private Vec3d nearestStand(Vec3d origin, List<Box> obstacles) {
            Vec3d start = null;
            double best = Double.MAX_VALUE;
            BlockPos feet = BlockPos.ofFloored(origin);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (Vec3d candidate : stands(feet.getX() + dx, feet.getZ() + dz)) {
                        double d = candidate.squaredDistanceTo(origin);
                        if (Math.abs(candidate.y - origin.y) <= 0.62 && d < 1.3 && d < best
                                && (d < 0.012 || canWalk(origin, candidate, obstacles))) {
                            best = d;
                            start = candidate;
                        }
                    }
                }
            }
            return start;
        }

        /** 唯一行走判定：每段按 stepBoxes 的全部碰撞盒，既查当前世界也查假想障碍。 */
        private boolean canWalk(Vec3d from, Vec3d to, List<Box> obstacles) {
            double rise = to.y - from.y;
            if (rise > 1.01 || rise < -1.26) return false;
            for (Box box : stepBoxes(from, to)) {
                for (Box o : obstacles) if (box.intersects(o)) return false;
                if (!clear(box)) return false;
            }
            return true;
        }

        /**
         * 严格蓝图和大型旧式工地的拆架安全判定：从拟站位 stand 起算，在当前世界（不改世界、不加障碍）
         * 若能把 removing 拆掉后仍走得到占地外、且脚下不是临时台阶，则允许拆。
         *
         * <p>路径节点只要脚支撑是 removing 就视为失效（拆后无落点），其余节点照常用
         * stands()/canWalk、blocked 与 MAX_VISITED；不要求单调下降，故复杂爬升不会误拒。
         * 出口须 XZ 越出 build 占地，且脚支撑不在 build.steps（否则等于靠临时方块站外面）。</p>
         */
        boolean canDismantle(BlockPos removing, Vec3d stand) {
            if (!build.exact() || stand == null || supportBlock(stand).equals(removing)) return false;
            Map<Vec3d, Vec3d> prev = new LinkedHashMap<>();
            ArrayDeque<Vec3d> openQ = new ArrayDeque<>();
            prev.put(stand, null);
            openQ.add(stand);
            int visited = 0;
            while (!openQ.isEmpty() && visited < MAX_VISITED) {
                Vec3d from = openQ.remove();
                visited++;
                int x = (int) Math.floor(from.x), z = (int) Math.floor(from.z);
                if ((x < build.minX || x > build.maxX || z < build.minZ || z > build.maxZ)
                        && !build.steps.containsKey(supportBlock(from))) return true;
                for (Direction dir : HORIZONTAL) {
                    int nx = x + dir.getOffsetX(), nz = z + dir.getOffsetZ();
                    if (nx < build.minX - 6 || nx > build.maxX + 6
                            || nz < build.minZ - 6 || nz > build.maxZ + 6) continue;
                    for (Vec3d to : stands(nx, nz)) {
                        if (prev.containsKey(to) || blocked.contains(new Edge(from, to))) continue;
                        if (supportBlock(to).equals(removing)) continue; // 拆后该站位无落点
                        if (!canWalk(from, to, NO_OBSTACLES)) continue;
                        prev.put(to, from);
                        openQ.add(to);
                    }
                }
            }
            return false;
        }

        /** stand 脚下支撑方块：full-block stand 的 y 为方块顶 y+1，故下移 EPS 再取整。 */
        private static BlockPos supportBlock(Vec3d feet) {
            return BlockPos.ofFloored(new Vec3d(feet.x, feet.y - EPS, feet.z));
        }
    }
}
