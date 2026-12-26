# 开发与构建

本文档面向开发者与维护者；玩家安装和使用请看 [README](../README.md)。

## 构建

需要 JDK 21：

```bash
./gradlew build
```

产物：

- `build/libs/carpet_litematica_ai-0.0.10-beta.jar`（发布用）
- `build/libs/carpet_litematica_ai-0.0.10-beta-sources.jar`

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
│   ├── BuildOrder.java               构建顺序枚举
│   ├── BuildScheduler.java           目标范围、连通簇与 BFS 顺序
│   ├── ScaffoldManager.java          脚手架塔生命周期
│   ├── ScaffoldTracker.java          脚手架坐标/目标关联/抖动历史
│   ├── MaterialHelper.java           材料统计/消耗/补给
│   └── HopperSafety.java             漏斗和漏斗矿车探测
├── region/
│   ├── RegionSelection.java          服务器当前框选、模式与投影原点
│   ├── RegionClip.java               子区域局部坐标裁剪范围
│   └── RegionManager.java            全局选区入口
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
5. 没有任何候选时：
   - 存在不可跳过的 HARD 等待（权限关闭等）→ 暂停等待；
   - `LAYER_ASC` → 跳过暂时性等待后做层校验/推进；被跳过的目标保留在 waitReasons，后续轮次回填；
   - `NEAREST_FIRST` / `CLUSTER_BFS` → 空闲 20 tick 后进入最终校验；
   - 最终阶段做全量验收。

所有等待会带原因，`status` 可见。

### 6.2.1 构建调度、区域裁剪与脚手架复用（0.0.2-beta）

- **WaitInfo 可跳过标记**：缺料、暂时无法到达、区块未加载、流体/侦测器延后等 HARD/SOFT 等待标记为 skippable；破坏/放置/移动权限关闭等需要玩家修改规则的 HARD 等待不可跳过。`LAYER_ASC` 的层推进只被不可跳过的 HARD 等待阻挡。
- **BuildScheduler**：`candidatePositions` 根据顺序决定候选范围（逐层 vs 全局）。`CLUSTER_BFS` 用 26 邻域做连通分量，簇按离假人距离排序，簇内从最近目标开始 BFS；顺序在任务期间保持稳定。
- **BuildOrder 规则**：`fakeplayerPrinterBuildOrder` 默认 `LAYER_ASC`，每个 tick 重新读取，运行中切换会触发重新扫描。
- **区域裁剪**：`PrinterJob` 构造时根据 `RegionClip` 生成 scopedTargets；候选、材料统计、进度、手动/自动校验、最终验收都只遍历 scopedTargets。空选区在 `PrinterManager.startJob` 阶段拒绝。
- **区域模式**：`RegionSelection.Mode.ALIGN` 以选区最小角为锚点打印完整投影；`SUBSET` 以 origin 为投影原点，用选择框裁剪。旧式 `start <假人> <x> <y> <z>` 在 ALIGN 模式保持完整打印，在 SUBSET 模式把显式坐标当作投影原点。
- **脚手架延迟回收**：目标完成后不再立即 requestTeardown；脚手架保持 READY。下一次选择时，只在假人能直接够到（`INTERACT_REACH = 4.5`）的目标里复用；在 `LAYER_ASC` 下如果当前层已经没有“尚未等待、但够不到”的目标，会保留脚手架跨过层校验/推进，下一层仍可直接复用；没有可达目标且（或）当前层还有够不到的目标、脚手架占用目标位置、需要去远处或任务结束时回收。
- **ScaffoldTracker**：记录当前塔的脚手架坐标、服务过的目标、释放时间与抖动重建次数；同一柱位 240 tick 内重建会写 WARN 日志，并给新塔 40–160 tick 的保留窗口（仅在无可达目标时生效，避免抖动）。
- **防止脚手架占用目标**：`ServerPathfinder.findTowerBase` 增加 forbidden 谓词；脚手架候选柱体的每一格都不能是 scoped 投影目标。
- **漏斗安全拆除**：`HopperSafety.nearHopperForScaffold` 检查曼哈顿距离 3 内和正下方 5 格柱体内的漏斗/漏斗矿车，按原有谨慎模式逐个贴身拆除。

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
- 只有真正的液体方块（`LiquidBlock`）登记为 `fluidSource`/`fluidFlow`；含水楼梯、栅栏等含水方块以及海带、海草等水生植物是普通方块目标。`FluidTargets` 提供液体/含水/植物分类和源水-流动水同族判断；`ItemResolver` 对含水方块使用“主方块 + 附加桶”，对植物使用方块物品。
- `WaterloggedPlacement` 把含水方块分为 `DRY`（先干放）和 `WATERLOG`（只改 `waterlogged=true`）两步；水化不破坏/重放方块实体数据、不重复扣主材料，并归还空桶。
- 模拟中当前世界已经是水或流动水时按同一流体族放行；已存在的含水固体视为围挡，不作为流动通道；计划中的水生植物允许水流通过。结果额外记录缺失围挡位置和需水植物位置，供放水顺序判断。
- `PrinterJob.blockLayerForCurrentFluid` 在当前层收尾时读取当前/下层（最后一层读取全部）水源模拟，区分“缺本层/下层围挡”和“只依赖上层”。已具备条件的水源、待水化的含水方块、等待本层或已建层水流的水生植物会阻止推进/封顶；依赖更高层的水源允许留待下一层。
- `FluidFlowCache` 的 `get` 支持投影选区限制；缓存按源位置与流体种类保存，区块/世界变化继续按原范围失效。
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

