# 开发与构建

本文档面向开发者与维护者；玩家安装和使用请看 [README](../README.md)。

## 构建

需要 JDK 21：

```bash
./gradlew build
```

产物：

- `build/libs/carpet_litematica_ai-0.0.1-beta.jar`（发布用）
- `build/libs/carpet_litematica_ai-0.0.1-beta-sources.jar`

本项目使用 Gradle 9.6.1、Fabric Loom 1.17.21、官方 Mojang 映射 + Parchment 1.21.11:2025.12.20。
离线构建时 Gradle 需要已经缓存这些依赖；首次联网运行一次 `./gradlew build` 即可。

`libs/carpet.jar` 是 Carpet 1.4.194+v251223，仅用于编译和开发服运行时；它**不会**被打进本模组 jar。如果升级 Carpet，替换该文件即可。

## 服务端 / 客户端声明

本模组是纯服务端逻辑，没有客户端入口、渲染或网络包。`fabric.mod.json` 的 `environment` 保持 `*`，这样单人和局域网的内置服务端也能加载；改成 `server` 后 Fabric 不会在客户端加载它，单人和局域网会失效。

多人服务器只需在服务端安装本模组 + Fabric API + Carpet，客户端无需安装。

## 架构与实现细节

## 6. 系统架构

```
src/main/java/dev/carpetlitematicaai/
├── CarpetLitematicaAiMod.java        Mod 初始化、命令注册
├── CarpetLitematicaAiExtension.java  Carpet 扩展、规则解析、tick 分发、翻译
├── PrinterRules.java                 @Rule 声明
├── PrinterSettings.java              规则读取与 clamp
├── litematic/
│   ├── LitematicParser.java          .litematic NBT / 位数组 / 调色板解析
│   ├── LitematicSchematic.java       归一化后的投影与分层索引
│   ├── BlockTarget.java              一个目标的全部元数据
│   └── ItemResolver.java             方块→生存物品/附加物品映射
├── analysis/
│   ├── RedstoneAnalyzer.java         侦测器链/环/风险分析
│   ├── RedstoneAnalysis.java         分析结果
│   └── FluidSimulator.java           只读流体扩散模拟
├── movement/
│   ├── ServerPathfinder.java         服务端 A*（到达目标/精确格/脚手架基座）
│   └── ServerNavigator.java          Carpet ActionPack 输入驱动
├── verify/
│   ├── LayerVerifier.java            BlockState 逐属性比较与 SOFT 分类
│   └── Mismatch.java                 差异记录
├── print/
│   ├── PrinterManager.java           全局投影/任务/补给点管理
│   ├── PrinterJob.java               主状态机
│   ├── ScaffoldManager.java          脚手架塔生命周期
│   ├── MaterialHelper.java           材料统计/消耗/补给
│   └── HopperSafety.java             漏斗和漏斗矿车探测
└── command/
    └── FakeplayerPrintCommand.java   Brigadier 指令
```

### 6.1 `.litematic` 解析

`LitematicParser` 在服务器线程读取 gzip NBT：

- 支持 v6/v7（核心格式与 1.21.11 Litematica 保存一致），多个 `Regions`，`Size` 为负数的区域。
- 区域最小角 = `min(Position, Position + sign(Size)*(|Size|-1))`；容器尺寸 = `|Size|`。
- 线性索引 = `x + z * sizeX + y * sizeX * sizeZ`。
- `BlockStates` 使用 Litematica 的交叉位打包；位宽 = `max(2, ceil(log2(paletteSize)))`，条目可跨越 long 边界。
- 调色板属性手工按 `Property.getValue(String)` 解析；未知方块、未知属性、无效属性值都会进入加载警告。
- 超出调色板范围的索引与 Litematica 一样按空气处理，并按区域聚合成一条警告。

**重要**：如果 `Size` 为负，我们仍按 Litematica 的容器顺序读取；把投影放到世界时，负方向已经体现在最小角归一化中，不会改变内部 x/y/z 的索引顺序。

### 6.2 主状态机

`PrinterJob` 每个服务端 tick 做：

