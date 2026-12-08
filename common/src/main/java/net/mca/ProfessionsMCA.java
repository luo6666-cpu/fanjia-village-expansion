package net.mca;

import com.google.common.collect.ImmutableSet;
import dev.architectury.registry.registries.DeferredRegister;
import dev.architectury.registry.registries.RegistrySupplier;
import net.mca.entity.ai.PointOfInterestTypeMCA;
import net.mca.mixin.MixinVillagerProfession;
import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.sound.SoundEvent;
import net.minecraft.sound.SoundEvents;
import net.minecraft.util.Identifier;
import net.minecraft.village.VillagerProfession;
import net.minecraft.world.poi.PointOfInterestType;
import org.jetbrains.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

public interface ProfessionsMCA {
    DeferredRegister<VillagerProfession> PROFESSIONS = DeferredRegister.create(MCA.MOD_ID, RegistryKeys.VILLAGER_PROFESSION);

    RegistrySupplier<VillagerProfession> OUTLAW = register("outlaw", false, true, true, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_FARMER);
    RegistrySupplier<VillagerProfession> GUARD = register("guard", false, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_ARMORER);
    RegistrySupplier<VillagerProfession> ARCHER = register("archer", false, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_FLETCHER);
    /** 战士：警卫与弓箭手合并后的唯一战斗职业（旧存档里的 guard/archer 会自动转成它）。 */
    RegistrySupplier<VillagerProfession> WARRIOR = register("warrior", false, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_ARMORER);
    RegistrySupplier<VillagerProfession> ADVENTURER = register("adventurer", true, true, true, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_FLETCHER);
    RegistrySupplier<VillagerProfession> MERCENARY = register("mercenary", false, true, true, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_FLETCHER);
    RegistrySupplier<VillagerProfession> CULTIST = register("cultist", true, true, true, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_FLETCHER);
    /** chs.44：医生——可交易、重要（不被自动清职业）、需要住房；村里有医生时感染的村民会慢慢被治好。 */
    RegistrySupplier<VillagerProfession> DOCTOR = register("doctor", true, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_CLERIC);

    // ———— chs.62：洁净室移植 VillagersPlus 的 5 个职业（GPL 项目，只按公开设计重写，不复制代码/素材） ————
    /** 园艺师：花艺/树苗/骨粉生意。 */
    RegistrySupplier<VillagerProfession> HORTICULTURIST = register("horticulturist", true, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_FARMER);
    /** 海洋学家：珊瑚/海草/水生生物。 */
    RegistrySupplier<VillagerProfession> OCEANOGRAPHER = register("oceanographer", true, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_FISHERMAN);
    /** 炼金术士：药水原料/玻璃瓶。 */
    RegistrySupplier<VillagerProfession> ALCHEMIST = register("alchemist", true, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_CLERIC);
    /** 秘术师：紫水晶/灵魂火/蜡烛。 */
    RegistrySupplier<VillagerProfession> OCCULTIST = register("occultist", true, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_LIBRARIAN);
    /** 矿工：煤炭/矿石/火把。 */
    RegistrySupplier<VillagerProfession> MINER = register("miner", true, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_ARMORER);
    /** chs.112：材料员——为工地到村外采集木/石/土并运回仓库、在工作台合成建材。 */
    RegistrySupplier<VillagerProfession> HAULER = register("hauler", true, true, false, PointOfInterestType.NONE, VillagerProfession.IS_ACQUIRABLE_JOB_SITE, SoundEvents.ENTITY_VILLAGER_WORK_MASON);
    // VillagerProfession JEWELER = register("jeweler", PointOfInterestTypeMCA.JEWELER, SoundEvents.ENTITY_VILLAGER_WORK_ARMORER);

    Set<VillagerProfession> canNotTrade = new HashSet<>();
    Set<VillagerProfession> isImportant = new HashSet<>();
    Set<VillagerProfession> needsNoHome = new HashSet<>();

