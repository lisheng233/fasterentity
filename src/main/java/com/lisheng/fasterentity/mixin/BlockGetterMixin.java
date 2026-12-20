package com.lisheng.fasterentity.mixin;

import com.lisheng.fasterentity.ai.FastBlockClip;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * 方块射线检测（{@code BlockGetter.clip(ClipContext)}）快速路径。
 *
 * <p>1.20.1 的 {@code clip} 是 {@link BlockGetter} 的默认方法，Mixin 0.8.5 不支持在接口 Mixin 中做
 * {@code @Inject}（{@code MixinApplicatorInterface} 会禁用注入），因此这里用 {@code @Overwrite} 替换该默认方法，
 * 把实现委托给 {@link FastBlockClip}：保持 DDA 步进与命中判定与原版逐条一致，只对「空气 + 空流体」格短路，
 * 跳过原版对空气格也要做的方块形状/流体形状查询与两次 {@code clip} 调用；对服务端 {@code Level} 还会直读
 * {@code LevelChunkSection}（空段整段跳过），避免每格两次区块与调色板查询。
 * 由 {@code ai.fastBlockRaycast} 控制；关闭时 {@link FastBlockClip} 走与 {@link BlockGetter#clip} 等价的原版逻辑。
 */
@Mixin(value = BlockGetter.class, priority = 1100)
public interface BlockGetterMixin {

    /**
     * @author lisheng233
     * @reason 空气方块短路跳过形状与裁剪计算，语义与原版一致（关闭开关时等价原版实现）。
     */
    @Overwrite
    default BlockHitResult clip(ClipContext ctx) {
        return FastBlockClip.clip((BlockGetter) (Object) this, ctx);
    }
}
