package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.EntityBroadphaseState;
import com.lisheng.fasterentity.bridge.EntityIndexDuck;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.AxisAlignedBB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Holds per-entity broadphase state and updates the chunk-section index when the bounding box changes. */
@Mixin(value = Entity.class, priority = 1100)
public abstract class EntityMixin implements EntityIndexDuck {

    @Unique private EntityBroadphaseState fasterentity$bpState;

    @Override
    public EntityBroadphaseState fasterentity$bpGetState() {
        return this.fasterentity$bpState;
    }

    @Override
    public EntityBroadphaseState fasterentity$bpGetOrCreateState() {
        EntityBroadphaseState state = this.fasterentity$bpState;
        if (state == null) {
            state = new EntityBroadphaseState();
            this.fasterentity$bpState = state;
        }
        return state;
    }

    @Inject(method = "setEntityBoundingBox", at = @At("TAIL"))
    private void fasterentity$afterSetEntityBoundingBox(AxisAlignedBB box, CallbackInfo ci) {
        EntityBroadphaseState state = this.fasterentity$bpState;
        if (state != null && state.section != null) {
            state.section.update(state, box);
        }
    }
}
