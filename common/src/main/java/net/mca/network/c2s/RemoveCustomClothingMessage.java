package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.server.world.data.CustomClothingManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;

import java.io.Serial;

public class RemoveCustomClothingMessage implements Message {
    @Serial
    private static final long serialVersionUID = 8751716740579401345L;

    final Type type;
    final String identifier;

    public RemoveCustomClothingMessage(Type type, Identifier identifier) {
        this.type = type;
        this.identifier = String.valueOf(identifier);
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        // 修复（越权）：原来零校验 —— 任何玩家都能删掉服务器共享的自定义服装/发型条目，
        // 还会触发一次全服广播。删比加破坏性更大，必须和加一样要求权限。
        if (!AddCustomClothingMessage.mayChangeSkinLibrary(player)) {
            return;
        }
        if (type == Type.CLOTHING) {
            CustomClothingManager.getClothing().removeEntry(identifier);
        } else if (type == Type.HAIR) {
            CustomClothingManager.getHair().removeEntry(identifier);
        }
    }

    public enum Type {
        CLOTHING,
        HAIR
    }
}
