# Carpet Litematica AI

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.11-3f9b47?style=flat-square)
![Fabric](https://img.shields.io/badge/Fabric-Loader%20%E2%89%A50.18.2-9b6a3f?style=flat-square)
![License](https://img.shields.io/badge/License-MIT-blue?style=flat-square)
![Version](https://img.shields.io/badge/Version-0.0.4--beta-orange?style=flat-square)

**让 Carpet 假人看懂 Litematica 投影，从底层开始自动施工。**

Carpet Litematica AI 是面向 **Minecraft 1.21.11（Fabric）** 的 Carpet 附加模组。你只需放好 `.litematic` 投影、生成一个 Carpet 假人，再执行一条命令，假人就会按投影放置方块；可以选择逐层、最近优先或连通簇顺序，用 `pos1` / `pos2` 框选位置或只打印子区域，设置补给点后还能自动取材料，高处够不到时会自己搭脚手架，遇到水和红石也会先评估风险。

> 这不是 Baritone 的整包移植。它只重写了与“投影打印”相关的服务端逻辑，不依赖 Litematica 或 Baritone 的运行时代码，**客户端无需安装**。

> **当前版本：`0.0.4-beta`（测试版）**。建议先在测试存档中使用，并做好备份。完整变更见 [CHANGELOG.md](CHANGELOG.md)。

---

## ✨ 核心特性

- **🧱 按投影打印**：读取 `.litematic`，把非空气方块按投影坐标放入世界。
- **🧭 多策略构建调度**：支持 `LAYER_ASC`（从下往上逐层）、`NEAREST_FIRST`（最近优先）、`CLUSTER_BFS`（连通簇 + BFS）；当前层遇到暂时无法到达/缺料/流体或侦测器延后时可以跳过并回填。
- **📐 两点框选与子区域**：用 `pos1` / `pos2` 框选对齐位置，或用 SUBSET 模式只打印/补全选区内的投影方块。
- **🎯 方块状态精确还原**：楼梯朝向、半砖、漏斗/活塞朝向、中继器档位、比较器模式、含水方块等都会尽量按投影状态放置。
- **✅ 逐层校验**：每层完成后检查方块和状态，发现缺口会重试补齐；最终再全量验收，结果分为完成、完成但有警告、阻塞。
- **💧 流体防冲毁**：放置水/岩浆源前先模拟扩散；会冲毁红石元件或围堵还没建好时，自动延后并继续打印其它方块。
- **🔴 侦测器与红石安全**：分析侦测器链、环和周边红石元件；侦测器会等到它面对的方块稳定后再放，降低误触发风险。
- **🪜 自动脚手架复用**：够不到高处方块时逐格搭脚手架；同一工作区还有待放方块时保留并复用，不再“放一块拆一次”，最后再统一回收。
- **📦 自动补货**：材料不足时前往指定箱子/放置的潜影盒取料（每个任务一个补给点）。
- **🛡️ 漏斗安全拆脚手架**：漏斗或漏斗矿车附近会逐个、贴身拆除，物品直接进假人背包，尽量不掉进漏斗。
- **🧭 服务端寻路与防卡死**：使用 Carpet 假人的服务端动作驱动，自己走路、跳跃、靠近目标，不依赖客户端 Baritone；起跳/搭脚手架前会校验头顶净空，遇到头顶阻挡或位移停滞会自动绕行、临时延后（`DEFERRED_REACH`）并先打印其它可达方块，不再原地顶头卡死。
- **🧩 精细权限开关**：按移动、放置、破坏、流体、脚手架、补货、校验、红石安全等分别控制。
- **🤝 对其它 Carpet 附加包友好**：无 Mixin，规则有独立分类，不占用 `/player` 子命令。

---

## 📦 环境要求与兼容性

| 项目 | 要求 |
|---|---|
| Minecraft | `1.21.11` |
| Fabric Loader | `≥ 0.18.2` |
| Fabric API | `≥ 0.140.0+1.21.11` |
| Carpet | `1.4.194+`（需对应 1.21.11 的版本） |
| Java | `21` |
| Litematica | 不需要安装（只用来生成 `.litematic` 投影） |
| Baritone | 不需要安装 |

### 服务端 / 客户端

- 本模组是**服务端逻辑**：命令、Carpet 规则、投影解析、寻路和区块加载都在服务端执行。
- **单人 / 局域网**：把模组放进 `mods/`，由游戏内置服务端加载。
- **多人服务器**：**服务端必须安装**本模组、Fabric API 和 Carpet；客户端无需安装本模组。
- **投影文件放在服务端**，读取路径见下方“放置投影”。

### 兼容性说明

- **GCA / TIS / Org Addition / AMS 等 Carpet 附加包**：本模组不使用 Mixin，不修改 `/player`，规则使用独立的 `litematica_ai` 分类和 `fakeplayerPrinter` 前缀；命令是独立的 `/fakeplayerprint`，与这些附加包的子命令不冲突。
- **Litematica**：仅兼容 `.litematic` 文件格式，没有运行时依赖，也不需要客户端打开 Litematica。
- **Baritone**：不是运行时依赖，也不是完整移植；只实现了与投影打印相关的服务端部分。
- **其它假人控制器**：`start` 会清空该假人的 Carpet ActionPack 动作。请勿同时用其它插件/命令控制同一个假人。
- **反作弊插件**：本模组直接以服务端权威方式写入方块状态，不保证兼容禁止直接 `setBlock` 的服务器。

---

## 🚀 安装与快速上手

### 1. 安装模组

从 [Releases](https://github.com/prdpmftm/carpet_litematica_ai/releases) 下载 `carpet_litematica_ai-0.0.4-beta.jar`，放进服务端的 `mods/`，并确认已安装：

- Fabric API
- Carpet（1.21.11 对应版本）

### 2. 放置投影

把 `.litematic` 放到服务端目录：

```
<服务端根目录>/config/carpet_litematica_ai/schematics/
```

游戏启动后会创建这个目录。也可以使用子目录，例如：

```
.../schematics/machine/big.litematic
```

文件名可以包含空格、中文、连字符、括号等字符。`/fakeplayerprint load` 的 `<file>` 是最后一个参数，直接输入完整文件名即可，不需要加引号；路径分隔符可用 `/` 或 `\`，末尾省略 `.litematic` 时会自动补全。

### 3. 生成假人并放到工地附近

```mcfunction
/player Builder spawn
/tp Builder <x> <y> <z>
```

> 假人需要由你在指令中移动到打印区域附近。本模组不会跨维度传送假人，也不会让它横跨未加载区块赶路。

### 4. 加载、打印和查看状态

```mcfunction
/fakeplayerprint load test_small.litematic
/fakeplayerprint start Builder 0 64 0
/fakeplayerprint status Builder
```

- `start` 的坐标是**投影包围盒的最小角**（x/y/z 都是整数）。
- 投影中每个目标的世界坐标 = 起始坐标 + 投影局部坐标；Y 从最小层开始逐层向上。
- 执行命令需要权限等级 2（`COMMANDS_GAMEMASTER`）。
- 创造模式不需要材料；生存模式需要材料在假人背包，或设置补给点。

带空格、中文和子目录的文件名示例：

```mcfunction
/fakeplayerprint load my house.litematic
/fakeplayerprint load "生电 机器-v1.litematic"
/fakeplayerprint load sub/my build.litematic
```

即使手动输入了成对的双引号或单引号，模组也会自动去掉首尾引号再查找文件。

### 5. 用选区定位或只打印子区域（可选）

**对齐定位**：框选后不写坐标，直接以选区最小角作为投影原点，打印完整投影：

```mcfunction
/fakeplayerprint pos1
/fakeplayerprint pos2
/fakeplayerprint region info
/fakeplayerprint start Builder
```

`pos1` / `pos2` 不写坐标时取玩家当前站立位置；也可以传 `x y z`。`region info` 会显示选区边界、尺寸、体积、已加载投影尺寸是否匹配、选区内目标数量。

**子区域裁剪**：设置投影原点并切到 SUBSET 模式，只处理选区内的投影方块：

```mcfunction
/fakeplayerprint pos1 <x1> <y1> <z1>
/fakeplayerprint pos2 <x2> <y2> <z2>
/fakeplayerprint region origin <原点x> <原点y> <原点z>
/fakeplayerprint region mode subset
/fakeplayerprint start Builder
```

也可以把显式坐标当作投影原点：

```mcfunction
/fakeplayerprint region mode subset
/fakeplayerprint start Builder <原点x> <原点y> <原点z>
```

`region preview` 会用粒子显示选区边框；`region clear` 清空选区并恢复对齐模式。

**切换打印顺序**：

```mcfunction
/carpet fakeplayerPrinterBuildOrder LAYER_ASC
/carpet fakeplayerPrinterBuildOrder NEAREST_FIRST
/carpet fakeplayerPrinterBuildOrder CLUSTER_BFS
```

### 6. 常用管理

```mcfunction
/fakeplayerprint pause Builder
/fakeplayerprint resume Builder
/fakeplayerprint stop Builder
```

`pause` 会停止移动和搭脚手架；`resume` 继续；`stop` 移除任务并清理临时脚手架（正常完成时也会逐格拆除）。

---

## 🔧 指令说明

| 指令 | 作用 |
|---|---|
| `/fakeplayerprint load <file>` | 读取服务端 `schematics/` 目录下的 `.litematic`；支持空格、中文、子目录，手写引号可选 |
| `/fakeplayerprint pos1 [x y z]` | 设置选区第一个角点；不写坐标取玩家当前位置 |
| `/fakeplayerprint pos2 [x y z]` | 设置选区第二个角点；不写坐标取玩家当前位置 |
| `/fakeplayerprint region info` | 显示选区范围、尺寸、体积、模式、原点、与投影尺寸是否匹配、选区内目标数量 |
| `/fakeplayerprint region clear` | 清空选区并恢复对齐定位模式 |
| `/fakeplayerprint region preview` | 用粒子显示选区边框（投影原点另用 END_ROD 标记） |
| `/fakeplayerprint region mode align` | 对齐定位：选区最小角作为投影原点，打印完整投影 |
| `/fakeplayerprint region mode subset` | 子区域裁剪：只处理选区内目标 |
| `/fakeplayerprint region origin [x y z]` | 查看或设置子区域模式的投影原点 |
| `/fakeplayerprint start <假人>` | 按当前选区启动：ALIGN 用选区最小角；SUBSET 用已设置的投影原点并裁剪 |
| `/fakeplayerprint start <假人> <x> <y> <z>` | 把已加载投影分配给假人，起点为投影最小角 |
| `/fakeplayerprint supply <假人> <x> <y> <z>` | 设置自动补货容器坐标（箱子、陷阱箱、放置的潜影盒等） |
| `/fakeplayerprint verify <假人> [layerY]` | 手动校验当前层、指定层或全部层 |
| `/fakeplayerprint status [假人]` | 查看已加载投影、任务状态、进度、等待项、缺料清单等 |
| `/fakeplayerprint pause <假人>` | 暂停移动和搭脚手架，已搭出的脚手架保留 |
| `/fakeplayerprint resume <假人>` | 从暂停处继续 |
| `/fakeplayerprint stop <假人>` | 停止任务并清理临时脚手架 |

补充说明：

- **load**：一次只保留一个已加载投影，再次 `load` 会替换；会自动去除首尾空白、成对引号，把 `\` 规范为 `/`，并在缺少 `.litematic` 后缀时补全。文件不存在时会显示实际尝试读取的规范化路径；名字不能越出 `schematics/` 目录。
- **start**：会释放该假人当前的 Carpet 动作；同一个假人已有运行中/暂停中的任务时会拒绝启动；任务绑定启动时的维度。不写坐标时必须有完整选区；显式坐标在 ALIGN 模式下仍按完整投影打印，在 SUBSET 模式下作为投影原点并应用选区裁剪。
- **supply**：每次只从这一个补给点取料，不会搜索附近其它箱子，也不会读取背包中潜影盒的内容；潜影盒需要放置成方块。任务未启动时设置会暂存，`start` 后生效。
- **verify**：不填 `layerY` 时，LAYER_ASC 运行中校验当前层、最终阶段校验全部层；NEAREST_FIRST / CLUSTER_BFS 无层概念，直接校验全部选区目标。填了数字会优先按世界 Y 解释，越界时才按层索引解释。
- **status**：不带假人名显示全局摘要；带名字显示层号、进度、延后项、缺料、无法到达/无法还原项、补给点等。

---

## ⚙️ Carpet 规则

规则位于 `/carpet` 的 **Litematica AI** 分类下（规则名以 `fakeplayerPrinter` 开头），修改后立即生效：

```mcfunction
/carpet fakeplayerPrinterEnabled
/carpet fakeplayerPrinterAllowFluid true
/carpet fakeplayerPrinterPlaceDelayTicks 2
/carpet fakeplayerPrinterBuildOrder NEAREST_FIRST
```

| 规则 | 默认值 | 作用 |
|---|---:|---|
| `fakeplayerPrinterEnabled` | `true` | 总开关。关闭时任务停止移动/搭脚手架但保留在内存，重新打开后继续 |
| `fakeplayerPrinterAllowMove` | `true` | 允许行走、跳跃、前往补给点/脚手架基座 |
| `fakeplayerPrinterAllowPlace` | `true` | 允许放置目标方块 |
| `fakeplayerPrinterAllowBreak` | `true` | 允许破坏占据目标位置的错误方块 |
| `fakeplayerPrinterAllowFluid` | **`false`** | 允许放置水/岩浆**源**；流体风险模拟始终运行 |
| `fakeplayerPrinterAllowScaffold` | `true` | 允许自动搭拆临时脚手架 |
| `fakeplayerPrinterAllowRestock` | `true` | 允许去补给容器取料 |
| `fakeplayerPrinterVerifyEachLayer` | `true` | 每层完成后校验，有 HARD 错误时阻止推进 |
| `fakeplayerPrinterRedstoneSafety` | `true` | 启用侦测器链分析与后置放置策略 |
| `fakeplayerPrinterHopperSafeScaffold` | `true` | 漏斗/漏斗矿车附近逐个、贴身拆脚手架 |
| `fakeplayerPrinterBuildOrder` | `LAYER_ASC` | 构建顺序：`LAYER_ASC` 逐层 / `NEAREST_FIRST` 最近优先 / `CLUSTER_BFS` 连通簇 BFS |
| `fakeplayerPrinterPlaceDelayTicks` | `2` | 每次放置/破坏后的 tick 间隔（限制在 0–100） |

> 默认**不允许**放置水/岩浆源。投影里包含水或岩浆时，需要先手动打开 `fakeplayerPrinterAllowFluid`；若没有可靠围堵，任务会一直处于流体延后状态。

> `fakeplayerPrinterBuildOrder` 每个 tick 都会重新读取，任务运行中可切换；切换后会按新顺序重新扫描。`LAYER_ASC` 在当前层遇到暂时性 HARD/SOFT 等待时会跳过并回填，权限关闭等需要玩家处理的 HARD 等待仍会暂停任务。

---

## 🧠 工作方式（玩家视角）

### 构建顺序与校验

- 只把投影中的**非空气方块**当作目标；投影里的空气格不会被清空，避免破坏周围地形或已有机器。
- 目标位置如果放着错误方块，会先破坏再放置正确方块。
- **`LAYER_ASC`**：从最小 Y 层逐层向上。当前层遇到暂时无法到达、缺料、流体延后或侦测器等待时，会先跳过该目标继续处理其它目标，条件满足后再回填；权限关闭等需要玩家处理的问题仍会暂停任务。每层完成后校验，支持逐层推进。
- **`NEAREST_FIRST`**：在全投影范围内优先选择离假人最近的可放置目标，减少折返跑动。
- **`CLUSTER_BFS`**：把目标按 26 邻域分成连通簇，先处理离假人最近的簇，簇内按 BFS 顺序推进。
- 无论哪种顺序，红石粉、火把、门、铁轨等需要支撑的方块都必须等支撑就位（`canSurvive`）后才放置；流体和侦测器安全策略始终生效。
- 逐层校验（`fakeplayerPrinterVerifyEachLayer`）在 `LAYER_ASC` 下生效；`NEAREST_FIRST` 和 `CLUSTER_BFS` 是全局顺序，最终会做全量校验。
- 最终结果：
  - `DONE`：全部一致；
  - `DONE_WITH_WARNINGS`：只剩动态属性差异，例如自激侦测器环导致红石灯常亮；
  - `BLOCKED`：存在缺料、权限关闭、无法到达、无法还原等问题。

### 流体

- 放置水/岩浆源前，会在服务端模拟流体扩散，检查是否可能冲毁易碎红石元件、未建好的围堵或计划外区域。
- 有风险的目标会延后，其它方块继续打印；等围堵和易碎元件就位后会自动重新检查。
- 流动水/岩浆格不会逐个用物品放置，而是依赖源方块扩散；如果投影中只有流动格没有源，可能无法补齐。

### 侦测器与红石

- 侦测器会最后放置，并等待它面对的方块达到预期状态，减少提前触发。
- 侦测器环会被识别并提示；环内无法避免的触发会在最终结果中体现为警告。
- 投影包含 `piston_head`、`moving_piston` 等瞬时状态时会提前警告；建议导出投影前让机器处于静止状态。

### 脚手架与漏斗

- 普通寻路到不了高处时会尝试搭脚手架，脚手架材料固定为 `minecraft:scaffolding`，最大高度 48 格。
- 放置完一个目标后**不会立刻拆脚手架**：只要假人还能从当前脚手架够到其它可放置目标（`LAYER_ASC` 下包括继续推进到下一层后复用），就会保留；没有可达目标、脚手架挡住目标位置、需要去远处区域或整个任务结束时才回收。
- 脚手架会记录在任务内的临时脚手架表中；同一柱位短时间内拆了又建会被记录为抖动，并临时提高保留优先级，减少反复拆搭。
- 脚手架目前**不会**自动从补给点补充，需要事先放进假人背包；创造模式不消耗也不回收。
- 漏斗或漏斗矿车附近会启用更谨慎的拆除方式，物品直接进假人背包；背包空间不足或外部破坏脚手架时会等待或报告。

### 自动补货

- 生存模式下会统计假人背包里的材料；缺料且允许补货、已设置补给点时会去容器取出当前需要的数量。
- 只取当前缺口对应的物品，不会顺手清空箱子；补给后仍有缺口会继续重试，直到成功或阻塞。

### 寻路、防顶头与区块

- 假人通过服务端动作真实行走、跳跃；起跳和向上搭脚手架前会严格检查头顶净空（`feet + 2`），不会在天花板正下方原地反复顶头。
- 多目标可选时，会适当降低假人正上方 1–2 格目标的当前优先级，减少提前把自己封在屋顶下方的概率；若目标方块与假人自身位置重合，会先尝试在交互半径内让位到替代站位。
- 当某个目标因头顶受阻、位移停滞或脚手架无法起跳而暂时不可达时，会自动标记为延后可达（`DEFERRED_REACH`），立即切换打印其它可达方块，等冷却结束或假人换位后再自动回填。
- 目标超出可搜索范围或需要跨越未加载区块时会等待/延后，把假人放近通常能解决。
- 任务会为投影目标所在区块申请临时区块加载票据，任务结束或停止时释放。

---

## ❓ 常见问题与排查

**假人在低矮红石空间或天花板下方被头上方块挡住怎么办？**
本模组会在起跳和搭脚手架前校验头顶净空，不会在头顶被挡时原地死循环；若连续移动受阻，会自动把该目标标为 `DEFERRED_REACH`（在 `/fakeplayerprint status` 中显示为“延后可达”），先去打印周边其它可达方块，换位后再回来补齐。如果机器内部非常狭窄、所有外围角度都被堵死导致最终仍有未达目标，建议：
- 临时切换构建顺序（如 `/carpet fakeplayerPrinterBuildOrder NEAREST_FIRST` 或 `CLUSTER_BFS`），让假人从外围顺着结构推进；
- 用 `/fakeplayerprint pos1`、`pos2` 配合 `/fakeplayerprint region mode subset` 把密集区域拆分成若干子区域分段打印；
- 或手动将假人传送到外围开阔可站立位置，让它从侧面/上方补完剩余方块。

**启动后找不到玩家 X / 命令提示找不到假人？**
先执行 `/player X spawn`；本模组不会自动创建假人。生成后等待 1–2 个 tick 再执行打印命令。

**提示“无法到达 / 寻路超时”？**
把假人传送到打印区附近，或检查中间是否被挡。目标在高处时确认已开启脚手架，并给假人准备 `minecraft:scaffolding`。`/fakeplayerprint status` 会显示等待项和延后可达项。

**一直提示“缺料”？**
- 生存模式需要材料在假人背包；
- 或设置补给点：`/fakeplayerprint supply X x y z`，并保持 `fakeplayerPrinterAllowRestock` 开启；
- 创造模式不需要材料，可执行 `/gamemode creative X`。

**开启流体后一直延后？**
说明按当前世界和投影方案，水/岩浆仍可能流到未就位的固体、易碎件或计划外区域。检查围堵是否完整；也确认已执行 `/carpet fakeplayerPrinterAllowFluid true`。

**最终 BLOCKED，但看起来方块都对？**
用 `/fakeplayerprint status` 查看 HARD/等待项和“无法还原”表，常见原因有缺料、权限关闭、未注册方块、瞬时状态、流动流体没有源等。只有动态属性差异时任务应是 `DONE_WITH_WARNINGS`。

**假人不动，或被别的插件控制？**
`start` 会清空该假人的 ActionPack 动作。启动后不要再手动 `/player <name>` 控制同一个假人，也不要同时运行其它假人控制器；需要接管时先 `stop`。

**服务器卡顿？**
减少投影中的流体源，增大 `fakeplayerPrinterPlaceDelayTicks`，或把投影拆小。开放水面的流体模拟可能展开数千格。

**启动崩溃，提示找不到 Carpet 类 / 规则不出现？**
确认 Carpet 是 1.21.11 的对应版本（1.4.194 或兼容更新），Fabric Loader ≥ 0.18.2；本模组对 Carpet 有硬依赖。规则在 `/carpet` 的 `Litematica AI` 分类下。

---

## 📌 当前进度、限制与免责声明

### 当前进度

这是 `0.0.4-beta` 测试版本，基于 `0.0.3-beta` 修复了 `/fakeplayerprint load` 无法直接加载带空格、中文或子目录投影文件名的问题。`0.0.4-beta` 已在无头开发服实测通过：带空格/中文/引号/子目录/反斜杠文件名、省略 `.litematic` 后缀、缺失文件错误提示和 `../` 越界拒绝。`0.0.3-beta` 已重点修复假人被头上方块挡住后原地顶头卡死停止打印的问题，并补全头部净空校验、替代站位让位与 `DEFERRED_REACH` 临时延后回填机制。`0.0.2-beta` 已在无头开发服（Minecraft 1.21.11 / Fabric Loader 0.18.2 / Fabric API 0.140.0 / Carpet 1.4.194）实测通过：新规则与指令注册、选区对齐/子区域打印、三种构建顺序完成 `test_small`（11/11），以及高空脚手架连续服务 10 个目标并在完成后安全清理。`0.0.3-beta` 的头顶阻挡修复及完整回归建议先在测试存档中验证。详细记录和验证步骤见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

### 已知限制

1. **只打印非空气目标**；投影中的空气格不会主动清空。
2. **不写入方块实体 NBT、不生成实体**：箱子内容、告示牌文字、刷怪笼数据、展示框内容等不会还原。
3. **瞬时/生成状态不支持**：如 `piston_head`、`moving_piston`、`bubble_column`、传送门、`fire/soul_fire`、`tall_seagrass` 等；非世界中已有状态往往会导致最终 `BLOCKED`。
4. **流动流体不逐个放置**：只放源，依赖扩散；只有流动格没有源的投影可能无法补齐。
5. **多格方块未原子化成对放置**：床、双格植物、门等不保证完整还原；门通常能按从低到高的顺序成功，但床/双格植物可能出现半格或反复失败。
6. **脚手架限制**：固定消耗 `minecraft:scaffolding`，最大高度 48 格，不会自动补充；不同工作区之间仍可能需要搭拆多座塔。
7. **单维度**：任务绑定启动时维度；假人换维度后任务停住，不会跨维度追赶。
8. **单补给点**：不会搜索附近其它容器，也不读取背包中潜影盒的内容；潜影盒必须放置成方块。
9. **不持久化**：任务、已加载投影、补给点暂存都只在内存，服务器重启会丢失。
10. **寻路范围有限**：A* 每步最多下落 3 格，水平搜索范围有限；目标过远或地形复杂时可能等待/失败。
11. **流体模拟可能较重**：开放水面可能扩散数千格，并在扫描时重复计算。
12. **不是完整 Baritone**：没有实现跑酷、自由挖掘隧道、鞘翅、矿物扫描等与投影打印无关的功能。
13. **直接服务端放置**：不保证兼容禁止直接 `setBlock` 的反作弊服务器。
14. **界面语言**：规则名称/描述提供中英双语；自定义命令输出目前为中文。
15. **子区域模式只处理选区内目标**：不会校验/清理选区外方块，最终校验也只检查选区内目标。
16. **选区是服务器全局的**：所有操作者共用当前选区；多人同时框选会互相覆盖。
17. **NEAREST_FIRST / CLUSTER_BFS 不做逐层校验**：它们是全局顺序，只做最终全量校验；需要逐层校验请使用 LAYER_ASC。
18. **区域预览是粒子边框**：不会保存为持续显示的区域；重新执行 `region preview` 才会再显示。
19. **尚无 GUI/HUD 或耗时预估**，任务也不会自动恢复到重启前。

### 以后可能做（尚未实现）

- 写入方块实体 NBT（数据组件 API）
- 成对放置床、双格植物、活塞伸出状态预处理
- 多补给点、容器内容搜索、读取潜影盒物品
- 任务持久化、GUI/HUD、打印前预览与耗时预估
- 更完整的 Baritone Movement 子集（跑酷、跳跃搭桥、避障）
- 更轻量的流体模拟缓存与增量更新

### 免责声明

本模组会直接修改世界。请先在测试存档或备份后使用；在公共服务器使用前确认服务器规则和插件兼容性。测试版可能存在未知问题，欢迎通过 Issues 反馈。

---

## 🛠 开发者与构建

<details>
<summary>展开构建命令与开发资料</summary>

需要 JDK 21：

```bash
./gradlew build
```

发布产物：

- `build/libs/carpet_litematica_ai-0.0.4-beta.jar`
- `build/libs/carpet_litematica_ai-0.0.4-beta-sources.jar`

`libs/carpet.jar` 只用于编译和开发服，不会打进模组 jar。项目使用 Gradle 9.6.1、Fabric Loom 1.17.21、官方 Mojang 映射 + Parchment `1.21.11:2025.12.20`。

开发说明见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)，包含：

- 项目结构与模块职责
- 构建调度器、区域裁剪与脚手架追踪器的实现说明
- `.litematic` 解析、状态机、流体模拟、红石分析等实现细节
- 服务端寻路与 Baritone 对照
- 完整测试回归表、最小冒烟测试和测试辅助文件
- 与其它 Carpet 附加包的实现层兼容说明

`fabric.mod.json` 的 `environment` 保持 `*`：本模组逻辑全在服务端，但这样单人和局域网的内置服务端才能加载；改成 `server` 会让单人和局域网也失效。

</details>

---

## 📄 开源协议与致谢

- 模组代码采用 **MIT** 许可证，见 [LICENSE](LICENSE)。
- `libs/carpet.jar` 仅用于编译/开发环境参考，版权与许可归 Carpet 作者所有。
- Litematica 提供 `.litematic` 文件格式；本项目没有复制其源码，也没有运行时依赖。
- Baritone 作为算法与架构概念来源；本项目没有复制其源码，也没有运行时依赖。
- 感谢 Fabric、Carpet、Litematica 及 Minecraft 社区的工具与文档。
