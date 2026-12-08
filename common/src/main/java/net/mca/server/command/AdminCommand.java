package net.mca.server.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.mca.Config;
import net.mca.entity.EntitiesMCA;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.relationship.RelationshipState;
import net.mca.item.BabyItem;
import net.mca.server.SpawnQueue;
import net.mca.server.world.data.*;
import net.minecraft.command.argument.UuidArgumentType;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.HoverEvent;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Util;
import net.minecraft.util.math.BlockPos;

import java.util.*;
import java.util.stream.Stream;

import static net.minecraft.util.Formatting.*;

public class AdminCommand {
    private static final List<NbtCompound> storedVillagers = new ArrayList<>();

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(CommandManager.literal("mca-admin")
                .then(register("help", AdminCommand::displayHelp))
                .then(register("clearLoadedVillagers", AdminCommand::clearLoadedVillagers))
                .then(register("restoreClearedVillagers", AdminCommand::restoreClearedVillagers))
                .then(register("forceBuildingType").then(CommandManager.argument("type", StringArgumentType.string()).executes(AdminCommand::forceBuildingType)).executes(AdminCommand::clearForcedBuildingType))
                .then(register("forceFullHearts", AdminCommand::forceFullHearts))
                .then(register("forceBabyGrowth", AdminCommand::forceBabyGrowth))
                .then(register("forceChildGrowth", AdminCommand::forceChildGrowth))
                .then(register("fixAges", AdminCommand::fixAges))
                .then(register("fixFamilyTree", AdminCommand::fixFamilyTree))
                .then(register("incrementHearts", AdminCommand::incrementHearts))
                .then(register("decrementHearts", AdminCommand::decrementHearts))
                .then(register("resetPlayerData", AdminCommand::resetPlayerData))
                .then(register("resetMarriage", AdminCommand::resetMarriage))
                .then(register("listVillages", AdminCommand::listVillages))
                .then(register("assumeNameDead").then(CommandManager.argument("name", StringArgumentType.string()).executes(AdminCommand::assumeNameDead)))
                .then(register("assumeUuidDead").then(CommandManager.argument("uuid", UuidArgumentType.uuid()).executes(AdminCommand::assumeUuidDead)))
                .then(register("removeVillageWithId").then(CommandManager.argument("id", IntegerArgumentType.integer()).executes(AdminCommand::removeVillageWithId)))
                .then(register("convertVanillaVillagers").then(CommandManager.argument("radius", IntegerArgumentType.integer()).executes(AdminCommand::convertVanillaVillagers)))
                .then(register("removeVillage").then(CommandManager.argument("name", StringArgumentType.string()).executes(AdminCommand::removeVillage)))
                .then(register("buildingProcessingRate").then(CommandManager.argument("cooldown", IntegerArgumentType.integer(1, 400)).executes(AdminCommand::buildingProcessingRate)))
                .then(register("placeBuilding").then(CommandManager.argument("type", StringArgumentType.string()).executes(AdminCommand::placeBuilding)))
                .then(register("repairBuildings", AdminCommand::repairBuildings))
                .then(register("buildDump", AdminCommand::buildDump))
                .then(register("testBuild")
                        .requires(source -> Boolean.getBoolean("mca.houseAcceptance"))
                        .then(CommandManager.argument("type", StringArgumentType.string())
                                .then(CommandManager.argument("pos", net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                                        .executes(AdminCommand::testBuild))))
                .then(blueprintCommand())
                .then(register("cancelBuild").then(CommandManager.argument("id", IntegerArgumentType.integer()).executes(AdminCommand::cancelBuild)))
                // chs.202：给自动测试用的"停工/开工"命令（蓝图界面走的是同一套 VillageUpkeep 方法）
                .then(register("pauseBuild").then(CommandManager.argument("pos", net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                        .executes(ctx -> setBuildPaused(ctx, true))))
                .then(register("resumeBuild").then(CommandManager.argument("pos", net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                        .executes(ctx -> setBuildPaused(ctx, false))))
                .then(register("siteDump", AdminCommand::siteDump))
                .then(register("gunProbe", AdminCommand::gunProbe))
                .then(register("gunDump", AdminCommand::gunDump))
                .then(register("testFire", AdminCommand::testFire))
                .then(register("ageDump", AdminCommand::ageDump))
                .then(register("jobQuota", AdminCommand::jobQuota))
                .then(register("factionDump", AdminCommand::factionDump))
                .then(register("villageEmc", AdminCommand::villageEmc))
                .then(register("war")
                        .then(register("status", AdminCommand::warStatus))
                        .then(register("declare")
                                .then(CommandManager.argument("target", IntegerArgumentType.integer())
                                        .executes(ctx -> warDeclareAtPlayer(ctx, IntegerArgumentType.getInteger(ctx, "target"), -1)))
                                .then(CommandManager.argument("attacker", IntegerArgumentType.integer())
                                        .then(CommandManager.argument("defender", IntegerArgumentType.integer())
                                                .executes(ctx -> warDeclareAtPlayer(ctx,
                                                        IntegerArgumentType.getInteger(ctx, "attacker"),
                                                        IntegerArgumentType.getInteger(ctx, "defender"))))))
                        .then(register("peace")
                                .executes(ctx -> warPeace(ctx, -1))
                                .then(CommandManager.argument("village", IntegerArgumentType.integer())
                                        .executes(ctx -> warPeace(ctx, IntegerArgumentType.getInteger(ctx, "village"))))))
                .then(register("pasteLitematic")                        .then(CommandManager.argument("path", StringArgumentType.greedyString())
                                .executes(ctx -> pasteLitematic(ctx, 0))
                                .then(CommandManager.argument("skipBottom", IntegerArgumentType.integer(0, 16))
                                        .executes(ctx -> pasteLitematic(ctx, IntegerArgumentType.getInteger(ctx, "skipBottom"))))))
                .requires((serverCommandSource) -> serverCommandSource.hasPermissionLevel(2))
        );
    }

    /**
     * 生成一栋现成建筑（chs.59）：用原版村庄结构模板，放在玩家面前 4 格，并尽量自动登记成建筑。
     * 玩家不用自己盖房；类型可强制指定。
     */
    /** chs.202：停工/开工（和蓝图工地页的按钮走同一个方法）。 */
    private static int setBuildPaused(CommandContext<ServerCommandSource> ctx, boolean paused) {
        ServerWorld world = ctx.getSource().getWorld();
        BlockPos pos = net.minecraft.command.argument.BlockPosArgumentType.getBlockPos(ctx, "pos");
        boolean ok = VillageUpkeep.get(world).pauseBuildAt(world, pos.asLong(), paused);
        net.mca.MCA.LOGGER.info("[MCA/Site] 命令 {} 工地 {} -> {}", paused ? "停工" : "开工",
                pos.toShortString(), ok ? "成功" : "失败");
        success((paused ? "已停工 " : "已开工 ") + pos.toShortString() + (ok ? "" : "（没找到这个工地）"), ctx);
        return ok ? 1 : 0;
    }

    /** chs.202：打印所有工地状态（验证停工/进度用）。 */
    private static int siteDump(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        VillageUpkeep.get(world).logAllBuilds();
        VillageUpkeep.get(world).logSiteHeights(world);
        success("已输出工地状态到日志", ctx);
        return 1;
    }

    private static int testBuild(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        String type = StringArgumentType.getString(ctx, "type");
        BlockPos pos = net.minecraft.command.argument.BlockPosArgumentType.getBlockPos(ctx, "pos");
        Village village = VillageManager.get(world).findNearestVillage(pos, Village.BORDER_MARGIN).orElse(null);
        if (village == null) {
            fail("testBuild：该位置附近没有村庄", ctx);
            return 0;
        }
        boolean ok = VillageUpkeep.get(world).debugStartBuild(world, village, type, pos);
        success(ok ? "testBuild：已开工 " + type + " @" + pos.toShortString()
                : "testBuild：没有可用建造工/参数无效", ctx);
        return ok ? 1 : 0;
    }

    static ArgumentBuilder<ServerCommandSource, ?> blueprintCommand() {
        return CommandManager.literal("buildBlueprint")
                .then(CommandManager.argument("blueprint", net.minecraft.command.argument.IdentifierArgumentType.identifier())
                        .then(CommandManager.argument("pos", net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                                .executes(AdminCommand::buildBlueprint)));
    }

    private static int buildBlueprint(CommandContext<ServerCommandSource> ctx) {
        ServerCommandSource source = ctx.getSource();
        ServerWorld world = source.getWorld();
        Village village = null;
        if (!source.hasPermissionLevel(2)) {
            if (!(source.getEntity() instanceof ServerPlayerEntity player)) return 0;
            village = VillageManager.get(world).findNearestVillage(player).orElse(null);
            if (village == null || !village.isMayor(player)) {
                fail("只有村长或管理员可以安排蓝图施工。", ctx);
                return 0;
            }
        }
        var id = net.minecraft.command.argument.IdentifierArgumentType.getIdentifier(ctx, "blueprint");
        BlockPos pos = net.minecraft.command.argument.BlockPosArgumentType.getBlockPos(ctx, "pos");
        try {
            BlockPos aligned = VillageUpkeep.get(world).queueBlueprint(world, id, pos, village);
            source.sendFeedback(() -> Text.literal("已排队 " + id + " @ " + aligned.toShortString()), false);
            return 1;
        } catch (IllegalArgumentException | java.io.IOException e) {
            fail("buildBlueprint: " + e.getMessage(), ctx);
            return 0;
        }
    }

    private static int placeBuilding(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        String type = StringArgumentType.getString(ctx, "type");
        if (!BuildingTemplates.TEMPLATES.containsKey(type)) {
            success("未知建筑类型：" + type + "。可用：" + String.join(", ", BuildingTemplates.TEMPLATES.keySet()), ctx);
            return 0;
        }

        ServerPlayerEntity player = ctx.getSource().getPlayer();
        BlockPos base = player.getBlockPos().offset(player.getHorizontalFacing(), 4);
        // chs.67：优先用用户文件夹里的 litematic 建筑，没有才退回原版结构模板
        if (!BuildingFiles.place(world, type, base)) {
            success("放置失败：结构模板/文件没加载。", ctx);
            return 0;
        }

        VillageManager manager = VillageManager.get(world);
        boolean registered = false;
        for (int dx = 2; dx <= 12 && !registered; dx += 2) {
            for (int dy = 0; dy <= 4 && !registered; dy += 2) {
                for (int dz = 2; dz <= 12 && !registered; dz += 2) {
                    BlockPos inside = base.add(dx, dy, dz);
                    if (!world.getBlockState(inside).isAir()) {
                        continue;
                    }
                    if (manager.processBuilding(inside, true, false) != Building.validationResult.SUCCESS) {
                        continue;
                    }
                    Village village = manager.findNearestVillage(inside, Village.BORDER_MARGIN).orElse(null);
                    if (village == null) {
                        continue;
                    }
                    Building building = village.getBuildingAt(inside).orElse(null);
                    if (building != null) {
                        building.setTypeForced(true);
                        building.setType(type);
                        village.markDirty();
                        registered = true;
                    }
                }
            }
        }

        success(registered
                ? "已生成建筑：" + type
                : "结构已放置，但没能自动登记；站进屋里，用蓝图的「添加建筑」手动登记即可。", ctx);
        return 1;
    }

    /**
     * 粘贴 .litematic 建筑（chs.64/66）：从玩家面前 3 格开始贴，skipBottom 层不贴（用来去掉多出来的地基）；
     * 贴完自动登记成建筑、按文件名猜类型，并**扩大村庄范围**把新建筑包进去。
     */
    private static int pasteLitematic(CommandContext<ServerCommandSource> ctx, int skipBottom) {
        ServerWorld world = ctx.getSource().getWorld();
        String path = StringArgumentType.getString(ctx, "path");
        ServerPlayerEntity player = ctx.getSource().getPlayer();
        BlockPos origin = player.getBlockPos().offset(player.getHorizontalFacing(), 3);
        int placed = LitematicaPaster.paste(world, path, origin, skipBottom);
        if (placed < 0) {
            success("读取失败：文件不存在或不是有效的 .litematic。", ctx);
            return 0;
        }

        // chs.66：登记建筑 + 按文件名猜类型 + 村界扩大
        VillageManager manager = VillageManager.get(world);
        BlockPos inside = origin.add(3, 1, 3);
        manager.processBuilding(inside, true, false);
        String type = typeFromFileName(path);
        Village village = manager.findNearestVillage(origin, Village.BORDER_MARGIN).orElse(null);
        if (village != null) {
            if (type != null) {
                village.getBuildingAt(inside).ifPresent(building -> {
                    building.setTypeForced(true);
                    building.setType(type);
                });
            }
            village.calculateDimensions();
            village.markDirty();
        }

        success("已粘贴 " + placed + " 个方块" + (skipBottom > 0 ? "（跳过底部 " + skipBottom + " 层）" : "")
                + (type != null ? "，识别为 " + type : "") + (village != null ? "，村庄范围已扩大" : "") + "。", ctx);
        return 1;
    }

    /** 按建筑文件名猜建筑类型（农库/住房/图书馆/教堂/税库/肉铺/铁匠铺…）。 */
    private static String typeFromFileName(String path) {
        String name = path.substring(Math.max(path.lastIndexOf('\\'), path.lastIndexOf('/')) + 1);
        if (name.contains("农库")) return "farm_storage";
        if (name.contains("住房")) return "house";
        if (name.contains("图书馆")) return "library";
        if (name.contains("教堂")) return "church";
        if (name.contains("税库")) return "storage";
        if (name.contains("肉铺")) return "butcher";
        if (name.contains("铁匠")) return "blacksmith";
        if (name.contains("牧场")) return "pasture";
        if (name.contains("医务")) return "infirmary";
        return null;
    }

    /** 修复存档：给悬空建筑下方补土地基，并报告互相重叠的建筑数量。 */
    /** 枪械适配诊断：列出探测到的 TaCZ 类/子弹实体/方法签名，用来定位开火失败原因。 */
    private static int gunProbe(CommandContext<ServerCommandSource> ctx) {
        for (String line : net.mca.util.compat.GunFireAdapter.probe().split("\n")) {
            ctx.getSource().sendFeedback(() -> Text.literal(line), false);
        }
        return 1;
    }

    /**
     * 战士装备诊断：把每个已加载战士的「主手/副手/背包里的枪与弹药/所在村庄」打进日志。
     * 排查「为什么战士不拿枪 / 不开枪」时先跑这个。
     */
    private static int gunDump(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        int count = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof net.mca.entity.VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive()) {
                continue;
            }
            if (villager.getProfession() != net.mca.ProfessionsMCA.WARRIOR.get()) {
                continue;
            }
            count++;
            net.minecraft.item.ItemStack hand = villager.getMainHandStack();
            net.minecraft.item.ItemStack off = villager.getStackInHand(net.minecraft.util.Hand.OFF_HAND);
            StringBuilder inv = new StringBuilder();
            int ammo = 0;
            int guns = 0;
            for (int i = 0; i < villager.getInventory().size(); i++) {
                net.minecraft.item.ItemStack stack = villager.getInventory().getStack(i);
                if (stack.isEmpty()) {
                    continue;
                }
                if (net.mca.server.world.data.GunSupport.isGun(stack)) {
                    guns++;
                    inv.append("gun");
                } else if (net.mca.server.world.data.GunSupport.isAmmo(stack)) {
                    ammo += stack.getCount();
                    inv.append("ammo");
                } else if (stack.getItem() instanceof net.minecraft.item.SwordItem) {
                    inv.append("sword");
                } else if (stack.getItem() instanceof net.minecraft.item.ShieldItem) {
                    inv.append("shield");
                } else {
                    inv.append("other");
                }
                inv.append('@').append(i).append(' ');
            }
            String gunId = "-";
            net.minecraft.nbt.NbtCompound tag = hand.getNbt();
            if (tag != null && tag.contains("GunId")) {
                gunId = tag.getString("GunId");
            }
            net.mca.MCA.LOGGER.info("[MCA/Gun] dump {} prof={} hand={} handGunId={} off={} ammo={} invGuns={} inv=[{}] village={} pos={}",
                    villager.getName().getString(),
                    net.minecraft.registry.Registries.VILLAGER_PROFESSION.getId(villager.getProfession()),
                    net.minecraft.registry.Registries.ITEM.getId(hand.getItem()), gunId,
                    net.minecraft.registry.Registries.ITEM.getId(off.getItem()), ammo, guns, inv.toString().trim(),
                    villager.getResidency().getHomeVillage().map(net.mca.server.world.data.Village::getId).orElse(-1),
                    villager.getBlockPos());
        }
        success("已把 " + count + " 个战士的装备情况写进日志（[MCA/Gun] dump ...）。", ctx);
        return 1;
    }

    /**
     * 调试：让每个已加载战士对附近最近的怪物"手动开一枪"，结果打进日志。
     * 用来验证「TaCZ 玩家同款开火路径」是否真的能打出去（不依赖 AI 是否锁定目标）。
     */
    private static int testFire(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        int fired = 0;
        int tried = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof net.mca.entity.VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive()) {
                continue;
            }
            if (villager.getProfession() != net.mca.ProfessionsMCA.WARRIOR.get()) {
                continue;
            }
            var monsters = world.getEntitiesByClass(net.minecraft.entity.mob.HostileEntity.class,
                    villager.getBoundingBox().expand(32.0), e -> e.isAlive());
            if (monsters.isEmpty()) {
                continue;
            }
            monsters.sort(java.util.Comparator.comparingDouble(m -> m.squaredDistanceTo(villager)));
            tried++;
            String result = villager.gunTest(monsters.get(0));
            net.mca.MCA.LOGGER.info("[MCA/Gun] testFire {} -> {}（目标 {}）",
                    villager.getName().getString(), result,
                    net.minecraft.registry.Registries.ENTITY_TYPE.getId(monsters.get(0).getType()));
            if (result.startsWith("已开火")) {
                fired++;
            }
        }
        success("testFire：尝试 " + tried + " 人，开火 " + fired + " 人（详情看日志 [MCA/Gun] testFire）", ctx);
        return 1;
    }

    /**
     * 年龄/体型/衣服诊断：把每个已加载村民的年龄段、成长值、体型缩放、衣服打进日志。
     * 排查"成年了身体还是小孩 / 还穿小孩衣服"时用。
     */
    private static int ageDump(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        int count = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof net.mca.entity.VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            count++;
            net.mca.MCA.LOGGER.info("[MCA/Age] dump {} ageState={} growth={} height={} width={} isBaby={} prof={} clothes={}",
                    villager.getName().getString(),
                    villager.getAgeState(),
                    villager.getGrowthAmountForRepair(),
                    villager.getVillagerDimensions().getHeight(),
                    villager.getVillagerDimensions().getWidth(),
                    villager.isBaby(),
                    net.minecraft.registry.Registries.VILLAGER_PROFESSION.getId(villager.getProfession()),
                    villager.getClothes());
        }
        success("已把 " + count + " 个村民的年龄/体型/衣服写进日志（[MCA/Age] dump ...）。", ctx);
        return 1;
    }

    /**
     * 职业编制诊断（chs.81）：按村打印「成年人口 → 各职业 现有/编制」，用来验证配额分配是否生效。
     *
     * <pre>[MCA/Jobs] village=7 人口 20 → farmer 5/5 miner 2/2 fisherman 1/2 ...</pre>
     */
    private static int jobQuota(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        int villages = 0;
        for (var village : net.mca.server.world.data.VillageManager.get(world)) {
            // 与 VillageUpkeep 的统计口径一致：村界内、成年
            int adults = 0;
            java.util.Map<String, Integer> counts = new java.util.HashMap<>();
            for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
                if (!(entity instanceof net.mca.entity.VillagerEntityMCA villager)
                        || villager.getAgeState() != net.mca.entity.ai.relationship.AgeState.ADULT
                        || !village.isWithinBorder(villager.getBlockPos(), Village.BORDER_MARGIN)) {
                    continue;
                }
                adults++;
                var profession = net.minecraft.registry.Registries.VILLAGER_PROFESSION.getId(villager.getProfession());
                String id = profession.toString();
                if (!id.endsWith(":none") && !id.endsWith(":nitwit")) {
                    counts.merge(id, 1, Integer::sum);
                }
            }
            villages++;
            net.mca.MCA.LOGGER.info("[MCA/Jobs] village={} {}  (配额表见 VillageJobs)",
                    village.getName(),
                    net.mca.server.world.data.VillageJobs.describe(adults, counts));
            success("【" + village.getName() + "】" + net.mca.server.world.data.VillageJobs.describe(adults, counts), ctx);
        }
        if (villages == 0) {
            fail("附近还没有村庄。", ctx);
        }
        return villages;
    }

    /**
     * 阵营诊断（chs.81）：打印每个村民的「阵营（村名）/ 名字 / 职业 / 婚配状态」，
     * 用来确认"每个村民都带上了自己村的阵营"。
     */
    private static int factionDump(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        int count = 0;
        int noFaction = 0;
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof net.mca.entity.VillagerEntityMCA villager) || !villager.isAlive()) {
                continue;
            }
            count++;
            String faction = villager.getResidency().getFactionName();
            if (faction == null || faction.isEmpty()) {
                noFaction++;
            }
            net.mca.MCA.LOGGER.info("[MCA/Faction] {} faction={} name={} prof={} married={}",
                    villager.getUuid(),
                    faction == null || faction.isEmpty() ? "-" : faction,
                    villager.getName().getString(),
                    net.minecraft.registry.Registries.VILLAGER_PROFESSION.getId(villager.getProfession()),
                    villager.getRelationships().isMarried());
        }
        success("已把 " + count + " 个村民的阵营写进日志（无阵营 " + noFaction + " 个）。", ctx);
        return count;
    }

    /** chs.82：查看每个村的 EMC 公库余额 + ProjectE 是否接入。 */
    private static int villageEmc(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        boolean emc = net.mca.util.compat.EmcAdapter.available();
        success("等价交换（ProjectE）：" + (emc ? "已接入，村庄货币 = EMC" : "未安装/探测失败，仍用铁锭金锭"), ctx);
        for (Village village : VillageManager.get(world)) {
            success(village.getName() + "：EMC " + village.getEmc() + "（人口 " + village.getPopulation()
                    + (village.isAtWar() ? "，战时" : "") + "）", ctx);
        }
        return 1;
    }

    // —— 战争状态（chs.81 · M0 骨架）——
    // 目前只做"谁和谁在打仗"。它是 VillageGrowth 的判定依据：**只有参战的村子才加速发展**
    // （生育/婚配/童年/移民/建房），和平村子按原版节奏。战斗、围城、赔款见《战争玩法-大纲.md》。

    private static int warStatus(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        int warring = 0;
        for (Village village : VillageManager.get(world)) {
            int[] targets = village.getWarTargets();
            String line = targets.length == 0
                    ? village.getName() + "：和平（原版发展速度）"
                    : village.getName() + "：交战 " + targets.length + " 方 → "
                    + java.util.Arrays.stream(targets)
                    .mapToObj(id -> VillageManager.get(world).getOrEmpty(id).map(Village::getName).orElse("已消失#" + id))
                    .collect(java.util.stream.Collectors.joining("、"))
                    + "（发展速度 ×" + net.mca.server.world.data.VillageGrowth.speed(village) + "）";
            if (targets.length > 0) {
                warring++;
            }
            success(line, ctx);
        }
        if (warring == 0) {
            success("当前没有任何村庄在交战。用 /mca-admin war declare <村id> 让附近村庄宣战。", ctx);
        }
        return warring;
    }

    /** 宣战：attacker<0 表示"玩家所在（最近）的村庄"。 */
    private static int warDeclareAtPlayer(CommandContext<ServerCommandSource> ctx, int attacker, int defender) {
        ServerWorld world = ctx.getSource().getWorld();
        VillageManager manager = VillageManager.get(world);

        Village attackerVillage;
        Village defenderVillage;
        if (defender < 0) {
            // 表单：/mca-admin war declare <target> —— 由玩家身边最近的村庄宣战。
            // 修复（单参形式永远失败）：原来第二行写的是 manager.getOrEmpty(attacker)，
            // 这里的 attacker 是**方法形参**（单参表单下 = -1），不是 attackerVillage.getId()，
            // 所以 getOrEmpty(-1) 恒为空 → 永远报"找不到村庄"，这条命令完全不可用。
            ServerPlayerEntity player = ctx.getSource().getPlayer();
            attackerVillage = player == null ? null : manager.findNearestVillage(player).orElse(null);
            defenderVillage = attackerVillage == null
                    ? null
                    : manager.getOrEmpty(attackerVillage.getId()).orElse(null);
        } else {
            attackerVillage = manager.getOrEmpty(attacker).orElse(null);
            defenderVillage = manager.getOrEmpty(defender).orElse(null);
        }

        if (attackerVillage == null || defenderVillage == null) {
            fail("找不到村庄（用 /mca-admin listVillages 看 id）。", ctx);
            return 0;
        }
        if (attackerVillage.getId() == defenderVillage.getId()) {
            fail("不能对同一个村庄宣战。", ctx);
            return 0;
        }

        long now = world.getTime();
        attackerVillage.declareWar(defenderVillage.getId(), now);
        defenderVillage.declareWar(attackerVillage.getId(), now);
        attackerVillage.markDirty();
        defenderVillage.markDirty();

        String msg = "【战争】" + attackerVillage.getName() + " 向 " + defenderVillage.getName()
                + " 宣战！双方进入战时状态，人口发展加速。";
        world.getServer().getPlayerManager().broadcast(Text.literal(msg), false);
        net.mca.MCA.LOGGER.info("[MCA/War] {}", msg);
        attackerVillage.getCivilRegistry().ifPresent(r -> r.addText(Text.literal(msg)));
        defenderVillage.getCivilRegistry().ifPresent(r -> r.addText(Text.literal(msg)));
        return 1;
    }

    private static int warPeace(CommandContext<ServerCommandSource> ctx, int villageId) {
        ServerWorld world = ctx.getSource().getWorld();
        VillageManager manager = VillageManager.get(world);

        Village village;
        if (villageId < 0) {
            ServerPlayerEntity player = ctx.getSource().getPlayer();
            village = player == null ? null : manager.findNearestVillage(player).orElse(null);
        } else {
            village = manager.getOrEmpty(villageId).orElse(null);
        }
        if (village == null) {
            fail("找不到村庄（用 /mca-admin listVillages 看 id）。", ctx);
            return 0;
        }
        if (!village.isAtWar()) {
            success(village.getName() + " 本来就没有在打仗。", ctx);
            return 0;
        }
        for (int target : village.getWarTargets()) {
            manager.getOrEmpty(target).ifPresent(other -> {
                other.endWarWith(village.getId());
                other.markDirty();
            });
        }
        village.makePeace();
        String msg = "【战争】" + village.getName() + " 及其对手停火，发展速度回到常态。";
        world.getServer().getPlayerManager().broadcast(Text.literal(msg), false);
        village.getCivilRegistry().ifPresent(r -> r.addText(Text.literal(msg)));
        return 1;
    }

    private static int repairBuildings(CommandContext<ServerCommandSource> ctx) {        ServerWorld world = ctx.getSource().getWorld();
        int columns = net.mca.server.world.data.SaveRepair.repairFloatingBuildings(world);
        int overlaps = net.mca.server.world.data.SaveRepair.countOverlappingBuildings(world);
        success("已修复悬空建筑的地基：" + columns + " 列；仍有重叠建筑 " + overlaps
                + " 对（重叠的请用蓝图「移除建筑」删掉其中一栋）。", ctx);
        return 1;
    }

    /** chs.107：列出每个工地的 cursor / 已放数 / 卡住时长 / 最大放置距离（排查“盖不完”用）。 */
    private static int buildDump(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        for (String line : VillageUpkeep.get(world).buildDumpLines(world)) {
            ctx.getSource().sendFeedback(() -> Text.literal(line), false);
        }
        return 1;
    }

    /** chs.107：撤掉某村全部工地（清记录 + 地皮占位，不拆已放的方块）。 */
    private static int cancelBuild(CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        int id = IntegerArgumentType.getInteger(ctx, "id");
        int n = VillageUpkeep.get(world).cancelBuilds(world, id);
        success("已撤销村 " + id + " 的 " + n + " 个工地（已放方块保留，可重新规划）。", ctx);
        return n;
    }

    private static int listVillages(CommandContext<ServerCommandSource> ctx) {
        for (Village village : VillageManager.get(ctx.getSource().getWorld())) {
            final BlockPos pos = village.getBox().getCenter();
            success(String.format(Locale.ROOT, "%d: %s with %d buildings and %d/%d villager(s)",
                            village.getId(),
                            village.getName(),
                            village.getBuildings().size(),
                            village.getPopulation(),
                            village.getMaxPopulation()
                    ), ctx,
                    new HoverEvent(HoverEvent.Action.SHOW_TEXT, Text.translatable("chat.coordinates.tooltip")),
                    new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/tp @s " + pos.getX() + " ~ " + pos.getZ()));
        }
        return 0;
    }

    private static int assumeNameDead(CommandContext<ServerCommandSource> ctx) {
        String name = StringArgumentType.getString(ctx, "name");
        FamilyTree tree = FamilyTree.get(ctx.getSource().getWorld());
        List<FamilyTreeNode> collect = tree.getAllWithName(name).filter(n -> !n.isDeceased()).toList();
        if (collect.isEmpty()) {
            fail("Villager does not exist.", ctx);
        } else if (collect.size() == 1) {
            collect.get(0).setDeceased(true);
            assumeDead(ctx, collect.get(0).id());
            success("Villager has been marked as deceased", ctx);
        } else {
            fail("Villager not unique, use uuid!", ctx);
        }
        return 0;
    }

    private static int assumeUuidDead(CommandContext<ServerCommandSource> ctx) {
        UUID uuid = UuidArgumentType.getUuid(ctx, "uuid");
        FamilyTree tree = FamilyTree.get(ctx.getSource().getWorld());
        Optional<FamilyTreeNode> node = tree.getOrEmpty(uuid);
        if (node.isPresent()) {
            node.get().setDeceased(true);
            assumeDead(ctx, uuid);
            success("Villager has been marked as deceased", ctx);
        } else {
            fail("Villager does not exist.", ctx);
        }
        return 0;
    }

    private static void assumeDead(CommandContext<ServerCommandSource> ctx, UUID uuid) {
        //remove from villages
        for (Village village : VillageManager.get(ctx.getSource().getWorld())) {
            village.removeResident(uuid);
        }

        //remove spouse too
        FamilyTree tree = FamilyTree.get(ctx.getSource().getWorld());
        Optional<FamilyTreeNode> node = tree.getOrEmpty(uuid);
        node.filter(n -> n.partner() != null).ifPresent(n -> n.updatePartner(null, RelationshipState.WIDOW));

        //remove from player spouse
        ctx.getSource().getWorld().getPlayers().forEach(player -> {
            PlayerSaveData playerData = PlayerSaveData.get(player);
            if (playerData.getPartnerUUID().orElse(Util.NIL_UUID).equals(uuid)) {
                playerData.endRelationShip(RelationshipState.SINGLE);
            }
        });
    }

    private static int removeVillageWithId(CommandContext<ServerCommandSource> ctx) {
        int id = IntegerArgumentType.getInteger(ctx, "id");
        if (VillageManager.get(ctx.getSource().getWorld()).removeVillage(id)) {
            success("Village deleted.", ctx);
        } else {
            fail("Village with this ID does not exist.", ctx);
        }
        return 0;
    }

    private static int convertVanillaVillagers(CommandContext<ServerCommandSource> ctx) {
        int radius = IntegerArgumentType.getInteger(ctx, "radius");
        ServerWorld world = ctx.getSource().getWorld();
        // chs.81：控制台执行（DevBridge 就是以控制台身份跑的）时 getEntity() 为 null，
        // 原来直接 distanceTo(null) → NPE。没有实体就以命令方块/玩家位置为圆心兜底。
        Entity sourceEntity = ctx.getSource().getEntity();
        var center = sourceEntity != null ? sourceEntity.getBlockPos() : BlockPos.ORIGIN;
        // 顺便改成范围查询，不再先把全世界的原版村民都取出来再筛距离
        world.getEntitiesByClass(VillagerEntity.class, new net.minecraft.util.math.Box(center).expand(radius), v -> true)
                .forEach(v -> SpawnQueue.getInstance().convert(v));
        return 0;
    }

    private static int setBuildingType(CommandContext<ServerCommandSource> ctx, String type) {
        PlayerEntity player = ctx.getSource().getPlayer();
        if (player == null) return 0;

        VillageManager villages = VillageManager.get(ctx.getSource().getWorld());
        Optional<Village> village = villages.findNearestVillage(player);

        Optional<Building> building = village.flatMap(v -> v.getBuildings().values().stream().filter((b) ->
                b.containsPos(player.getBlockPos())).findAny());
        if (building.isPresent()) {
            // 清除强制类型（type == null）时要重新判定，绝不能把 null 写进 type 字段
            if (type == null || building.get().getType().equals(type)) {
                building.get().setTypeForced(false);
                building.get().determineType();
            } else {
                building.get().setTypeForced(true);
                building.get().setType(type);
            }
        } else {
            fail(Text.translatable("blueprint.noBuilding").getString(), ctx);
        }
        return 0;
    }

    private static int forceBuildingType(CommandContext<ServerCommandSource> ctx) {
        return setBuildingType(ctx, StringArgumentType.getString(ctx, "type"));
    }

    private static int clearForcedBuildingType(CommandContext<ServerCommandSource> ctx) {
        return setBuildingType(ctx, null);
    }

    private static int removeVillage(CommandContext<ServerCommandSource> ctx) {
        String name = StringArgumentType.getString(ctx, "name");
        List<Village> collect = VillageManager.get(ctx.getSource().getWorld()).findVillages(v -> v.getName().equals(name)).toList();
        if (collect.isEmpty()) {
            fail("No village with this name exists.", ctx);
        } else if (collect.size() > 1) {
            // chs.81：原来这里同时打 "Village deleted." 和 "No village..."，实际什么都没删
            fail("找到 " + collect.size() + " 个同名村庄，请用 removeVillageWithId <id> 指定。", ctx);
        } else if (VillageManager.get(ctx.getSource().getWorld()).removeVillage(collect.get(0).getId())) {
            success("Village deleted.", ctx);
        } else {
            fail("Unknown error.", ctx);
        }
        return 0;
    }

    private static int buildingProcessingRate(CommandContext<ServerCommandSource> ctx) {
        int cooldown = IntegerArgumentType.getInteger(ctx, "cooldown");
        VillageManager.get(ctx.getSource().getWorld()).setBuildingCooldown(cooldown);
        return 0;
    }

    private static int resetPlayerData(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity player = ctx.getSource().getPlayer();
        if (player == null) return 0;
        PlayerSaveData playerData = PlayerSaveData.get(player);
        playerData.reset();
        success("Player data reset.", ctx);
        return 0;
    }

    private static int resetMarriage(CommandContext<ServerCommandSource> ctx) {
        ServerPlayerEntity player = ctx.getSource().getPlayer();
        if (player == null) return 0;
        PlayerSaveData playerData = PlayerSaveData.get(player);
        playerData.endRelationShip(RelationshipState.SINGLE);
        success("Marriage reset.", ctx);
        return 0;
    }

    private static int decrementHearts(CommandContext<ServerCommandSource> ctx) {
        PlayerEntity player = ctx.getSource().getPlayer();
        if (player == null) return 0;
        getLoadedVillagers(ctx).forEach(v -> v.getVillagerBrain().getMemoriesForPlayer(player).modHearts(-10));
        return 0;
    }

    private static int incrementHearts(CommandContext<ServerCommandSource> ctx) {
        PlayerEntity player = ctx.getSource().getPlayer();
        if (player == null) return 0;
        getLoadedVillagers(ctx).forEach(v -> v.getVillagerBrain().getMemoriesForPlayer(player).modHearts(10));
        return 0;
    }

    private static int forceChildGrowth(CommandContext<ServerCommandSource> ctx) {
        getLoadedVillagers(ctx).forEach(v -> v.setBreedingAge(0));
        return 0;
    }

    /** 修复被“抢婚/近亲结婚”弄乱的族谱：把同时是血亲的配偶关系解除。 */
    private static int fixFamilyTree(CommandContext<ServerCommandSource> ctx) {
        FamilyTree tree = FamilyTree.get(ctx.getSource().getWorld());
        int fixed = 0;
        for (FamilyTreeNode node : tree.allNodes()) {
            for (UUID spouse : new ArrayList<>(node.partners())) {
                if (node.isRelative(spouse)) {
                    node.removePartner(spouse);
                    fixed++;
                }
            }
        }
        tree.markDirty();
        success("已清理 " + fixed + " 条血亲配偶关系。", ctx);
        return 0;
    }

    /** 修复旧存档：把加载范围内的 MCA 村民统一重置为成年，解决“全是小孩”的外观问题。 */
    private static int fixAges(CommandContext<ServerCommandSource> ctx) {
        getLoadedVillagers(ctx).forEach(v -> {
            v.setBreedingAge(0);
            v.setAgeState(net.mca.entity.ai.relationship.AgeState.ADULT);
        });
        success("已将附近 MCA 村民重置为成年人。", ctx);
        return 0;
    }

    private static int forceBabyGrowth(CommandContext<ServerCommandSource> ctx) {
        PlayerEntity player = ctx.getSource().getPlayer();
        ItemStack heldStack;
        if (player != null) {
            heldStack = player.getMainHandStack();

            if (heldStack.getItem() instanceof BabyItem) {
                NbtCompound nbt = BabyItem.getBabyNbt(heldStack);
                nbt.putInt("age", Config.getInstance().babyItemGrowUpTime);
                success("Baby is old enough to place now.", ctx);
            } else {
                fail("Hold a baby first.", ctx);
            }
        }
        return 0;
    }

    private static int forceFullHearts(CommandContext<ServerCommandSource> ctx) {
        PlayerEntity player = ctx.getSource().getPlayer();
        if (player != null) {
            getLoadedVillagers(ctx).forEach(v -> {
                v.getVillagerBrain().getMemoriesForPlayer(player).setHearts(1000);
            });
        }
        return 0;
    }

    private static int restoreClearedVillagers(CommandContext<ServerCommandSource> ctx) {
        storedVillagers.forEach(tag ->
                EntityType.getEntityFromNbt(tag, ctx.getSource().getWorld()).ifPresent(v ->
                        ctx.getSource().getWorld().spawnEntity(v)
                )
        );
        storedVillagers.clear();
        success("Restored cleared villagers.", ctx);
        return 0;
    }

    private static ArgumentBuilder<ServerCommandSource, ?> register(String name, Command<ServerCommandSource> cmd) {
        return CommandManager.literal(name).requires(cs -> cs.hasPermissionLevel(2)).executes(cmd);
    }

    private static ArgumentBuilder<ServerCommandSource, ?> register(String name) {
        return CommandManager.literal(name).requires(cs -> cs.hasPermissionLevel(2));
    }

    private static int clearLoadedVillagers(final CommandContext<ServerCommandSource> ctx) {
        storedVillagers.clear();
        getLoadedVillagers(ctx).forEach(v -> {
            NbtCompound tag = new NbtCompound();
            if (v.saveSelfNbt(tag)) {
                storedVillagers.add(tag);
                // 修复（幽灵居民）：discard() 不触发 onDeath，村庄的 residentNames 里会永久留下
                // 这些 UUID → 人口虚高、该村生育/移民被 hasSpace() 永久卡死。
                // 存了 NBT 之后（restoreClearedVillagers 还要用）主动退村。
                v.getResidency().leaveHome();
                v.discard();
            }
        });

        success("Removed loaded villagers.", ctx);
        return 0;
    }

    private static Stream<VillagerEntityMCA> getLoadedVillagers(final CommandContext<ServerCommandSource> ctx) {
        ServerWorld world = ctx.getSource().getWorld();
        return Stream.concat(world.getEntitiesByType(EntitiesMCA.FEMALE_VILLAGER.get(), x -> true).stream(), world.getEntitiesByType(EntitiesMCA.MALE_VILLAGER.get(), x -> true).stream()).map(VillagerEntityMCA.class::cast);
    }

    private static void success(String message, CommandContext<ServerCommandSource> ctx, Object... events) {
        ctx.getSource().sendFeedback(() -> message(message, GREEN, events), true);
    }

    private static void fail(String message, CommandContext<ServerCommandSource> ctx, Object... events) {
        ctx.getSource().sendError(message(message, RED, events));
    }

    private static Text message(String message, Formatting red, Object[] events) {
        MutableText data = Text.literal(message).formatted(red);
        for (Object evt : events) {
            if (evt instanceof ClickEvent clickEvent) {
                data.styled((style -> style.withClickEvent(clickEvent)));
            }
            if (evt instanceof HoverEvent hoverEvent) {
                data.styled((style -> style.withHoverEvent(hoverEvent)));
            }
        }
        return data;
    }

    private static int displayHelp(CommandContext<ServerCommandSource> ctx) {
        Entity player = ctx.getSource().getEntity();
        if (player == null) {
            return 0;
        }

        sendMessage(player, DARK_RED + "--- " + GOLD + "OP COMMANDS" + DARK_RED + " ---");
        sendMessage(player, WHITE + " /mca-admin forceBuildingType id " + GOLD + " - Force a building's type. " + RED + "(Must be a valid building type)");
        sendMessage(player, WHITE + " /mca-admin forceFullHearts " + GOLD + " - Force all hearts on all villagers.");
        sendMessage(player, WHITE + " /mca-admin forceBabyGrowth " + GOLD + " - Force your baby to grow up.");
        sendMessage(player, WHITE + " /mca-admin forceChildGrowth " + GOLD + " - Force nearby children to grow.");
        sendMessage(player, WHITE + " /mca-admin clearLoadedVillagers " + GOLD + " - Clear all loaded villagers. " + RED + "(IRREVERSIBLE)");
        sendMessage(player, WHITE + " /mca-admin restoreClearedVillagers " + GOLD + " - Restores cleared villagers. ");

        sendMessage(player, WHITE + " /mca-admin listVillages " + GOLD + " - Prints a list of all villages.");
        sendMessage(player, WHITE + " /mca-admin removeVillage id" + GOLD + " - Removed a village with given ID.");

        sendMessage(player, WHITE + " /mca-admin convertVanillaVillagers radius" + GOLD + " - Convert vanilla villagers in the given radius");

        sendMessage(player, WHITE + " /mca-admin incrementHearts " + GOLD + " - Increase hearts by 10.");
        sendMessage(player, WHITE + " /mca-admin decrementHearts " + GOLD + " - Decrease hearts by 10.");
        sendMessage(player, WHITE + " /mca-admin resetPlayerData " + GOLD + " - Resets genetics.");
        sendMessage(player, WHITE + " /mca-admin resetMarriage " + GOLD + " - Resets your marriage.");

        sendMessage(player, WHITE + " /mca-admin listVillages " + GOLD + " - List all known villages.");
        sendMessage(player, WHITE + " /mca-admin removeVillage " + GOLD + " - Remove a given village.");

        sendMessage(player, DARK_RED + "--- " + GOLD + "GLOBAL COMMANDS" + DARK_RED + " ---");
        sendMessage(player, WHITE + " /mca-admin help " + GOLD + " - Shows this list of commands.");

        return 0;
    }


    private static void sendMessage(Entity commandSender, String message) {
        commandSender.sendMessage(Text.literal(GOLD + "[MCA] " + RESET + message));
    }
}