    static void bootstrap() {
        PROFESSIONS.register();
        PointOfInterestTypeMCA.bootstrap();

        canNotTrade.add(VillagerProfession.NONE);
        canNotTrade.add(VillagerProfession.NITWIT);
    }

    private static RegistrySupplier<VillagerProfession> register(String name, boolean canTradeWith, boolean important, boolean needsNoHome, RegistryKey<PointOfInterestType> heldWorkstation, @Nullable SoundEvent workSound) {
        return register(name, canTradeWith, important, needsNoHome, (entry) -> {
            return entry.matchesKey(heldWorkstation);
        }, (entry) -> {
            return entry.matchesKey(heldWorkstation);
        }, workSound);
    }

    static RegistrySupplier<VillagerProfession> register(String name, boolean canTradeWith, boolean important, boolean needsNoHome, Predicate<RegistryEntry<PointOfInterestType>> heldWorkstation, Predicate<RegistryEntry<PointOfInterestType>> acquirableWorkstation, @Nullable SoundEvent workSound) {
        return register(name, canTradeWith, important, needsNoHome, heldWorkstation, acquirableWorkstation, ImmutableSet.of(), ImmutableSet.of(), workSound);
    }

    static RegistrySupplier<VillagerProfession> register(String name, boolean canTradeWith, boolean important, boolean needsNoHome, RegistryKey<PointOfInterestType> heldWorkstation, ImmutableSet<Item> gatherableItems, ImmutableSet<Block> secondaryJobSites, @Nullable SoundEvent workSound) {
        return register(name, canTradeWith, important, needsNoHome, (entry) -> {
            return entry.matchesKey(heldWorkstation);
        }, (entry) -> {
            return entry.matchesKey(heldWorkstation);
        }, gatherableItems, secondaryJobSites, workSound);
    }

    static RegistrySupplier<VillagerProfession> register(String name, boolean canTradeWith, boolean important, boolean needsNoHome, Predicate<RegistryEntry<PointOfInterestType>> heldWorkstation, Predicate<RegistryEntry<PointOfInterestType>> acquirableWorkstation, ImmutableSet<Item> gatherableItems, ImmutableSet<Block> secondaryJobSites, @Nullable SoundEvent workSound) {
        Identifier id = new Identifier(MCA.MOD_ID, name);
        return PROFESSIONS.register(id, () -> {
            VillagerProfession result = MixinVillagerProfession.init(
                    id.toString().replace(':', '.'), heldWorkstation, acquirableWorkstation, gatherableItems, secondaryJobSites, workSound
            );
            if (!canTradeWith) {
                canNotTrade.add(result);
            }
            if (important) {
                isImportant.add(result);
            }
            if (needsNoHome) {
                ProfessionsMCA.needsNoHome.add(result);
            }
            return result;
        });
    }

    static String getFavoredBuilding(VillagerProfession profession) {
        // chs.46：职业偏爱去自己工作的建筑（心情恢复/休息时前往）
        if (profession == VillagerProfession.CARTOGRAPHER || profession == VillagerProfession.LIBRARIAN) {
            return "library";
        } else if (profession == VillagerProfession.CLERIC) {
            return "church";
        } else if (profession == VillagerProfession.FARMER) {
            return "farm_storage";
        } else if (profession == VillagerProfession.SHEPHERD || profession == VillagerProfession.BUTCHER) {
            return "pasture";
        } else if (profession == VillagerProfession.MASON) {
            return "mason";
        } else if (profession == VillagerProfession.TOOLSMITH
                || profession == VillagerProfession.WEAPONSMITH
                || profession == VillagerProfession.ARMORER) {
            return "blacksmith";
        } else if (profession == DOCTOR.get()) {
            return "infirmary";
        } else if (WARRIOR.get() == profession) {
            return "inn";
        } else if (HAULER.get() == profession) {
            return "farm_storage";
        }
        return null;
    }
}
