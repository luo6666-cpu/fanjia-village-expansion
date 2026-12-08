package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.Serial;

public class RenameVillageMessage implements Message {
    @Serial
    private static final long serialVersionUID = -7194992618247743620L;

    private final int id;
    private final String name;

    public RenameVillageMessage(int id, String name) {
        this.id = id;
        this.name = name;
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        // chs.81：原来没有权限校验，任何客户端都能改任意村的名字。
        Village village = VillageManager.get(player.getServerWorld()).getOrEmpty(id).orElse(null);
        if (village == null) {
            return;
        }
        if (!C2SPermissions.canEditVillage(player, village)) {
            player.sendMessage(net.minecraft.text.Text.translatable("gui.mca.house_region.nopermission"), true);
            return;
        }
        if (name == null || name.isBlank() || name.length() > 48) {
            return;
        }
        village.setName(name.strip());
    }
}