1. 检查总开关、假人是否在线/存活/同维度。
2. 若有补货/当前目标，继续执行；否则扫描候选。
3. 扫描候选时：
   - 已经满足（同类型且只有 SOFT 或完全一致）→ 完成/跳过；
   - 缺料、未加载、权限问题、无法到达等 → HARD 等待；
   - 未放置的支撑、流体风险、侦测器输入未就绪 → SOFT 等待；
   - 未满足的缺口 → 进入当前目标。
4. 执行：破坏错误方块 → 走到交互距离 → 放置预期状态。
5. 没有任何候选时：若存在 HARD 等待就停住等条件变化；否则做层校验/推进；最终阶段做全量验收。

所有等待会带原因，`status` 可见。

### 6.3 破坏

- 只破坏**目标位置上**的方块，不主动清空投影空气格或区域外方块。
- 先取 `Block.getDrops`；如果附近（5 格）有漏斗/漏斗矿车且背包装不下所有掉落物，就延迟破坏并报告。
- 破坏后用显式空气 `setBlock`（不是 `removeBlock`），避免水logged 方块或流体留下残余。
- 掉落物直接进假人背包，避免地面掉落被漏斗吸走。

### 6.4 放置

- 放置前检查权限、材料、`canSurvive` 支撑、交互距离。
- 用 `level.setBlock(world, expectedState, UPDATE_ALL)` 写入完整 BlockState；对流体源再 `scheduleTick`。
- 生存模式按目标的主物品 + 附加物品消耗（液体用空桶归还；装有液体的炼药锅消耗炼药锅 + 桶）；创造模式不消耗。
- 不根据玩家朝向/点击面触发原版放置逻辑——这是为了保证投影中的楼梯/半砖/比较器/中继器等状态不被上下文意外改写。代价是它不做原版使用条件检查，也不模拟客户端反作弊；**命令权限和规则权限**仍然生效。

---

## 7. 流体扩散模拟

`FluidSimulator` 不改动世界，使用 BFS 在“当前世界 + 投影计划”上预测：

- 水平最大距离：水 7、主世界岩浆 3、下界岩浆 7（与 1.21.11 原版规则一致）。
- 下落会重置水平扩散强度；落地后继续蔓延。
- **实测行为**：1.21.11 的源方块即使下方悬空也会向四周扩散，所以源继续做水平展开；普通流动水悬空时只下落，避免误报“空中水毯”。
- 对于每个可能进入的格：
  - 当前世界是可替换/空气/同种流体 → 可进入；
  - 当前世界是易碎元件 → 可进入并记为风险；
  - 投影规划中该格是固体/任何非流体目标且当前尚未建好 → 可进入并记为“待补围堵”（HARD 风险）；
  - 规划中是易碎目标 → 额外记风险；
  - 规划中是流体源/流动流体 → 允许流入。
- 易碎判定包括红石线、火把/墙火把/红石火把、中继器、比较器、按钮、压力板、拉杆、铁轨、绊线、绊线钩、作物、花、树苗、甘蔗、仙人掌类植物、藤蔓类、花盆等。
- 只有 fluidSource 目标走模拟和延后；`fluidFlow` 目标不直接放置，等待源扩散，校验时只要求同种流体。
- 有风险 → 目标进入 SOFT 等待，其它方块继续；随着围堵/易碎元件就位，下轮模拟自动放行。
- 模拟最多 20,000 格；超出则保守延后。

> 性能提示：开放水面的模拟可能扩散到数千格（测试中 5641 格），每次扫描会重新运行。大型水域请用围堵先收束，或增大放置间隔。

---

## 8. 侦测器链与红石安全

`RedstoneAnalyzer` 在 `load` 时预处理：

- 对每个 `minecraft:observer` 读取 `FACING`，把面向的方块记为 front input。
- 建立侦测器之间的有向边与无向连通分量，得到链数量与最长链。
- 沿 front 边走，检出环；环内侦测器标记为 single-trigger 风险。
- 统计相邻红石元件（活塞、音符盒、红石灯、投掷器、中继器、比较器、红石线、TNT、铜灯、合成器等）。
- 投影包含 `piston_head` / `moving_piston` 时提前警告（这些瞬时状态通常无法在静止世界里直接还原）。

执行策略：