### 10.1 脚手架柱下降

- `ServerPathfinder.neighbors` 增加柱内直上/直下节点：`isScaffoldingStand` 识别柱顶和柱内站位，`isScaffoldingColumnNode` 允许柱内节点站立；垂直代价 4，不叠加普通脚手架的高额支撑代价，确保下降比绕路、新搭脚手架和 3 格危险跳落便宜。
- `findPath` / `findPathExcluding` 先搜索非脚手架目标站位；只有找不到时才回退到脚手架站位。这样目标层有平台时不会停在柱中。
- `ServerNavigator` 新增下降状态：先在柱中心附近对齐，再 `setSneaking(true)` 下降；到达路径中最后一段脚手架节点的 Y 后松开潜行，切到出口索引并水平走出；`isArrived`、`tickTowards`、`tickToCell` 在下降或尚未离开柱体时都不判定到达。
- `PrinterJob` 在下降/待离开阶段不会用 `navigator.withinInteractReach` 抢占放置；`ScaffoldManager` 与 `requestScaffoldTeardown` 在这两个阶段暂停该柱的拆/搭/回收。

### 10.2 雪层脚手架

- 新增 `ScaffoldSupport`：区分 1 层薄雪、2–7 层厚雪、8 层雪和雪块。1 层薄雪永远可替换；2–7 层仅 `fakeplayerPrinterAllowBreak=true` 时清理；8 层雪和雪块作为完整支撑，脚手架放在其上方。
- 8 层雪在 1.21.11 的实际碰撞高度是 14/16（不是满格）；`ServerPathfinder.isStandable` 允许站在任意雪层上，但 `isTowerBase` 只在可替换雪层/8 层雪上选择基座。8 层雪基座在 `ScaffoldManager` 中按“基座格上方一格”起塔，保留下方雪层。
- 放脚手架前统一走 `ScaffoldManager.placeScaffoldCell`：厚雪清理、薄雪替换、放后确认方块确实是 `minecraft:scaffolding`；失败返回 `SNOW_LAYER_BLOCKED` 原因。
- `isTowerBase`/`isStandable` 还会识别雪块和 8 层雪为完整支撑；桥接支撑格复用同一套清理/替换逻辑。

### 10.3 脚手架上升与登顶

- `ServerPathfinder` 继续提供柱内向上节点；`isScaffoldAscentStep` 要求目标格是脚手架，避免把普通跳跃误判成攀爬。
- `ServerNavigator` 增加 `ALIGN_CENTER → CLIMB_UP → EXIT_PLATFORM`：先水平对中，再持续按住跳跃并保持向心微调；到达顶层后松开跳跃/潜行、切到出口索引，横向移动到实体平台。下降/上升/待离开任一阶段都不提前判定到达或允许 `PrinterJob` 放置。
- `PrinterJob.canInteractNow` 与 `ScaffoldManager` 的暂停条件同时覆盖下降、上升、待离开；`fakeplayerPrinterAllowScaffold=false` 只禁止新建临时脚手架，不阻止沿已有脚手架攀爬。

### 10.4 四级脚手架与接入塔

- Level 0 仍由普通寻路承担；只有普通路径失败才进入脚手架分支。
- Level 1 接入塔：`startAccessToward` 以“楼板/平台边缘可站格”为高度焦点，塔高不超过 `MAX_ACCESS_HEIGHT=16`，基座必须相邻可走；`tryProactiveAccess` 在目标高于脚部 1 格以上且存在已建楼板时主动触发，避免先砌外围墙封住入口。
- 接入塔跨层：目标仍在建筑上时，先把假人安全放回自建塔顶，再 `extendTowerForAccess` 原地加高到新楼板；`abortActive`/`selectAndStart` 对 `accessTower` 不主动拆塔，任务结束统一清理。
- Level 2 外侧作业塔沿用 48 格上限；已就位塔通过 `retargetOrExtend` 原地加高。Level 3 用 `isNarrowTowerSite`/窄空间规则拒绝，窄竖井/三面围堵的柱位和基座都不进入脚手架。
- 目标/柱位失败分别做 60→160→320、100→200→400 tick 退避；静置/偏航/回塔失败不再立即拆整塔。

