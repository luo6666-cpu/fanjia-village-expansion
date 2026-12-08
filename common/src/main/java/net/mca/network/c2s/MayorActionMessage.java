package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.entity.VillagerEntityMCA;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.village.VillagerProfession;

import java.io.Serial;
import java.util.UUID;

/** Player-mayor controls. The server rechecks mayor status, village membership and target on every action. */
public class MayorActionMessage implements Message {
    @Serial private static final long serialVersionUID = 6413377819237051021L;
    public enum Action { ASSIGN_JOB, PUBLISH_BUILDING_TASK, PUBLISH_GATHER_TASK, PUBLISH_FARMLAND_TASK }
    private final Action action;
    private final String target;
    private final String value;

    public MayorActionMessage(Action action, String target, String value) {
        this.action = action;
        this.target = target;
        this.value = value;
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        Village village = VillageManager.get(player.getServerWorld()).findNearestVillage(player).orElse(null);
        if (village == null || !village.isMayor(player)) {
            player.sendMessage(Text.literal("只有本村村长可以执行此操作。"), true);
            return;
        }
        if (action == Action.ASSIGN_JOB) {
            UUID id;
            try { id = UUID.fromString(target); } catch (RuntimeException e) { return; }
            Entity entity = player.getServerWorld().getEntity(id);
            net.minecraft.util.Identifier professionId = value == null ? null
                    : net.minecraft.util.Identifier.tryParse(value);
            VillagerProfession profession = professionId == null ? null
                    : net.minecraft.registry.Registries.VILLAGER_PROFESSION.get(professionId);
            if (!(entity instanceof VillagerEntityMCA villager) || !village.hasResident(id)
                    || !villager.isAlive() || villager.isBaby()
                    || profession == null || profession == VillagerProfession.NITWIT) {
                player.sendMessage(Text.literal("目标村民不可设置该职业。"), true);
                return;
            }
            villager.setVillagerData(villager.getVillagerData().withProfession(profession).withLevel(1));
            villager.setOffers(null);
            villager.getOffers();
            villager.reinitializeBrain(player.getServerWorld());
            village.setMayorAssignedJob(villager.getUuid(), true);
            player.sendMessage(Text.literal("已为 " + villager.getName().getString() + " 设置职业。"), true);
            return;
        }
        if (action == Action.PUBLISH_BUILDING_TASK) {
            if (value == null || !net.mca.resources.BuildingTypes.getInstance().getServerBuildingTypes().containsKey(value)
                    || value.equals("house")) {
                player.sendMessage(Text.literal("建筑类型无效。"), true);
                return;
            }
            if (village.publishBuildingTask(value)) {
                player.sendMessage(Text.literal("已发布村庄建筑任务：" + Text.translatable("buildingType." + value).getString()
                        + "。村民施工队列将派员完成。"), true);
            } else {
                player.sendMessage(Text.literal("该建筑已存在或已有同类任务。"), true);
            }
            return;
        }
        if (action == Action.PUBLISH_GATHER_TASK) {
            if (value == null || !value.matches("[a-z0-9_]+:[a-z0-9_/]+")) {
                player.sendMessage(Text.literal("采集物品 ID 无效。"), true);
                return;
            }
            var item = net.minecraft.registry.Registries.ITEM.get(net.minecraft.util.Identifier.tryParse(value));
            boolean supported = item == net.minecraft.item.Items.WHEAT || item == net.minecraft.item.Items.CARROT
                    || item == net.minecraft.item.Items.POTATO || item == net.minecraft.item.Items.COAL
                    || item == net.minecraft.item.Items.RAW_IRON || item == net.minecraft.item.Items.RAW_COPPER;
            if (!supported || !village.publishWorkTask("gather:" + value)) {
                player.sendMessage(Text.literal("无法发布该采集任务。"), true);
                return;
            }
            player.sendMessage(Text.literal("已发布采集任务：" + item.getName().getString() + "。"), true);
            return;
        }
        if (action == Action.PUBLISH_FARMLAND_TASK) {
            player.sendMessage(village.publishWorkTask("farmland")
                    ? Text.literal("已发布开垦任务。村民会寻找合规的近水耕地。")
                    : Text.literal("开垦任务已在队列中。"), true);
        }
    }
}
