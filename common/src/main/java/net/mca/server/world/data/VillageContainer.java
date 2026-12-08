package net.mca.server.world.data;

import net.mca.Config;
import net.mca.entity.VillagerEntityMCA;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.LidOpenable;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 村民开箱执行器（chs.101）：村民用容器时**真的把盖子打开**。
 *
 * <h2>为什么以前不开</h2>
 * 旧代码直接 {@code world.getBlockEntity(pos) instanceof Inventory} 就改槽位，
 * 完全没有动画/音效/观看者记账——玩家只看到箱子里东西悄悄变多或变少。
 * 原版的盖子动画是**服务端发 block event**驱动的：
 * {@code ChestBlockEntity.onSyncedBlockEvent(type=1, data>0)} → {@code ChestLidAnimator.setOpen(true)}，
 * 而 {@code ChestBlockEntity.onOpen/onClose} 的形参是 {@code PlayerEntity}，村民根本传不进去，
 * 所以只能走 block event 这条路。
 *
 * <h2>做法</h2>
 * <ol>
 *   <li>{@link #open} 校验距离（{@code villagerContainerReach}，默认 4 格），发 block event 1/1 开盖；</li>
 *   <li>同一格在 {@link #HOLD_TICKS} 内重复访问不重复发（避免每 tick 抖一次）；</li>
 *   <li>到期由 {@link #tick} 统一发 block event 1/0 关盖 —— 不能同 tick 开关，否则客户端动画一闪而过等于没做；</li>
 *   <li>木桶/漏斗/熔炉这类**没有盖子**的容器不发 block event，改为冒一点村民粒子（有"有人在翻"的观感）；</li>
 *   <li>玩家能看见：只要有人在旁边，箱子盖会掀开 2 秒再合上。</li>
 * </ol>
 *
 * <p>开关：{@code Config.villagerOpensContainers}（默认 true）。
 */
public final class VillageContainer {
    private VillageContainer() {
    }

    /** 盖子保持打开的 tick 数（40 tick = 2 秒）。 */
    private static final int HOLD_TICKS = 40;

    /**
     * 已打开的容器：key = 维度 + BlockPos.asLong()，value = 到期关闭的世界时间。
     *
     * <p>chs.113 修复：原来 key 只有坐标，主世界和下界同坐标的箱子会互相顶掉，
     * 而且 A 维度的 {@link #tick} 会给 B 维度同坐标的容器发关盖事件。
     */
    private static final Map<String, Long> OPEN = new ConcurrentHashMap<>();

    private static String key(ServerWorld world, BlockPos pos) {
        return world.getRegistryKey().getValue() + "@" + pos.asLong();
    }

    private static String prefix(ServerWorld world) {
        return world.getRegistryKey().getValue() + "@";
    }

    /** 村民和容器之间允许的最大距离。 */
    public static double reach() {
        // chs.204：箱子本身是实心方块，村民只能站在它**旁边**，寻路会停在 4.1~4.2 格；
        // 而默认 villagerContainerReach = 4.0 → inReach 永远 false，村民背着料在箱子边上
        // 无限重试（实测 126 条 SupplyDBG 里 0 条 reach=true，dist 恒为 4.1/4.2）。
        // 加一格余量把这段"够得着的站不住"补上。
        return Math.max(1.0, Config.getInstance().villagerContainerReach) + 1.0;
    }

    public static boolean inReach(VillagerEntityMCA worker, BlockPos pos) {
        if (worker == null || pos == null) {
            return false;
        }
        double r = reach();
        return worker.squaredDistanceTo(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) <= r * r;
    }

    /**
     * 打开容器盖子（原版 block event 1）。
     *
     * <p>**不做距离强制**：够得到就开，够不到就静默返回 false（调用方行为不变）。
     * 这是刻意的——有些固定流程（渔夫站在水边从渔屋箱子里取钓竿）本来就不站在箱子旁边，
     * 强行要求到场会把行为卡死。要强制的场景（军械库、手艺工坊）调用方已经先走到位了。
     *
     * @return true = 这次确实在开（或本来就开着）
     */
    public static boolean open(ServerWorld world, VillagerEntityMCA worker, BlockPos pos) {
        if (!Config.getInstance().villagerOpensContainers || worker == null || pos == null) {
            return false;
        }
        if (!inReach(worker, pos)) {
            return false;
        }
        long now = world.getTime();
        String mapKey = key(world, pos);
        Long until = OPEN.get(mapKey);
        if (until != null && until > now) {
            return true; // 还开着，别重复发事件
        }
        emit(world, pos, true);
        OPEN.put(mapKey, now + HOLD_TICKS);
        return true;
    }

    /** 立刻关盖（读完/放完就想收手的场景用；一般靠 {@link #tick} 到期关）。 */
    public static void close(ServerWorld world, BlockPos pos) {
        if (pos == null) {
            return;
        }
        Long until = OPEN.remove(key(world, pos));
        if (until != null) {
            emit(world, pos, false);
        }
    }

    /** 到期关盖。由 {@link VillageUpkeep#tick} 每秒调一次。 */
    public static void tick(ServerWorld world) {
        if (OPEN.isEmpty()) {
            return;
        }
        long now = world.getTime();
        String prefix = prefix(world);
        for (Iterator<Map.Entry<String, Long>> it = OPEN.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> entry = it.next();
            // 只处理本维度的记录，别的维度由它自己的 tick 收尾
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            if (entry.getValue() <= now) {
                it.remove();
                long packed = Long.parseLong(entry.getKey().substring(prefix.length()));
                emit(world, BlockPos.fromLong(packed), false);
            }
        }
    }

    private static void emit(ServerWorld world, BlockPos pos, boolean opening) {
        // 区块没加载就别去碰：getBlockState 会同步加载/生成区块，主线程上可能卡顿
        if (pos == null || !world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) {
            return;
        }
        BlockState state = world.getBlockState(pos);
        if (state.isAir() || !state.hasBlockEntity()) {
            return;
        }
        Object blockEntity = world.getBlockEntity(pos);
        if (blockEntity instanceof LidOpenable) {
            // 原版路径：客户端 ChestBlockEntity.onSyncedBlockEvent(1, data) → ChestLidAnimator.setOpen(data > 0)
            world.addSyncedBlockEvent(pos, state.getBlock(), 1, opening ? 1 : 0);
            return;
        }
        // 木桶/漏斗/熔炉这些没有盖子：只给一点"有人在翻"的观感，别假装能开
        if (opening && blockEntity instanceof net.minecraft.inventory.Inventory) {
            world.spawnParticles(ParticleTypes.HAPPY_VILLAGER,
                    pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, 2, 0.25, 0.2, 0.25, 0.0);
        }
    }

    /** 桶/箱子都算；给"这次访问是不是真的开了盖"用（调试/日志）。 */
    public static boolean isOpen(BlockPos pos) {
        String suffix = "@" + pos.asLong();
        for (String k : OPEN.keySet()) {
            if (k.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    /** 清空状态（换世界/调试用）。 */
    public static void clear() {
        OPEN.clear();
    }
}
