package net.mca.mixin;

import net.mca.ducks.IVillagerEntity;
import net.mca.entity.VillagerEntityMCA;
import net.minecraft.entity.EntityData;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.ai.brain.Brain;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.LocalDifficulty;
import net.minecraft.world.ServerWorldAccess;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(VillagerEntity.class)
abstract class MixinVillagerEntity implements IVillagerEntity {

    @Nullable
    private transient SpawnReason reason;

    @Override
    public SpawnReason getSpawnReason() {
        return reason == null ? SpawnReason.NATURAL : reason;
    }

    @Redirect(method = "mobTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/entity/ai/brain/Brain;tick(Lnet/minecraft/server/world/ServerWorld;Lnet/minecraft/entity/LivingEntity;)V"))
    private <E extends LivingEntity> void tickBrain(Brain<E> brain, ServerWorld world, E entity) {
        if (!(entity instanceof VillagerEntityMCA worker) || !worker.isConstructionControlled()) {
            brain.tick(world, entity);
        }
    }

    @Inject(method = "initialize", at = @At("HEAD"))
    private void onInitialize(ServerWorldAccess world, LocalDifficulty difficulty, SpawnReason spawnReason,
            @Nullable EntityData entityData,
            @Nullable NbtCompound entityNbt, CallbackInfoReturnable<EntityData> info) {
        reason = spawnReason;
    }
}
