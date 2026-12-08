package net.mca.network.c2s;

import net.mca.Config;
import net.mca.MCA;
import net.mca.cobalt.network.Message;
import net.mca.util.WorldUtils;
import net.mca.util.compat.ExtendedFuzzyPositions;
import net.minecraft.entity.ai.FuzzyPositions;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.network.packet.s2c.play.PositionFlag;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ChunkTicketType;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.Heightmap;

import java.io.Serial;
import java.util.EnumSet;

public class DestinyMessage implements Message {
    @Serial
    private static final long serialVersionUID = -782119062565197963L;

    private final String location;
    private final boolean isClosing;

    public DestinyMessage(String location, boolean isClosing) {
        this.location = location;
        this.isClosing = isClosing;
    }

    public DestinyMessage(String location) {
        this(location, false);
    }

    public DestinyMessage(boolean isClosing) {
        this(null, isClosing);
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        if (isClosing) {
            player.removeStatusEffect(StatusEffects.INVISIBILITY);
            player.removeStatusEffect(StatusEffects.HEALTH_BOOST);
        }

        if (Config.getInstance().allowDestinyTeleportation && location != null) {
            // chs.81：结构搜索（locateStructure）很重，放后台；但**落地动作必须回主线程**。
            // 原来整个 handleBlockPos 都在 executor 线程里跑：getWorldChunk / getBlockState /
            // requestTeleport / setSpawnPos / addTicket 全是不允许跨线程的世界操作。
            // 另外 location 是客户端传来的字符串，原来直接 new Identifier 会抛异常。
            net.minecraft.server.MinecraftServer server = player.getServer();
            if (server == null) {
                return;
            }
            MCA.executorService.execute(() -> {
                java.util.Optional<net.minecraft.util.math.BlockPos> found;
                try {
                    if (location.charAt(0) == '#') {
                        String tagId = location.substring(1);
                        net.minecraft.util.Identifier tag = net.minecraft.util.Identifier.tryParse(tagId);
                        if (tag == null) {
                            return;
                        }
                        found = WorldUtils.getClosestStructurePosition(player.getServerWorld(), player.getBlockPos(),
                                TagKey.of(RegistryKeys.STRUCTURE, tag), 128);
                    } else {
                        net.minecraft.util.Identifier id = net.minecraft.util.Identifier.tryParse(location);
                        if (id == null) {
                            return;
                        }
                        found = WorldUtils.getClosestStructurePosition(player.getServerWorld(), player.getBlockPos(), id, 128);
                    }
                } catch (RuntimeException e) {
                    MCA.LOGGER.warn("[MCA] 命运传送的结构搜索失败：{}", e.toString());
                    return;
                }
                found.ifPresent(pos -> server.execute(() -> handleBlockPos(player, pos)));
            });
        }
    }


    private void handleBlockPos(ServerPlayerEntity player, BlockPos pos) {
        player.getWorld().getWorldChunk(pos);

        if (location.equals("minecraft:ancient_city")) {
            pos = new BlockPos(pos.getX(), -50, pos.getZ());
        } else {
            pos = player.getWorld().getTopPosition(Heightmap.Type.WORLD_SURFACE, pos);
        }

        pos = FuzzyPositions.upWhile(pos, player.getWorld().getHeight(), p -> player.getWorld().getBlockState(p).shouldSuffocate(player.getWorld(), p));
        pos = ExtendedFuzzyPositions.downWhile(pos, 1, p -> !player.getWorld().getBlockState(p.down()).isFullCube(player.getWorld(), p));

        ChunkPos chunkPos = new ChunkPos(pos);
        player.getServerWorld().getChunkManager().addTicket(ChunkTicketType.POST_TELEPORT, chunkPos, 1, player.getId());
        player.networkHandler.requestTeleport(pos.getX(), pos.getY(), pos.getZ(), player.getYaw(), player.getPitch(), EnumSet.noneOf(PositionFlag.class));

        //set spawn
        player.setSpawnPoint(player.getWorld().getRegistryKey(), pos, 0.0f, true, false);
        if (player.getWorld().getServer() != null && player.getWorld().getServer().isHost(player.getGameProfile())) {
            player.getServerWorld().setSpawnPos(pos, 0.0f);
        }
    }
}
