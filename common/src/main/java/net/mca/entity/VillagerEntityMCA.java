package net.mca.entity;

import com.mojang.authlib.GameProfile;
import com.mojang.serialization.Dynamic;
import net.mca.*;
import net.mca.advancement.criterion.CriterionMCA;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.entity.ai.*;
import net.mca.entity.ai.brain.VillagerBrain;
import net.mca.entity.ai.brain.VillagerTasksMCA;
import net.mca.entity.ai.pathfinder.VillagerNavigation;
import net.mca.entity.ai.relationship.*;
import net.mca.entity.interaction.VillagerCommandHandler;
import net.mca.item.ItemsMCA;
import net.mca.network.c2s.InteractionVillagerMessage;
import net.mca.resources.Names;
import net.mca.resources.Rank;
import net.mca.resources.Tasks;
import net.mca.server.world.data.FamilyTree;
import net.mca.server.world.data.FamilyTreeNode;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillagerTrackerManager;
import net.mca.util.InventoryUtils;
import net.mca.util.network.datasync.CDataManager;
import net.mca.util.network.datasync.CDataParameter;
import net.mca.util.network.datasync.CParameter;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.SkullBlockEntity;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.entity.*;
import net.minecraft.entity.ai.brain.BlockPosLookTarget;
import net.minecraft.entity.ai.brain.Brain;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.entity.ai.brain.WalkTarget;
import net.minecraft.entity.ai.control.MoveControl;
import net.minecraft.entity.ai.goal.GoalSelector;
import net.minecraft.entity.ai.goal.TrackTargetGoal;
import net.minecraft.entity.ai.pathing.EntityNavigation;
import net.minecraft.entity.attribute.DefaultAttributeContainer;
import net.minecraft.entity.attribute.EntityAttributeInstance;
import net.minecraft.entity.attribute.EntityAttributeModifier;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.data.DataTracker;
import net.minecraft.entity.data.TrackedData;
import net.minecraft.entity.data.TrackedDataHandlerRegistry;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.mob.PathAwareEntity;
import net.minecraft.entity.mob.ZombieEntity;
import net.minecraft.entity.mob.ZombieVillagerEntity;
import net.minecraft.entity.passive.AbstractHorseEntity;
import net.minecraft.entity.passive.IronGolemEntity;
import net.minecraft.entity.passive.PassiveEntity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.entity.projectile.PersistentProjectileEntity;
import net.minecraft.entity.projectile.ProjectileEntity;
import net.minecraft.entity.projectile.ProjectileUtil;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.CrossbowItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.RangedWeaponItem;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtOps;
import net.minecraft.particle.ParticleEffect;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.DamageTypeTags;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.NamedScreenHandlerFactory;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundEvent;
import net.minecraft.sound.SoundEvents;
import net.minecraft.stat.Stats;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.VillagerData;
import net.minecraft.village.VillagerProfession;
import net.minecraft.village.VillagerType;
import net.minecraft.world.LocalDifficulty;
import net.minecraft.world.ServerWorldAccess;
import net.minecraft.world.World;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.*;
import java.util.function.Predicate;

import static net.mca.client.model.CommonVillagerModel.getVillager;

public class VillagerEntityMCA extends VillagerEntity implements VillagerLike<VillagerEntityMCA>, NamedScreenHandlerFactory, CompassionateEntity<BreedableRelationship>, CrossbowUser {
    final UUID EXTRA_HEALTH_EFFECT_ID = UUID.fromString("87f56a96-686f-4796-b035-22e16ee9e038");

    private static final CDataParameter<Float> INFECTION_PROGRESS = CParameter.create("infectionProgress", 0.0f);
    private static final CDataParameter<Integer> GROWTH_AMOUNT = CParameter.create("growthAmount", -AgeState.getMaxAge());
    private static final CDataManager<VillagerEntityMCA> DATA = createTrackedData(VillagerEntityMCA.class).build();

    public final ConversationManager conversationManager = new ConversationManager(this);
    private final VillagerBrain<VillagerEntityMCA> mcaBrain = new VillagerBrain<>(this);
    private final LongTermMemory longTermMemory = new LongTermMemory(this);
    private final Genetics genetics = new Genetics(this);
    private final Traits traits = new Traits(this);
    private final Residency residency = new Residency(this);
    private final BreedableRelationship relations = new BreedableRelationship(this);
    private final VillagerCommandHandler interactions = new VillagerCommandHandler(this);
    private final UpdatableInventory inventory = new UpdatableInventory(27);
    private final VillagerDimensions.Mutable dimensions = new VillagerDimensions.Mutable(AgeState.UNASSIGNED);

    private GameProfile gameProfile;
    private PlayerModel playerModel;

    private int despawnDelay;
    private int burned;
    private long lastHit = 0;
    /** 上次用枪的时间（tick），用来做射击间隔。 */
    private int lastGunShot = 0;
    /** 上一次"没开枪"的原因（null = 上次成功或没在战斗），低频写日志用。 */
    private String gunBlockReason;
    /** 上次把"没开枪原因"写进日志的时间（tick）。 */
    private int lastGunDebug = -1000;
    /** 上次写入"等级生命加成"时的等级（chs.81：避免每 tick 重算属性）。 */
    private int lastHealthLevel = Integer.MIN_VALUE;
    private int prevGrowthAmount;
    private boolean interactedWith;

    private static final int RECALCULATE_DIMENSIONS_EVERY_N_TICKS = 100;

    public static <E extends Entity> CDataManager.Builder<E> createTrackedData(Class<E> type) {
        return VillagerLike.createTrackedData(type).addAll(INFECTION_PROGRESS, GROWTH_AMOUNT)
                .add(Residency::createTrackedData)
                .add(BreedableRelationship::createTrackedData);
    }

    public VillagerEntityMCA(EntityType<VillagerEntityMCA> type, World w, Gender gender) {
        super(type, w);
        inventory.addListener(this::onInvChange);
        genetics.setGender(gender);
    }

    @Override
    public PlayerModel getPlayerModel() {
        return playerModel;
    }

    @Override
    public boolean isBurned() {
        return burned > 0;
    }

    @Override
    public void restock() {
        super.restock();

        if (!getWorld().isClient) {
            Optional<Village> village = residency.getHomeVillage();
            if (village.isPresent() && Config.getInstance().villagerRestockNotification) {
                village.get().broadCastMessage((ServerWorld) getWorld(), "events.restock", getName().getString());
            }
        }
    }

    @Override
    protected void initDataTracker() {
        super.initDataTracker();

        getTypeDataManager().register(this);
    }

    @Override
    public GameProfile getGameProfile() {
        return gameProfile;
    }

    @Override
    public void updateCustomSkin() {
        if (!MCA.isBlankString(getTrackedValue(CUSTOM_SKIN))) {
            gameProfile = new GameProfile(null, getTrackedValue(CUSTOM_SKIN));
            SkullBlockEntity.loadProperties(gameProfile, profile -> gameProfile = profile);
        } else {
            gameProfile = null;
        }
    }

    @Override
    public CDataManager<VillagerEntityMCA> getTypeDataManager() {
        return DATA;
    }

    @Override
    protected EntityNavigation createNavigation(World world) {
        return new VillagerNavigation(this, world);
    }

    @Override
    protected Brain<?> deserializeBrain(Dynamic<?> dynamic) {
        return VillagerTasksMCA.initializeTasks(this, VillagerTasksMCA.createProfile().deserialize(dynamic));
    }

    @Override
    public void reinitializeBrain(ServerWorld world) {
        Brain<VillagerEntityMCA> brain = getMCABrain();
        brain.stopAllTasks(world, this);
        //copyWithoutBehaviors will copy the memories of the old brain to the new brain
        this.brain = brain.copy();
        VillagerTasksMCA.initializeTasks(this, getMCABrain());
    }

    @SuppressWarnings("unchecked")
    public Brain<VillagerEntityMCA> getMCABrain() {
        return (Brain<VillagerEntityMCA>) brain;
    }

    @Override
    public Genetics getGenetics() {
        return genetics;
    }

    @Override
    public Traits getTraits() {
        return traits;
    }

    @Override
    public BreedableRelationship getRelationships() {
        return relations;
    }

    @Override
    public VillagerBrain<?> getVillagerBrain() {
        return mcaBrain;
    }

    public LongTermMemory getLongTermMemory() {
        return longTermMemory;
    }

    public Residency getResidency() {
        return residency;
    }

    @Override
    public VillagerCommandHandler getInteractions() {
        return interactions;
    }

    @Override
    protected Text getDefaultName() {
        return getProfessionText();
    }

    @Nullable
    @Override
    public EntityData initialize(ServerWorldAccess world, LocalDifficulty difficulty, SpawnReason spawnReason, @Nullable EntityData entityData, @Nullable NbtCompound entityNbt) {
        EntityData data = super.initialize(world, difficulty, spawnReason, entityData, entityNbt);

        initialize(spawnReason);

        setAgeState(AgeState.byCurrentAge(getBreedingAge()));

        FamilyTreeNode entry = getRelationships().getFamilyEntry();
        if (!FamilyTreeNode.isValid(entry.father()) && !FamilyTreeNode.isValid(entry.mother())) {
            FamilyTree tree = FamilyTree.get(world.toServerWorld());
            FamilyTreeNode father = tree.getOrCreate(UUID.randomUUID(), Names.pickCitizenName(Gender.MALE), Gender.MALE);
            FamilyTreeNode mother = tree.getOrCreate(UUID.randomUUID(), Names.pickCitizenName(Gender.FEMALE), Gender.FEMALE);
            father.setDeceased(true);
            mother.setDeceased(true);
            entry.setFather(father);
            entry.setMother(mother);
        }

        return data;
    }

    public final VillagerProfession getProfession() {
        return getVillagerData().getProfession();
    }

    public final void setProfession(VillagerProfession profession) {
        setVillagerData(getVillagerData().withProfession(profession));
        reinitializeBrain((ServerWorld) getWorld());
    }

    @Override
    public Identifier getProfessionId() {
        return Registries.VILLAGER_PROFESSION.getId(getProfession());
    }

    @Override
    public boolean isProfessionImportant() {
        // chs.44：玩家的手动职业选择不能被“失去无意义工作”任务清掉。
        // 以前只认 ProfessionsMCA.isImportant（守卫/弓箭手等），原版 13 职业不在里面：
        // 编辑器里设成农民这类职业后，0 经验 1 级的村民几秒内就被 LoseUnimportantJobTask 清成无业，
        // 随后 assignJobs 又按附近工作站分回“原版职业”——看起来就是“选了不生效”。
        VillagerProfession profession = getProfession();
        return profession != VillagerProfession.NONE && profession != VillagerProfession.NITWIT;
    }

    @Override
    public boolean requiresHome() {
        return !ProfessionsMCA.needsNoHome.contains(getProfession()) && getDespawnDelay() <= 0;
    }

    @Override
    public boolean canTradeWithProfession() {
        return !ProfessionsMCA.canNotTrade.contains(getProfession()) || (offers != null && !offers.isEmpty());
    }

