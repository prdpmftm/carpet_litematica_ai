# Carpet Litematica AI

面向 **Minecraft 1.21.11 (Fabric)** 的 Carpet 附加模组：把 Litematica 投影交给 Carpet 假人，由服务端 AI 逐层打印。

- 模组 ID：`carpet_litematica_ai`
- 运行环境：Minecraft 1.21.11、Fabric Loader ≥ 0.18.2、Fabric API ≥ 0.140.0、Carpet 1.4.194+（同版本 1.21.11）
- 模组性质：服务端逻辑，客户端无需安装
- 编译期只额外依赖 `libs/carpet.jar`；**不依赖 Litematica 或 Baritone 的运行时代码**
- 无 Mixin；只使用 Carpet 公开 API、Fabric 命令注册和 Minecraft 1.21.11 服务端 API
- 许可证：MIT

> 这不是 Baritone 的整包移植。它把 Baritone 中与“投影打印”切实相关的部分（可站立点寻路、输入驱动移动、缺失方块扫描、放置/破坏状态机）重写成了服务端版本；无法直接复用的客户端缓存、回放、反作弊绕过等没有搬进来。完整的取舍见下文“Baritone 移植说明”。

---

## 1. 功能概览

- **Carpet 规则**：独立分类 `litematica_ai`，可在 `/carpet` 中实时查看和修改。
- **指令**：`/fakeplayerprint load|start|supply|verify|status|pause|resume|stop`。
- **完整 BlockState**：解析 `.litematic` 的调色板属性（楼梯朝向/半砖、漏斗/活塞/侦测器朝向、中继器档位、比较器模式、水logged 等），按预期状态放置。
- **精确逐层校验**：每层结束后校验每个方块的方块 ID 与属性；HARD 错误阻挡下一层，SOFT（连接/充能等动态属性）允许先过、最终再全量验收。
- **流体防冲毁**：放置水/岩浆源前模拟扩散；会冲毁易碎方块或围堵尚未就位时标记为 DEFERRED，其他方块继续打印。
- **侦测器链防护**：分析侦测器链、环、面向更高层的输入和周边红石元件；侦测器延后，直到它面对的方块稳定。
- **自动补货**：材料不足时前往补给箱/放置的潜影盒取料。
- **自动脚手架**：够不到高处方块时，用真实跳跃逐格搭脚手架，完成后从顶部逐格收回。
- **漏斗安全拆脚手架**：物品不生成掉落物，直接进假人背包；漏斗附近逐个拆、检查背包空间与站位。
- **服务端 A* 移动**：通过 Carpet `EntityPlayerActionPack` 设置前进/跳跃/视角，让服务端物理驱动假人，而不是客户端回放。
- **区块按需加载**：为任务目标动态添加非持久化区块票据，任务结束或停止时撤销。

---

## 2. 快速开始

### 2.1 构建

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

### 2.2 安装

把 `carpet_litematica_ai-0.0.1-beta.jar` 放进整合包 `mods/`，同时保证：

- 同一版本的 Carpet（`carpet`）
- Fabric API（`fabric-api`）
- Fabric Loader ≥ 0.18.2

Litematica 和 Baritone 不是运行时前置；投影文件仍由 Litematica 生成。

**服务端 / 客户端说明**

- 本模组是纯服务端逻辑：Carpet 规则、命令、投影解析、寻路、区块票据都在服务端执行；没有客户端入口、渲染或网络包。客户端不需要安装，也不依赖 Litematica/Baritone 的运行时代码。
- `fabric.mod.json` 的 `environment` 保持 `*`。这是为了让单人和局域网的内置服务端也能加载本模组；若改成 `server`，Fabric 不会在客户端加载它，**单人和局域网也会失效**。
- 单人：放进 `mods/`，由游戏内置服务端加载。
- 多人：服务端必须安装本模组 + Fabric API + Carpet；客户端不用装。
- 投影文件读取的是服务端目录，不是客户端本地的 Litematica 投影。

### 2.3 放置投影

把 `.litematic` 放到服务端目录：

```
<服务端根目录>/config/carpet_litematica_ai/schematics/
```

游戏启动后会创建该目录。也可以使用子目录（例如 `machine/big.litematic`）。

