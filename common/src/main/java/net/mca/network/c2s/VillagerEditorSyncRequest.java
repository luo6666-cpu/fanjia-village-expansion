package net.mca.network.c2s;

import net.mca.MCA;
import net.mca.cobalt.network.Message;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.VillagerLike;
import net.mca.entity.ai.relationship.Gender;
import net.mca.network.NbtDataMessage;
import net.mca.network.s2c.PlayerDataMessage;
import net.mca.resources.ClothingList;
import net.mca.resources.HairList;
import net.mca.server.world.data.FamilyTree;
import net.mca.server.world.data.FamilyTreeNode;
import net.mca.server.world.data.PlayerSaveData;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.Registries;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.village.VillagerProfession;

import java.io.Serial;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

public class VillagerEditorSyncRequest extends NbtDataMessage implements Message {
    @Serial
    private static final long serialVersionUID = -5581564927127176555L;

    private final String command;
    private final UUID uuid;

    public VillagerEditorSyncRequest(String command, UUID uuid, NbtCompound data) {
        super(data);
        this.command = command;
        this.uuid = uuid;
    }

    private void setHair(ServerPlayerEntity player, Entity entity) {
        NbtCompound villagerData = GetVillagerRequest.getVillagerData(entity);
        if (villagerData != null) {
            // fetch hair
            String hair;
            if (getData().contains("offset")) {
                hair = HairList.getInstance().getPool(getGender(villagerData)).pickNext(villagerData.getString("hair"), getData().getInt("offset"));
            } else {
                hair = HairList.getInstance().getPool(getGender(villagerData)).pickOne();
            }

            // set
            villagerData.putString("hair", hair);
            saveEntity(player, entity, villagerData);
        }
    }

    private void setClothing(ServerPlayerEntity player, Entity entity) {
        NbtCompound villagerData = GetVillagerRequest.getVillagerData(entity);
        if (villagerData != null) {
            String clothes = "mca:missing";
            if (entity instanceof PlayerEntity) {
                if (getData().contains("offset")) {
                    clothes = ClothingList.getInstance().getPool(getGender(villagerData), VillagerProfession.NONE).pickNext(villagerData.getString("clothes"), getData().getInt("offset"));
                } else {
                    clothes = ClothingList.getInstance().getPool(getGender(villagerData), VillagerProfession.NONE).pickOne();
                }
            } else if (entity instanceof VillagerLike<?> villager) {
                if (getData().contains("offset")) {
                    clothes = ClothingList.getInstance().getPool(villager).pickNext(villager.getClothes(), getData().getInt("offset"));
                } else {
                    clothes = ClothingList.getInstance().getPool(villager).pickOne();
                }
            }
            villagerData.putString("clothes", clothes);
            saveEntity(player, entity, villagerData);
        }
    }

    /** 编辑器物品允许的最大作用距离（格）。 */
    private static final double MAX_EDIT_DISTANCE = 16.0;

    /** 玩家有没有资格用编辑器改这个实体：OP、或者手上真的拿着村民编辑器。 */
    private static boolean mayEdit(ServerPlayerEntity player, Entity entity) {
        if (player.hasPermissionLevel(2)) {
            return true;
        }
        return isHoldingEditor(player)
                && entity.getBlockPos().isWithinDistance(player.getBlockPos(), MAX_EDIT_DISTANCE);
    }

    private static boolean isHoldingEditor(ServerPlayerEntity player) {
        return player.getMainHandStack().isOf(net.mca.item.ItemsMCA.VILLAGER_EDITOR.get())
                || player.getOffHandStack().isOf(net.mca.item.ItemsMCA.VILLAGER_EDITOR.get());
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        Entity entity = player.getServerWorld().getEntity(uuid);
        if (entity == null || getData() == null) {
            return;
        }
        // chs.81：这里原来对 uuid 完全不设限 —— 任何客户端都能改**别的玩家**的外观数据
        // （saveEntity 的 ServerPlayerEntity 分支）以及任意村民的名字/职业/族谱。
        // 现在：改玩家数据只能改自己（OP 除外）。
        if (entity instanceof ServerPlayerEntity && !C2SPermissions.canEditPlayer(player, entity)) {
            player.sendMessage(Text.translatable("gui.mca.house_region.nopermission"), true);
            return;
        }
        // 修复（越权）：原来只拦「改别的玩家」，**村民分支完全放行** ——
        // 任何客户端都能对全服任意村民 writeCustomDataFromNbt(自己的 NBT)：
        // 把好感记忆写成 1000 直接绕过求婚/生育门槛、改年龄/性别/职业、污染全局族谱。
        // 正常玩法是「手持村民编辑器右键村民」才打开界面，所以这里要求：
        // 要么是 OP，要么手上真的拿着编辑器且目标在 16 格内。
        if (!(entity instanceof ServerPlayerEntity) && !mayEdit(player, entity)) {
            player.sendMessage(Text.translatable("gui.mca.house_region.nopermission"), true);
            return;
        }
        // 修复（崩服）：客户端可以把 clothes / hair 写成任意字符串，
        // readCustomDataFromNbt → validateClothes → new Identifier(非法串) 抛 InvalidIdentifierException，
        // 这条异常在 netty 主线程上没人接，直接把服务端打崩。这里在进实体之前就做语法校验。
        NbtCompound data = getData();
        for (String key : new String[]{"clothes", "hair"}) {
            if (data.contains(key) && net.minecraft.util.Identifier.tryParse(data.getString(key)) == null) {
                player.sendMessage(Text.translatable("gui.mca.house_region.nopermission"), true);
                return;
            }
        }
        switch (command) {
            case "hair":
                setHair(player, entity);
                break;
            case "clothing":
                setClothing(player, entity);
                break;
            case "gender":
                setHair(player, entity);
                setClothing(player, entity);
                break;
            case "sync":
                saveEntity(player, entity, getData());
                break;
            case "profession":
                if (entity instanceof VillagerEntityMCA villager) {
                    // chs.81：客户端字符串直接 new Identifier 会抛 InvalidIdentifierException 打崩服务端线程
                    Identifier professionId = Identifier.tryParse(getData().getString("profession"));
                    VillagerProfession profession = professionId == null
                            ? VillagerProfession.NONE
                            : Registries.VILLAGER_PROFESSION.get(professionId);
                    villager.setProfession(profession);
                }
                break;
            default:
                break;
        }
    }