    @Override
    public void setVillagerData(VillagerData data) {
        boolean hasChanged = !getWorld().isClient && getProfession() != data.getProfession() && data.getProfession() != ProfessionsMCA.OUTLAW.get();
        super.setVillagerData(data);
        if (hasChanged) {
            // 衣服锁定：换职业不再自动换装（需要换装请在村民编辑器里手动选）
            getRelationships().getFamilyEntry().setProfession(data.getProfession());
        }
    }

    @Override
    public void setBaby(boolean isBaby) {
        setBreedingAge(isBaby ? -AgeState.getMaxAge() : 0);
    }

    @Override
    public void setCustomName(@Nullable Text name) {
        super.setCustomName(name);

        if (name != null) {
            setName(name.getString());
        }
    }

    @Override
    public void setBreedingAge(int age) {
        super.setBreedingAge(age);

        // high quality iguana tweaks reborn LivestockSlowdownFeature fix
        if (age != -2) {
            setTrackedValue(GROWTH_AMOUNT, age);
            setAgeState(AgeState.byCurrentAge(age));

            AgeState current = getAgeState();

            AgeState next = current.getNext();
            if (current != next) {
                dimensions.interpolate(current, next, AgeState.getDelta(age));
            } else {
                dimensions.set(current);
            }
        }
    }

    /**
     * 战士开枪：手上是枪、背包里有弹药、目标在 24 格内，就交给 TaCZ 的子弹实体去打。
     * 任何一步不满足（没枪/没弹/没装 TaCZ/距离太远）都返回 false，退回近战，不影响原有行为。
     *
     * <p>chs.80：每次提前 return 都记下原因（{@link #gunBlockReason}），由 tick 里低频打进日志，
     * 这样"战士不开枪"能在日志里直接看到卡在哪一步，不用再靠猜。
     */
    private boolean tryGunAttack(Entity target) {
        if (!isWarrior()) {
            gunBlockReason = "不是战士";
            return false;
        }
        if (!(target instanceof LivingEntity living)) {
            gunBlockReason = "目标不是生物";
            return false;
        }
        if (!(getWorld() instanceof ServerWorld serverWorld)) {
            gunBlockReason = "不是服务端世界";
            return false;
        }
        ItemStack gun = getStackInHand(getDominantHand());
        if (!net.mca.server.world.data.GunSupport.isGun(gun)) {
            gunBlockReason = "主手不是枪（" + gun.getItem() + "）";
            return false;
        }
        double distance = Math.sqrt(squaredDistanceTo(living));
        if (distance > 24) {
            gunBlockReason = "目标太远（" + (int) distance + " 格）";
            return false;
        }
        if (age - lastGunShot < 10) {
            gunBlockReason = "冷却中";
            return false;
        }
        ItemStack ammo = findAmmo();
        if (ammo.isEmpty()) {
            gunBlockReason = "背包/副手没有弹药";
            return false;
        }
        getLookControl().lookAt(living, 30.0f, 30.0f);
        if (!net.mca.util.compat.GunFireAdapter.fire(serverWorld, this, gun, ammo, living)) {
            gunBlockReason = "适配层拒绝（看 [MCA/TaCZ] 那行）";
            return false;
        }
        gunBlockReason = null;
        // 弹药由 GunFireAdapter 自己处理（TaCZ 那条路走枪的弹匣，兜底路走背包扣一发）
        lastGunShot = age;
        swingHand(getDominantHand());
        return true;
    }

    /**
     * 战士的枪「粘手」：任何逻辑想把主手从枪改成别的东西/空手，一律拒绝。
     *
     * <p>实测找到真凶：原版 {@code ShowTradesToPlayer}（村民向玩家"展示交易物品"）会
     * {@code setStackInHand(MAIN_HAND, 交易物)} 然后再 {@code setStackInHand(MAIN_HAND, EMPTY)}，
     * 把战士手里的枪直接抹掉——所以"枪拿一会儿就没了、打怪变徒手"。这里直接拦掉，枪不会被换走。
     * 死亡（血量 ≤ 0）时放行，让掉落逻辑正常工作。
     */
    @Override
    public void equipStack(net.minecraft.entity.EquipmentSlot slot, ItemStack stack) {
        if (!getWorld().isClient
                && slot == dominantSlot()
                && getHealth() > 0) {
            ItemStack old = getEquippedStack(slot);
            if (!old.isEmpty()
                    && net.mca.server.world.data.GunSupport.isGun(old)
                    && !net.mca.server.world.data.GunSupport.isGun(stack)) {
                if (KEEP_GUN_LOGGED.add(getUuid())) {
                    StackTraceElement[] trace = Thread.currentThread().getStackTrace();
                    StringBuilder where = new StringBuilder();
                    for (int i = 1; i < Math.min(trace.length, 7); i++) {
                        where.append(trace[i].getClassName().replaceAll(".*\\.", ""))
                                .append('.').append(trace[i].getMethodName()).append(" <- ");
                    }
                    net.mca.MCA.LOGGER.info("[MCA/Gun] {} 的枪被拦下（原本想换成 {}）：{}",
                            getName().getString(),
                            net.minecraft.registry.Registries.ITEM.getId(stack.getItem()), where);
                }
                // chs.81：被拦下的东西不能凭空消失（原来直接 return，物品蒸发）。
                if (!stack.isEmpty()) {
                    ItemStack leftover = inventory.addStack(stack.copy());
                    if (!leftover.isEmpty()) {
                        net.minecraft.block.Block.dropStack(getWorld(), getBlockPos(), leftover);
                    }
                }
                return; // 保持枪在手上
            }
        }
        super.equipStack(slot, stack);
    }

    /** 惯用手对应的装备槽（左撇子=副手）。枪械相关的读写都必须走这里，不能写死 MAINHAND。 */
    private net.minecraft.entity.EquipmentSlot dominantSlot() {
        return getDominantHand() == net.minecraft.util.Hand.OFF_HAND
                ? net.minecraft.entity.EquipmentSlot.OFFHAND
                : net.minecraft.entity.EquipmentSlot.MAINHAND;
    }

    /** 每个村民只打一条"枪被拦下"的日志，避免刷屏。 */
    private static final java.util.Set<java.util.UUID> KEEP_GUN_LOGGED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 调试：让这个战士对指定目标尝试开一枪（`/mca-admin testFire` 用），返回人话结果。 */
    public String gunTest(LivingEntity target) {
        boolean fired = tryGunAttack(target);
        return fired ? "已开火" : "未开火（" + gunBlockReason + "）";
    }

