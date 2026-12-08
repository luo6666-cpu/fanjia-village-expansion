package net.mca.network.s2c;

import net.mca.ClientProxy;
import net.mca.cobalt.network.Message;

import java.io.Serial;

/**
 * chs.180：村庄蓝图「工地」页的数据 —— 正在施工的工地列表（位置/类型/进度/是否停工）。
 */
public class BuildListData implements Message {
    @Serial
    private static final long serialVersionUID = 4481200351773120978L; // chs.204：新增 waitTicks 字段

    /** 工地原点（BlockPos.asLong()），所有操作都用它做标识。 */
    public final long[] origins;
    /** 建筑类型（house / library / blacksmith …）。 */
    public final String[] types;
    /** 已放方块数。 */
    public final int[] placed;
    /** 总方块数。 */
    public final int[] total;
    /** 是否被玩家停工。 */
    public final boolean[] paused;
    /** 当前建造工名字（空串 = 没人在建）。 */
    public final String[] builders;
    /** 工地占地范围（地图上画框、点击命中用）。 */
    public final int[] minX;
    public final int[] minZ;
    public final int[] maxX;
    public final int[] maxZ;
    /** chs.204：缺料等待 tick 数（0 = 不缺料），蓝图界面按它标红。 */
    public final int[] waitTicks;

    public BuildListData(long[] origins, String[] types, int[] placed, int[] total, boolean[] paused, String[] builders,
                         int[] minX, int[] minZ, int[] maxX, int[] maxZ, int[] waitTicks) {
        this.minX = minX;
        this.minZ = minZ;
        this.maxX = maxX;
        this.maxZ = maxZ;
        this.origins = origins;
        this.types = types;
        this.placed = placed;
        this.total = total;
        this.paused = paused;
        this.builders = builders;
        this.waitTicks = waitTicks;
    }

    @Override
    public void receive() {
        ClientProxy.getNetworkHandler().handleBuildList(this);
    }
}
