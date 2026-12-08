package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.Serial;

public class SaveVillageMessage implements Message {
    @Serial
    private static final long serialVersionUID = -4830365225086158551L;

    private final int id;
    private final float taxes;
    private final float populationThreshold;
    private final float marriageThreshold;

    public SaveVillageMessage(Village village) {
        this.id = village.getId();
        this.taxes = village.getTaxes();
        this.populationThreshold = village.getPopulationThreshold();
        this.marriageThreshold = village.getMarriageThreshold();
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        // chs.81：原来没有权限校验，任何客户端都能改任意村的税率/门槛。
        Village village = VillageManager.get(player.getServerWorld()).getOrEmpty(id).orElse(null);
        if (village == null) {
            return;
        }
        if (!C2SPermissions.canEditVillage(player, village)) {
            player.sendMessage(net.minecraft.text.Text.translatable("gui.mca.house_region.nopermission"), true);
            return;
        }
        // 顺手夹紧范围：负税率/NaN 会把经济结算算成死循环或负库存
        if (!Float.isFinite(taxes) || !Float.isFinite(populationThreshold) || !Float.isFinite(marriageThreshold)) {
            return;
        }
        village.setTaxes(Math.max(0.0f, Math.min(1.0f, taxes)));
        village.setPopulationThreshold(Math.max(0.0f, populationThreshold));
        village.setMarriageThreshold(Math.max(0.0f, marriageThreshold));
    }
}
