# FasterEntity 1.21.1 第 21 轮优化（2026-12-21）

## 变更

- **`PlainBlockShapeCache` + `BlockCollisionsMixin`**（`ai.fastBlockCollisions` 控制）
  - 1.21.1 `BlockBehaviour.getCollisionShape` 默认实现为 `hasCollision ? state.getShape(...) : Shapes.empty()`，
    `BlockBehaviour.getShape` 默认返回 `Shapes.block()`。
  - 通过 `ClassValue` 检查方块类继承链是否覆写 `getCollisionShape` / `getShape`（4 参）；未覆写的常见地形类方块
    （石头、泥土、草方块等）在 `BlockCollisions` 中直接按 `hasCollision` 判定为 `Shapes.block()` 或空形状，
    跳过 `BlockStateBase -> Block -> BlockBehaviour` 虚调用链；覆写方法的方块仍走原版 `state.getCollisionShape`。
  - 探测默认实现使用 `EmptyBlockGetter.INSTANCE + BlockPos.ZERO + CollisionContext.empty()`（避免 null 参数）。
  - 新增 `PlainBlockShapeCacheTest`（3 项）：石头/草方块/泥土为普通整方块；火把/栅栏/台阶为非普通（走原方法）；
    重复查询稳定。单元测试合计 31 项全部通过。

## 验证

- `./gradlew build`（含 31 项 JUnit 5 测试）通过。
- 开发服运行冒烟：1000 村民 + 50 僵尸 + 356 掉落物加载后村民持续移动并保持在 y=-62/-61 地面，无穿地/异常日志。
  （该次 spark profile 捕获期间叠加了 ChunkMap 自动保存/卸载噪音，未作为可靠百分比引用。）

## 产物

- `src/main/java/com/lisheng/fasterentity/ai/PlainBlockShapeCache.java`
- `src/main/java/com/lisheng/fasterentity/mixin/BlockCollisionsMixin.java`
- `src/test/java/com/lisheng/fasterentity/ai/PlainBlockShapeCacheTest.java`
- `_test/neoforge_round21_result.md`
