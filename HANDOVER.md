# HANDOVER.md — S1MTRAddon 遮挡剔除模块

## 本轮工作（已完成）

### 1. `TrainCullingService.java` (`.../service/TrainCullingService.java`)
- 单例，提供 `isCarVisible(client, camera, camPos, cx, cy, cz, precision, carLength, carWidth, headPos, tailPos)`
- 射线起点 = 车厢中心世界坐标（`StoredMatrixTransformations.initialTranslateX/Y/Z`）向上偏移 2 方块
- 按精度档位生成检查点（1-4档）：
  - 1档：仅原点朝摄像机一根射线
  - 2档：额外检查头部和尾部 bogie
  - 3档：头部+尾部各 4 个角点（共 8 个）
  - 4档：在 3 档基础上额外 8 个中心轴线点（±L/4, ±L/8，上下 ±height/4）
- 任一检查点在视锥体内且未被不透明方块遮挡，则车厢可见；否则剔除
- `s1mtr$generateCheckPoints(...)`：公共静态方法，供调试命令复用
- 调试线段存储：`s1mtr$addFreezeLine(x1,y1,z1,x2,y2,z2,color)` / `s1mtr$clearFreezeLines()` / `s1mtr$getFreezeLines()`

### 2. `DynamicVehicleModelCullMixin.java` (`.../mixin/client/DynamicVehicleModelCullMixin.java`)
- 在 `ModelPropertiesPart.render` HEAD 注入，读取 `StoredMatrixTransformations.initialTranslateX/Y/Z` (+2 Y) 作为计算原点
- 从 `vehicle.getVehicleCarsAndPositions()` 获取 `headPos`、`tailPos`、`carLength`、`carWidth`
- 调用 `TrainCullingService.isCarVisible(...)`，不可见则 `ci.cancel()`
- 始终注册车辆到 `TrainCullingService` 供 `/getcarpos` 查询（在 `trainCullingEnabled` 检查之前）
- Mixin 方法签名已补全 `light` (`I`) 参数

### 3. `VehicleRenderCullMixin.java` (`.../mixin/client/VehicleRenderCullMixin.java`)
- `@Inject` 在 `render()` HEAD（static），每帧清空 `TrainCullingService` 缓存
- 已移除无法扫描的 `@WrapOperation`

### 4. `S1RayCommand.java` (`.../client/command/S1RayCommand.java`)
- Fabric API v2 `/s1ray` 命令，始终注册（不依赖 `debugMode`，执行时检查 `debugMode`）
- `/s1ray freeze`：直接从 `MinecraftClientData.getInstance().vehicles` 获取所有车辆，为每个车厢生成检查点到摄像机的线段，冻结存储到 `TrainCullingService`
- `/s1ray clean`：清除所有冻结调试线段
- 线段颜色按车厢整体遮挡状态：白色=无阻挡，黄色=部分阻挡，红色=完全阻挡

### 5. `DebugLineRenderer.java` (`.../client/render/DebugLineRenderer.java`)
- 使用 `RenderLayer.getLines()` + `VertexConsumerProvider`（参考 `MultiDirectionNodeRenderer.java:48,79`），**不再崩溃**
- 使用 `matrixStack.peek().getPositionMatrix()` 位置矩阵
- 当前内容：
  - 在 `(0, 0, 0)` 画亮绿色立方体线框（半边长 2，12 条边）
  - 画亮红色测试线 `(0,0,0) → (10,0,0)`
- 已移除之前导致 `IllegalStateException` 的 `RenderLayer.getTranslucent()` 与 5 条平行线模拟粗线

### 6. `S1mtraddonClient.java` (`.../client/S1mtraddonClient.java`)
- 始终注册 `WorldRenderEvents.AFTER_TRANSLUCENT.register(DebugLineRenderer::render)`
- 条件注册 `S1RayCommand.register()`（仅 `debugMode=true` 时）

### 7. `S1mtrConfig.java` (`.../service/S1mtrConfig.java`)
- 新增 `debugMode` 字段（boolean，默认 false），JVM input args 含 `jdwp` 或 `Xdebug` 时自动开启

### 8. `s1mtraddon.mixins.json`
- 已添加 `client.WorldRendererDebugLineMixin`

### 9. `WorldRendererDebugLineMixin.java` (`.../mixin/client/WorldRendererDebugLineMixin.java`)
- `@Mixin(WorldRenderer.class)`，注入 `render` RETURN，调用 `DebugLineRenderer.render(context)`

### 10. 构建验证
- `./gradlew build -x test --rerun-tasks` → `BUILD SUCCESSFUL`

---

## 当前状态：已解决

