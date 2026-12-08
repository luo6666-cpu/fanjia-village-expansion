package net.mca.server.world.data;

import net.mca.util.NbtHelper;
import net.mca.util.WorldUtils;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtString;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.world.PersistentState;

import java.util.LinkedList;
import java.util.List;

public class CivilRegistryManager extends PersistentState {
    private final LinkedList<Text> entries = new LinkedList<>();

    public static CivilRegistryManager get(ServerWorld world, Village village) {
        // chs.113 修复：village id 是按维度各自从 0 递增的，原来 dataId 只带 id，
        // 主世界 id=0 和下界 id=0 会共用同一份编年史。主世界保留旧 id 以兼容老存档。
        String dataId;
        if (world.getRegistryKey() == net.minecraft.world.World.OVERWORLD) {
            dataId = "mca_civil_registry_" + village.getId();
        } else {
            dataId = "mca_civil_registry_"
                    + world.getRegistryKey().getValue().toString().replace(':', '_')
                    + "_" + village.getId();
        }
        return WorldUtils.loadData(world.getServer().getOverworld(), CivilRegistryManager::new, CivilRegistryManager::new, dataId);
    }

    CivilRegistryManager(ServerWorld world) {

    }

    CivilRegistryManager(NbtCompound nbt) {
        entries.addAll(NbtHelper.toList(nbt.get("entries"), element -> Text.Serializer.fromJson(element.asString())));
    }

    @Override
    public NbtCompound writeNbt(NbtCompound nbt) {
        NbtList elements = NbtHelper.fromList(entries, a -> NbtString.of(Text.Serializer.toJson(a)));
        NbtCompound compound = new NbtCompound();
        compound.put("entries", elements);
        return compound;
    }

    public void addText(Text text) {
        entries.addFirst(text);
        markDirty();
    }

    public List<Text> getPage(int from, int to) {
        // chs.113 修复：from 来自客户端包，负数会让 subList 抛 IndexOutOfBoundsException 崩服
        int size = entries.size();
        int safeFrom = Math.max(0, Math.min(from, size));
        int safeTo = Math.max(safeFrom, Math.min(to, size));
        // 单页上限，避免一次请求把整本编年史全塞进一个包
        safeTo = Math.min(safeTo, safeFrom + 64);
        return safeTo <= safeFrom ? List.of() : entries.subList(safeFrom, safeTo);
    }
}
