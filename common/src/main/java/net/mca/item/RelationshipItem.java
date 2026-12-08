package net.mca.item;

import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.Memories;
import net.mca.server.world.data.FamilyTreeNode;
import net.minecraft.server.network.ServerPlayerEntity;

import java.util.ArrayList;
import java.util.UUID;

/**
 * 花束 / 订婚戒指 / 结婚戒指的公共入口（chs.42 重写拦截规则）。
 *
 * 只拦两件事：
 * 1. 婴儿（不能求婚）；
 * 2. **这个村民已经和本人结过婚**（重复求婚没意义；多配偶时只查“和本人”那一段）。
 * 另外保留好感度门槛（花束 10 / 订婚 50 / 结婚 100）。
 *
 * 全部放行的：对方已婚（和别的村民或玩家）、对方已订婚/已承诺、玩家自己已婚（多配偶）、
 * 族谱里有血缘（亲戚可婚）。抢婚时会先把对方**全部**旧关系解除干净并记入“前配偶”。
 */
public abstract class RelationshipItem extends TooltippedItem implements SpecialCaseGift {
    public RelationshipItem(Settings properties) {
        super(properties);
    }

    abstract int getHeartsRequired();

    @Override
    public boolean handle(ServerPlayerEntity player, VillagerEntityMCA villager) {
        // chs.105：以 ageState 为准（isBaby() 看 breedingAge，旧档里可能已经是 0 → 小孩也能求婚）
        if (villager.getAgeState() != net.mca.entity.ai.relationship.AgeState.ADULT) {
            villager.sendChatMessage(player, "interaction.relationship.fail.isbaby");
            // 光靠村民的台词看不出原因：补一条系统提示（“爷爷却还是小孩”这种年龄数据矛盾就是卡在这）
            player.sendMessage(net.minecraft.text.Text.translatable("interaction.relationship.fail.notadult"), true);
            return true;
        }

        FamilyTreeNode node = villager.getRelationships().getFamilyEntry();

        // 只拦“已经和本人结过婚”：查 partners 列表（多配偶下 partner() 只指向最近一位，用它判会误伤）
        if (villager.getRelationships().isMarried() && node.partners().contains(player.getUuid())) {
            villager.sendChatMessage(player, "interaction.relationship.fail.marriedtogiver");
            return true;
        }

        // 好感度门槛：花束 10 / 订婚 50 / 结婚 100（Config）。
        // 必须放在解除对方旧关系之前：先退婚再发现好感不够，等于白拆人家一桩婚事。
        Memories memory = villager.getVillagerBrain().getMemoriesForPlayer(player);
        if (memory.getHearts() < getHeartsRequired()) {
            villager.sendChatMessage(player, "interaction.relationship.fail.lowhearts");
            return true;
        }

        // 对方已婚 / 已订婚 / 已承诺：抢婚——逐个解除全部旧关系（双向清理、记入前配偶），
        // 不留下“状态不是 SINGLE 但 partner 已换人”的脏数据。
        if (villager.getRelationships().isMarried()
                || villager.getRelationships().isEngaged()
                || villager.getRelationships().isPromised()) {
            for (UUID old : new ArrayList<>(node.partners())) {
                node.removePartner(old);
            }
        }
        return false;
    }
}