### 2.4 生成假人并放到工地附近

假人需要先由 Carpet 生成：

```mcfunction
/player Builder spawn
/tp Builder <x> <y> <z>
```

> 假人必须由操作者/命令移动到打印区域附近。本模组不会把假人跨维度传送，也不会横跨未加载区块赶路。

### 2.5 加载、打印、观察

```mcfunction
/fakeplayerprint load test_small.litematic
/fakeplayerprint start Builder 10 64 0
/fakeplayerprint status Builder
```

`start` 的坐标是**投影包围盒的最小角**（x/y/z 都是整数）。投影中每个目标的世界坐标 = `(x,y,z) + 局部坐标`，Y 从最小层开始逐层向上。

---

## 3. Carpet 规则

所有规则都在主 Carpet 规则管理器中、分类 `litematica_ai` 下，因此使用：

```mcfunction
/carpet fakeplayerPrinterEnabled
/carpet fakeplayerPrinterAllowFluid true
/carpet fakeplayerPrinterPlaceDelayTicks 2
```

| 规则 | 默认 | 作用 |
|---|---:|---|
| `fakeplayerPrinterEnabled` | true | 总开关。关闭时任务停止移动/搭脚手架，但保留在内存中，重新打开后继续 |
| `fakeplayerPrinterAllowMove` | true | 允许行走、跳跃、去补给点/脚手架基座 |
| `fakeplayerPrinterAllowPlace` | true | 允许放置目标方块 |
| `fakeplayerPrinterAllowBreak` | true | 允许破坏占据目标位置的错误方块 |
| `fakeplayerPrinterAllowFluid` | **false** | 允许放置水/岩浆**源**；风险模拟始终运行 |
| `fakeplayerPrinterAllowScaffold` | true | 允许自动搭拆临时脚手架 |
| `fakeplayerPrinterAllowRestock` | true | 允许去补给容器取料 |
| `fakeplayerPrinterVerifyEachLayer` | true | 每层完成后校验并阻止带 HARD 错误的层推进 |
| `fakeplayerPrinterRedstoneSafety` | true | 启用侦测器链分析与后置策略 |
| `fakeplayerPrinterHopperSafeScaffold` | true | 漏斗/漏斗矿车附近逐个、贴身拆脚手架 |
| `fakeplayerPrinterPlaceDelayTicks` | 2 | 每次放置/破坏后的 tick 间隔（内部限制在 0–100） |

> 规则值在每个 tick 重新读取；在任务运行中切换权限会立即生效。
> 默认关闭流体权限：需要打印水/岩浆源时手动打开；不带围堵的流体任务会一直处于延后状态。

---

## 4. 指令

权限要求：命令权限等级 2（`COMMANDS_GAMEMASTER`）。

### `/fakeplayerprint load <file>`

在服务端读取 `.litematic`，解析方块、方块状态与红石拓扑。

- 文件路径被限制在 `schematics/` 目录内，不能逃逸。
- 若由玩家执行，会在**指令执行者当前位置**临时预演一次流体扩散（只读），并提示要在 `start` 按实际锚点重算。
- 由控制台执行时无法预演流体，只做红石分析和目标统计。
- 一次只保留一个“已加载投影”；再次 `load` 会替换。

示例：

```mcfunction
/fakeplayerprint load test_small.litematic
/fakeplayerprint load machine/raid_farm.litematic
```

### `/fakeplayerprint start <fakeplayerName> <x> <y> <z>`

把当前已加载投影分配给一个 `EntityPlayerMPFake`。

- 坐标 = 投影包围盒最小角。
- 会释放假人当前所有 Carpet ActionPack 动作（等价于 `/player <name> stop`），然后由打印任务接管它。
- 若同名假人已有运行中/暂停中的任务，会拒绝启动；已结束/阻塞的任务会被新任务替换。
- 任务绑定到启动时假人所在维度。假人换维度后任务会暂停行动并报告。

### `/fakeplayerprint supply <fakeplayerName> <x> <y> <z>`

设置补给容器坐标（箱子、陷阱箱、放置的潜影盒等 `Container`）。

- 任务未启动时会暂存，`start` 后生效。
- 任务已启动时立即生效。
- 该坐标在取料时必须是**已加载的容器**；当前不是容器会警告。
- 每次只从这一个补给点取料，不会搜索其他箱子，也不会读取背包中潜影盒的内容。

