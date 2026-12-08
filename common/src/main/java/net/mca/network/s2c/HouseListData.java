package net.mca.network.s2c;

import net.mca.client.gui.BlueprintScreen;
import net.mca.cobalt.network.Message;
import net.minecraft.client.MinecraftClient;

import java.io.Serial;

/** 村庄蓝图「高级 → 住房设置」用的房屋列表，也是地图页画房屋区域框的数据源。 */
public class HouseListData implements Message {
    @Serial
    private static final long serialVersionUID = -3310558712340491128L;

    /** 每栋房子区域中心（用来回头请求详情）。 */
    public final long[] positions;
    /** 每行显示的文字，比如「7×7×8 · 屋主：王雨桐 · 白名单 2 人」。 */
    public final String[] labels;
    /** 每栋房的屋主 UUID（空串 = 没有屋主），点「屋主」按钮时用来跳转。 */
    public final String[] owners;
    /** 区域最小角（世界坐标 long），蓝图地图页按它画区域框。 */
    public final long[] min;
    /** 区域最大角（世界坐标 long）。 */
    public final long[] max;
    /** 屋主显示名（没屋主时是空串），地图页标在区域框上。 */
    public final String[] ownerNames;
    public final long[] buildingMin;
    public final long[] buildingMax;
    public final long[] buildingPositions;
    public final String[] buildingOwnerNames;
    public final String[][] buildingFamilyNames;
    /** 每栋扫描建筑的建筑类型（house / farm_storage …），公共建筑悬浮时显示村庄名。 */
    public final String[] buildingTypes;
    /** 村庄名字：公共建筑悬浮提示用。 */
    public final String villageName;

    public HouseListData(long[] positions, String[] labels, String[] owners, long[] min, long[] max, String[] ownerNames,
                         long[] buildingMin, long[] buildingMax, long[] buildingPositions,
                         String[] buildingOwnerNames, String[][] buildingFamilyNames,
                         String[] buildingTypes, String villageName) {
        this.positions = positions;
        this.labels = labels;
        this.owners = owners;
        this.min = min;
        this.max = max;
        this.ownerNames = ownerNames;
        this.buildingMin = buildingMin;
        this.buildingMax = buildingMax;
        this.buildingPositions = buildingPositions;
        this.buildingOwnerNames = buildingOwnerNames;
        this.buildingFamilyNames = buildingFamilyNames;
        this.buildingTypes = buildingTypes == null ? new String[0] : buildingTypes;
        this.villageName = villageName == null ? "" : villageName;
    }

    @Override
    public void receive() {
        if (MinecraftClient.getInstance().currentScreen instanceof BlueprintScreen screen) {
            screen.setHouseList(positions, labels, owners, min, max, ownerNames, buildingMin, buildingMax,
                    buildingPositions, buildingOwnerNames, buildingFamilyNames, buildingTypes, villageName);
        }
    }
}