### 10.5 MSPT 预算与负缓存

- `ServerPathfinder` 单次硬上限 3500；`findPath` 先 1200 低预算，再按需 3500 高预算。每游戏 tick 所有假人共享 12000 节点/8 次搜索；预算耗尽时返回空并置 `lastSearchBudgetLimited`，导航以 `WAITING` 下 tick 继续，基座搜索以“寻路预算耗尽”延后。
- `PrinterJob` 失败目标按 4×4×4 区域写 80 tick 负缓存；区域外目标仍可试，区域内其他目标跳过；玩家移动 4 格或附近方块变化失效。`selectAndStart` 无候选后 5 tick 再扫。
- `FluidFlowCache` 每 tick 最多模拟 2 个源，超预算返回 `Result(deferred=true)`，调用方等待而不是误放；模拟异常只警告一次并延后。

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
  - 新增脚手架柱内直上/直下节点；柱内节点由 `isScaffoldingColumnNode` 允许站立。下降代价 4 低于绕路、新搭脚手架和 3 格跳落；有非脚手架目标站位时优先，只有找不到时才回退到脚手架站位。
- `ServerNavigator` 使用 `carpet.helpers.EntityPlayerActionPack`：
  - `lookAt` 下一节点、`setForward(1)`、`setSprinting(true)`；
  - 需要上一格时调用 `player.jumpFromGround()`；
  - 脚手架柱下降先对齐柱中心，再 `setSneaking(true)` 下降；到目标层后松开潜行、切出口节点、水平走到平台；下降与待离开阶段禁止判定到达。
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
| 命令树 | `/help fakeplayerprint` | 0.0.1 的 8 个基础命令为根级兄弟节点；0.0.2 新增 `pos1` / `pos2` / `region` |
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

这些测试在 0.0.1-beta 期间对核心实现执行；**没有**在最终打包的 jar 上重新跑完整回归。最后的收尾改动只是把 `moisture/age/stage/snowy` 归入 SOFT、补充紧急停止时的落点保护与 README，不改变上述主要路径。构建后请按 16.2 再跑一次最小冒烟测试。

> **0.0.2-beta 注意**：上面是 0.0.1-beta 的回归记录。0.0.2-beta 已通过 `./gradlew build`，并在无头开发服（1.21.11 / Fabric Loader 0.18.2 / Fabric API 0.140.0 / Carpet 1.4.194）完成新功能冒烟：规则与指令注册、选区 ALIGN/SUBSET、三种构建顺序完成 `test_small` 11/11、高空 9 格脚手架连续服务 10 个目标并在完成后清理。尚未完成完整回归，详见 16.3。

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

### 16.3 0.0.2-beta 新增功能验证

已执行的冒烟结果：`fakeplayerPrinterBuildOrder` 三个值均可注册和切换；`pos1`/`pos2`/`region info`/`origin`/`mode subset`/`preview` 正常；ALIGN 选区启动与 SUBSET 裁剪启动均完成（测试 `test_small` 时 SUBSET 为 4/11 目标）；高空测试中 9 格脚手架平台连续服务 10 个目标，完成后无脚手架残留，修复跨层复用后未再出现同一柱位重建告警。以下为可重复的人工验证步骤：

**A. 构建顺序与跳过回填**

1. 加载一个至少 3 层、同层有多个目标的小投影，假人放在附近。
2. 分别执行 `/carpet fakeplayerPrinterBuildOrder LAYER_ASC`、`NEAREST_FIRST`、`CLUSTER_BFS`，用 `status` 确认显示“构建顺序”，并观察移动路径差异。
3. 在 `LAYER_ASC` 下故意让同层一个目标缺料或无法到达：确认其它同层目标继续放置，`status` 显示该目标仍在等待；补料或挪近假人后应回填。
4. 用火把/红石粉等需要支撑的方块验证：在 `NEAREST_FIRST` / `CLUSTER_BFS` 下也不会先于支撑方块被放置。

**B. 脚手架复用**

1. 在高处同一工作区放多个相邻目标，假人准备 32+ 个 `minecraft:scaffolding`。
2. 用 `start` 启动，观察只搭一次塔并连续放置多个目标；`status` 的脚手架行应出现“已服务 N 个目标”。
3. 等该区域完成或脚手架挡住目标后，再确认逐格安全拆除；附近放漏斗测试漏斗中不出现脚手架。
4. 在短时间内重复触发同一柱位，检查日志中是否出现“提高该脚手架的保留优先级”的 WARN。

**C. 框选、对齐与子区域**

