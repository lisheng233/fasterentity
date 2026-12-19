package com.lisheng.fasterentity.bridge;

import net.minecraft.world.entity.ai.goal.Goal;

import java.util.EnumSet;

/**
 * 缓存 {@link Goal#getFlags()} 的位掩码（{@code GoalMixin} 实现）。
 * {@code Goal.setFlags} 是唯一修改 flags 的原版入口，TAIL 注入会把缓存标脏。
 */
public interface GoalFlagsDuck {

    /** 返回 4 位掩码：bit0=MOVE, bit1=LOOK, bit2=JUMP, bit3=TARGET。 */
    int fasterentity$flagsMask();

    static int computeMask(EnumSet<Goal.Flag> flags) {
        int mask = 0;
        // Goal.Flag 枚举顺序固定为 MOVE, LOOK, JUMP, TARGET（ordinal 0..3）
        if (flags.contains(Goal.Flag.MOVE)) {
            mask |= 1;
        }
        if (flags.contains(Goal.Flag.LOOK)) {
            mask |= 2;
        }
        if (flags.contains(Goal.Flag.JUMP)) {
            mask |= 4;
        }
        if (flags.contains(Goal.Flag.TARGET)) {
            mask |= 8;
        }
        return mask;
    }
}