### `/fakeplayerprint verify <fakeplayerName> [layerY]`

手动校验：

- 不带 `layerY`：运行中校验当前层；最终阶段校验全部层。
- 带 `layerY`：优先按**世界 Y** 解释；如果越界但落在 `[0, 高度-1]` 内，则按相对层索引解释并给出提示。
- 输出 HARD/SOFT 计数与最多 5 条样本。
- 处于等待/延后状态的目标会被跳过；最终验收不跳过。

### `/fakeplayerprint status [fakeplayerName]`

- 不带名字：显示已加载投影、红石告警、任务列表摘要。
- 带名字：显示状态、当前层、进度、延后流体/侦测器、HARD/SOFT 等待项、缺料清单、无法还原项、脚手架阶段、补给点、红石风险。

### `/fakeplayerprint pause|resume|stop <fakeplayerName>`

- `pause`：停止移动与搭脚手架；已经搭出的脚手架保留，假人物理照常落地。
- `resume`：从暂停处继续。
- `stop`：移除任务；临时脚手架会被立即清理（正常完成流程会逐格安全拆除），区块票据释放。若漏斗附近强制清理，物品优先放回假人背包。

---

## 5. 任务语义

### 5.1 目标与层

- 只把**非空气**方块作为目标；投影中的空气格不会主动清除（避免破坏原始地形和已完成机器）。
- 目标以最小角归一化，层号从 0 开始，世界 Y = `anchor.y + layer`。
- 每个目标保存：世界坐标、预期 BlockState、所需主物品/附加物品、流体源/流动流体标记、不可还原原因。
- 每 tick 的候选集合 = **当前层**所有未完成目标 + 所有正在等待的目标（包括更低层被延后的目标）。
- 优先级：普通方块/支撑结构 → 流体源 → 侦测器；同优先级按假人眼部到目标的距离排序。

### 5.2 HARD 与 SOFT

等待记录分两类：

- **SOFT**（允许先进入下一层，最终必须补齐）：
  - 流体风险未解除；
  - 侦测器等待面前输入方块；
  - 侦测器在环中（无法完全避免触发，告警并允许放置）；
  - 支撑/相邻方块未就位（`BlockState.canSurvive` 为 false；双格植物除外）；
  - 流动流体等待源扩散；
  - 流体放置权限关闭；
  - 锁定目标（待补充的归为硬等待/阻塞）。
- **HARD**（会阻止层校验/推进）：
  - 缺失材料且无法补货；
  - 允许放置/破坏/移动的权限关闭；
  - 无法到达目标；
  - 区块加载中；
  - 去补给点路上失败等。
- **HARD_BLOCKED**（永久无法满足，单独列出）：
  - 未知方块、瞬时状态、没有生存物品对应、无法破坏的方块、重复失败次数超限、层校验多次失败。

只有没有 HARD 等待时才进行下一层校验；HARD_BLOCKED 不阻止其他层继续，但最终验收会失败，任务变成 `BLOCKED`。

### 5.3 逐层校验

每层最后一次动作后先等 3 tick 的邻居更新，然后按以下规则比较每个目标：

- 方块类型、不可推导属性完全一致 → 通过。
- 同类型方块，仅 `waterlogged, powered, lit, open, extended, triggered, in_wall, shape, north/east/south/west/up/down, low, type, signal_fire, bottom, distance, power, attached, instrument, level, moisture, age, stage, snowy` 这些动态属性不同 → 记为 SOFT（跨层依赖）。
- 其他状态或方块类型错误 → HARD。
- 方块实体、空气和实体不参与比较。

HARD 会触发重试；连续 3 轮仍有 HARD 会把这些目标标记为 HARD_BLOCKED 并放行，避免无限循环。SOFT 允许进入下一层，但最终校验会全量比较所有目标。

### 5.4 最终验收

所有层都处理完后进入最终阶段：

