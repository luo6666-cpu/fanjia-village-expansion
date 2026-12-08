package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.server.world.data.Building;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

import java.io.Serial;
import java.util.Locale;
import java.util.Optional;

public class ReportBuildingMessage implements Message {
    @Serial
    private static final long serialVersionUID = 3510050513221709603L;

    private final Action action;
    private final String data;

    public ReportBuildingMessage(Action action, String data) {
        this.action = action;
        this.data = data;
    }

    public ReportBuildingMessage(Action action) {
        this(action, null);
    }

    /** 扫描类动作的最小间隔（毫秒）：processBuilding 是洪水填充全量扫描，别让一个客户端连点刷爆主线程。 */
    private static final long SCAN_COOLDOWN_MS = 1500L;
    private static final java.util.Map<java.util.UUID, Long> LAST_SCAN = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public void receive(ServerPlayerEntity player) {
        // chs.113 修复：action 是客户端可控字段，null 会让下面的 switch 抛 NPE 崩服
        if (action == null) {
            return;
        }
        VillageManager villages = VillageManager.get(player.getServerWorld());
        // chs.81：破坏性动作（删建筑 / 强改类型 / 全量重扫）原来没有任何校验：
        // 任何客户端都能删别人村的建筑，或反复触发全量重扫当 DoS 用。这里按"村长或 OP"把关。
        if (action == Action.REMOVE || action == Action.FORCE_TYPE || action == Action.FULL_SCAN) {
            if (!C2SPermissions.canManageVillageAt(player, player.getBlockPos())) {
                player.sendMessage(Text.translatable("gui.mca.house_region.nopermission"), true);
                return;
            }
        } else if (action == Action.AUTO_SCAN) {
            // chs.113：AUTO_SCAN 是村庄级持久开关，原来谁都能翻转。村长/OP 才能改；单人世界放行（房主即管理者）。
            if (!C2SPermissions.canManageVillageAt(player, player.getBlockPos()) && !isSinglePlayer(player)) {
                player.sendMessage(Text.translatable("gui.mca.house_region.nopermission"), true);
                return;
            }
        } else {
            // ADD / ADD_ROOM 是正常玩法动作（扫描玩家脚下的建筑），保持放行；
            // chs.113：只加一个频率限制，避免被连点刷成全量扫描 DoS。
            long now = System.currentTimeMillis();
            Long last = LAST_SCAN.get(player.getUuid());
            if (last != null && now - last < SCAN_COOLDOWN_MS) {
                return;
            }
            LAST_SCAN.put(player.getUuid(), now);
        }
        switch (action) {
            case ADD, ADD_ROOM -> {
                Building.validationResult result = villages.processBuilding(player.getBlockPos(), true, action == Action.ADD_ROOM);
                player.sendMessage(Text.translatable("blueprint.scan." + result.name().toLowerCase(Locale.ENGLISH)), true);
            }
            case AUTO_SCAN -> villages.findNearestVillage(player).ifPresent(Village::toggleAutoScan);
            case FULL_SCAN -> villages.findNearestVillage(player).ifPresent(buildings ->
                    buildings.getBuildings().values().stream().toList().forEach(b ->
                            villages.processBuilding(b.getCenter(), true, b.isStrictScan())
                    )
            );
            case FORCE_TYPE, REMOVE -> {
                Optional<Village> village = villages.findNearestVillage(player);
                Optional<Building> building = village.flatMap(v -> v.getBuildings().values().stream()
                        .filter(b -> b.containsPos(player.getBlockPos()))
                        .filter(b -> action != Action.FORCE_TYPE || !b.getBuildingType().grouped())
                        .findAny());
                building.ifPresentOrElse(b -> {
                    if (action == Action.FORCE_TYPE) {
                        if (b.getType().equals(data)) {
                            b.setTypeForced(false);
                            b.determineType();
                        } else {
                            b.setTypeForced(true);
                            b.setType(data);
                        }
                    } else {
                        //noinspection OptionalGetWithoutIsPresent
                        village.get().removeBuilding(b.getId());
                    }
                }, () -> {
                    player.sendMessage(Text.translatable("blueprint.noBuilding"), true);
                });
            }
        }
    }

    public enum Action {
        AUTO_SCAN,
        ADD_ROOM,
        ADD,
        REMOVE,
        FORCE_TYPE,
        FULL_SCAN
    }

    /** 单人/局域网房主：没有作弊时 permissionLevel 是 0，也不是村长，但这个世界就是他自己的。 */
    private static boolean isSinglePlayer(ServerPlayerEntity player) {
        return player.getServer() != null
                && player.getServer().getPlayerManager().getCurrentPlayerCount() <= 1;
    }
}
