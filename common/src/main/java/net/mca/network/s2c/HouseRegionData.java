package net.mca.network.s2c;

import net.mca.client.gui.HouseRegionScreen;
import net.mca.cobalt.network.Message;
import net.minecraft.client.MinecraftClient;

import java.io.Serial;

/**
 * 打开「房屋设置」界面：区域范围 + 主人 + 白名单/黑名单模式 + 村里每个村民的身份与是否在名单里。
 */
public class HouseRegionData implements Message {
    @Serial
    private static final long serialVersionUID = 4839271651023148851L;

    public final long min;
    public final long max;
    public final String[] uuids;
    public final String[] names;
    public final String[] professionKeys;
    /** 每行是不是“在名单里”（白名单=允许，黑名单=禁止）。 */
    public final boolean[] listed;
    /** 这个村民是不是已经有房子了（有房子的不能选为住户）。 */
    public final boolean[] hasHome;
    /** chs.45：这个村民有没有「房主资格」（未成年、或配偶住在别处的人没有资格当房主）。 */
    public final boolean[] eligibleOwner;
    /** 这个村民的床就在本区域内（已经住在这里，可以直接设为房主）。 */
    public final boolean[] bedHere;
    /** 屋主 UUID，没有就是空串。 */
    public final String owner;
    /** true = 黑名单模式。 */
    public final boolean blacklist;
    /** 请求者能不能改（村长 / 管理员 / 村子还没村长）。 */
    public final boolean editable;
    /** chs.71：这栋房的建筑类型（空串 = 未识别）。 */
    public final String buildingType;
    /** 家属（床就在这栋房里的人），只读展示：家属能进出，但没有房权。 */
    public final String[] familyNames;

    public HouseRegionData(long min, long max, String[] uuids, String[] names, String[] professionKeys,
                           boolean[] listed, boolean[] hasHome, boolean[] eligibleOwner, boolean[] bedHere,
                           String owner, boolean blacklist, boolean editable, String buildingType, String[] familyNames) {
        this.min = min;
        this.max = max;
        this.uuids = uuids;
        this.names = names;
        this.professionKeys = professionKeys;
        this.listed = listed;
        this.hasHome = hasHome;
        this.eligibleOwner = eligibleOwner;
        this.bedHere = bedHere;
        this.owner = owner == null ? "" : owner;
        this.blacklist = blacklist;
        this.editable = editable;
        this.buildingType = buildingType == null ? "" : buildingType;
        this.familyNames = familyNames == null ? new String[0] : familyNames;
    }

    @Override
    public void receive() {
        MinecraftClient.getInstance().setScreen(new HouseRegionScreen(this));
    }
}