1. 等待 30 tick 让邻居/红石稳定。
2. 全量校验，**不跳过任何等待目标**。
3. 如果只剩 SOFT 差异，会尝试直接把预期 BlockState 写回一次（不消耗材料）再等 20 tick。
4. 最终：
   - 全一致 → `DONE`；
   - 仅剩 SOFT → `DONE_WITH_WARNINGS`（例如自激侦测器环/亮着的红石灯）；
   - 有 HARD / 缺料 / 无法到达 / 无法还原 → `BLOCKED`，原因写入任务结果。
5. 完成/阻塞后不再自动恢复；修改世界或物品后可 `stop` 再重新 `start`。

---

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

## 14. 与其他 Carpet 附加包共存

- **无 Mixin**：没有向 `ServerPlayer`、`PlayerCommand`、区块系统等注入；唯一通过 Carpet 使用的能力是 `ServerPlayerInterface.getActionPack()`（Carpet 自己的公开服务端接口）。
- **独立分类/独立规则名**：所有规则都带 `litematica_ai` 分类和 `fakeplayerPrinter` 前缀，不占用现有假人指令。
- **不新增/不覆盖 `/player`**：继续使用其他附加包已有的假人生成/控制命令。
- **命令根**：`/fakeplayerprint`，与 GCA/TIS/AMS/Org 等子命令不冲突。
- **注意**：`start` 会调用该假人的 `ActionPack.stopAll()` 清掉其它 Carpet 动作输入。不要让其它假人控制器和本任务同时控制同一个假人；本模组不提供冲突检测。启动后再用 `/player <name> ...` 操作该假人，可能破坏任务移动。
- **规则读取**：每个 tick 重新读取静态字段/规则值，兼容 Carpet 实时修改。
- **启动翻译**：规则解析延后到 `onGameStarted`，且通过 `canHasTranslations` 提供语言表，这是 Carpet 1.4.194 的正确做法。

---

## 15. 已知限制

按重要程度列出（不隐藏）：

1. **只打印非空气目标**；投影中的空气格不会清场。目标位置的错误方块会被替换。
2. **不写入方块实体 NBT、不生成实体**。箱子内容、告示牌文字、刷怪笼数据、展示框内容等不会还原；`status` 会提示数量。
3. **瞬时/生成状态不支持**：`piston_head`、`moving_piston`、`bubble_column`、`fire/soul_fire`、传送门、`tall_seagrass` 等没有可用方块物品的状态会显示警告；如果它们不是世界里已经存在，最终任务会 `BLOCKED`。建议投影前让机器处于静止状态（收回活塞、关火等）。
4. **流动流体**：流动水/岩浆格不会逐个用物品放置；只放源，依赖源扩散。若投影中只有流动格没有源，可能无法补齐。
5. **多格方块**：床、双格植物、门等没有做“成对方块原子放置”。门通常能按低层→高层顺序成功；床/双格植物可能出现半格或反复失败。双格植物已跳过 `canSurvive` 检查，仍不保证可还原。
6. **脚手架**：固定消耗 `minecraft:scaffolding`，最多 48 格；不会自动补脚手架；大型高层结构可能重复搭拆多座塔，耗时较长。
7. **大范围未加载区块**：任务只给自己的目标区块加票据；假人必须位于打印区域附近。跨越未加载区块的寻路会失败，本模组不做远距离传送。
8. **单维度**：任务绑定启动时的维度；假人换维度后任务停住，不跨维度追人。
9. **单补给点**：自动补货只服务一个已放置容器；不会在附近搜索箱子，也不读取背包中潜影盒。潜影盒需要作为地方方块放置。
10. **直接 setBlock**：服务端权威放置，不经过原版 `useItemOn`/BlockItem 上下文。它不做反作弊兼容承诺；在禁止直接 setBlock 的插件服务器上不适用。
11. **无持久化**：任务、已加载投影、补给点暂存都只在内存；服务器重启即丢失。
12. **进度/路径寻路边界**：A* 每步最多下落 3 格、水平搜索范围有限（以起点/目标为中心约 ±24 格 + 垂直范围）；目标极远或地形复杂时会等待/失败，需要把假人放近。
13. **流体模拟可能很重**：开放水面可能展开数千格，而且会随候选扫描反复计算。
14. **不保证完整 Baritone 功能**：没有实现 Baritone 的跑酷、自由挖掘隧道、鞘翅、矿物扫描等与投影打印无关的功能。
15. **命令与状态消息为中文**：Carpet 规则名/描述提供中英双语；自定义命令输出目前是中文。