**问题**：Debug lines 在游戏内可见，但绑定的是摄像头，不是世界坐标。

### 根因
`WorldRenderEvents.AFTER_TRANSLUCENT` 回调中 `WorldRenderContext.matrixStack()` 的栈顶只包含**相机旋转**（pitch/yaw），不包含**相机平移**。Minecraft 的 `WorldRenderer.render` 把相机位移通过一个独立的 `RenderSystem.getModelViewStack()` 处理，传给 `WorldRenderer.render` 的 `MatrixStack` 本身不带 `-cameraPos`。因此直接把世界坐标 `(0,0,0)` 交给 `buffer.vertex(positionMatrix, ...)`，顶点会被渲染在相机相对原点，表现为线段随镜头移动。

### 修复
`DebugLineRenderer.render(...)` 在取矩阵前对 `context.matrixStack()` 执行 `push()` + `translate(-camPos.x, -camPos.y, -camPos.z)`，用栈顶矩阵写入顶点，绘制结束后 `pop()`。固定测试线框与 `/s1ray freeze` 线段因此锚定世界坐标。

依据：反编译核对 `GameRenderer.renderWorld`（`new MatrixStack()` 后只 `multiply` 相机旋转）、`WorldRenderer.render`（2411 处 `MatrixStack.push()` 作用在 `RenderSystem.getModelViewStack()`，随后 `multiplyPositionMatrix` 再 `applyModelViewMatrix`）、Fabric API `WorldRendererMixin`（`AFTER_TRANSLUCENT` 由 `beforeClouds` 在该 push 之前触发，`WorldRenderContext` 持有的是 `WorldRenderer.render` 的原始 `matrices` 参数）。

### 附注
`CompositePreviewRenderer` 同样在 `AFTER_TRANSLUCENT` 用 `renderBlock` 传世界坐标，按同一机制也应补相机反向平移；本次未改动（不在交接阻塞项范围内）。

---

## 设计要点（供下一轮参考）

- 列车不是 Minecraft 实体，是 `VehicleExtension` 对象，位置以 `railProgress`（沿轨距离，米）存储
- 车厢位置通过 `StoredMatrixTransformations.initialTranslateX/Y/Z` 获取（渲染时的车厢中心世界坐标），计算原点向上偏移 2 个方块
- `vehicle.getVehicleCarsAndPositions()` 返回 `ObjectArrayList<ObjectObjectImmutablePair<VehicleCar, ObjectArrayList<ObjectObjectImmutablePair<Vector, Vector>>>>`
- 射线遮挡：从检查点向摄像机方向按 0.5 方块步长采样，遇到不透明方块则视为被遮挡
- 精度档位由 `S1mtrConfig.trainCullingPrecision()`（1-4）控制
- 调试模式由 `S1mtrConfig.debugMode()`（boolean）控制，仅在 true 时 `/s1ray` 可用
- 配置文件：`config/s1mtr/config.json`，字段 `trainCullingEnabled`、`trainCullingPrecision`、`debugMode`

---

## 关键文件清单

| 文件 | 用途 |
|------|------|
| `src/main/java/top/s1metro/s1mtr/service/TrainCullingService.java` | 遮挡剔除服务 + 调试线段存储 |
| `src/main/java/top/s1metro/s1mtr/mixin/client/DynamicVehicleModelCullMixin.java` | 车厢渲染遮挡检测 + 车辆注册 |
| `src/main/java/top/s1metro/s1mtr/mixin/client/VehicleRenderCullMixin.java` | 每帧清空烟熏缓存 |
| `src/main/java/top/s1metro/s1mtr/client/command/S1RayCommand.java` | `/s1ray freeze`/`clean` 调试命令 |
| `src/main/java/top/s1metro/s1mtr/client/render/DebugLineRenderer.java` | 调试线段渲染（已补相机反向平移，锚定世界坐标） |
| `src/main/java/top/s1metro/s1mtr/mixin/client/WorldRendererDebugLineMixin.java` | WorldRenderer.render RETURN 注入 |
| `src/main/java/top/s1metro/s1mtr/service/S1mtrConfig.java` | 配置（含 debugMode） |
| `src/main/java/top/s1metro/s1mtr/client/S1mtraddonClient.java` | 客户端初始化 |
| `src/main/resources/s1mtraddon.mixins.json` | Mixin 注册 |

---

## 构建与运行指令

```powershell
# 编译
./gradlew compileJava --rerun-tasks

# 完整构建（跳过测试）
./gradlew build -x test --rerun-tasks

# 启动游戏（IDE 中运行 Minecraft 客户端）
# 调试命令：/s1ray freeze （需 debugMode=true）
# 清除线段：/s1ray clean
```