    private void saveEntity(ServerPlayerEntity player, Entity entity, NbtCompound villagerData) {
        if (entity instanceof ServerPlayerEntity serverPlayer) {
            PlayerSaveData data = PlayerSaveData.get(serverPlayer);
            data.setEntityData(villagerData);
            data.setEntityDataSet(true);
            syncFamilyTree(player, entity, villagerData);

            //also update players
            serverPlayer.getServerWorld().getPlayers().forEach(p -> NetworkHandler.sendToPlayer(new PlayerDataMessage(player.getUuid(), villagerData), p));
        } else if (entity instanceof VillagerLike) {
            // 客户端副本可能是新建的临时实体，衣着/发型是空的；别把服务端好好的外观覆盖成空
            if (entity instanceof VillagerLike<?> like) {
                String clothes = villagerData.getString("clothes");
                if (MCA.isBlankString(clothes) || "mca:missing".equals(clothes)) {
                    villagerData.putString("clothes", like.getClothes());
                }
                String hair = villagerData.getString("hair");
                if (MCA.isBlankString(hair) || "mca:missing".equals(hair)) {
                    villagerData.putString("hair", like.getHair());
                }
            }
            ((LivingEntity)entity).readCustomDataFromNbt(villagerData);
            entity.calculateDimensions();
            syncFamilyTree(player, entity, villagerData);

            if (entity instanceof VillagerEntityMCA villager) {
                villager.getResidency().getHomeVillage().ifPresent(b -> b.updateResident(villager));
            }
        }
    }

    private Gender getGender(NbtCompound villagerData) {
        return Gender.byId(villagerData.getInt("gender"));
    }

    private Optional<FamilyTreeNode> getFamilyNode(ServerPlayerEntity player, FamilyTree tree, String name, Gender gender) {
        try {
            UUID uuid = UUID.fromString(name);
            Optional<FamilyTreeNode> node = tree.getOrEmpty(uuid);
            if (node.isPresent()) {
                player.sendMessage(Text.translatable("gui.villager_editor.uuid_known", name, node.get().getName()), true);
                return node;
            } else {
                player.sendMessage(Text.translatable("gui.villager_editor.uuid_unknown", name).formatted(Formatting.RED), true);
                return Optional.empty();
            }
        } catch (IllegalArgumentException exception) {
            List<FamilyTreeNode> nodes = tree.getAllWithName(name).toList();
            if (nodes.isEmpty()) {
                //create a new entry
                player.sendMessage(Text.translatable("gui.villager_editor.name_created", name).formatted(Formatting.YELLOW), true);
                return Optional.of(tree.getOrCreate(UUID.randomUUID(), name, gender));
            } else {
                if (nodes.size() > 1) {
                    player.sendMessage(Text.translatable("gui.villager_editor.name_not_unique", name).formatted(Formatting.RED), true);

                    String uuids = nodes.stream().map(FamilyTreeNode::id).map(UUID::toString).collect(Collectors.joining(", "));
                    player.sendMessage(Text.translatable("gui.villager_editor.list_of_ids", uuids), false);
                } else {
                    player.sendMessage(Text.translatable("gui.villager_editor.name_unique", name), true);
                }

                return Optional.ofNullable(nodes.get(0));
            }
        }
    }

    private void syncFamilyTree(ServerPlayerEntity player, Entity entity, NbtCompound villagerData) {
        FamilyTree tree = FamilyTree.get((ServerWorld)entity.getWorld());
        FamilyTreeNode entry = tree.getOrCreate(entity);
        entry.setGender(getGender(getData()));
        entry.setName(getData().getString("villagerName"));

        if (villagerData.contains("tree_father_new")) {
            String name = villagerData.getString("tree_father_new");
            if (MCA.isBlankString(name)) {
                entry.removeFather();
            } else {
                getFamilyNode(player, tree, name, Gender.MALE).ifPresent(entry::setFather);
            }
        }

        if (villagerData.contains("tree_mother_new")) {
            String name = villagerData.getString("tree_mother_new");
            if (MCA.isBlankString(name)) {
                entry.removeMother();
            } else {
                getFamilyNode(player, tree, name, Gender.FEMALE).ifPresent(entry::setMother);
            }
        }

        if (villagerData.contains("tree_spouse_new")) {
            String name = villagerData.getString("tree_spouse_new");
            if (MCA.isBlankString(name)) {
                Optional.of(entry.partner()).flatMap(tree::getOrEmpty).ifPresent(node -> node.updatePartner(null, null));
                entry.updatePartner(null, null);
            } else {
                getFamilyNode(player, tree, name, entry.gender().opposite()).ifPresent(node -> {
                    entry.updatePartner(node);
                    node.updatePartner(entry);
                });
            }
        }
    }
}
