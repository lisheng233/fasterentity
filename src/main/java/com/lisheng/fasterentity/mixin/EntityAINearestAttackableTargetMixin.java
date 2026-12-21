package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.TargetSortHelper;
import com.lisheng.fasterentity.config.FeatureFlags;
import net.minecraft.entity.ai.EntityAINearestAttackableTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Replaces full Collections.sort in shouldExecute with an O(n) stable nearest-element selection. */
@Mixin(value = EntityAINearestAttackableTarget.class, priority = 1100)
public abstract class EntityAINearestAttackableTargetMixin {

    @SuppressWarnings("rawtypes")
    @Redirect(method = "shouldExecute",
        at = @At(value = "INVOKE", target = "Ljava/util/Collections;sort(Ljava/util/List;Ljava/util/Comparator;)V"))
    private void fasterentity$selectNearest(List list, Comparator comparator) {
        if (FeatureFlags.aiTaskOptimization) {
            TargetSortHelper.selectFirst(list, comparator);
        } else {
            Collections.sort(list, comparator);
        }
    }
}