1. 执行 `pos1` / `pos2`，确认 `region info` 显示边界、尺寸、体积、与投影尺寸是否匹配。
2. `region preview` 应出现绿色粒子边框；`pos1/pos2` 不写坐标时取玩家当前位置。
3. 对齐模式执行 `start Builder`：聊天栏应显示投影覆盖范围、子区域裁剪关闭；与本模组坐标计算核对边界。
4. 切到 `region mode subset`，设置 `region origin`，再执行 `start Builder`：只处理选区内目标；确认选区外方块不变，`status` 显示子区域目标和 `scopedTotal`。
5. 检查非法情况：`SUBSET` 缺少原点、选区与假人维度不一致、选区与投影无交集，均应给出明确错误而不是启动偏移。

### 16.4 测试辅助文件

- `scripts/make_test_schematics.py`：生成 20 个测试投影（小平台、侦测器环、水盆延后、支撑依赖、临时不可达、头顶阻挡、单柱脚手架、成对/活塞、方块实体、补货、跑酷、水平桥、铁轨、告示牌、当层放水、放水顺序/含水/水生植物、9×5×9 协作石墙、3 个高目标的协作脚手架争抢、10×10×21 五层楼板塔、单方块目标）。
- `scripts/rcon.py`：测试服用的极简 RCON 客户端。
- `examples/schematics/`：生成好的测试投影。

它们只用于测试，不参与模组打包。

### 16.5 0.0.5-beta 回归记录（0.0.4 之后的 DEFERRED_REACH 回填修复）

环境：Minecraft 1.21.11 / Fabric Loader 0.18.2 / Fabric API 0.140.0 / Carpet 1.4.194；无头开发服，超平坦创造/生存测试，RCON 执行命令。

本轮发现并修复的缺口：目标因暂时不可达进入 `DEFERRED_REACH` 后，如果其它目标很快完成，任务会在 60 tick 冷却结束前进入最终校验（`LAYER_ASC` 下还会直接推进下一层）。即使障碍随后清除，延后目标也不会再被重试，最终误报 HARD 差异。修复后：

- 只要还有可重试的 `DEFERRED_REACH` 项，就不进入逐层校验或最终校验。
- 冷却结束或假人移动 ≥ 2 格后，延后目标重新进入候选；成功后清理延后计数。
- 每个目标最多延后重试 3 次；第 4 次仍失败则标记为“无法还原”，避免无限重试。

#### 可重复的受控回填测试

用 `test_defer.litematic`（远处两个石头目标）：

```mcfunction
forceload add 352 -10 368 10
fill 352 63 -10 368 63 10 minecraft:stone
fill 352 64 1 368 65 1 minecraft:stone
tp Builder 360 64 0
carpet fakeplayerPrinterAllowScaffold false
carpet fakeplayerPrinterBuildOrder NEAREST_FIRST
fakeplayerprint load test_defer.litematic
fakeplayerprint start Builder 360 64 -6
```

等待约 1.5 秒，`status` 应显示已有 1 个目标延后、任务仍在运行而不是“最终校验”。随后清除墙体并把假人放到走廊：

```mcfunction
fill 352 64 1 368 65 1 minecraft:air
tp Builder 360 64 1
```

冷却结束后应自动回填第二个目标，最终完成 2/2。把构建顺序切到 `LAYER_ASC` 重复同一流程，也应完成 2/2 且层校验 `HARD=0`。若保留墙体不放行，约 10 秒后应结束为 BLOCKED，状态显示“连续 4 次临时不可达”，日志中共 4 次延后记录、第 4 次后停止重试，不再无限循环。

#### 本轮回归结果

| 测试 | 设置 | 结果 |
|---|---|---|
| `DEFERRED_REACH` 回填（全局顺序） | 临时墙，1.5 秒后清除并换位 | 完成 2/2 |
| `DEFERRED_REACH` 回填（逐层） | 同上，`LAYER_ASC` | 完成 2/2，层校验 HARD=0 |
| 永久不可达终止 | 墙不移除，`LAYER_ASC` | 重试 3 次后 BLOCKED，HARD=1 |
| 头顶阻挡 | `test_head`，2 格高屋顶挡住高处目标 | 高处目标记录“头顶受阻/暂时不可达”，低处目标正常完成；无原地反复起跳；高目标重试后明确阻塞 |
| 低矮空间打印 | `test_small`，屋顶下从投影外围打印 | 11/11，HARD=0，SOFT=0 |
| 缺料跳过与补料 | 生存模式只给 8 块石头，先缺 1 块再补 | 先完成其余目标，补料后 11/11 |
| 流体延后与围堵 | `test_water_defer`，开启流体权限 | 5/5，中心为水源，侦测器/石墙位置无泄漏 |
| 侦测器环 | `test_observer_cycle`，红石安全开启 | 放置 8，HARD=0，仅剩 2 个 SOFT 动态属性，`DONE_WITH_WARNINGS` |
| 漏斗安全拆脚手架 | `test_tower`，生存模式，目标附近有漏斗，自带 32 脚手架 | 目标完成；漏斗为空；假人背包退回 32 脚手架；区域无脚手架残留 |

