package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.entity.VillagerEntityMCA;
import net.mca.network.s2c.OpenGuiRequest;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

import java.io.Serial;
import java.util.UUID;

/** 客户端：直接打开某个村民的编辑器（住房列表里点「屋主」用）。 */
public class OpenVillagerEditorRequest implements Message {
    @Serial
    private static final long serialVersionUID = -5518821004731255215L;

    private final String uuid;

    public OpenVillagerEditorRequest(String uuid) {
        this.uuid = uuid;
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        UUID id;
        try {
            id = UUID.fromString(uuid);
        } catch (IllegalArgumentException e) {
            return;
        }

        if (player.getServerWorld().getEntity(id) instanceof VillagerEntityMCA villager) {
            NetworkHandler.sendToPlayer(new OpenGuiRequest(OpenGuiRequest.Type.VILLAGER_EDITOR, villager), player);
        } else {
            player.sendMessage(Text.translatable("item.mca.house_marker.missing_villager"), true);
        }
    }
}
