package net.mca.item;

import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.world.World;

/**
 * 身份牌：右键查看自己在当前村庄的身份（村长 / 村民 / 外来人）和村长是谁。
 * 村长身份由投票自动产生，见 VillageUpkeep.updateVillageHeads。
 */
public class VillageBadgeItem extends TooltippedItem {
    public VillageBadgeItem(Settings properties) {
        super(properties);
    }

    @Override
    public TypedActionResult<ItemStack> use(World world, PlayerEntity player, Hand hand) {
        ItemStack stack = player.getStackInHand(hand);
        if (world instanceof ServerWorld serverWorld && player instanceof ServerPlayerEntity serverPlayer) {
            Village village = VillageManager.get(serverWorld).findNearestVillage(serverPlayer).orElse(null);
            if (village == null) {
                serverPlayer.sendMessage(Text.translatable("item.mca.village_badge.none"), true);
                return TypedActionResult.success(stack);
            }

            boolean isMayor = village.isMayor(serverPlayer);
            boolean isResident = village.hasResident(serverPlayer.getUuid());
            String identityKey = isMayor ? "item.mca.village_badge.mayor"
                    : isResident ? "item.mca.village_badge.resident"
                    : "item.mca.village_badge.visitor";

            serverPlayer.sendMessage(Text.translatable("item.mca.village_badge.info", village.getName(),
                    Text.translatable(identityKey).formatted(isMayor ? Formatting.GOLD : Formatting.WHITE)), false);

            MutableText mayorLine = village.getMayor()
                    .map(uuid -> {
                        var mayor = serverWorld.getServer().getPlayerManager().getPlayer(uuid);
                        return Text.translatable("item.mca.village_badge.mayor_named",
                                mayor == null ? uuid.toString().substring(0, 8) : mayor.getName().getString());
                    })
                    .orElse(Text.translatable("item.mca.village_badge.no_mayor"));
            serverPlayer.sendMessage(mayorLine.formatted(Formatting.GRAY), false);

            serverPlayer.sendMessage(Text.translatable("item.mca.village_badge.population",
                    village.getPopulation(), village.getResidents(serverWorld).size()).formatted(Formatting.DARK_GRAY), false);
        }
        return TypedActionResult.success(stack);
    }
}