说明：`test_head` 的高目标最终仍是永久不可达（屋顶阻挡脚手架基座），因此该用例验证的是“及时延后、继续可达目标、有限重试后明确报错”，而不是最终成功。低矮空间中假人若一开始站在投影内部且被已打印底层包围，仍会受限于无法跳跃；本次低矮空间成功用例按文档要求把假人放在投影外围。

### 16.6 0.0.6-beta 进阶功能回归

环境同 16.5。本轮新增/修改的功能及实测结果：

| 测试 | 设置 | 结果 |
|---|---|---|
| 方块实体写入 | `test_nbt`，开启 `fakeplayerPrinterAllowBlockEntityNbt` | 箱子恢复 3 个石头；告示牌前后文本恢复 |
| 方块实体规则关闭 | 同上，关闭规则 | 方块正常放置，箱子/告示牌不写入；状态显示跳过 2 |
| 高危字段剥离 | 命令方块 `Command`、刷怪笼 `SpawnData`，非 OP 假人 | 命令字段为空；刷怪笼实体 id 被剥离；状态/日志有提示 |
| 成对/活塞预处理 | `test_pairs`，生存模式每种材料只给 1 个 | 床/门/双格花/活塞全部完成；只放置 4 个主目标，副半格自动补全且不重复消耗 |
| 活塞状态 | `test_pairs` | 最终为 `piston[extended=false,facing=east]`；`piston_head`/`moving_piston` 未单独放置 |
| 多补给点 | 近处空箱、远处有 3 石头 | 选择远处有货点，完成 11/11；旧版单点语法会替换所有点 |
| 潜影盒检索 | 补给点 2 格外箱中的潜影盒，盒内 3 石头 | 通过 `CONTAINER` 组件取出 3 石头并完成 3/3；潜影盒留在原槽 |
| 暂停/重启恢复 | 子区域 1 格、1 个补给点、保存玩家位置 | 重启后 `resume` 恢复选区/补给点/玩家位置并完成 1/1 |
| 延后队列恢复 | `test_defer`，墙体阻挡并暂停 | `tasks.json` 保存 DEFERRED_REACH；重启恢复后清墙回填完成 2/2 |
| 预览 | 生存模式，0 石头背包、补给点 1 石头、投影需 3 石头 | 输出 `缺料 Top 1：Stone x2`，并给出风险与耗时 |
| HUD/面板 | `test_small`，暂停，`gui`，`status` | 状态显示速度/ETA；GUI 面板输出继续/校验/状态/停止按钮 |
| 3 格跑酷 | `test_parkour`，缺口 3 格，关闭脚手架 | 跑酷跨过缺口，目标完成 |
| 水平桥 | `test_bridge`，4 格宽缺口，生存模式 | 7 格脚手架桥跨过缺口，目标完成；退回起点并退回全部 10 个脚手架 |
| 流体缓存 | `test_water_defer`，开启流体 | 5/5 完成；状态显示命中 1/6、重算 5、dirty 5 |
| 大型投影加载 | `Unnamed.litematic` | 加载成功；23106 个方块实体数据可还原，761 个伸出活塞被预处理，514 个无对应方块的数据被忽略 |

说明：ActionBar HUD 只通过运行日志与状态数据验证，RCON 无法读取客户端 ActionBar；GUI 的点击事件只能在实际客户端中点击验证。水平脚手架桥受原版横向脚手架链最多 7 格限制，超出会延后目标。

### 16.7 0.0.7-beta 铁轨、告示牌、登楼与中心空层回归

环境同 16.5。本轮在 `0.0.6-beta` 基础上修改并实测：

