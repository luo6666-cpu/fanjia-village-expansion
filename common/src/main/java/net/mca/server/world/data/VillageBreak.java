package net.mca.server.world.data;

import net.mca.Config;
import net.mca.entity.VillagerEntityMCA;
import net.minecraft.block.BlockState;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.AxeItem;
import net.minecraft.item.BlockItem;
import net.minecraft.item.HoeItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.PickaxeItem;
import net.minecraft.item.ShovelItem;
import net.minecraft.particle.BlockStateParticleEffect;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.util.ItemScatterer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 村民挖掘执行器（chs.100）：**村民挖方块 = 原版方块破坏逻辑**。
 *
 * <h2>为什么单独一个类</h2>
 * 旧实现（chs.83 之前）由 {@link VillageWork#remove} 直接把方块 {@code setBlockState(AIR)}：
 * 没有掉落物、不触发方块实体、不跑战利品表、也不看工具——玩家看到的是"树和石头凭空消失"。
 * 这里改成和玩家一样的流程：
 *
 * <ol>
 *   <li><b>手持工具</b>：手里/背包有对口的镐/斧/锹/锄就拿在手上（{@link #holdToolFor}），
 *       没有就徒手（原版速度，很慢；需要工具的方块挖了也不掉东西——原版规则）；</li>
 *   <li><b>挖掘进度</b>：按原版公式 {@code 硬度 × (可收获 ? 30 : 100) ÷ 工具速度} 算需要多少 tick，
 *       进度按世界时间累积，够了才真的破坏（不再是"挥手一次就消失"）；</li>
 *   <li><b>破坏</b>：{@link ServerWorld#breakBlock(BlockPos, boolean, net.minecraft.entity.Entity)}
 *       带 {@code drop=true} 和村民本人——掉落表、经验、方块实体、特殊方块逻辑全走原版；</li>
 *   <li><b>拾取</b>：破坏后把脚边 2.5 格内新掉的物品捡进村民背包（背包满了才留在地上）。</li>
 * </ol>
 *
 * <p>第零规则仍然优先：{@link VillageWork#canWork} 没过（没人/太远/未成年/客户端）一律不动世界。
 * 关掉 {@code Config.villagerVanillaBreaking} 会退回旧的"瞬时变空气、无掉落"行为，仅供调试/回滚。
 */
public final class VillageBreak {
    private VillageBreak() {
    }

    /** 一次挖掘任务的账本（同一个人、同一个方块）。 */
    private static final class Session {
        long pos = Long.MIN_VALUE;
        int ticks;
        long lastTick;
    }

    /** 挖掘进度：key = 村民 UUID。内存态即可，重启丢失只是"这一格得重挖"。 */
    private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();

    /** 进度账本超过这么久没动就作废（防止站着不挖的村民永久占着一条记录）。 */
    private static final long SESSION_TIMEOUT = 1200L;

    // —————————————————— 能否挖 ——————————————————

    /** 原版语义下这个方块能不能被破坏（基岩/屏障等 hardness < 0 的不能）。 */
    public static boolean canMine(ServerWorld world, VillagerEntityMCA worker, BlockPos pos) {
        if (!VillageWork.canWork(worker, pos, false)) {
            return false;
        }
        BlockState state = world.getBlockState(pos);
        if (state.isAir()) {
            return false;
        }
        return state.getHardness(world, pos) >= 0;
    }

    /** 这个方块需不需要"对口工具"才能掉落（石头/矿石要镐，原木不需要）。 */
    public static boolean isToolRequired(BlockState state) {
        return state.isToolRequired();
    }

    /** 手里这把东西算不算这个方块的对口工具。 */
    public static boolean isToolFor(ItemStack stack, BlockState state) {
        if (stack.isEmpty()) {
            return false;
        }
        Item item = stack.getItem();
        if (state.isIn(BlockTags.PICKAXE_MINEABLE)) {
            return item instanceof PickaxeItem;
        }
        if (state.isIn(BlockTags.AXE_MINEABLE)) {
            return item instanceof AxeItem;
        }
        if (state.isIn(BlockTags.SHOVEL_MINEABLE)) {
            return item instanceof ShovelItem;
        }
        if (state.isIn(BlockTags.HOE_MINEABLE)) {
            return item instanceof HoeItem;
        }
        return false;
    }

    // —————————————————— 手持工具 ——————————————————

    /**
     * 把最适合这个方块的读工具拿到手上：先看手里，再看背包（挑挖掘速度最高的）。
     *
     * @return true = 此刻手上有对口工具；false = 手里/背包都没有（调用方决定去仓库拿还是徒手）
     */
    public static boolean holdToolFor(ServerWorld world, VillagerEntityMCA worker, BlockState state) {
        ItemStack hand = worker.getMainHandStack();
        if (isToolFor(hand, state)) {
            return true;
        }
        int bestSlot = -1;
        float bestSpeed = -1.0F;
        for (int i = 0; i < worker.getInventory().size(); i++) {
            ItemStack candidate = worker.getInventory().getStack(i);
            if (!isToolFor(candidate, state)) {
                continue;
            }
            // 坏掉的工具不拿（原版：耐久 0 的物品挖掘速度按 1 算，等于徒手）
            if (candidate.getMaxDamage() > 0 && candidate.getDamage() >= candidate.getMaxDamage()) {
                continue;
            }
            float speed = candidate.getMiningSpeedMultiplier(state);
            if (speed > bestSpeed) {
                bestSpeed = speed;
                bestSlot = i;
            }
        }
        if (bestSlot < 0) {
            return false;
        }
        swapIntoHand(world, worker, worker.getInventory().removeStack(bestSlot));
        return true;
    }

    /** 把手里的东西放回背包（放不下就丢脚边，不凭空消失），再拿新的。 */
    public static void swapIntoHand(ServerWorld world, VillagerEntityMCA worker, ItemStack next) {
        ItemStack hand = worker.getMainHandStack();
        if (!hand.isEmpty()) {
            // 建造时举着的"建材"只是显示用的模型（没从背包扣过），不能塞回背包变成真物资
            boolean displayProp = hand.getItem() instanceof BlockItem
                    && Config.getInstance().villagerHoldsBlockWhenBuilding;
            if (!displayProp) {
                ItemStack rest = worker.getInventory().addStack(hand.copy());
                if (!rest.isEmpty()) {
                    ItemScatterer.spawn(world, worker.getX(), worker.getY() + 0.5, worker.getZ(), rest);
                }
            }
        }
        worker.setStackInHand(Hand.MAIN_HAND, next);
    }

    // —————————————————— 挖掘 ——————————————————

    /**
     * 这个方块按原版公式要挖多少 tick。
     *
     * <p>对应 {@code AbstractBlockState#calcBlockBreakingDelta}：
     * {@code delta = 工具速度 / 硬度 / (可收获 ? 30 : 100)}，取倒数向上取整。
     *
     * @return 需要的 tick 数；(int) -1 表示挖不动（基岩等）
     */
    public static int ticksNeeded(ServerWorld world, BlockState state, ItemStack tool, BlockPos pos) {
        float hardness = state.getHardness(world, pos);
        if (hardness < 0) {
            return -1;
        }
        if (hardness == 0) {
            return 1;
        }
        float speed = tool.isEmpty() ? 1.0F : tool.getMiningSpeedMultiplier(state);
        boolean canHarvest = !state.isToolRequired() || (!tool.isEmpty() && tool.isSuitableFor(state));
        float delta = speed / hardness / (canHarvest ? 30.0F : 100.0F);
        float scale = Math.max(0.1F, Config.getInstance().villagerMiningSpeed);
        int ticks = (int) Math.ceil(1.0F / (delta * scale));
        return Math.max(1, Math.min(1200, ticks));
    }

    /**
     * 挖一格：累积进度，满了才真的按原版破坏。
     *
     * @return true = 这一格**这一次真的破了**；false = 还在挖 / 够不到 / 挖不动（调用方等下一轮再来）
     */
    public static boolean mine(ServerWorld world, VillagerEntityMCA worker, BlockPos pos) {
        return mine(world, worker, pos, false);
    }

    static boolean equipForBlueprint(ServerWorld world, VillagerEntityMCA worker,
                                     java.util.function.Predicate<ItemStack> suitable) {
        for (int i = 0; i < worker.getInventory().size(); i++) {
            if (!suitable.test(worker.getInventory().getStack(i))) continue;
            ItemStack next = worker.getInventory().removeStack(i);
            ItemStack previous = worker.getMainHandStack();
            worker.setStackInHand(Hand.MAIN_HAND, next);
            VillageBuildSupply.giveBack(world, worker, previous);
            return true;
        }
        return false;
    }

    static boolean mineForBlueprint(ServerWorld world, VillagerEntityMCA worker, BlockPos pos) {
        if (!VillageWork.canBuild(world, worker, pos)) return false;
        BlockState state = world.getBlockState(pos);
        ItemStack tool = worker.getMainHandStack();
        if (!isToolFor(tool, state) || (state.isToolRequired() && !tool.isSuitableFor(state))) return false;
        return mine(world, worker, pos, true);
    }

    private static boolean mine(ServerWorld world, VillagerEntityMCA worker, BlockPos pos, boolean useHeldTool) {
        if (!canMine(world, worker, pos)) {
            return false;
        }
        BlockState state = world.getBlockState(pos);

        // 调试/回滚开关：旧行为（瞬间变空气、无掉落）
        if (!useHeldTool && !Config.getInstance().villagerVanillaBreaking) {
            boolean broken = VillageWork.remove(world, worker, pos, false);
            if (broken) {
                worker.swingHand(Hand.MAIN_HAND);
                collectDrops(world, worker);
            }
            return broken;
        }

        // ① 手持工具：有就拿上，没有就徒手（原版速度）
        if (!useHeldTool) holdToolFor(world, worker, state);
        ItemStack tool = worker.getMainHandStack();

        // ② 进度：按世界时间累积（本方法每秒/每 10 秒被调用一次也能算对）
        long now = world.getTime();
        Session session = SESSIONS.computeIfAbsent(worker.getUuid(), k -> new Session());
        int need = ticksNeeded(world, state, tool, pos);
        if (need < 0) {
            SESSIONS.remove(worker.getUuid());
            return false;
        }
        boolean fresh = session.pos != pos.asLong() || now - session.lastTick > SESSION_TIMEOUT;
        if (fresh) {
            session.pos = pos.asLong();
            session.ticks = 0;
            session.lastTick = now;
            // 第一下只是"开始挖"：挥一次手，进度从下一次调用开始累积。
            // 硬度 0 的方块（作物/花草，1 tick 就破）不拖这一下，否则收一次菜要多等一轮。
            if (need > 1) {
                swing(world, worker, state, pos);
                return false;
            }
        }
        int elapsed = (int) Math.max(1L, Math.min(SESSION_TIMEOUT, now - session.lastTick));
        session.lastTick = now;
        session.ticks += elapsed;

        if (session.ticks < need) {
            swing(world, worker, state, pos);
            return false;
        }
        SESSIONS.remove(worker.getUuid());

        // World.breakBlock(drop=true) passes an empty tool stack to the loot table.
        var drops = useHeldTool
                ? net.minecraft.block.Block.getDroppedStacks(state, world, pos, null, worker, tool)
                : java.util.List.<ItemStack>of();
        if (!world.breakBlock(pos, !useHeldTool, worker)) return false;
        // chs.204：挖掉一格的日志（用来判断"到底有没有人在挖"）
        if (VillageWork.AUDIT_HOUSE) {
            net.mca.MCA.LOGGER.info("[MCA/Break] {} 挖掉 {} @ {}",
                    worker.getUuid(), net.minecraft.registry.Registries.BLOCK.getId(state.getBlock()).getPath(),
                    pos.toShortString());
        }
        if (useHeldTool) {
            for (ItemStack drop : drops) VillageBuildSupply.giveBack(world, worker, drop);
            state.onStacksDropped(world, pos, tool, true);
        }
        // ④ 工具掉耐久（原版：每次破坏 -1，坏了就消失）
        if (!tool.isEmpty() && tool.getMaxDamage() > 0) {
            tool.damage(1, worker, e -> e.sendEquipmentBreakStatus(EquipmentSlot.MAINHAND));
        }
        swing(world, worker, state, pos);
        // chs.204：砍树要"连根拔"——顺着树干往上把整棵砍完。
        // 原来一次只砍一格，砍一棵 5 格的树要来回走 5 趟，实测挖掘速度只有 4 块/分钟。
        if (!useHeldTool && state.isIn(net.minecraft.registry.tag.BlockTags.LOGS)) {
            for (int i = 1; i <= 6; i++) {
                BlockPos up = pos.up(i);
                BlockState above = world.getBlockState(up);
                if (!above.isIn(net.minecraft.registry.tag.BlockTags.LOGS)) break;
                if (!VillageWork.canWork(worker, up, false)) break;
                if (!world.breakBlock(up, true, worker)) break;
                if (VillageWork.AUDIT_HOUSE) {
                    net.mca.MCA.LOGGER.info("[MCA/Break] {} 连砍 {} @ {}", worker.getUuid(),
                            net.minecraft.registry.Registries.BLOCK.getId(above.getBlock()).getPath(), up.toShortString());
                }
            }
        }


        // Exact gathering already delivered its own loot. Nearby player drops are unrelated.
        if (!useHeldTool) collectDrops(world, worker);
        return true;
    }

    /** 立即按原版破坏一格（不做进度），用于"已经挖完只差落地"的场景。 */
    public static boolean breakNow(ServerWorld world, VillagerEntityMCA worker, BlockPos pos, boolean dropItems) {
        if (!VillageWork.canWork(worker, pos, false)) {
            return false;
        }
        BlockState state = world.getBlockState(pos);
        if (state.isAir()) {
            return false;
        }
        boolean broken = world.breakBlock(pos, dropItems, worker);
        if (broken) {
            swing(world, worker, state, pos);
            if (dropItems) {
                collectDrops(world, worker);
            }
        }
        return broken;
    }

    /** 挖矿的挥手动效：挥手 + 一小片该方块的碎屑。 */
    private static void swing(ServerWorld world, VillagerEntityMCA worker, BlockState state, BlockPos pos) {
        worker.swingHand(Hand.MAIN_HAND);
        world.spawnParticles(new BlockStateParticleEffect(ParticleTypes.BLOCK, state),
                pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 3, 0.25, 0.25, 0.25, 0.0);
    }

    /** 把脚边的掉落物捡进村民背包（2.5 格内），背包塞不下的留在原地。 */
    public static void collectDrops(ServerWorld world, VillagerEntityMCA worker) {
        Box box = new Box(worker.getBlockPos()).expand(2.5);
        for (ItemEntity item : world.getEntitiesByClass(ItemEntity.class, box, ItemEntity::isAlive)) {
            if (item.getOwner() != null && !worker.getUuid().equals(item.getOwner())) {
                continue; // 别人扔的东西不捡（玩家的掉落物保持原版归属）
            }
            ItemStack stack = item.getStack();
            ItemStack rest = worker.getInventory().addStack(stack);
            if (rest.isEmpty()) {
                item.discard();
            } else if (rest.getCount() != stack.getCount()) {
                item.setStack(rest);
            }
        }
    }

    /** 背包里的东西整批送进一个容器；塞不下的丢在工人脚边。 */
    public static void depositInventory(ServerWorld world, VillagerEntityMCA worker, net.minecraft.inventory.Inventory chest) {
        if (chest == null) {
            return;
        }
        for (int i = 0; i < worker.getInventory().size(); i++) {
            ItemStack stack = worker.getInventory().getStack(i);
            if (stack.isEmpty()) {
                continue;
            }
            ItemStack remain = stack.copy();
            for (int slot = 0; slot < chest.size() && !remain.isEmpty(); slot++) {
                ItemStack target = chest.getStack(slot);
                if (target.isEmpty()) {
                    chest.setStack(slot, remain.copy());
                    remain.setCount(0);
                } else if (ItemStack.canCombine(target, remain)) {
                    int move = Math.min(remain.getCount(), target.getMaxCount() - target.getCount());
                    if (move > 0) {
                        target.increment(move);
                        remain.decrement(move);
                    }
                }
            }
            if (!remain.isEmpty()) {
                ItemScatterer.spawn(world, worker.getX(), worker.getY() + 0.5, worker.getZ(), remain.copy());
            }
            worker.getInventory().setStack(i, ItemStack.EMPTY);
        }
        worker.getInventory().markDirty();
    }

    /** 手里举着要放的方块（建造用）——由 {@link VillageWork#place} 调用。 */
    public static void holdBlock(ServerWorld world, VillagerEntityMCA worker, BlockState state) {
        Item item = state.getBlock().asItem();
        if (item == Items.AIR) {
            return;
        }
        ItemStack hand = worker.getMainHandStack();
        if (!hand.isEmpty() && hand.getItem() == item) {
            return; // 已经举着这种方块了，别每格都重设
        }
        if (!hand.isEmpty() && !(hand.getItem() instanceof BlockItem)) {
            // 手里是工具/武器：先放回背包，别被建材顶掉（建材只是"举着的模型"，不是真物资）
            swapIntoHand(world, worker, new ItemStack(item, 1));
        } else {
            worker.setStackInHand(Hand.MAIN_HAND, new ItemStack(item, 1));
        }
    }

    /** 收工：把手里当道具用的方块收起来（工具/武器不动）。 */
    public static void clearBlockFromHand(VillagerEntityMCA worker) {
        ItemStack hand = worker.getMainHandStack();
        if (!hand.isEmpty() && hand.getItem() instanceof BlockItem) {
            worker.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
        }
    }

    /** 清掉进度账本（服务器换世界/调试用）。 */
    public static void clearSessions() {
        SESSIONS.clear();
    }
}
