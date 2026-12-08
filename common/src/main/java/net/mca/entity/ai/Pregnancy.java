package net.mca.entity.ai;

import net.mca.Config;
import net.mca.advancement.criterion.CriterionMCA;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.relationship.AgeState;
import net.mca.entity.ai.relationship.Gender;
import net.mca.item.BabyItem;
import net.mca.server.world.data.Village;
import net.mca.util.WorldUtils;
import net.mca.util.network.datasync.CDataManager;
import net.mca.util.network.datasync.CDataParameter;
import net.mca.util.network.datasync.CParameter;
import net.minecraft.entity.Entity;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.random.Random;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The progenator. Preg-genator? Preg-genator.
 */
public class Pregnancy {
    private static final CDataParameter<Boolean> HAS_BABY = CParameter.create("hasBaby", false);
    private static final CDataParameter<Boolean> IS_BABY_MALE = CParameter.create("isBabyMale", false);
    private static final CDataParameter<Integer> BABY_AGE = CParameter.create("babyAge", 0);
    /** 受孕时锁定的生父，避免孕妇改嫁后孩子被登记成新丈夫的 */
    private static final CDataParameter<Optional<UUID>> FATHER = CParameter.create("fatherUUID", Optional.<UUID>empty());

    public static <E extends Entity> CDataManager.Builder<E> createTrackedData(CDataManager.Builder<E> builder) {
        return builder.addAll(HAS_BABY, IS_BABY_MALE, BABY_AGE, FATHER);
    }

    private final VillagerEntityMCA mother;

    Pregnancy(VillagerEntityMCA entity) {
        this.mother = entity;
    }

    public boolean isPregnant() {
        return mother.getTrackedValue(HAS_BABY);
    }

    public void setPregnant(boolean pregnant) {
        mother.setTrackedValue(HAS_BABY, pregnant);
    }

    public int getBabyAge() {
        return mother.getTrackedValue(BABY_AGE);
    }

    public void setBabyAge(int age) {
        mother.setTrackedValue(BABY_AGE, age);
    }

    public Gender getGender() {
        return mother.getTrackedValue(IS_BABY_MALE) ? Gender.MALE : Gender.FEMALE;
    }

    public void tick() {
        if (!isPregnant()) {
            return;
        }

        // chs.81：村庄发展速度 —— 孕期也按倍率推进（24000 单位 ≈ 6.7 分钟 → 3× 后约 2.2 分钟）
        setBabyAge(getBabyAge() + 60 * net.mca.server.world.data.VillageGrowth.rounded(mother));

        if (getBabyAge() < Config.getInstance().babyItemGrowUpTime) {
            return;
        }

        // 修复（怀孕永久卡死）：原来 setBabyAge(0) 在 getFather().ifPresent(...) **外面**无条件执行，
        // 而 setPregnant(false) 在里面。生父一旦走出加载范围（getFather 返回 empty），
        // 母亲就一直 HAS_BABY=true、babyAge 反复到点归零 —— 永远生不出孩子；
        // 同时 tryStartGestation 因 isPregnant() 恒真而永久拒绝再孕，该女性村民彻底失去生育能力。
        // 现在：生父不在场就保留进度，等他回来再生。
        getFather().ifPresent(father -> {
            setBabyAge(0);
            setPregnant(false);
            mother.setTrackedValue(FATHER, Optional.empty());

            VillagerEntityMCA child = createChild(getGender(), father);

            child.setPosition(mother.getX(), mother.getY(), mother.getZ());
            WorldUtils.spawnEntity(mother.getWorld(), child, SpawnReason.BREEDING);
            // chs.82：出生后给这间房加一张床（放得下就加），放不下孩子就跟父母睡
            if (mother.getWorld() instanceof net.minecraft.server.world.ServerWorld serverWorld) {
                net.mca.server.world.data.VillageUpkeep.addBedForNewborn(serverWorld, mother, child);
            }
        });
    }

    public boolean tryStartGestation() {
        // You can't get double-pregnant
        if (isPregnant()) {
            return false;
        }
        // chs.105：未成年不怀孕（以 ageState 为准）
        if (mother.getAgeState() != AgeState.ADULT) {
            return false;
        }

        return getFather().map(father -> {
            // In case we're the father, impregnate the other
            if (mother.getGenetics().getGender() == Gender.MALE && father.getGenetics().getGender() != Gender.MALE) {
                return father.getRelationships().getPregnancy().tryStartGestation();
            }

            mother.setTrackedValue(FATHER, Optional.of(father.getUuid()));
            setPregnant(true);
            mother.setTrackedValue(IS_BABY_MALE, mother.getWorld().random.nextBoolean());
            return true;
        }).orElse(false);
    }

    public VillagerEntityMCA createChild(Gender gender, VillagerEntityMCA partner) {
        VillagerEntityMCA child = Objects.requireNonNull(gender.getVillagerType().create(mother.getWorld()));

        child.getGenetics().combine(partner.getGenetics(), mother.getGenetics());
        child.getTraits().inherit(partner.getTraits());
        child.getTraits().inherit(mother.getTraits());
        child.setBaby(true);
        child.setAgeState(AgeState.TODDLER);
        child.getRelationships().getFamilyEntry().replaceParents(mother.getRelationships(), partner.getRelationships());

        // advancement
        child.getRelationships().getFamily(2, 0)
                .filter(ServerPlayerEntity.class::isInstance)
                .map(ServerPlayerEntity.class::cast)
                .forEach(CriterionMCA.FAMILY::trigger);

        // civil entry
        mother.getResidency().getHomeVillage().flatMap(Village::getCivilRegistry).ifPresent(r -> r.addText(Text.translatable("events.baby", mother.getName(), partner.getName())));

        return child;
    }

    public VillagerEntityMCA createChild(Gender gender) {
        return createChild(gender, mother);
    }

    private Optional<VillagerEntityMCA> getFather() {
        // 优先使用受孕时锁定的生父
        UUID locked = mother.getTrackedValue(FATHER).orElse(null);
        if (locked != null) {
            Entity entity = ((net.minecraft.server.world.ServerWorld) mother.getWorld()).getEntity(locked);
            if (entity instanceof VillagerEntityMCA villager) {
                return Optional.of(villager);
            }
            // 生父实体不在加载范围：等一会再出生，避免错误地改成当前伴侣
            return Optional.empty();
        }
        return mother.getRelationships().getPartner()
                .filter(VillagerEntityMCA.class::isInstance)
                .map(VillagerEntityMCA.class::cast);
    }

    public void procreate(Entity spouse) {
        Random random = mother.getRandom();

        //make sure this villager is registered in the family tree
        int count = 1;
        while (random.nextFloat() < Config.getInstance().twinBabyChance && count < 8) {
            count++;
        }

        // advancement
        if (spouse instanceof ServerPlayerEntity player) {
            CriterionMCA.BABY_CRITERION.trigger(player, count);
        }

        long seed = random.nextLong();
        for (int i = 0; i < count; i++) {
            boolean flip = mother.getGenetics().getGender() == Gender.MALE;
            ItemStack stack = BabyItem.createItem(flip ? spouse : mother, flip ? mother : spouse, seed);
            if (!(spouse instanceof PlayerEntity player && player.giveItemStack(stack))) {
                mother.getInventory().addStack(stack);
            }
        }
    }
}