---

## 16. 测试与排查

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

### 16.3 常见问题

**构建时报 “Failed to download mappings”**
- 本工程使用 `officialMojangMappings` + Parchment `1.21.11:2025.12.20`。首次构建需要联网下载；若离线，请先确保目录 `~/.gradle/caches/fabric-loom/1.21.11` 和 Parchment 缓存完整，或去掉 `--offline` 联网一次。

**启动即崩溃：找不到 Carpet 类 / 规则没有出现**
- 确认 Carpet 是本版本的 1.21.11 版本（1.4.194 或兼容更新），且 Fabric Loader ≥ 0.18.2；`fabric.mod.json` 对 `carpet` 有硬依赖。
- 规则在 `/carpet` 的 `Litematica AI` 分类下；也可以 `/carpet fakeplayerPrinterEnabled` 直接查询。

**“找不到玩家 X”**
- 先 `/player X spawn`；命令不会自动创建假人。假人生成后需要等待 1–2 个 tick 再使用。

**“无法到达 / 寻路超时”**
- 假人离目标太远或中间区块未加载；把假人传送到打印区附近。
- 如果目标在高处且没有基座，开启脚手架（默认开）并给假人 `minecraft:scaffolding`。
- 查看 `status` 中的“等待项”。

**“缺料”**
- 生存模式需要材料在假人背包，或设置 `/fakeplayerprint supply X x y z`（容器），并保持 `fakeplayerPrinterAllowRestock` 开启。
- 创造模式不需要材料；可以 `/gamemode creative X`。

**“流体延后”一直不消失**
- 说明按当前世界和投影方案，水/岩浆源必然还会流到未就位的固体、易碎件或计划外区域。检查投影是否真的包含完整围堵。
- 如果只是还没建好，等其它层建完；如果永远不能安全，最终会 `BLOCKED`。
- 默认 fluid 权限关闭；需要 `/carpet fakeplayerPrinterAllowFluid true`。

**最终 BLOCKED，但方块看起来都对**
- `status` 会列出 HARD/等待项；常见是缺料、权限关闭、未注册/瞬时方块、流动流体目标没有源、或需要更长时间才稳定的红石属性。查看 `load` 的警告和 `status` 的“无法还原”表。
- 检查是否是 `DONE_WITH_WARNINGS`（仅有 SOFT 动态属性差异，例如自激侦测器环导致红石灯常亮）。

**假人不动 / 被别的插件控制**
- 本任务启动时会清空该假人的 ActionPack 动作。启动后不要再用 `/player <name>` 手动控制同一个假人。任务期间不要同时运行其它假人控制器。

**服务器卡顿**
- 减少流体源、增大 `fakeplayerPrinterPlaceDelayTicks`、把投影拆小，或先处理掉开放水面。流体模拟在开放区域可能展开数千格。

### 16.4 测试辅助文件

- `scripts/make_test_schematics.py`：生成 4 个测试投影（小平台、侦测器环、水盆延后、支撑依赖）。
- `scripts/rcon.py`：测试服用的极简 RCON 客户端。
- `examples/schematics/`：生成好的测试投影。

它们只用于测试，不参与模组打包。

---

## 17. 许可与来源

- 模组代码：MIT（见 [LICENSE](LICENSE)）。
- `libs/carpet.jar` 仅作编译/开发服运行时参考，版权与许可归 Carpet 作者所有（其 jar 内附带原始许可文件）。
- Litematica 仅定义了 `.litematic` 文件格式；本项目没有复制其源码，也没有在运行时依赖它。
- Baritone 仅作为算法与架构的概念来源；本项目没有复制其源码，也没有在运行时依赖它。

---

## 18. 后续可做

- 把 Baritone 的 `Movement` 完整子集（跑酷、跳跃搭桥、避障成本）进一步移植。
- 写入方块实体 NBT（1.21.11 数据组件 API）。
- 成对放置床/双格植物、活塞伸出状态的自动预处理。
- 多补给点/容器内容搜索、潜影盒物品内容的读取。
- 任务持久化、GUI/HUD、打印前预览与耗时预估。
- 更轻量的流体模拟缓存与增量更新（按受影响区域失效）。