- 侦测器始终最后放置（优先级 3）。
- 侦测器只有在它面向的 front 方块**完全达到预期状态**后才允许放置；如果 front 在更高层或还没建好，侦测器进入 SOFT 等待。
- 环内侦测器无法找到无脉冲起点，允许忽略这条等待（仍会在 status/load 中告警）。
- front 方块是未注册/无法还原时，侦测器保持风险状态并最终使任务阻塞，而不是假装成功。

关闭 `fakeplayerPrinterRedstoneSafety` 后，侦测器按普通方块优先级参与，不做后置和 front 等待。

---

## 9. 支撑与跨层依赖

放置前对非流体目标调用 `BlockState.canSurvive(level, pos)`：

- 火把/墙火把、按钮、拉杆、压力板、红石线、中继器、比较器、铁轨、作物、告示牌、悬挂告示牌、绊线钩等，如果所需底面/侧面支撑还没就位，则进入 SOFT 等待。
- 这自然覆盖“支撑方块在更高层”的跨层情况：当前层校验通过后先向上，支撑就位后扫描会重新拾起被延后的目标。
- 双格植物（`DoublePlantBlock`）的上下两半互为 `canSurvive` 依赖，当前逐格模型会互相等待，因此**显式跳过**这类支撑检查。它的放置并不被保证，详见“已知限制”。
- 床、门、双格植物等成对/多格方块没有做原子化成对放置；本版本不保证这些方块能完整还原。

---

## 10. 自动脚手架与漏斗安全

当普通寻路返回 NO_PATH 且允许脚手架时：

1. `ServerPathfinder.findTowerBase` 在 A* 中寻找目标附近（水平 ≤ 3、目标下方 1–48 格、整列到目标上方一格都为空气）的可站立基座。
2. `ServerNavigator.tickToCell` 精确走到基座。
3. `ScaffoldManager` 循环：在基座起跳 → 在脚下方一格放脚手架 → 落在上一层 → 重复，直到玩家站在 `targetY - 1`，目标正好在相邻的头部高度。
4. 目标完成后，从塔顶开始逐格移除，落到下一层再继续；物品直接放入背包，不生成 ItemEntity。
5. 如果漏斗/漏斗矿车在附近（5 格）且规则开启：额外要求假人站在该脚手架上方、背包有空间，然后逐个拆、拆一格等两 tick。
6. 若脚手架被外部破坏或背包放不下，谨慎模式会等待或报告错误，而不是把物品丢到漏斗上。

脚手架材料固定为 `minecraft:scaffolding`；高塔会消耗相应数量。最大高度 48 格。创造模式不消耗不回收。脚手架材料目前**不会**自动去补给点补充，需要事先放进假人背包。

大型高层结构可能需要为不同目标反复搭拆多座塔；这是为了安全（不保留不明来源的脚手架）而做的性能取舍。

---

## 11. 补给与材料

- 统计和消耗遍历假人完整 Inventory；创造模式跳过。
- 缺料且 `fakeplayerPrinterAllowRestock=true`、补给点已设置时，假人会走到补给点取出所需数量（不超过 64 且有背包容量限制）；容器可以是箱子或放置的潜影盒。
- 取料时只取当前缺口对应的物品；不会顺手清空箱子。
- 补给后如果仍有缺口，会继续重试（例如补给点物品不够）。
- 如果补给点不是容器、无法到达或没有对应物品，任务进入 HARD 等待，status 会显示。

---

## 12. 服务端移动（Baritone 风格）

- `ServerPathfinder` 是一个**服务端体素 A***：
  - 目标谓词可以是“走到任意能以 4.2 格够到目标方块的格子”“走到精确的脚手架基座”“找到有空气柱的脚手架基座”。
  - 支持上一格（跳跃）、最多下落 3 格、对角移动（不切角）、危险支撑规避（岩浆块/仙人掌/甜浆果）、节点上限 9000。
- `ServerNavigator` 使用 `carpet.helpers.EntityPlayerActionPack`：
  - `lookAt` 下一节点、`setForward(1)`、`setSprinting(true)`；
  - 需要上一格时调用 `player.jumpFromGround()`；
  - 卡住 70 tick 重新寻路；失败路径冷却 20 tick。
  - 物理、重力、碰撞和跳跃完全由服务端 `ServerPlayer.tick()` 驱动，不需要客户端连接或客户端 Baritone。