| 测试 | 设置 | 结果 |
|---|---|---|
| 铁轨形状 | `test_rails`，含直线、`south_east` 弯道、`ascending_north` 坡道、动力/探测/激活铁轨与高端支撑 | 50/50 完成，最终校验第 2 层 HARD=0、SOFT=0；逐格确认直线/弯道/坡道与三类功能铁轨的 `shape`、`powered` 与支撑正确 |
| 告示牌形态与数据 | `test_signs`，站立、墙面、天花板悬挂、墙面悬挂、旧版 `Text1..Text4` 共 5 个方块实体 | 39/39 完成，HARD=0、SOFT=0；`data get block` 确认四种形态的 `rotation`/`facing`/`attached`、正反面文本、颜色、发光与上蜡；旧版字段转换后文本/颜色/发光/上蜡一致 |
| 告示牌旧字段 | `test_signs` 中 `Text1..Text4`、`Color=green`、`GlowingText=1`、`IsWaxed=1` | 自动转换为 `front_text`、`front_text.color=green`、`has_glowing_text=1`、`is_waxed=1`；日志有转换提示 |
| 中心/不可达阻塞 | `test_defer`，目标在完全封闭石箱内，锚点 `500 -58 94`，关闭脚手架与破坏 | 可达目标完成后，第 2 个目标记录 4 次临时不可达；任务保持当前层，状态显示“当前层阻塞：1 项（不会静默封顶）”及世界坐标 `500 -58 105`，聊天/日志输出相同坐标与原因 |
| 阻塞自动恢复 | 同上，清除石箱上方与四周的 9×9×9 石头后等待 | 任务约 10 秒内自动重试，完成 2/2，层校验 HARD=0、SOFT=0 |
| 逐层失败不再静默封顶 | 阻塞目标存在时观察状态 | 当前层不推进，不产生中心空层；阻塞项清障并补全后才继续 |
| 登楼（楼梯+半砖） | `test_tower`，`oak_stairs` 通向 `stone_slab[type=bottom]` 平台，关闭脚手架；目标在平台内侧 `(702,-53,704)` | 假人沿楼梯登上半砖平台（站位 `y=-55.5`）后完成 1/1，HARD=0、SOFT=0；未生成脚手架，未破坏方块 |

说明：

- 0.0.7 改变了 0.0.5/0.0.6 的记录行为：达到延后重试上限的目标不再立即结束为 `BLOCKED`，而是停在当前层显示“当前层阻塞”并继续周期重试（约 200 tick）；清障后可自动恢复。`BLOCKED` 现在主要用于最终全量校验仍无法通过的情况。
- 本轮未实现自动攀爬梯子的服务端动作；建筑内的地板、楼梯、下半砖/台阶和建筑表面可作为优先站位，梯子较多的场景仍可能需要脚手架或手动引导。
- 状态输出新增“当前层阻塞”与“铁轨形状复查”统计；阻塞广播包含世界坐标，日志中的延后记录仍使用投影局部坐标。

### 16.8 0.0.8-beta 含水/水生植物与脚手架柱下降回归

环境同 16.5。本轮在 `0.0.7-beta` 基础上修改并实测：

| 测试 | 设置 | 结果 |
|---|---|---|
| 放水顺序 / 含水 / 植物 | `test_fluid_order`，创造，`allowFluid=true` | 79/79 完成，HARD=0、SOFT=0；共放置 81（两个水化步骤）、破坏 49 个原地面草方块；内部固体与含水方块先干放，水源在围挡合拢后放置，楼梯/栅栏随后为 `waterlogged=true`，海带/海草在地面已有水后才出现 |
| 无桶两阶段 | `test_fluid_order`，生存，预铺地面，只给方块与楼梯/栅栏/海带/海草材料，不给水桶 | 楼梯/栅栏保持 `waterlogged=false`；任务停在“本层含水方块 902,-60,102 等待水化”，不提前封顶、不拆重放；补 3 个水桶后完成，消耗 3 桶并归还 3 个空桶 |
| 当层放水 | `test_fluid_layer`，创造，`allowFluid=true` | 47/47 完成；第 1/3 层围挡合拢后水源在当层放下，之后才推进到上层平台；HARD=0、SOFT=0 |
| 流体权限关闭 | `test_water_defer`，`allowFluid=false` | 水源保持未放置，最终报告 1 个 HARD（水源），不误报完成 |
| 脚手架柱下降 | 预建 5×5 中间平台（地板 y=-54，平台面 y=-53）与 10 格脚手架柱（y=-53..-44），`test_tower` 目标在 `(1100,-51,102)`，假人从柱顶 `(1102,-43,102)` 出发，关闭新建脚手架 | 路径走完整柱体；假人最终脚部 y=-53 位于中间平台并完成目标；脚手架柱 y=-53/-50/-44 均保留，未被误拆；下降中未提前放置 |
| 脚手架柱目标优先级 | 同上 | 目标层有非脚手架平台时，寻路不把柱内/柱顶脚手架站位当作目标；下降终点为 y=-53 的出口平台节点，而不是柱中 |
| 多假人占用 | `Guard` 站在水源目标格 `(1202,-60,102)`，其余用 `test_fluid_layer` | 任务运行到 98% 时水源已具备条件但不放置；`Guard` 移开后才补放并完成 47/47 |
| 3 位宽投影 | `test_signs`（39 个目标，调色板 6 → 3 位）和 `test_rails`（50 个目标） | 修复 `LitematicParser.getPacked` 跨 64 位读取后，分别 39/39、50/50 完成，HARD=0、SOFT=0 |

说明：