    /**
     * 立刻把背包里的枪拿到主手（战士看到怪时调用）。
     *
     * <p>为什么需要：村庄维护是每 10 秒一次，期间手被清空（比如村民"展示交易物品"、吃东西）就会徒手打怪。
     * 这里在战斗 tick 里每 10 tick 检查一次，手里不是枪就从背包里掏出来；换下来的东西放回背包（不丢）。
     */
    public void ensureGunInHand() {
        if (getWorld().isClient || !isWarrior()) {
            return;
        }
        ItemStack hand = getStackInHand(getDominantHand());
        if (net.mca.server.world.data.GunSupport.isGun(hand)) {
            return;
        }
        int slot = -1;
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isEmpty() && net.mca.server.world.data.GunSupport.isGun(stack)) {
                slot = i;
                break;
            }
        }
        if (slot < 0) {
            return; // 背包里也没枪：只能近战（或等军械库补给）
        }
        ItemStack picked = inventory.removeStack(slot, 1);
        if (picked.isEmpty()) {
            return;
        }
        if (!hand.isEmpty()) {
            ItemStack leftover = inventory.addStack(hand.copy());
            if (!leftover.isEmpty()) {
                net.minecraft.block.Block.dropStack(getWorld(), getBlockPos(), leftover);
            }
        }
        setStackInHand(getDominantHand(), picked);
        net.mca.MCA.LOGGER.info("[MCA/Gun] {} 看到怪物，立刻掏枪", getName().getString());
    }

    /** 手里是枪、且背包/副手有弹药 = 能远程打。战斗任务用它来关掉"贴脸肉搏"。 */
    public boolean isArmedWithGun() {
        // chs.81：战斗期 ConditionalTask 每 tick 都会问一次，而这里要遍历 27 格背包 + 反射适配层。
        // 同一 tick 内结果不会变，按 tick 缓一下。
        if (armedGunCacheTick == this.age) {
            return armedGunCache;
        }
        armedGunCacheTick = this.age;
        armedGunCache = net.mca.server.world.data.GunSupport.isGun(getStackInHand(getDominantHand()))
                && !findAmmo().isEmpty();
        return armedGunCache;
    }

    private int armedGunCacheTick = -1;
    private boolean armedGunCache;

    /** 背包（含副手）里第一份弹药。 */
    private ItemStack findAmmo() {        for (int i = 0; i < getInventory().size(); i++) {
            ItemStack stack = getInventory().getStack(i);
            if (!stack.isEmpty() && net.mca.server.world.data.GunSupport.isAmmo(stack)) {
                return stack;
            }
        }
        ItemStack offhand = getStackInHand(Hand.OFF_HAND);
        return !offhand.isEmpty() && net.mca.server.world.data.GunSupport.isAmmo(offhand) ? offhand : ItemStack.EMPTY;
    }

    @Override
    public boolean tryAttack(Entity target) {
        //村民不攻击本村村长（就算村长先动手，也只挨打不还手）
        if (target instanceof PlayerEntity player
                && getResidency().getHomeVillage().map(village -> village.isMayor(player)).orElse(false)) {
            return false;
        }

        //player just get a beating
        attackedEntity(target);

        // 战士持枪：走 TaCZ 反射开火（弹道/伤害/音效都是 TaCZ 自己的）；成功就不进近战
        if (tryGunAttack(target)) {
            return true;
        }

        //base damage
        double baseDamage = getAttributeValue(EntityAttributes.GENERIC_ATTACK_DAMAGE);
        float damage = (float) (baseDamage * (getProfession() == ProfessionsMCA.WARRIOR.get() ? 3.0f : 1.0f));
        float knockback = (float) getAttributeValue(EntityAttributes.GENERIC_ATTACK_KNOCKBACK);

        //traits
        if (getTraits().hasTrait(Traits.WEAK)) {
            damage *= 0.75f;
        }
        if (getTraits().hasTrait(Traits.TOUGH)) {
            damage *= 1.25f;
        }

        //enchantment
        if (target instanceof LivingEntity livingEntity) {
            damage += EnchantmentHelper.getAttackDamage(getMainHandStack(), livingEntity.getGroup());
            knockback += EnchantmentHelper.getKnockback(this);
        }

        //fire aspect
        int i = EnchantmentHelper.getFireAspect(this);
        if (i > 0) {
            target.setOnFireFor(i * 4);
        }

        boolean damageDealt = target.damage(getWorld().getDamageSources().mobAttack(this), damage);

        //knockback and post damage stuff
        if (damageDealt) {
            if (knockback > 0 && target instanceof LivingEntity livingEntity) {
                livingEntity.takeKnockback(
                        knockback / 2, MathHelper.sin(getYaw() * ((float) Math.PI / 180F)),
                        -MathHelper.cos(getYaw() * ((float) Math.PI / 180F))
                );

                setVelocity(getVelocity().multiply(0.6D, 1, 0.6));
            }

            applyDamageEffects(this, target);
            onAttacking(target);
        }

        return damageDealt;
    }

    private void attackedEntity(Entity target) {
        if (target instanceof PlayerEntity player) {
            pardonPlayers(player);
        }
    }

    /**
     * decrease the personal bounty counter by one
     */
    private void pardonPlayers() {
        pardonPlayers(1);
    }

    public void pardonPlayers(int amount) {
        int bounty = getSmallBounty();
        if (bounty <= amount) {
            getBrain().forget(MemoryModuleTypeMCA.SMALL_BOUNTY.get());
            getBrain().forget(MemoryModuleType.ATTACK_TARGET);
            getBrain().forget(MemoryModuleTypeMCA.HIT_BY_PLAYER.get());
        } else {
            getBrain().remember(MemoryModuleTypeMCA.SMALL_BOUNTY.get(), bounty - amount);
        }
    }

    private void pardonPlayers(PlayerEntity attacker) {
        pardonPlayers();
        int bounty = getSmallBounty();
        if (bounty <= getMaxWarnings(attacker)) {
            getBrain().forget(MemoryModuleType.ATTACK_TARGET);
        }
    }

    public boolean canInteractWithItemStackInHand(ItemStack stack) {
        return stack.getItem() != ItemsMCA.VILLAGER_EDITOR.get()
               && stack.getItem() != ItemsMCA.NEEDLE_AND_THREAD.get()
               && stack.getItem() != ItemsMCA.COMB.get()
               && stack.getItem() != ItemsMCA.POTION_OF_FEMINITY.get()
               && stack.getItem() != ItemsMCA.POTION_OF_MASCULINITY.get();
    }

    @Override
    public final ActionResult interactAt(PlayerEntity player, Vec3d pos, @NotNull Hand hand) {
        // This allows hitbox interactions to be ignored if the player is carrying a child villager.
        if (getVehicle() != null && getVehicle().equals(player)) return ActionResult.PASS;

        ItemStack stack = player.getStackInHand(hand);
        boolean isOnBlacklist = Config.getInstance().villagerInteractionItemBlacklist.contains(Registries.ITEM.getId(stack.getItem()).toString());
        if (hand.equals(Hand.MAIN_HAND) && !isOnBlacklist && !stack.isIn(TagsMCA.Items.VILLAGER_EGGS) && canInteractWithItemStackInHand(stack) && !getVillagerBrain().isPanicking()) {
            //make sure dialogueType is synced in case the client needs it
            getDialogueType(player);

            if (player.isSneaking()) {
                if (player instanceof ServerPlayerEntity e) {
                    NetworkHandler.sendToPlayer(new InteractionVillagerMessage("trade", uuid), e);
                }
            } else {
                playWelcomeSound();
                interactedWith = true;
                return interactions.interactAt(player, pos, hand);
            }
        }
        return super.interactAt(player, pos, hand);
    }

    @Override
    public ActionResult interactMob(PlayerEntity player, Hand hand) {
        // This allows hitbox interactions to be ignored if the player is carrying a child villager.
        if (getVehicle() != null && getVehicle().equals(player)) return ActionResult.PASS;

        ItemStack stack = player.getStackInHand(hand);
        if (!stack.isIn(TagsMCA.Items.VILLAGER_EGGS) && isAlive() && !hasCustomer() && !isSleeping() && canInteractWithItemStackInHand(stack) && !getVillagerBrain().isPanicking()) {
            if (isBaby()) {
                copiedSayNo();
            } else {
                boolean hasOffers = hasTradeOffers();
                if (hand == Hand.MAIN_HAND) {
                    if (!hasOffers && !getWorld().isClient) {
                        copiedSayNo();
                    }

                    player.incrementStat(Stats.TALKED_TO_VILLAGER);
                }

                if (hasOffers && !getWorld().isClient) {
                    copiedBeginTradeWith(player);
                }
            }
            return ActionResult.success(getWorld().isClient);
        }
        return ActionResult.PASS;
    }

    private void copiedSayNo() {
        this.setHeadRollingTimeLeft(40);
        if (!this.getWorld().isClient()) {
            this.playSound(this.getNoSound(), this.getSoundVolume(), this.getSoundPitch());
        }
    }

    public boolean hasTradeOffers() {
        return !getOffers().isEmpty();
    }

    public void beginTradeWith(PlayerEntity customer) {
        copiedBeginTradeWith(customer);
    }

    private void copiedBeginTradeWith(PlayerEntity customer) {
        this.copiedPrepareOffersFor(customer);
        this.setCustomer(customer);
        this.sendOffers(customer, this.getDisplayName(), this.getVillagerData().getLevel());
    }

    private void copiedPrepareOffersFor(PlayerEntity player) {
        int reputation = this.getReputation(player);
        if (reputation != 0) {
            for (TradeOffer tradeOffer : this.getOffers()) {
                tradeOffer.increaseSpecialPrice(-MathHelper.floor((float) reputation * tradeOffer.getPriceMultiplier()));
            }
        }

        if (player.hasStatusEffect(StatusEffects.HERO_OF_THE_VILLAGE)) {
            StatusEffectInstance statusEffect = player.getStatusEffect(StatusEffects.HERO_OF_THE_VILLAGE);
            //noinspection ConstantConditions
            int amplifier = statusEffect.getAmplifier();

            for (TradeOffer tradeOffer2 : this.getOffers()) {
                double d = 0.3 + 0.0625 * (double) amplifier;
                int k = (int) Math.floor(d * (double) tradeOffer2.getOriginalFirstBuyItem().getCount());
                tradeOffer2.increaseSpecialPrice(-Math.max(k, 1));
            }
        }
    }

    @Override
    public VillagerEntityMCA createChild(ServerWorld world, PassiveEntity partner) {
        VillagerEntityMCA child = partner instanceof VillagerEntityMCA partnerVillager
                ? relations.getPregnancy().createChild(Gender.getRandom(), partnerVillager)
                : relations.getPregnancy().createChild(Gender.getRandom());

        child.setVillagerData(child.getVillagerData().withType(getRandomType(partner)));

        child.initialize(world, world.getLocalDifficulty(child.getBlockPos()), SpawnReason.BREEDING, null, null);
        return child;
    }

    private VillagerType getRandomType(PassiveEntity partner) {
        double d = random.nextDouble();

        if (d < 0.5D) {
            return VillagerType.forBiome(getWorld().getBiome(getBlockPos()));
        }

        if (d < 0.75D) {
            return getVillagerData().getType();
        }

        return ((VillagerEntity) partner).getVillagerData().getType();
    }

    @Override
    public final boolean damage(DamageSource source, float damageAmount) {
        // no baby squishes
        if (getVehicle() instanceof PlayerEntity) {
            return super.damage(source, 0.0f);
        }

        // you can't hit babies!
        // TODO: Verify the `isUnblockable` replacement for 1.19.4, ensure same behavior
        if (!Config.getInstance().canHurtBabies && !source.isIn(DamageTypeTags.BYPASSES_SHIELD) && getAgeState() == AgeState.BABY) {
            if (source.getAttacker() instanceof PlayerEntity && requestCooldown()) {
                sendEventMessage(Text.translatable("villager.baby_hit"));
            }
            return super.damage(source, 0.0f);
        }

        // Guards take 50% less damage
        if (getProfession() == ProfessionsMCA.WARRIOR.get()) {
            damageAmount *= 0.5f;
        }

        if (getTraits().hasTrait(Traits.TOUGH)) {
            damageAmount *= 0.75f;
        }

        if (!getWorld().isClient) {
            //scream and loose hearts
            if (source.getAttacker() instanceof PlayerEntity player) {
                if (getWorld().getTime() - lastHit > 40) {
                    lastHit = getWorld().getTime();
                    if ((!isWarrior() || getSmallBounty() == 0) && requestCooldown()) {
                        if (getHealth() < getMaxHealth() / 2) {
                            sendChatMessage(player, "villager.badly_hurt");
                        } else {
                            sendChatMessage(player, "villager.hurt");
                        }
                    }
                }

                //loose hearts, the weaker the villager, the more it is scared. The first hit might be an accident.
                int trustIssues = (int) ((1.0 - getHealth() / getMaxHealth() * 0.75) * (3.0 + 2.0 * damageAmount));
                getVillagerBrain().getMemoriesForPlayer(player).modHearts(-trustIssues);
            }

            //infect the villager
            if (source.getSource() instanceof ZombieEntity
                && getProfession() != ProfessionsMCA.WARRIOR.get()
                && Config.getInstance().enableInfection
                && random.nextFloat() < Config.getInstance().zombieBiteInfectionChance
                && random.nextFloat() > (getVillagerData().getLevel() - 1) * Config.getInstance().infectionChanceDecreasePerLevel
                && (getResidency().getHomeVillage().filter(v -> v.hasBuilding("infirmary")).isEmpty() || random.nextBoolean())) {
                setInfected(true);
                sendChatToAllAround("villager.bitten");
                MCA.LOGGER.info("{} has been infected", getName());
            }
        }

        @Nullable
        Entity attacker = source != null ? source.getAttacker() : null;

        // Notify the surrounding guards when a villager is attacked. Yoinks!
        if (attacker instanceof LivingEntity livingEntity && !isHostile() && !isFriend(attacker.getType())) {
            // remember the specific attacker
            getBrain().remember(MemoryModuleTypeMCA.HIT_BY_PLAYER.get(), Optional.of(livingEntity));
            getBrain().remember(MemoryModuleTypeMCA.SMALL_BOUNTY.get(), getSmallBounty() + 1);

            Vec3d pos = getPos();
            getWorld().getNonSpectatingEntities(VillagerEntityMCA.class, new Box(pos, pos).expand(32)).forEach(v -> {
                if (this.squaredDistanceTo(v) <= (v.getTarget() == null ? 1024 : 64)) {
                    if (attacker instanceof PlayerEntity player) {
                        int bounty = v.getSmallBounty();
                        if (v.isWarrior()) {
                            int maxWarning = v.getMaxWarnings(player);
                            if (bounty > maxWarning) {
                                // ok, that was enough
                                v.getBrain().remember(MemoryModuleType.ATTACK_TARGET, livingEntity);
                            } else if (bounty == 0 || bounty == maxWarning) {
                                // just a warning
                                v.sendChatMessage(player, "villager.warning");
                            }
                            v.getBrain().remember(MemoryModuleTypeMCA.SMALL_BOUNTY.get(), bounty + 1);
                        }
                    } else if (v.isWarrior()) {
                        // non players get attacked straight away
                        v.getBrain().remember(MemoryModuleType.ATTACK_TARGET, livingEntity);
                    }
                }
            });
        }

        // Iron Golem got his revenge, now chill
        if (attacker instanceof IronGolemEntity golem) {
            golem.stopAnger();

            //kill the damn tracker goals
            try {
                Field targetSelector = MobEntity.class.getDeclaredField("targetSelector");
                // chs.81：这个字段是 private，不设 setAccessible(true) 时 get() 必抛
                // IllegalAccessException 并被下面的 catch 静默吞掉 —— 这段逻辑其实从未生效过。
                targetSelector.setAccessible(true);
                ((GoalSelector) targetSelector.get(attacker)).getRunningGoals().forEach(g -> {
                    if (g.getGoal() instanceof TrackTargetGoal) {
                        g.getGoal().stop();
                    }
                });
            } catch (NoSuchFieldException | IllegalAccessException | RuntimeException e) {
                //nop
            }

            damageAmount *= 0.0f;
        }

        return super.damage(source, damageAmount);
    }

    long lastCooldown = 0L;

    private boolean requestCooldown() {
        if (getWorld().getTime() - lastCooldown > 100) {
            lastCooldown = getWorld().getTime();
            return true;
        } else {
            return false;
        }
    }

    /** 战斗职业：战士（原警卫与弓箭手已合并）。 */
    public boolean isWarrior() {
        return getProfession() == ProfessionsMCA.WARRIOR.get();
    }

    public int getSmallBounty() {
        return Objects.requireNonNull(getBrain().getOptionalMemory(MemoryModuleTypeMCA.SMALL_BOUNTY.get())).orElse(0);
    }

    public boolean isHitBy(ServerPlayerEntity player) {
        return Objects.requireNonNull(getBrain().getOptionalMemory(MemoryModuleTypeMCA.HIT_BY_PLAYER.get())).filter(v -> v == player).isPresent();
    }

    private int getMaxWarnings(PlayerEntity attacker) {
        return getVillagerBrain().getMemoriesForPlayer(attacker).getHearts() / Math.max(1, Config.getInstance().heartsForPardonHit);
    }

    @Override
    public void tickMovement() {
        if (constructionSite != null && !isConstructionControlled()) releaseConstructionControl(constructionSite);
        if (!getWorld().isClient && isConstructionControlled()) refreshConstructionHand();
        tickHandSwing();

        super.tickMovement();

        burned--;
        if (isOnFire()) {
            burned = Config.getInstance().burnedClothingTickLength;
        }
        if (burned > 0) {
            spawnBurntParticles();
        }

        if (!getWorld().isClient) {
            if (age % 200 == 0
                    && getHealth() < getMaxHealth()
                    && !getBrain().getOptionalMemory(MemoryModuleType.ATTACK_TARGET).isPresent()) {
                // if the villager has food they should try to eat.
                ItemStack food = getMainHandStack();

                if (food.isFood()) {
                    eatFood(getWorld(), food);
                } else {
                    // chs.80：**不再把食物塞到手上**。原来的 findAndEquipToMain() 会 setStackInHand()
                    // 把手里的枪直接顶掉（还不还背包），而且每 10 秒和"把武器拿到手上"来回抢一次，
                    // 表现就是「枪一会儿有一会儿没有、打怪时是徒手」。现在直接从背包里吃掉一份。
                    ItemStack bitten = eatOneFoodFromInventory();
                    if (bitten.isEmpty()) {
                        heal(1); // natural regeneration
                    }
                }
            }

            tickDespawnDelay();

            residency.tick();

            relations.tick(age);

            inventory.update(this);

            if (age % Math.max(1, Config.getInstance().pardonPlayerTicks) == 0) {
                pardonPlayers();
            }

            // Brain and pregnancy depend on the above states, so we tick them last
            // Every 1 second
            mcaBrain.think();

            // pop a item from the desaturation queue
            if (age % Math.max(1, Config.getInstance().giftDesaturationReset) == 0) {
                getRelationships().getGiftSaturation().pop();
            }

            // track the position from time to time
            if (interactedWith && age % Math.max(1, Config.getInstance().trackVillagerPositionEveryNTicks) == 0) {
                VillagerTrackerManager.update(this);
            }
        }
    }

    /**
     * 从背包里直接吃掉一份食物（不碰主手，避免和"拿武器"互相抢）。
     * 吃掉返回那一份（空 = 背包里没有安全可吃的）。
     */
    private ItemStack eatOneFoodFromInventory() {
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.isEmpty() || !stack.isFood()) {
                continue;
            }
            var component = stack.getItem().getFoodComponent();
            if (component == null || component.getHunger() <= 0) {
                continue;
            }
            if (component.getStatusEffects().stream()
                    .anyMatch(e -> StatusEffectDangerSet.isDanger.contains(e.getFirst().getEffectType()))) {
                continue;
            }
            ItemStack one = stack.split(1);
            inventory.markDirty();
            heal(component.getHunger());
            return one;
        }
        return ItemStack.EMPTY;
    }

    protected boolean findAndEquipToMain(Predicate<ItemStack> predicate) {
        int slot = InventoryUtils.getFirstSlotContainingItem(getInventory(), predicate);

        if (slot > -1) {
            ItemStack replacement = getInventory().getStack(slot).split(1);

            if (!replacement.isEmpty()) {
                // chs.81：setStackInHand 会直接顶掉手上的东西，旧物必须回收，
                // 否则每次"拿东西"都凭空销毁一件物品（原来这里是裸覆盖）。
                ItemStack replaced = getStackInHand(getDominantHand());
                setStackInHand(getDominantHand(), replacement);
                if (!replaced.isEmpty()) {
                    ItemStack leftover = inventory.addStack(replaced.copy());
                    if (!leftover.isEmpty()) {
                        net.minecraft.block.Block.dropStack(getWorld(), getBlockPos(), leftover);
                    }
                }
                return true;
            }
        }

        return false;
    }

    @Override
    public void tick() {
        super.tick();

        // update visual age
        int age = getTrackedValue(GROWTH_AMOUNT);
        if (age / RECALCULATE_DIMENSIONS_EVERY_N_TICKS != prevGrowthAmount / RECALCULATE_DIMENSIONS_EVERY_N_TICKS) {
            prevGrowthAmount = age;
            calculateDimensions();
        }

        if (getWorld().isClient) {
            // procreate anim
            if (relations.isProcreating()) {
                headYaw += 50;
            }

            // mood particles
            Mood mood = mcaBrain.getMood();
            if (mood.getParticle() != null && this.age % mood.getParticleInterval() == 0 && getWorld().random.nextBoolean()) {
                produceParticles(mood.getParticle());
            }
            // 老存档或其他模组生成的村民可能没有性别/外观：补一次，避免“没性别、没皮肤”
            if (this.age % 100 == 0) {
                // chs.103：阵营名与村长标记**不能**在客户端算 —— 客户端的世界是 ClientLevel，
                // 任何 getHomeVillage() 都会 ClassCastException（chs.79/98/102 三次崩溃）。
                // 阵营名由服务端 Residency.joinVillage/seekHome 同步；村长标记由 VillageUpkeep.updateVillageHeads 同步。
                if (getGenetics().getGender() == net.mca.entity.ai.relationship.Gender.UNASSIGNED) {
                    getGenetics().setGender(net.mca.entity.ai.relationship.Gender.getRandom());
                    initializeSkin(false);
                }
                if (net.mca.MCA.isBlankString(getTrackedValue(VILLAGER_NAME))) {
                    setName(net.mca.resources.Names.pickCitizenName(getGenetics().getGender(), this));
                }
                validateClothes();
            }
        } else {
            // ———————— chs.113 修复：以下全部是**服务端**玩法状态 ————————
            // 原来整段（成长加速 / 战士开枪 / 感染 / 喊话 / 等级血量 / 心情）都被包在
            // `if (getWorld().isClient)` 里且没有 else：
            //   · 服务端感染值永远不增长 → 村民永远不会变僵尸；
            //   · 客户端感染攒满会自己 convertTo + discard → 客户端出现"幽灵村民"；
            //   · 等级加血、成长加速、战士开枪只在客户端算，服务端与显示不一致。
            // 现在统一放到服务端分支，客户端只保留上面的动画/粒子/外观修补。

            // 村庄发展速度：每 20 tick 额外推进 (倍率-1) 点成长值（setBreedingAge 会顺带重算体型/年龄段）
            if (this.age % 20 == 0) {
                int growthSpeed = net.mca.server.world.data.VillageGrowth.rounded(this);
                int growth = getTrackedValue(GROWTH_AMOUNT);
                if (growthSpeed > 1 && growth < 0) {
                    setBreedingAge(Math.min(0, growth + 20 * (growthSpeed - 1)));
                }
            }

            // 战士持枪：近战 AI 只在 3 格内触发，够不到枪的射程，这里自己补一轮远程开火
            if (this.age % 10 == 0 && isWarrior()) {
                // MCA 的敌人是记在脑记忆 ATTACK_TARGET 里的（MobEntity.getTarget() 常常是 null），
                // 只查 getTarget() 会导致「战士明明在打，却从来不开枪」。
                LivingEntity gunTarget = getBrain().getOptionalMemory(MemoryModuleType.ATTACK_TARGET)
                        .filter(LivingEntity::isAlive)
                        .orElseGet(this::getTarget);
                if (gunTarget != null && gunTarget.isAlive()) {
                    // chs.80：看到怪就立刻掏枪——不等 10 秒一次的村庄维护，也避免被"展示交易物品"清空后徒手。
                    ensureGunInHand();
                    tryGunAttack(gunTarget);
                    // 每 60 秒最多打一条"为什么没开枪"，方便排查（成功时 gunBlockReason 为 null）
                    if (gunBlockReason != null && this.age - lastGunDebug >= 1200) {
                        lastGunDebug = this.age;
                        net.mca.MCA.LOGGER.info("[MCA/Gun] {} 没开枪：{}", getName().getString(), gunBlockReason);
                    }
                }
            }

            // infection
            float infection = getInfectionProgress();
            if (infection > 0 && this.age % 20 == 0) {
                if (infection > FEVER_THRESHOLD && getWorld().random.nextInt(25) == 0) {
                    sendChatToAllAround("villager.sickness");
                }

                infection += 1.0f / Config.getInstance().infectionTime;
                setInfectionProgress(infection);

                if (infection > 1.0f) {
                    convertTo(EntityType.ZOMBIE_VILLAGER, false);
                    discard();
                }
            }

            // panic screams
            if (this.age % 90 == 0 && mcaBrain.isPanicking()) {
                sendChatToAllAround("villager.scream");
            }

            // sirben noises
            if (this.age % 60 == 0 && random.nextInt(50) == 0 && traits.hasTrait(Traits.SIRBEN)) {
                sendChatToAllAround("sirben");
            }

            //strengthen experienced villagers
            EntityAttributeInstance instance = this.getAttributes().getCustomInstance(EntityAttributes.GENERIC_MAX_HEALTH);
            if (instance != null) {
                int level = this.getVillagerData().getLevel() - 1;
                // chs.81：原来每 tick 都 remove+add 一次（新对象 + 属性脏标记 + 客户端同步）。
                // 等级没变就不必重算，只在第一次或等级变化时更新。
                if (level != lastHealthLevel) {
                    lastHealthLevel = level;
                    instance.removeModifier(EXTRA_HEALTH_EFFECT_ID);
                    instance.addTemporaryModifier(new EntityAttributeModifier(EXTRA_HEALTH_EFFECT_ID, "level health boost", Config.getInstance().villagerHealthBonusPerLevel * level, EntityAttributeModifier.Operation.ADDITION));
                }
            }

            //twice a day, randomize the mood a bit
            if (this.age % 12000 == 0) {
                int base = Math.round(mcaBrain.getMoodValue() / 12.0f);
                int value = random.nextInt(7) - 3;
                mcaBrain.modifyMoodValue(value - base);
            }
        }
    }

    @Override
    public void calculateDimensions() {
        AgeState current = getAgeState();
        AgeState next = current.getNext();

        // either interpolate or set if final age is reached
        if (next != current) {
            dimensions.interpolate(current, next, AgeState.getDelta(getTrackedValue(GROWTH_AMOUNT)));
        } else {
            dimensions.set(current);
        }

        // todo calculateDimensions call move, move sets some flags, but since it's a "fake" move no collision happen
        // without collision the pathfinder skips the frame, causing children to not move
        // there are more flags affected, none of them seem to affect the game tho
        boolean oldOnGround = this.isOnGround();
        super.calculateDimensions();
        this.setOnGround(oldOnGround);
    }

    @Override
    public ItemStack eatFood(World world, ItemStack stack) {
        if (stack.isFood()) {
            //noinspection ConstantConditions
            heal(stack.getItem().getFoodComponent().getHunger());
        }
        return super.eatFood(world, stack);
    }

    @Override
    public void tickRiding() {
        super.tickRiding();

        Entity vehicle = getVehicle();

        if (vehicle instanceof PathAwareEntity pathAwareEntity) {
            bodyYaw = pathAwareEntity.bodyYaw;
        }

        if (vehicle instanceof PlayerEntity player) {
            List<Entity> passengers = vehicle.getPassengerList();

            float yaw = -player.bodyYaw * 0.017453292F;

            boolean left = passengers.get(0) == this;
            boolean head = passengers.size() > 2 && passengers.get(2) == this;

            Vec3d offset = head ? new Vec3d(0, 0.35f, 0) : new Vec3d(left ? 0.4F : -0.4F, 0.05f, 0).rotateY(yaw);

            // todo currently only client side
            if (isClient() && MCAClient.useGeneticsRenderer(vehicle.getUuid())) {
                float height = getVillager(vehicle).getRawScaleFactor();
                offset = offset.multiply(1.0f, height, 1.0f);
                offset = offset.add(0.0f, vehicle.getMountedHeightOffset() * height - vehicle.getMountedHeightOffset(), 0.0f);
            }

            Vec3d pos = this.getPos();
            this.setPos(pos.getX() + offset.getX(), pos.getY() + offset.getY(), pos.getZ() + offset.getZ());

            if (vehicle.isSneaking()) {
                stopRiding();
            }
        }
    }

    @Override
    public double getHeightOffset() {
        Entity vehicle = getVehicle();
        if (vehicle instanceof PlayerEntity) {
            return -0.2;
        }
        return -0.35;
    }

    @Override
    public EntityDimensions getDimensions(EntityPose pose) {

        Entity vehicle = getVehicle();
        if (vehicle instanceof PlayerEntity) {
            return SLEEPING_DIMENSIONS;
        }

        if (pose == EntityPose.SLEEPING) {
            return SLEEPING_DIMENSIONS;
        }

        float height = getScaleFactor() * 2.0F;
        float width = getHorizontalScaleFactor() * 0.6F;

        return EntityDimensions.changing(width, height);
    }

    @Override
    public void onDeath(DamageSource cause) {
        restoreConstructionHand();
        // chs.81：原来这里直接把装备抹成 EMPTY，随后 dropEquipment 无物可掉 = 甲/武器凭空消失。
        // 现在清装备的同时把它们真的丢出来：物品不消失，也不会被 dropEquipment 再掉一次。
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            ItemStack equipped = this.getEquippedStack(slot);
            if (!equipped.isEmpty()) {
                this.equipStack(slot, ItemStack.EMPTY);
                net.minecraft.block.Block.dropStack(getWorld(), getBlockPos(), equipped);
            }
        }

        //death message
        if (!getWorld().isClient) {
            // chs.82：战时阵亡计入本村战损（用于"伤亡 60% = 战败并国"）
            residency.getHomeVillage().ifPresent(net.mca.server.world.data.Village::addWarCasualty);
            getResidency().getHomeVillage().flatMap(Village::getCivilRegistry).ifPresent(r -> r.addText(getDamageTracker().getDeathMessage()));
        }

        super.onDeath(cause);

        if (getWorld().isClient) {
            return;
        }

        //drop stuff
        InventoryUtils.dropAllItems(this, inventory);

        //alert family and nearby villagers
        relations.onDeath(cause);
        // 配偶死亡后，存活一方必须解除婚姻、变成可再婚（族谱里保留已故节点）
        if (relations.isMarried() || relations.isEngaged() || relations.isPromised()) {
            relations.endRelationShip(net.mca.entity.ai.relationship.RelationshipState.WIDOW);
        }

        //distribute the hearts across the other villagers
        //this prevents rapid drops in village reputation as well as bounty hunters to know what you did
        Optional<Village> village = residency.getHomeVillage();
        village.ifPresent(v -> {
            v.removeMayoralCandidate(getUuid());
            net.mca.server.world.data.HouseRegions.get((ServerWorld) getWorld()).purgeMember(getUuid());
        });
        village.filter(v -> v.getMayor().map(id -> id.equals(getUuid())).orElse(false))
                .ifPresent(Village::declareMayorDead);
        if (village.isPresent()) {
            ServerWorld servRef = (ServerWorld) getWorld();
            Map<UUID, Memories> memories = mcaBrain.getMemories();

            //iterate through all players for fate system
            if (cause.getAttacker() != null) {
                servRef.getPlayers().forEach(player -> {
                    Rank relationToVillage = Tasks.getRank(village.get(), player);
                    Identifier causeId = EntityType.getId(cause.getAttacker().getType());
                    CriterionMCA.FATE.trigger(player, causeId, relationToVillage);
                });
            }

            for (Map.Entry<UUID, Memories> entry : memories.entrySet()) {
                village.get().pushHearts(entry.getKey(), entry.getValue().getHearts());
            }
        }

        //move out
        residency.leaveHome();

        if (interactedWith) {
            VillagerTrackerManager.update(this);
        }
    }

    @Override
    public MoveControl getMoveControl() {
        return isRidingHorse() ? moveControl : super.getMoveControl();
    }

    @Override
    public EntityNavigation getNavigation() {
        return isRidingHorse() ? navigation : super.getNavigation();
    }

    protected boolean isRidingHorse() {
        return hasVehicle() && getVehicle() instanceof AbstractHorseEntity;
    }

    @Override
    public void requestTeleport(double destX, double destY, double destZ) {
        if (hasVehicle()) {
            Entity rootVehicle = getRootVehicle();
            if (rootVehicle instanceof MobEntity) {
                rootVehicle.requestTeleport(destX, destY, destZ);
                return; // villagers can travel by teleporting, so make sure they take their mount with
            }
        }

        super.requestTeleport(destX, destY, destZ);
    }

    @Override
    public SoundEvent getDeathSound() {
        if (Config.getInstance().useMCAVoices) {
            return getGenetics().getGender() == Gender.MALE ? SoundsMCA.VILLAGER_MALE_SCREAM.get() : SoundsMCA.VILLAGER_FEMALE_SCREAM.get();
        } else if (Config.getInstance().useVanillaVoices) {
            return super.getDeathSound();
        } else {
            return SoundsMCA.SILENT.get();
        }
    }

    public SoundEvent getSurprisedSound() {
        if (Config.getInstance().useMCAVoices) {
            return getGenetics().getGender() == Gender.MALE ? SoundsMCA.VILLAGER_MALE_SURPRISE.get() : SoundsMCA.VILLAGER_FEMALE_SURPRISE.get();
        } else {
            return SoundsMCA.SILENT.get();
        }
    }

    @Nullable
    @Override
    protected final SoundEvent getAmbientSound() {
        if (Config.getInstance().useMCAVoices) {
            //baby sounds
            if (getAgeState() == AgeState.BABY) {
                return SoundsMCA.VILLAGER_BABY_LAUGH.get();
            }

            //snoring
            if (isSleeping()) {
                return getGenetics().getGender() == Gender.MALE ? SoundsMCA.VILLAGER_MALE_SNORE.get() : SoundsMCA.VILLAGER_FEMALE_SNORE.get();
            }

            //scream in terror and pain
            if (getVillagerBrain().isPanicking()) {
                return getDeathSound();
            }

            //coughing
            if (isInfected() && random.nextBoolean()) {
                return getGenetics().getGender() == Gender.MALE ? SoundsMCA.VILLAGER_MALE_COUGH.get() : SoundsMCA.VILLAGER_FEMALE_COUGH.get();
            }

            //sirben
            if (random.nextBoolean() && getTraits().hasTrait(Traits.SIRBEN)) {
                return SoundsMCA.SIRBEN.get();
            }

            //generic mood sounds
            Mood mood = getVillagerBrain().getMood();
            if (mood.getSoundInterval() > 0 && age % mood.getSoundInterval() == 0) {
                return getGenetics().getGender() == Gender.MALE ? mood.getSoundMale() : mood.getSoundFemale();
            }

            return SoundsMCA.SILENT.get();
        } else if (Config.getInstance().useVanillaVoices) {
            return super.getAmbientSound();
        } else {
            return SoundsMCA.SILENT.get();
        }
    }

    @Override
    protected final SoundEvent getHurtSound(DamageSource cause) {
        if (Config.getInstance().useMCAVoices) {
            return getGenetics().getGender() == Gender.MALE ? SoundsMCA.VILLAGER_MALE_HURT.get() : SoundsMCA.VILLAGER_FEMALE_HURT.get();
        } else if (Config.getInstance().useVanillaVoices) {
            return super.getHurtSound(cause);
        } else {
            return SoundsMCA.SILENT.get();
        }
    }

    public final void playWelcomeSound() {
        if (Config.getInstance().useMCAVoices && !getVillagerBrain().isPanicking() && getAgeState() != AgeState.BABY) {
            playSound(getGenetics().getGender() == Gender.MALE ? SoundsMCA.VILLAGER_MALE_GREET.get() : SoundsMCA.VILLAGER_FEMALE_GREET.get(), getSoundVolume(), getSoundPitch());
        }
    }

    public final void playSurprisedSound() {
        if (Config.getInstance().useMCAVoices) {
            playSound(getSurprisedSound(), getSoundVolume(), getSoundPitch());
        }
    }

    @Override
    public SoundEvent getYesSound() {
        if (Config.getInstance().useMCAVoices) {
            return getGenetics().getGender() == Gender.MALE ? SoundsMCA.VILLAGER_MALE_YES.get() : SoundsMCA.VILLAGER_FEMALE_YES.get();
        } else if (Config.getInstance().useVanillaVoices) {
            return super.getYesSound();
        } else {
            return SoundsMCA.SILENT.get();
        }
    }

    public SoundEvent getNoSound() {
        if (Config.getInstance().useMCAVoices) {
            return getGenetics().getGender() == Gender.MALE ? SoundsMCA.VILLAGER_MALE_NO.get() : SoundsMCA.VILLAGER_FEMALE_NO.get();
        } else if (Config.getInstance().useVanillaVoices) {
            return SoundEvents.ENTITY_VILLAGER_NO;
        } else {
            return SoundsMCA.SILENT.get();
        }
    }

    @Override
    protected SoundEvent getTradingSound(boolean sold) {
        if (Config.getInstance().useMCAVoices) {
            return sold ? getYesSound() : getNoSound();
        } else if (Config.getInstance().useVanillaVoices) {
            return super.getTradingSound(sold);
        } else {
            return SoundsMCA.SILENT.get();
        }
    }

    @Override
    public void playCelebrateSound() {
        if (Config.getInstance().useMCAVoices) {
            playSound(getGenetics().getGender() == Gender.MALE ? SoundsMCA.VILLAGER_MALE_CELEBRATE.get() : SoundsMCA.VILLAGER_FEMALE_CELEBRATE.get(), getSoundVolume(), getSoundPitch());
        } else if (Config.getInstance().useVanillaVoices) {
            super.playCelebrateSound();
        } else {
            playSound(SoundsMCA.SILENT.get(), getSoundVolume(), getSoundPitch());
        }
    }

    @Override
    public float getSoundPitch() {
        float r = (random.nextFloat() - 0.5f) * 0.05f;
        float g = (genetics.getGene(Genetics.VOICE) - 0.5f) * 0.3f;
        float a = MathHelper.lerp(AgeState.getDelta(age), getAgeState().getPitch(), getAgeState().getNext().getPitch());
        return a + r + g;
    }

    @Override
    public final Text getDisplayName() {
        Text name = super.getDisplayName();

        if (getVillagerBrain() != null) {
            MoveState state = getVillagerBrain().getMoveState();
            if (state != MoveState.MOVE) {
                name = name.copyContentOnly().append(" (").append(state.getName()).append(")");
            }
            Chore chore = getVillagerBrain().getCurrentJob();
            if (chore != Chore.NONE) {
                name = name.copyContentOnly().append(" (").append(chore.getName()).append(")");
            }
        }

        if (isInfected()) {
            return name.copyContentOnly().formatted(Formatting.GREEN);
        } else if (getProfession() == ProfessionsMCA.OUTLAW.get()) {
            return name.copyContentOnly().formatted(Formatting.RED);
        }
        return name;
    }

    @Override
    @Nullable
    public final Text getCustomName() {
        String value = getTrackedValue(VILLAGER_NAME);
        return MCA.isBlankString(value) ? null : Text.literal(value);
    }

    @Override
    public float getInfectionProgress() {
        return getTrackedValue(INFECTION_PROGRESS);
    }

    @Override
    public void setInfectionProgress(float progress) {
        setTrackedValue(INFECTION_PROGRESS, progress);
    }

    @Override
    public void playSpeechEffect() {
        if (isSpeechImpaired()) {
            playSound(SoundEvents.ENTITY_ZOMBIE_AMBIENT, getSoundVolume(), getSoundPitch());
        }
    }

    // we make it public here
    @Override
    public void produceParticles(ParticleEffect parameters) {
        super.produceParticles(parameters);
    }

    @Nullable
    @Override
    public ScreenHandler createMenu(int i, PlayerInventory playerInventory, PlayerEntity playerEntity) {
        return GenericContainerScreenHandler.createGeneric9x3(i, playerInventory, inventory);
    }

    @Override
    public VillagerDimensions getVillagerDimensions() {
        return dimensions;
    }

    /** 给"年龄纠错"用的成长值（内部 tracked 参数 GROWTH_AMOUNT 的只读入口）。 */
    public int getGrowthAmountForRepair() {
        return getTrackedValue(GROWTH_AMOUNT);
    }

    /**
     * 让衣服匹配当前年龄段。
     *
     * <p>旧版把"成长换装"锁掉了（见 {@code setAgeState} 里的注释），结果就是
     * **成年人还穿着小孩时期的衣服**。这里只做"纠正"：身上这件如果不在当前年龄段的衣服池里
     * 才重新挑一件；已经合适的不动，所以不会每次读档都换装。
     */
    public void refreshClothesForAge() {
        if (getWorld().isClient) {
            return;
        }
        net.mca.resources.WeightedPool<String> pool = net.mca.resources.ClothingList.getInstance().getPool(this);
        if (pool.getEntries().isEmpty()) {
            return;
        }
        String current = getClothes();
        boolean valid = current != null
                && pool.getEntries().stream().anyMatch(entry -> current.equals(entry.getValue()));
        if (!valid) {
            String picked = pool.pickOne();
            setClothes(picked);
            net.mca.MCA.LOGGER.info("[MCA/Age] {} 是 {}，换上了对应年龄段的衣服：{}",
                    getName().getString(), getAgeState(), picked);
        }
    }

    @Override
    public boolean setAgeState(AgeState state) {
        if (VillagerLike.super.setAgeState(state)) {
            if (!getWorld().isClient) {
                // trigger grow up advancements
                relations.getParents()
                        .filter(ServerPlayerEntity.class::isInstance)
                        .map(ServerPlayerEntity.class::cast).forEach(
                                e -> CriterionMCA.CHILD_AGE_STATE_CHANGE.trigger(e, state.name())
                        );

                if (state == AgeState.ADULT) {
                    // Notify player parents of the age up and set correct dialogue type.
                    relations.getParents()
                            .filter(PlayerEntity.class::isInstance)
                            .map(PlayerEntity.class::cast).forEach(
                                    p -> sendEventMessage(Text.translatable("notify.child.grownup", getName()), p)
                            );
                }

                reinitializeBrain((ServerWorld) getWorld());

                // chs.80：成长换年龄段时要换衣服（旧版锁死了 → 成年人还穿小孩衣服）
                refreshClothesForAge();
            }
            return true;
        }

        return false;
    }

    @Override
    public float getScaleFactor() {
        return Math.min(0.999f, getRawScaleFactor());
    }

    @Override
    protected float getActiveEyeHeight(EntityPose pose, EntityDimensions size) {
        if (isInPose(EntityPose.SLEEPING)) {
            return super.getActiveEyeHeight(pose, size);
        }
        return getScaleFactor() * 1.75f;
    }

    @Override
    public void onTrackedDataSet(TrackedData<?> par) {
        if (getTypeDataManager().isParam(AGE_STATE, par) || getTypeDataManager().isParam(Genetics.SIZE.getParam(), par)) {
            calculateDimensions();
        }
        if (getTypeDataManager().isParam(CUSTOM_SKIN, par)) {
            updateCustomSkin();
        }

        super.onTrackedDataSet(par);
    }

    @Override
    public SimpleInventory getInventory() {
        return inventory;
    }

    private BlockPos constructionSite;
    /** chs.204：采集寻路的"原地抖"检测（不写 NBT）。 */
    private BlockPos approachLastPos;
    private long approachLastAt;
    private long constructionUntil;
    private Vec3d constructionDestination;
    private boolean constructionJump;
    private boolean constructionApproach;
    private boolean constructionHandSaved;
    private ItemStack constructionSavedHand = ItemStack.EMPTY;
    private Item constructionLastBlock = Items.AIR;

    /** chs.142：诊断用——当前施工目标点。 */
    public net.minecraft.util.math.Vec3d constructionDestinationForLog() {
        return constructionDestination;
    }

    /** chs.142：诊断用——是否处于"用寻路靠近"模式。 */
    public boolean constructionApproachForLog() {
        return constructionApproach;
    }

    public boolean isConstructionControlled() {
        return constructionSite != null && getWorld().getTime() <= constructionUntil
                && isAlive() && !isRemoved() && !isAiDisabled() && getAgeState() == AgeState.ADULT
                && !hasVehicle() && !isSleeping() && !hasCustomer();
    }

    /**
     * chs.159：给"非建造任务"（采集/砍树/入库）也用上"暂停大脑 + 寻路"这套机制。
     * 原来采集工只用 getBrain().stopAllTasks + startMovingTo，大脑下一 tick 就重新调度任务，
     * 把导航覆盖掉 → 采集工在目标和原地之间来回走，永远到不了（实测 target 一直变、pos 不变）。
     */
    public void beginWork(net.minecraft.server.world.ServerWorld world, BlockPos target, int ticks) {
        if (world != getWorld() || !isAlive() || isRemoved() || isAiDisabled() || isSleeping()) return;
        if (!isConstructionControlled()) {
            getBrain().stopAllTasks(world, this);
            getNavigation().stop();
            constructionSite = target;
        }
        constructionUntil = Math.max(constructionUntil, world.getTime() + Math.max(3, ticks));
        constructionApproach = true;
    }

    public boolean controlsConstructionAt(BlockPos site) {
        return site.equals(constructionSite);
    }

    public boolean takeConstructionControl(ServerWorld world, BlockPos site) {
        if (getWorld() != world || !isAlive() || isRemoved() || isAiDisabled() || hasVehicle()
                || isSleeping() || hasCustomer() || getAgeState() != AgeState.ADULT) {
            return false;
        }
        if (isConstructionControlled()) {
            if (!site.equals(constructionSite)) return false;
        } else {
            releaseConstructionControl(constructionSite);
            getBrain().stopAllTasks(world, this);
            getNavigation().stop();
            forgetConstructionMovement();
            setJumping(false);
            constructionSite = site;
        }
        constructionUntil = world.getTime() + 3;
        return true;
    }

    public void releaseConstructionControl(BlockPos site) {
        if (constructionSite == null || !constructionSite.equals(site)) return;
        constructionSite = null;
        constructionDestination = null;
        constructionJump = false;
        constructionApproach = false;
        getNavigation().stop();
        forgetConstructionMovement();
        restoreConstructionHand();
    }

    /**
     * chs.204：把当前这次「控制」无条件放掉，不管它指向哪个位置。
     *
     * <p>实测：村民正被采集系统派去砍树（constructionSite 指向树）时，建造工来接管，
     * {@link #takeConstructionControl} 会返回 false（已控制且不是本站），
     * 于是 advanceBuilds 直接 continue，工地永远轮不到 —— 表现为 builder 一直挂着、
     * placed 却十分钟不动。建造工接管前先调用本方法即可。
     */
    public void abandonConstructionWork() {
        if (constructionSite != null) {
            releaseConstructionControl(constructionSite);
        }
    }

    /**
     * 建造时把要放的方块真的拿到手上（chs.111）。
     *
     * <p>chs.109 用的是"客户端只显示"的 tracked data，实机看不到方块 —— 客户端渲染器并不都读它。
     * 现在直接改主手，原手物品先存起来，收工/放手时原样还回去；每 tick 检查一次，被别的逻辑顶掉就重新举。
     */
    public void showConstructionBlock(BlockState state) {
        if (getWorld().isClient) return;
        Item item = state.getBlock().asItem();
        if (item == Items.AIR) return;
        if (!constructionHandSaved) {
            constructionSavedHand = getMainHandStack().copy();
            constructionHandSaved = true;
        }
        if (getMainHandStack().isOf(item)) return;
        constructionLastBlock = item;
        setStackInHand(Hand.MAIN_HAND, new ItemStack(item));
    }

    /** 施工期间每 tick 重新举好，避免被背包/装备同步覆盖。 */
    public void refreshConstructionHand() {
        if (getWorld().isClient || !constructionHandSaved) return;
        ItemStack hand = getMainHandStack();
        if (hand.isEmpty() || !(hand.getItem() instanceof net.minecraft.item.BlockItem)) {
            setStackInHand(Hand.MAIN_HAND, new ItemStack(constructionLastBlock));
        }
    }

    private void restoreConstructionHand() {
        if (!constructionHandSaved) return;
        constructionHandSaved = false;
        ItemStack hand = getMainHandStack();
        if (hand.isEmpty() || hand.getItem() instanceof net.minecraft.item.BlockItem) {
            setStackInHand(Hand.MAIN_HAND, constructionSavedHand);
        } else {
            ItemStack rest = inventory.addStack(constructionSavedHand);
            if (!rest.isEmpty()) net.minecraft.block.Block.dropStack(getWorld(), getBlockPos(), rest);
        }
        constructionSavedHand = ItemStack.EMPTY;
        constructionLastBlock = Items.AIR;
    }

    private void forgetConstructionMovement() {
        this.brain.forget(MemoryModuleType.WALK_TARGET);
        this.brain.forget(MemoryModuleType.PATH);
        this.brain.forget(MemoryModuleType.LOOK_TARGET);
        this.brain.forget(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE);
    }

    public boolean isApproachingConstructionSite() {
        return constructionApproach;
    }

    public void approachConstructionSite(BlockPos site) {
        // chs.204：只在**没有路径**时才重发导航。原来每 20 tick 重发一次，
        // 村民会在一个格子里来回抖（速度 0.11 却 10 秒不换格子）。
        if (!constructionApproach || getNavigation().isIdle()) {
            getNavigation().startMovingTo(site.getX() + 0.5, site.getY(), site.getZ() + 0.5, 0.65);
        }
        constructionApproach = true;
    }

    /**
     * chs.204：按**水平位置**走过去，Y 用自己脚下的高度。
     *
     * <p>采集目标（树干上的原木）常在头顶 4~5 格，用方块自身的 Y 去寻路会指向一个站不住的格子，
     * 导航直接失败 —— 村民原地不动却每 20 tick 重试一次。实测某个采集工在 (-10,68,-417)
     * 站了整整 12 小时（786k 行日志里位置只有一个取值），而目标在 (34,72,-441)。
     */
    public void approachGroundLevel(BlockPos site) {
        BlockPos stand = findStandNear(site);
        // chs.204：只在没有路径时重发，避免每 20 tick 重建路径导致原地抖。
        if (!constructionApproach || getNavigation().isIdle()) {
            getNavigation().startMovingTo(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 0.65);
            if (getNavigation().isIdle()) {
                getMoveControl().moveTo(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5, 0.65);
            }
        }
        // chs.204：兜底 —— 5 秒没换格子就直接送到站位。
        // 实测采集工速度 0.12 却在同一格抖 10 秒以上，导航有路径但推不动。
        // chs.204：兜底传送只在"还没到站位"时生效。
        // 否则村民挖矿时本来就站着不动，5 秒后被传走 → 掉落物留在原地，
        // 实测挖 20 块只有 6 次入库。
        if (approachLastPos != null && approachLastPos.equals(getBlockPos())
                && getBlockPos().getSquaredDistance(stand) > 9) {
            if (getWorld().getTime() - approachLastAt > 100) {
                requestTeleport(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5);
                approachLastAt = getWorld().getTime();
            }
        } else {
            approachLastPos = getBlockPos();
            approachLastAt = getWorld().getTime();
        }
        constructionApproach = true;
    }

    /** 在目标附近找一个"脚下实心、头脚两格空气"的落脚点（由近到远）。 */
    private BlockPos findStandNear(BlockPos site) {
        net.minecraft.world.World world = getWorld();
        // 目标常在树冠层（y=72），同层的邻居都是空气，站不住。
        // 所以按**每一列的地表高度**找落脚点：站到树干旁边那格地面上。
        for (int r = 0; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.abs(dx) != r && Math.abs(dz) != r) continue;
                    int x = site.getX() + dx;
                    int z = site.getZ() + dz;
                    int top = world.getTopY(net.minecraft.world.Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z);
                    BlockPos p = new BlockPos(x, top, z);
                    if (world.getBlockState(p).isAir()
                            && world.getBlockState(p.up()).isAir()
                            && world.getBlockState(p.down()).isSolidBlock(world, p.down())) {
                        return p;
                    }
                }
            }
        }
        return new BlockPos(site.getX(), getBlockY(), site.getZ());
    }

    public void prepareConstructionSupplies() {
        restoreConstructionHand();
    }

    public boolean followConstructionSupplyPath(net.minecraft.entity.ai.pathing.Path path) {
        constructionDestination = null;
        constructionJump = false;
        constructionApproach = getNavigation().startMovingAlong(path, 0.65);
        return constructionApproach;
    }

    public void constructionMoveTo(Vec3d destination, boolean jump) {
        if (constructionApproach) {
            getNavigation().stop();
            constructionApproach = false;
        }
        constructionDestination = destination;
        constructionJump = jump;
        if (destination != null) getLookControl().lookAt(destination.x, getEyeY(), destination.z, 35, 35);
    }

    @Override
    public void travel(Vec3d input) {
        // chs.204：移动探针（每 10 秒、抽 1/10 的受控村民）——定位"有路径但速度为 0"
        if (!getWorld().isClient && isConstructionControlled()
                && getWorld().getTime() % 200 == 0 && getId() % 10 == 0) {
            net.mca.MCA.LOGGER.info("[MCA/Travel] id={} approach={} dest={} input={} nav={} vel={} onGround={}",
                    getId(), constructionApproach,
                    constructionDestination == null ? "null" : constructionDestination.toString(),
                    String.format("%.2f", input.horizontalLength()),
                    getNavigation().isFollowingPath(),
                    String.format("%.2f", getVelocity().horizontalLength()), isOnGround());
        }
        if (!isConstructionControlled() || constructionApproach) {
            super.travel(input);
            return;
        }
        if (constructionJump && isOnGround()) jump();
        Vec3d destination = constructionDestination;
        if (destination == null) {
            // chs.204：受控但没有明确目标时**不要接管移动**。
            // 原来这里会 setVelocity(0, .., 0) 每 tick 把速度清零 ——
            // 只要有人调过 constructionMoveTo(null, false)（例如供货 pause），
            // 村民就被钉死在原地，导航明明有路径、速度却恒为 0。
            super.travel(input);
            return;
        }
        Vec3d motion = destination == null ? Vec3d.ZERO
                : new Vec3d(destination.x - getX(), 0, destination.z - getZ());
        // 只有"原地起跳"（目标就在当前水平格）才禁止水平移动；
        // pillar up 时目标在相邻格上方，跳跃过程中必须允许水平移动才能落上柱顶。
        if (constructionJump && destination != null
                && Math.abs(destination.x - getX()) < 0.3 && Math.abs(destination.z - getZ()) < 0.3
                && getY() + 0.035 < destination.y) motion = Vec3d.ZERO;
        if (motion.horizontalLengthSquared() > 0.18 * 0.18) motion = motion.normalize().multiply(0.18);
        setVelocity(motion.x, getVelocity().y, motion.z);
        super.travel(Vec3d.ZERO);
    }

    public void moveTowards(BlockPos pos, float speed, int closeEnoughDist) {
        if (isConstructionControlled()) return;
        this.brain.remember(MemoryModuleType.WALK_TARGET, new WalkTarget(pos, speed, closeEnoughDist));
        this.lookAt(pos);
    }

    public void moveTowards(BlockPos pos, float speed) {
        moveTowards(pos, speed, 1);
    }

    public void moveTowards(BlockPos pos) {
        moveTowards(pos, 0.5F);
    }

    public void lookAt(BlockPos pos) {
        this.brain.remember(MemoryModuleType.LOOK_TARGET, new BlockPosLookTarget(pos));
    }

    @Override
    public void handleStatus(byte id) {
        switch (id) {
            case Status.MCA_VILLAGER_NEG_INTERACTION ->
                    getWorld().addImportantParticle(ParticleTypesMCA.NEG_INTERACTION.get(), true, getX(), getEyeY() + 0.5, getZ(), 0, 0, 0);
            case Status.MCA_VILLAGER_POS_INTERACTION ->
                    getWorld().addImportantParticle(ParticleTypesMCA.POS_INTERACTION.get(), true, getX(), getEyeY() + 0.5, getZ(), 0, 0, 0);
            case Status.MCA_VILLAGER_TRAGEDY -> this.produceParticles(ParticleTypes.DAMAGE_INDICATOR);
            default -> super.handleStatus(id);
        }
    }

    public void onInvChange(Inventory inventoryFromListener) {
        //nop
    }

    public void setInventory(UpdatableInventory inventory) {
        NbtCompound nbt = new NbtCompound();
        InventoryUtils.saveToNBT(inventory, nbt);
        InventoryUtils.readFromNBT(this.inventory, nbt);
    }

    @SuppressWarnings("unchecked")
    @Override
    @Nullable
    public <T extends MobEntity> T convertTo(EntityType<T> type, boolean keepInventory) {
        residency.leaveHome();

        T mob;
        if (!isRemoved() && type == EntityType.ZOMBIE_VILLAGER) {
            mob = (T) super.convertTo(getGenetics().getGender().getZombieType(), keepInventory);
        } else {
            mob = super.convertTo(type, keepInventory);
        }

        if (mob instanceof VillagerLike<?> zombie) {
            zombie.copyVillagerAttributesFrom(this);
        }

        if (mob instanceof ZombieVillagerEntity zombie) {
            zombie.initialize((ServerWorld) getWorld(), getWorld().getLocalDifficulty(zombie.getBlockPos()), SpawnReason.CONVERSION, new ZombieEntity.ZombieData(false, true), null);
            zombie.setVillagerData(getVillagerData());
            zombie.setGossipData(getGossip().serialize(NbtOps.INSTANCE));
            zombie.setOfferData(getOffers().toNbt());
            zombie.setXp(getExperience());
            zombie.setUuid(getUuid());
            zombie.setPersistent();

            getWorld().syncWorldEvent(null, 1026, this.getBlockPos(), 0);
        }

        if (mob instanceof ZombieVillagerEntityMCA zombie) {
            zombie.setInventory(inventory);
        }

        return mob;
    }

    @Override
    public void readCustomDataFromNbt(NbtCompound nbt) {
        // 兼容 7.7.1-beta.6 存档的旧参数名（旧版写法是大驼峰）
        if (!nbt.contains("growthAmount")) {
            if (nbt.contains("GrowthAmount")) {
                nbt.putInt("growthAmount", nbt.getInt("GrowthAmount"));
            } else if (nbt.contains("Age")) {
                nbt.putInt("growthAmount", nbt.getInt("Age"));
            }
        }
        if (!nbt.contains("ageState") && nbt.contains("Age")) {
            nbt.putInt("ageState", AgeState.byCurrentAge(nbt.getInt("Age")).ordinal());
        }
        if (!nbt.contains("gender")) {
            nbt.putInt("gender", getRandom().nextBoolean() ? 0 : 1);
        }
        if (!nbt.contains("infectionProgress") && nbt.contains("InfectionProgress")) {
            nbt.putFloat("infectionProgress", nbt.getFloat("InfectionProgress"));
        }
        super.readCustomDataFromNbt(nbt);
        getTypeDataManager().load(this, nbt);
        relations.readFromNbt(nbt);
        longTermMemory.readFromNbt(nbt);

        // chs.80：旧档里 ageState 可能和真实成长值对不上（成年了却还记着 CHILD/TEEN）
        // → 身体（dimensions）和衣服都会停在小孩阶段。读档时按 growthAmount 重新判定一次。
        // chs.81：**只能升不能降**。刷怪蛋 / `/summon` 生成的成年村民 growthAmount 还是默认值
        // （= -maxAge，等于 BABY），原来会把这个成年村民强行改成婴儿体型；改成只在
        // "成长值指向更老的阶段"时才覆盖。反向不一致（ageState 已成年但 breedingAge 还是负数）
        // 用 setBreedingAge(0) 把成长值补齐。
        AgeState derived = AgeState.byCurrentAge(getTrackedValue(GROWTH_AMOUNT));
        if (derived != AgeState.UNASSIGNED && derived.ordinal() > getAgeState().ordinal()) {
            setTrackedValue(VillagerLike.AGE_STATE, derived);
        } else if (getAgeState() == AgeState.ADULT && getTrackedValue(GROWTH_AMOUNT) < 0) {
            setBreedingAge(0);
        }
        calculateDimensions();
        refreshClothesForAge();

        // chs.81：这个下标来自存档/客户端 NBT，越界会抛 ArrayIndexOutOfBoundsException。
        playerModel = PlayerModel.byId(nbt.getInt("playerModel"));

        updateSpeed();

        inventory.clear();
        InventoryUtils.readFromNBT(inventory, nbt);
        if (nbt.contains("MCAConstructionSavedHand", net.minecraft.nbt.NbtElement.COMPOUND_TYPE)) {
            ItemStack rest = inventory.addStack(ItemStack.fromNbt(nbt.getCompound("MCAConstructionSavedHand")));
            if (!rest.isEmpty() && !getWorld().isClient) net.minecraft.block.Block.dropStack(getWorld(), getBlockPos(), rest);
        }

        if (nbt.contains("DespawnDelay")) {
            this.despawnDelay = nbt.getInt("DespawnDelay");
        }

        if (nbt.contains("InteractedWith")) {
            this.interactedWith = nbt.getBoolean("InteractedWith");
        }

        if (nbt.contains("clothes")) {
            validateClothes();
        }

        if (getVillagerBrain().getPersonality() == Personality.UNASSIGNED) {
            getVillagerBrain().randomize();
        }
    }

    @Override
    public final void writeCustomDataToNbt(NbtCompound nbt) {
        super.writeCustomDataToNbt(nbt);
        if (constructionHandSaved) {
            // The live main hand may be a rendering prop, not a second copy of a paid block.
            var hands = nbt.getList("HandItems", net.minecraft.nbt.NbtElement.COMPOUND_TYPE);
            if (!hands.isEmpty() && (getMainHandStack().isEmpty()
                    || getMainHandStack().getItem() instanceof net.minecraft.item.BlockItem)) {
                hands.set(0, constructionSavedHand.writeNbt(new NbtCompound()));
            } else if (!constructionSavedHand.isEmpty()) {
                nbt.put("MCAConstructionSavedHand", constructionSavedHand.writeNbt(new NbtCompound()));
            }
        }
        getTypeDataManager().save(this, nbt);
        relations.writeToNbt(nbt);
        longTermMemory.writeToNbt(nbt);
        nbt.putInt("DespawnDelay", this.despawnDelay);
        nbt.putBoolean("InteractedWith", this.interactedWith);
        InventoryUtils.saveToNBT(inventory, nbt);

        if (interactedWith) {
            VillagerTrackerManager.update(this);
        }
    }

    @Override
    public boolean isHostile() {
        return getProfession() == ProfessionsMCA.OUTLAW.get();
    }

    //friends will not get slapped in revenge
    public boolean isFriend(EntityType<?> type) {
        return type == EntityType.IRON_GOLEM || type == EntitiesMCA.FEMALE_VILLAGER.get() || type == EntitiesMCA.MALE_VILLAGER.get();
    }

    @Override
    public boolean canUseRangedWeapon(RangedWeaponItem weapon) {
        return true;
    }

    @Override
    public void shoot(LivingEntity arg, float f) {
        Hand lv = ProjectileUtil.getHandPossiblyHolding(arg, Items.CROSSBOW);
        ItemStack lv2 = arg.getStackInHand(lv);

        if (arg.isHolding(Items.CROSSBOW)) {
            CrossbowItem.shootAll(arg.getWorld(), arg, lv, lv2, f, 4);
        }

        this.postShoot();
    }

    @Override
    public void setCharging(boolean charging) {
        //nop
    }

    @Override
    public void shoot(LivingEntity target, ItemStack crossbow, ProjectileEntity projectile, float multiShotSpray) {
        this.shoot(this, target, projectile, multiShotSpray, 1.6F);
    }

    @Override
    public void postShoot() {
        //nop
    }

    @Override
    public void onStruckByLightning(ServerWorld world, LightningEntity lightning) {
        getTraits().addTrait(Traits.ELECTRIFIED);
    }

    @Override
    public void attack(LivingEntity target, float pullProgress) {
        setTarget(target);
        attackedEntity(target);

        if (isHolding(Items.CROSSBOW)) {
            this.shoot(this, 1.75F);
        } else if (isHolding(Items.BOW)) {
            ItemStack bowStack = this.getStackInHand(ProjectileUtil.getHandPossiblyHolding(this, Items.BOW));
            ItemStack ammoStack = this.getProjectileType(bowStack);
            if (ammoStack.isEmpty()) {
                // chs.81：没有箭就不要凭空射（原来这里会 new 一支 AIR 箭，等于无限箭）
                return;
            }
            PersistentProjectileEntity persistentProjectileEntity = this.createArrowProjectile(ammoStack, pullProgress);
            double x = target.getX() - this.getX();
            double y = target.getBodyY(0.3333333333333333D) - persistentProjectileEntity.getY();
            double z = target.getZ() - this.getZ();
            double vel = Math.sqrt(x * x + z * z);
            persistentProjectileEntity.setVelocity(x, y + vel * 0.20000000298023224D, z, 1.6F, 3);
            this.playSound(SoundEvents.ENTITY_SKELETON_SHOOT, 1.0F, 1.0F / (this.getRandom().nextFloat() * 0.4F + 0.8F));
            this.getWorld().spawnEntity(persistentProjectileEntity);
            // chs.81：真消耗一支箭（原来从不 decrement）
            ammoStack.decrement(1);
        }
    }

    protected PersistentProjectileEntity createArrowProjectile(ItemStack arrow, float damageModifier) {
        return ProjectileUtil.createArrowProjectile(this, arrow, damageModifier);
    }

    @Override
    public ItemStack getProjectileType(ItemStack stack) {
        if (stack.getItem() instanceof RangedWeaponItem weapon) {
            Predicate<ItemStack> predicate = weapon.getHeldProjectiles();
            // chs.81：只返回背包/副手里真有的箭；原来没有箭时会 new 一支，导致无限箭。
            return RangedWeaponItem.getHeldProjectile(this, predicate);
        } else {
            return ItemStack.EMPTY;
        }
    }

    public static DefaultAttributeContainer.Builder createVillagerAttributes() {
        return VillagerEntity.createVillagerAttributes()
                .add(EntityAttributes.GENERIC_ATTACK_DAMAGE, 3.0f)
                .add(EntityAttributes.GENERIC_ATTACK_KNOCKBACK, 1.0f)
                .add(EntityAttributes.GENERIC_MAX_HEALTH, Config.getInstance().villagerMaxHealth)
                .add(EntityAttributes.GENERIC_FOLLOW_RANGE, Config.getInstance().getVillagerPathfindingDistance());
    }

    private void tickDespawnDelay() {
        if (this.despawnDelay > 0 && !this.hasCustomer() && --this.despawnDelay == 0) {
            if (getRelationships().getPartner().isPresent() || getVillagerBrain().getMemories().values().stream().anyMatch(m -> random.nextInt(Math.max(1, Config.getInstance().marriageHeartsRequirement)) < m.getHearts())) {
                setProfession(VillagerProfession.NONE);
                setDespawnDelay(0);
            } else {
                // 修复（幽灵居民）：discard() 不会触发 onDeath，所以 residency.leaveHome() 不会被调用 ——
                // residentNames 里的 UUID 永久残留，而 getResidents() 只返回**已加载**实体，
                // 于是 getPopulation() 虚高 → hasSpace()/procreate/immigrationTick 的
                // `population >= beds * threshold` 恒真 → 该村永久停止生育与移民。
                // 这里在消失前主动退村。
                residency.leaveHome();
                this.discard();
            }
        }
    }

    public void setDespawnDelay(int despawnDelay) {
        this.despawnDelay = despawnDelay;
    }

    public int getDespawnDelay() {
        return this.despawnDelay;
    }

    public void makeMercenary() {
        setProfession(ProfessionsMCA.MERCENARY.get());

        // chs.81：背包满时 addStack 的余量会直接丢失；改成塞不下就掉在脚下。
        giveOrDrop(new ItemStack(Items.IRON_SWORD));
        giveOrDrop(new ItemStack(Items.IRON_AXE));
        giveOrDrop(new ItemStack(Items.IRON_PICKAXE));
        giveOrDrop(new ItemStack(Items.IRON_HOE));
        giveOrDrop(new ItemStack(Items.FISHING_ROD));
        giveOrDrop(new ItemStack(Items.BREAD, 16));
    }

    private void giveOrDrop(ItemStack stack) {
        ItemStack leftover = inventory.addStack(stack);
        if (!leftover.isEmpty()) {
            net.minecraft.block.Block.dropStack(getWorld(), getBlockPos(), leftover);
        }
    }

    public void customLevelUp() {
        this.setVillagerData(this.getVillagerData().withLevel(this.getVillagerData().getLevel() + 1));
        this.fillRecipes();
    }
}