- 假人到达不了、又无法搭脚手架时，目标进入 HARD 等待；把假人挪近/开启脚手架后可继续。

---

## 13. Baritone 移植说明

为什么没有直接调用 `1.21.11-baritone.jar` 里的类：

- Baritone 的 `BaritoneAPI` / `IPlayerContext` / `Behavior` / `BuilderProcess` 设计为**客户端玩家**上下文：依赖客户端世界、`Minecraft` 单例、输入轮询、客户端区块缓存和网络包回放。
- Carpet 的 `EntityPlayerMPFake` 是 `ServerPlayer`，没有客户端连接。服务端也不能直接走 Baritone 的 `PlayerController` / `LookManager` 流程。
- 直接实例化 Baritone 进程会在服务端引发对客户端类/当前玩家引用的依赖，也不能正确驱动假人。

因此重写的是“需要的算法部分”：

| Baritone 客户端逻辑 | 服务端化后的对应实现 |
|---|---|
| `IPlayerContext` 世界/玩家查询 | `ServerLevel` + `ServerPlayer`，全部在主线程 |
| 寻路与 `Movement` | `ServerPathfinder` A* + `ServerNavigator` ActionPack 输入 |
| `BuilderProcess` 缺失方块扫描/目标选择 | `PrinterJob.selectAndStart` + 逐层扫描；目标来自投影 |
| 放置/破坏的客户端交互 | 服务端精确 `setBlock` + 材料扣除 + 音效；破坏走掉落物直入背包 |
| 客户端区块缓存 | 不移植；直接用服务端已加载区块 + 非持久化区块票据 |
| 玩家视角/回放 | `ActionPack.lookAt` |
| 跳跃/搭脚手架 | 服务端真实跳跃 + 逐格脚手架搭拆 |
| 客户端反作弊/预测 | 不适用；以服务端权威状态为准 |

移植时最关键的改变是：**所有世界访问都必须在服务器线程执行**；**假人没有客户端输入**，所以只能通过 ActionPack 的 `forward/strafing/sneak/sprint`、`lookAt` 和直接 `jumpFromGround()` 来驱动；**原版放置上下文**容易根据玩家朝向/点击面改写楼梯、半砖等状态，所以选择了直接写 BlockState。

---

## 兼容性实现细节

## 14. 与其他 Carpet 附加包共存

- **无 Mixin**：没有向 `ServerPlayer`、`PlayerCommand`、区块系统等注入；唯一通过 Carpet 使用的能力是 `ServerPlayerInterface.getActionPack()`（Carpet 自己的公开服务端接口）。
- **独立分类/独立规则名**：所有规则都带 `litematica_ai` 分类和 `fakeplayerPrinter` 前缀，不占用现有假人指令。
- **不新增/不覆盖 `/player`**：继续使用其他附加包已有的假人生成/控制命令。
- **命令根**：`/fakeplayerprint`，与 GCA/TIS/AMS/Org 等子命令不冲突。
- **注意**：`start` 会调用该假人的 `ActionPack.stopAll()` 清掉其它 Carpet 动作输入。不要让其它假人控制器和本任务同时控制同一个假人；本模组不提供冲突检测。启动后再用 `/player <name> ...` 操作该假人，可能破坏任务移动。
- **规则读取**：每个 tick 重新读取静态字段/规则值，兼容 Carpet 实时修改。
- **启动翻译**：规则解析延后到 `onGameStarted`，且通过 `canHasTranslations` 提供语言表，这是 Carpet 1.4.194 的正确做法。

---

## 测试与回归

### 16.1 已执行的真实游戏内回归（1.21.11 / Fabric Loader 0.18.2 / Fabric API 0.140.0 / Carpet 1.4.194）

在本地专用超平坦服务器上通过 RCON 执行，结果如下：