- `test_fluid_order` 的调色板为 7 项（3 位），首次运行暴露了 `getPacked` 跨 64 位时把下一字左移 `bits - endOffset` 的错误；已按 Litematica 实际实现改为 `endOffset`，同时验证了旧测试投影。
- 含水方块的水化只修改 `waterlogged`，不会破坏/重放方块实体数据；生存模式缺桶时保持干态等待，符合“先干放、后水化”的顺序。
- 水生植物不会创造水，必须等目标格已有水；当前当层门禁也覆盖下层遗留的含水/植物，并在最后一层复查。0.0.8 当时只做轻量多假人占用检查，0.0.9 已扩展为任务/脚手架租约与层屏障。

### 16.9 0.0.9-beta 雪地脚手架、脚手架上升与多假人协作回归

环境同 16.5。本轮在 `0.0.8-beta` 基础上修改并实测：

| 测试 | 设置 | 结果 |
|---|---|---|
| 1 层薄雪、关闭破坏 | `test_tower`，地面铺 `snow[layers=1]`，`allowBreak=false` | 目标完成；基座雪格被脚手架替换，清理后该格为空气，邻近雪层保留 |
| 3 层厚雪、允许破坏 | 地面铺 `snow[layers=3]`，`allowBreak=true` | 目标完成；基座雪层先被清理，清理后基座格为空气，邻近雪层保留 |
| 3 层厚雪、关闭破坏 | 同上，`allowBreak=false` | 不放置任何脚手架；最终阻塞原因明确为 `SNOW_LAYER_BLOCKED：厚雪层需要 fakeplayerPrinterAllowBreak=true` |
| 雪块支撑 | 地面铺 `snow_block`，玩家站在上方 | 目标完成；雪块保持，脚手架放在雪块上方，清理后上方为空气 |
| 8 层雪支撑 | 地面铺 `snow[layers=8]`，玩家实际站在 14/16 碰撞面 | 目标完成；8 层雪保持，脚手架放在其上方一格并清理；验证了 8 层雪不能当普通雪替换 |
| 已有脚手架上平台 | 5×5 平台（面 y=-53）+ 8 格脚手架柱（y=-60..-53），目标 `(3202,-51,102)`，`allowScaffold=false` | 假人沿柱上升并最终脚部 y=-53 站在平台，完成 1/1，未新建脚手架；验证了 `ALIGN_CENTER → CLIMB_UP → EXIT_PLATFORM` |
| 3 假人脚手架争抢 | `test_collab_tower`，3 个高目标，清除地面并保留受限落脚平台 | 3/3 完成；日志中 3 根脚手架柱各只有一个 owner，三个假人排队/分流使用柱位，未出现同列重复搭建 |
| 单目标争抢 | `test_tower`，3 个假人同时启动/加入 | 主假人放置 1，其余 2 人放置 0；目标租约阻止重复认领；全部最终校验通过 |
| 大型分层协作（SECTOR） | `test_collab`（9×5×9 石墙，160 目标，5 层），3 假人，`CollabMode=SECTOR` | 3 人均完成，最终层 5/5 校验 HARD=0、SOFT=0；放置数约 41/59/60（多次运行有波动），层屏障未卡死 |
| 大型分层协作（NEAREST_SPREAD） | 同上，`CollabMode=NEAREST_SPREAD` | 3 人均完成，最终层 5/5 校验 HARD=0；放置数约 55/51/54 |
| 单人离线接管 | `test_rails` 3 假人，1 人被 `kill` 下线 | 离线假人任务停住并显示“假人不在线”；其余 2 人接管完成 50/50，逐层与最终校验 HARD=0；离线假人的目标租约超时释放 |
| 单人缺料接管 | `test_collab` 160 目标，生存，3 假人，仅 Builder 64 石、Alpha 96 石，Beta 0 石，无补给 | Builder 放置 64、Alpha 放置 96、Beta 放置 0；Beta 标记缺料并被租约/屏障排除，其余 2 人完成 160/160，第 5 层校验 HARD=0、SOFT=0 |
| 0.0.8 流体回归 | `test_fluid_order`，最终 0.0.9 代码 | 79/79 完成；放置 81、破坏 49；HARD=0、SOFT=0；水源、含水、海带/海草顺序保持 |

说明：

- 8 层雪在 1.21.11 的实际碰撞高度是 14/16；测试中假人脚部为 `y=-59.125`。实现把 8 层雪作为完整支撑，并在其上方起塔，保留雪层。
- 脚手架柱位日志（`预约脚手架柱`）用于核对并发：同列不会出现第二个 owner；其他假人通过等待、改选目标或另选柱位分流。
- 协作状态（租约、脚手架柱、共享层）只在当前服务器进程内有效，重启后要重新 `join`。

### 16.10 0.0.10-beta 脚手架分级、窄道/深坑与 MSPT 预算回归

环境同 16.5。本轮在 `0.0.9-beta` 基础上修改并实测：

