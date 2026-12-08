package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.resources.data.skin.Clothing;
import net.mca.resources.data.skin.Hair;
import net.mca.resources.data.skin.SkinListEntry;
import net.mca.server.world.data.CustomClothingManager;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.Serial;

public class AddCustomClothingMessage implements Message {
    @Serial
    private static final long serialVersionUID = 4620788389788045910L;

    final SkinListEntry entry;

    public AddCustomClothingMessage(SkinListEntry entry) {
        this.entry = entry;
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        // 修复（越权）：原来零校验 —— 任何玩家都能往**全服共享**的皮肤库里塞条目，
        // markDirty() 还会给所有在线玩家广播一次 CustomSkinsChangedMessage（单客户端连发即刷屏）。
        // 客户端的门禁（SkinLibraryScreen.isOp()）只负责隐藏按钮，服务端必须自己再判一次。
        if (!mayChangeSkinLibrary(player)) {
            return;
        }
        if (entry instanceof Clothing clothing) {
            CustomClothingManager.getClothing().addEntry(entry.getIdentifier(), clothing);
        } else if (entry instanceof Hair hair) {
            CustomClothingManager.getHair().addEntry(entry.getIdentifier(), hair);
        }
    }

    /** 能不能改全服皮肤库：OP，或者服主显式开了"人人可加"。 */
    static boolean mayChangeSkinLibrary(net.minecraft.server.network.ServerPlayerEntity player) {
        return player.hasPermissionLevel(2)
                || net.mca.Config.getServerConfig().allowEveryoneToAddContentGlobally;
    }
}