| 测试 | 设置 | 结果 |
|---|---|---|
| 规则注册 | `/carpet` | 出现 `[Litematica AI]` 分类；`fakeplayerPrinterEnabled` 等规则可读写 |
| 命令树 | `/help fakeplayerprint` | 8 个子命令都是根级兄弟节点 |
| 自制投影加载 | `test_small.litematic` | 3×2×3、11 个非空气方块，0 个不可还原 |
| 真实投影加载 | `Unnamed.litematic`（整合包中真实文件） | 40×21×5、3667 个可打印非空气方块、17 条侦测器链（最长 27）、76 个越界索引按空气处理；未运行该超大投影 |
| 低处打印 | 3×2×3 平台 + 楼梯/玻璃 | 放置 11、破坏 0、HARD=0、SOFT=0，`output=test_small` 检查楼梯方向正确 |
| 行走 | 目标在 10 格外 | 假人走到目标附近并完成 11 个方块 |
| 水盆延后 | 水 + 三面石头 + 一面侦测器围堵 | 初次扫描报“延后流体：待补围堵 12，计划外扩散 5641”；最终 5/5、HARD=0、SOFT=0；中心有水、侦测器格没有水 |
| 侦测器环 | 两个互相面对的侦测器 + 红石灯 | 加载时报告环风险；放置 8、最终 HARD=0，仅红石灯 `lit` 为 SOFT，状态 `DONE_WITH_WARNINGS` |
| 高处脚手架 | 目标 Y=110、基座平台 Y=99 | 自动搭/拆多座脚手架，最终 11/11、HARD=0；测试区域无脚手架残留，假人回到平台 |
| 生存材料 + 脚手架 | 32 个脚手架、64 石头、16 玻璃、16 楼梯 | 完成 11 个；归还脚手架 32；消耗石头 9、玻璃 1、楼梯 1 |
| 漏斗附近拆脚手架 | 打印区下有漏斗 | 完成后漏斗 Items 为空；脚手架全部回到假人背包 |
| 自动补货 | 空背包，补给箱有石头/玻璃/楼梯 | 箱子 64→55、16→15、16→15；假人无剩余材料；任务完成 |
| 错误方块替换 | 目标格放金块 | 破坏 1、放置 1，目标格变为石头，任务完成 |
| 支撑依赖 | 墙面火把贴在旁边石头 | 只放置 2、破坏 0；火把状态 `facing=east` 正确 |
| 暂停/恢复/停止 | 高处打印中 | 暂停后假人落地并保持位置；恢复后继续；停止后脚手架被清理 |

这些测试在开发服里对核心实现执行；**没有**在最终打包的 jar 上重新跑完整回归。最后的收尾改动只是把 `moisture/age/stage/snowy` 归入 SOFT、补充紧急停止时的落点保护与 README，不改变上述主要路径。构建后请按 16.2 再跑一次最小冒烟测试。

### 16.2 最小冒烟测试（推荐）

1. 启动带 Carpet 和本模组的服务器，放一个假人并传送到测试平台旁。
2. 把 `examples/schematics/test_small.litematic` 放进 `config/carpet_litematica_ai/schematics/`。
3. 执行：

```mcfunction
/player Builder spawn
/fill -2 63 -2 4 63 5 minecraft:stone
/tp Builder 0 64 4
/gamemode creative Builder
/fakeplayerprint load test_small.litematic
/fakeplayerprint start Builder 0 64 0
/fakeplayerprint status Builder
```

4. 看 `status` 是否到“完成：放置 11”；再用 `/execute if block` 检查楼梯和玻璃。
5. 复现脚手架：把 `start` 的 Y 改成平台上方 10 格，确认会搭脚手架并在完成后清除。

### 16.4 测试辅助文件

- `scripts/make_test_schematics.py`：生成 4 个测试投影（小平台、侦测器环、水盆延后、支撑依赖）。
- `scripts/rcon.py`：测试服用的极简 RCON 客户端。
- `examples/schematics/`：生成好的测试投影。

它们只用于测试，不参与模组打包。

---

## 18. 后续可做

- 把 Baritone 的 `Movement` 完整子集（跑酷、跳跃搭桥、避障成本）进一步移植。
- 写入方块实体 NBT（1.21.11 数据组件 API）。
- 成对放置床/双格植物、活塞伸出状态的自动预处理。
- 多补给点/容器内容搜索、潜影盒物品内容的读取。
- 任务持久化、GUI/HUD、打印前预览与耗时预估。
- 更轻量的流体模拟缓存与增量更新（按受影响区域失效）。