| 测试 | 设置 | 结果 |
|---|---|---|
| 高层楼板塔 | `test_highrise`（10×10×21，5 块 10×10 楼板，共 500 目标），单假人，`allowScaffold=true` | 500/500 完成，最终层 HARD=0、SOFT=0；接入塔 5→10→15 格在建塔层原地加高，服务 3 个楼层目标，最终任务结束回收；未出现从地面反复拆搭长塔 |
| 低矮窄走廊 | 1 格宽、2 格高走廊，目标在走廊另一端；关闭脚手架 | 目标完成，HARD=0、SOFT=0；窄道到达半径收紧并关闭冲刺，未卡在墙角 |
| 1×1 死坑 | 独立封闭窄道内挖 2 格深 1×1 坑，目标在坑后，走廊两端封闭 | 假人保持在坑上方（y=-60），没有跳入坑；目标延后并报告狭窄空间禁止脚手架，未死等 |
| 大投影局部不可达 | `test_collab` 160 目标，3 假人；9×9×9 密封石壳覆盖部分目标，内部目标严格超出 4.5 交互距离 | 任务在第 2/5 层阻塞（密封层目标不可达）；MSPT 平均 17.9ms、P95 56.3ms、P99 191.6ms；日志仅 7 条 `DEFERRED_REACH`，无主线程卡死/刷屏；P99 尖峰仍为已知边界 |

说明：

- 接入塔扫描半径为 8 格，确保假人离开塔边后仍能找到自己的接入塔；回塔失败只允许回到自建接入塔顶继续加高。
- 9×9×9 密封测试中，密封层内多个目标不可达，任务按设计停在当前层并等待清障；该结果用于 MSPT/日志压力，不代表可自动修复不可达区域。
- 窄道单格宽路径的到达半径 0.30、转角/非满格支撑自动关闭冲刺；2–3 格下落必须 `hasPitEscape` 通过。

---

## 17. 多假人协作（0.0.9）

- `CollabTaskContext` 由 `/fakeplayerprint join <成员> <主假人>` 创建/复用，成员共享投影/锚点/选区、`FluidFlowCache`、红石分析和 1 个共享层。
- `TaskReservationManager` 管理目标独占租约：`owner`、`acquiredAt`、`expiresAt`、`priority`。任务在选择前检查他人租约，选中时原子认领；活跃目标每 tick 刷新，暂停/停止/让出时释放，离线/卡死时超时释放。
- `ScaffoldReservationManager` 按 `(x,z)` 柱位管理搭建 owner、TTL、`activeUsers` / `dependentUsers` 与 `CLIMBING/DESCENDING/IDLE`；`ScaffoldManager` 在寻基座时避开他人预约，建/拆前做原子复核，下降/上升/离开柱体期间暂停。
- 分配：`SECTOR` 按各 Y 层的 scoped 目标排序后用 `CollabClusterSize` 切小簇，按已分配目标数量选择最轻成员；`NEAREST_SPREAD` 只用距离和密度惩罚。目标选择把“非本区”作为次级排序，允许在本区无目标或被占用时工作窃取。
- 防扎堆/防堵：候选代价加每个 6 格内其他活跃假人的密度惩罚；`ServerPathfinder.setSoftObstacles` 把其他假人当前格、面向下一格和活动目标作为高代价软障碍；`PrinterManager.tick` 先按“脚手架移动/出口 > 关键放置 > 租约数 > UUID”对同 tick 任务排序。
- 层屏障：`PrinterJob.advanceLayer` 调用 `CollabTaskContext.tryAdvanceLayer`，由 `LayerVerifier` 对整层做全局校验；跳过集合只取可用成员中非“权限/其他玩家/协作”的 SOFT 等待。未完成目标、缺料、阻塞、占用/权限等待都会阻塞屏障。共享层推进后其他成员在 `tickCollab` 中同步。
- 防一人拖累：`isCollabAvailable` 排除离线/暂停/缺料/卡死/让出/完成中的成员；目标租约和无进展超时会释放，健康成员通过正常候选选择接管。`collabStateName` 输出 `BUILDING/MOVING/RESTOCKING/YIELDING/WAITING/STALLED`，并在 `status` 中显示目标/脚手架租约数、`waitingFor` 和柱位占用。

---

## 18. 后续可做

- 把 Baritone 的 `Movement` 完整子集（自由挖掘、鞘翅、矿物扫描等）继续移植。
- 服务器启动后自动恢复任务，并保存更完整的已完成位置快照。
- 真正的客户端 GUI 屏幕和 BossBar 多任务面板。
- 覆盖更多 BlockEntity/物品组件类型与模组数据。
- 更细粒度的补给容器搜索、库存去重。
- 通过全局方块变化事件驱动流体缓存失效（当前已接入任务内变化与玩家破坏事件）。
