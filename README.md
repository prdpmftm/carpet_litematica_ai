# Carpet Litematica AI

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.11-3f9b47?style=flat-square)
![Fabric](https://img.shields.io/badge/Fabric-Loader%20%E2%89%A50.18.2-9b6a3f?style=flat-square)
![License](https://img.shields.io/badge/License-MIT-blue?style=flat-square)
![Version](https://img.shields.io/badge/Version-0.0.7--beta-orange?style=flat-square)

**让 Carpet 假人看懂 Litematica 投影，从底层开始自动施工。**

Carpet Litematica AI 是面向 **Minecraft 1.21.11（Fabric）** 的 Carpet 附加模组。你只需放好 `.litematic` 投影、生成一个 Carpet 假人，再执行一条命令，假人就会按投影放置方块；可以选择逐层、最近优先或连通簇顺序，用 `pos1` / `pos2` 框选位置或只打印子区域，设置多个补给点后自动搜索箱子/潜影盒取料，高处够不到时会搭脚手架或水平桥，遇到水和红石也会先评估风险。模组还能还原方块实体数据、精细还原铁轨形状与告示牌朝向/文本，预处理床/门/活塞等成对或伸出状态，并支持任务持久化、HUD、打印前预览与重启恢复。

> 这不是 Baritone 的整包移植。它只重写了与“投影打印”相关的服务端逻辑，不依赖 Litematica 或 Baritone 的运行时代码，**客户端无需安装**。

> **当前版本：`0.0.9-beta`（测试版）**。建议先在测试存档中使用，并做好备份。完整变更见 [CHANGELOG.md](CHANGELOG.md)。

---

## ✨ 核心特性

- **🧱 按投影打印**：读取 `.litematic`，把非空气方块按投影坐标放入世界。
- **🧭 多策略构建调度**：支持 `LAYER_ASC`（从下往上逐层）、`NEAREST_FIRST`（最近优先）、`CLUSTER_BFS`（连通簇 + BFS）；当前层遇到暂时无法到达/缺料/流体或侦测器延后时可以跳过并回填。
- **🛤️ 铁轨精确还原**：直线、弯道、坡道、动力/探测/激活铁轨按投影 `shape` 放置；坡道等待高端支撑，弯道降低优先级等待相邻铁轨，放置后延迟复查并在邻居改写时自动修正，形状不匹配不再被当作 SOFT 放行。
- **🪧 告示牌完整还原**：站立式、墙面式、天花板悬挂、墙面悬挂告示牌按投影朝向与支撑放置；支持正反面文本、颜色、发光与上蜡，兼容旧版 `Text1..Text4` / `Color` / `GlowingText` 字段，文本/样式差异只计为 SOFT 警告。
- **📐 两点框选与子区域**：用 `pos1` / `pos2` 框选对齐位置，或用 SUBSET 模式只打印/补全选区内的投影方块。
- **🎯 方块状态精确还原**：楼梯朝向、半砖、漏斗/活塞朝向、中继器档位、比较器模式、含水方块等都会尽量按投影状态放置。
- **🧾 方块实体数据**：还原告示牌文本、箱子/木桶/漏斗等容器内容、旗帜图案、头颅皮肤等常见方块实体数据；非 OP 假人自动剥离命令方块/刷怪笼高危字段。
- **🧩 成对与预处理**：床、门、双格植物只从主半格触发并自动补全另一半；伸出活塞改为放置未伸出底座，活塞头/移动块不再单独放置。
- **✅ 逐层校验**：每层完成后检查方块和状态，发现缺口会重试补齐；最终再全量验收，结果分为完成、完成但有警告、阻塞。
- **🧱 当前层不允许静默封顶**：中心/不可达目标连续重试失败、铁轨形状重复失效、逐层 HARD 校验失败时，会停在当前层并广播世界坐标与原因，不会直接跳层留下中心空层；清障后会定时重试。
- **💧 流体防冲毁与缓存**：放置水/岩浆源前先模拟扩散；会冲毁红石元件或围堵还没建好时自动延后。模拟结果按源缓存，只对附近变化做增量失效。
- **🔴 侦测器与红石安全**：分析侦测器链、环和周边红石元件；侦测器会等到它面对的方块稳定后再放，降低误触发风险。
- **🪜 自动脚手架复用**：够不到高处方块时逐格搭脚手架；同一工作区还有待放方块时保留并复用，不再“放一块拆一次”，最后再统一回收。
- **❄️ 雪地脚手架**：1 层薄雪直接替换；2–7 层厚雪在允许破坏时先清理、否则安全跳过；8 层雪和雪块作为完整支撑，在其上方放置脚手架，并做放后校验与 `SNOW_LAYER_BLOCKED` 诊断。
- **🧗 脚手架登顶**：沿已有脚手架柱向上攀爬，到顶层后松跳/松潜行并横向迈上平台；不要求允许新建脚手架。多人使用时脚手架柱按 (x,z) 独占预约，避免抢放和误拆。
- **🤝 多假人协作**：通过 `/fakeplayerprint join` 让 2–8+ 假人共享同一投影任务；目标/脚手架独占租约、按有效目标数量的分区/小簇、密度惩罚、软障碍避让、层屏障、缺料/卡死/离线接管和确定性优先级都已接入。`status` 显示 `BUILDING / MOVING / RESTOCKING / YIELDING / WAITING / STALLED`、租约数、`waitingFor` 与脚手架占用。
- **🏃 进阶移动**：支持 1–3 格安全缺口跑酷、水平脚手架桥、危险方块绕行，并保持头顶净空校验；寻路会优先选择已建地板/楼梯/半砖/台阶，站在临时脚手架上的代价约为普通行走的 8 倍。
- **📦 多补给点与潜影盒检索**：可绑定多个命名/编号补给点，按距离与库存自动选择；在补给点周围搜索箱子、木桶和潜影盒，并读取潜影盒内部物品。
- **💾 任务持久化与恢复**：任务、选区、构建顺序、延后队列与补给点保存到存档目录，服务器重启后可用 `resume` 恢复。
- **📊 HUD、GUI 与预览**：ActionBar 实时显示进度/速度/ETA；`gui` 提供可点击操作面板；`preview` 在开打前统计缺料、风险和耗时。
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

从 [Releases](https://github.com/prdpmftm/carpet_litematica_ai/releases) 下载 `carpet_litematica_ai-0.0.9-beta.jar`，放进服务端的 `mods/`，并确认已安装：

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
/fakeplayerprint preview Builder
/fakeplayerprint gui Builder
```

`pause` 会停止移动和搭脚手架；`resume` 继续暂停任务，或在服务器重启后从 `world/carpet_litematica_ai/tasks.json` 恢复保存的任务；`stop` 移除任务并清理临时脚手架（正常完成时也会逐格拆除）。`preview` 是只读预检，`gui` 会显示一个带“暂停/继续/校验/状态/停止”可点击按钮的聊天面板。

重启恢复流程：先让假人在同维度上线（`/player Builder spawn`），再执行 `/fakeplayerprint resume Builder`。恢复时会把假人传送到存档中保存的位置，并重新核对世界中的已完成方块。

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
| `/fakeplayerprint join <假人> <主假人>` | 让一个在线 Carpet 假人加入主假人的协作任务，共享目标/脚手架租约、流体缓存和层屏障 |
| `/fakeplayerprint supply <假人> <x> <y> <z>` | 旧版单位置语法：设置/替换为该假人的唯一“默认”补给点 |
| `/fakeplayerprint supply add <假人> <x> <y> <z> [label]` | 添加一个补给点；标签可包含空格 |
| `/fakeplayerprint supply list <假人>` | 列出该假人的所有补给点 |
| `/fakeplayerprint supply remove <假人> <编号或标签>` | 按从 1 开始的编号或标签删除补给点 |
| `/fakeplayerprint preview [假人]` | 只读预检：待放置数、缺料 Top 8、风险项与耗时预估 |
| `/fakeplayerprint gui <假人>` | 显示聊天面板，带可点击的暂停/继续/校验/状态/停止按钮 |
| `/fakeplayerprint verify <假人> [layerY]` | 手动校验当前层、指定层或全部层 |
| `/fakeplayerprint status [假人]` | 查看已加载投影、任务状态、进度、等待项、缺料清单等 |
| `/fakeplayerprint pause <假人>` | 暂停移动和搭脚手架，已搭出的脚手架保留 |
| `/fakeplayerprint resume <假人>` | 恢复暂停的任务；没有活跃任务时尝试从 `tasks.json` 恢复保存的任务 |
| `/fakeplayerprint stop <假人>` | 停止任务并清理临时脚手架 |

补充说明：

- **load**：一次只保留一个已加载投影，再次 `load` 会替换；会自动去除首尾空白、成对引号，把 `\` 规范为 `/`，并在缺少 `.litematic` 后缀时补全。文件不存在时会显示实际尝试读取的规范化路径；名字不能越出 `schematics/` 目录。
- **start**：会释放该假人当前的 Carpet 动作；同一个假人已有运行中/暂停中的任务时会拒绝启动；任务绑定启动时的维度。不写坐标时必须有完整选区；显式坐标在 ALIGN 模式下仍按完整投影打印，在 SUBSET 模式下作为投影原点并应用选区裁剪。
- **join**：成员必须已经在同一维度上线；主假人任务必须是运行中或暂停中。成员从当前共享层开始，领取自己的目标/脚手架租约；目标范围、构建顺序、共享流体缓存与红石分析沿用主任务。
- **supply**：每个假人可以有多个补给点；补货时会选“最近且当前有货”的一个点，并在其周围 `fakeplayerPrinterSupplySearchRadius` 格内搜索箱子、陷阱箱、木桶和潜影盒方块。容器里的潜影盒物品会通过 1.21+ `CONTAINER` 数据组件读取，材料可直接从盒内提取；潜影盒本身会留在原容器中。旧版 `supply <假人> <x> <y> <z>` 仍可用，但会替换掉现有多点列表。
- **preview**：`preview [假人]` 不会修改世界；带假人名时用假人当前所在位置（或完整选区）作为预览锚点，并比较假人背包 + 所有补给点库存。没有指定假人时仍会统计方块、风险和耗时，但跳过材料对比。
- **gui**：聊天面板中的按钮通过点击事件执行对应 `/fakeplayerprint` 指令；RCON/控制台看不到可点击效果，仍可直接执行这些命令。
- **verify**：不填 `layerY` 时，LAYER_ASC 运行中校验当前层、最终阶段校验全部层；NEAREST_FIRST / CLUSTER_BFS 无层概念，直接校验全部选区目标。填了数字会优先按世界 Y 解释，越界时才按层索引解释。
- **status**：不带假人名显示全局摘要和可恢复任务；带名字显示层号、进度、速度/ETA、延后项、缺料、无法到达/无法还原项、方块实体、预处理、补给点和流体缓存统计。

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
| `fakeplayerPrinterAllowBlockEntityNbt` | `true` | 允许写回告示牌、容器物品、旗帜等方块实体数据 |
| `fakeplayerPrinterShowHud` | `true` | 通过 ActionBar 向同维度真实玩家/主控假人显示任务 HUD |
| `fakeplayerPrinterVerifyEachLayer` | `true` | 每层完成后校验，有 HARD 错误时阻止推进 |
| `fakeplayerPrinterRedstoneSafety` | `true` | 启用侦测器链分析与后置放置策略 |
| `fakeplayerPrinterHopperSafeScaffold` | `true` | 漏斗/漏斗矿车附近逐个、贴身拆脚手架 |
| `fakeplayerPrinterAllowCollab` | `true` | 允许 `/fakeplayerprint join` 让多个假人协作同一投影任务 |
| `fakeplayerPrinterCollabMode` | `SECTOR` | 协作分配：`SECTOR` 按目标数量分区；`NEAREST_SPREAD` 最近目标加防扎堆密度惩罚 |
| `fakeplayerPrinterCollabLeaseTicks` | `100` | 目标独占租约的无进展超时（tick）；过期后其他假人可接管 |
| `fakeplayerPrinterCollabClusterSize` | `4` | 每个协作假人优先认领的相邻目标小簇大小 |
| `fakeplayerPrinterCollabMaxWaitTicks` | `60` | 等待其他假人/让出目标后的重试间隔（tick） |
| `fakeplayerPrinterSupplySearchRadius` | `4` | 补给点周围搜索箱子/木桶/潜影盒的半径（0–8） |
| `fakeplayerPrinterBuildOrder` | `LAYER_ASC` | 构建顺序：`LAYER_ASC` 逐层 / `NEAREST_FIRST` 最近优先 / `CLUSTER_BFS` 连通簇 BFS |
| `fakeplayerPrinterPlaceDelayTicks` | `2` | 每次放置/破坏后的 tick 间隔（限制在 0–100） |

> 默认**不允许**放置水/岩浆源。投影里包含水或岩浆时，需要先手动打开 `fakeplayerPrinterAllowFluid`；若没有可靠围堵，任务会一直处于流体延后状态。

> `fakeplayerPrinterBuildOrder` 每个 tick 都会重新读取，任务运行中可切换；切换后会按新顺序重新扫描。`LAYER_ASC` 在当前层遇到暂时性 HARD/SOFT 等待时会跳过并回填，权限关闭等需要玩家处理的 HARD 等待仍会暂停任务。被中心不可达、铁轨形状失效或逐层校验反复失败标记为“阻塞”的目标不会被当作可忽略项跳过，任务会停在当前层并报告坐标。

> `fakeplayerPrinterAllowBlockEntityNbt` 关闭后，方块状态仍会照常放置，但不会写告示牌文本、容器内容等。即使开启，假人缺少管理员权限时也会剥离命令方块 `Command` 与刷怪笼实体配置，避免越权写入。

> `fakeplayerPrinterShowHud` 显示的是 ActionBar，不会打开真正的 GUI 窗口；想查看更完整的文本摘要请用 `/fakeplayerprint status`，想点击按钮请用 `/fakeplayerprint gui`。

---

## 🧠 工作方式（玩家视角）

### 构建顺序与校验

- 只把投影中的**非空气方块**当作目标；投影里的空气格不会被清空，避免破坏周围地形或已有机器。
- 目标位置如果放着错误方块，会先破坏再放置正确方块。
- **`LAYER_ASC`**：从最小 Y 层逐层向上。当前层遇到暂时无法到达、缺料、流体延后或侦测器等待时，会先跳过该目标继续处理其它目标，条件满足后再回填；权限关闭等需要玩家处理的问题仍会暂停任务。跨度大于 6×6 的水平层会优先处理中心目标、再由内向外推进。每层完成后校验；中心不可达、铁轨形状重复失效或逐层 HARD 校验反复失败时不会推进到上一层，会停在当前层并报告。
- **`NEAREST_FIRST`**：在全投影范围内优先选择离假人最近的可放置目标，减少折返跑动。
- **`CLUSTER_BFS`**：把目标按 26 邻域分成连通簇，先处理离假人最近的簇，簇内按 BFS 顺序推进。
- 无论哪种顺序，红石粉、火把、门、铁轨、告示牌等需要支撑的方块都必须等支撑就位后才放置；坡道铁轨还会额外等待高端方块，告示牌会区分站立/墙面/悬挂式支撑；流体和侦测器安全策略始终生效。
- 逐层校验（`fakeplayerPrinterVerifyEachLayer`）在 `LAYER_ASC` 下生效；`NEAREST_FIRST` 和 `CLUSTER_BFS` 是全局顺序，最终会做全量校验。
- 最终结果：
  - `DONE`：全部一致；
  - `DONE_WITH_WARNINGS`：只剩动态属性差异，例如自激侦测器环导致红石灯常亮；
  - `BLOCKED`：最终校验仍存在无法还原的问题；
  - 运行中遇到中心不可达或逐层校验反复失败时，任务不会静默跳层，而是保持运行、停在当前层显示“当前层阻塞”，并输出坐标与原因；清障后会定时重试，成功后自动继续。

### 方块实体数据与成对/活塞预处理

- 投影里的 `TileEntities` / `BlockEntities` 会按局部坐标绑定到目标方块；放置后通过 1.21+ 的 `ValueInput` / components 接口写回方块实体。已实测告示牌文本与箱子内容。
- 告示牌支持站立、墙面、天花板悬挂和墙面悬挂；正反面文本、颜色、发光与上蜡状态都会还原。旧版 `Text1..Text4` / `Color` / `GlowingText` / `IsWaxed` 会自动转换为 1.21+ 的 `front_text` / `back_text` / `is_waxed`。上蜡在文本写完后最后设置；文本/样式差异只在规则开启时以 SOFT 校验，不会为了轻微序列化差异反复挖放。
- 方块实体的 `x/y/z/id` 会被剥离，坐标由实际世界位置决定。假人没有管理员权限时，命令方块 `Command`、`LastOutput` 和刷怪笼 `SpawnData`/`SpawnPotentials` 等高危字段会被跳过并给出提示。
- 床只从 `FOOT` 触发一次放置，自动补全 `HEAD`；门、双格花只从 `LOWER` 触发并补全 `UPPER`。副半格不会单独消耗材料。
- 伸出活塞只放置“朝向正确的未伸出底座”；`piston_head` 和 `moving_piston` 不再单独放置、也不参与状态报错。等红石电路就位后，活塞可由电路正常伸出。

### 流体

- 放置水/岩浆源前，会在服务端模拟流体扩散，检查是否可能冲毁易碎红石元件、未建好的围堵或计划外区域。
- 有风险的目标会延后，其它方块继续打印；等围堵和易碎元件就位后会自动重新检查。
- **含水方块与水生植物不再误判为液体**：楼梯、栅栏等含水方块的主材料仍是方块本身，只有真正的水/岩浆源才消耗桶；海带、海草等也不会被当作液体源或易碎设施。
- **含水方块两步放置**：先放干态方块（`waterlogged=false`），再用水桶只把 `waterlogged` 改成 `true`；缺桶时保持干态并等待，不会拆掉重放或重复扣主材料。水化后会归还空桶。
- **放水与种植顺序**：围挡、内部干态方块先就位；水源 / 含水方块水化 / 需要水的海带、海草按当前层门禁推进。海带、海草必须等目标格已有水（源水或流动水）后才种下。
- **当层放水门禁**：当前层还有已具备放水条件但尚未放置的水源、待水化的含水方块，或等待本层/已建层水流的水生植物时，不推进下一层、不提前封顶。只有确实依赖更高层结构的流体才允许跨层；到达最后一层时会复查下层遗留的水源、含水方块和水生植物。
- 水源、水化和水生植物放置前会检查其他玩家/假人的占用；被占用的目标会等待，不会把方块放到别人身体里。水化与植物需要的水仍按原版扩散产生。
- 流动水/岩浆格不会逐个用物品放置，而是依赖源方块扩散；如果投影中只有流动格没有源，可能无法补齐。
- 每个任务维护 `FluidFlowCache`：按源缓存模拟结果，方块变化只把水平 8 格、垂直 ±4 格内的缓存条目设为 dirty；下一次检查该流体时才重算，不会每 tick 全图重算。`status` 会显示命中率、重算次数和 dirty 数。

### 侦测器与红石

- 侦测器会最后放置，并等待它面对的方块达到预期状态，减少提前触发。
- 侦测器环会被识别并提示；环内无法避免的触发会在最终结果中体现为警告。
- 投影包含 `piston_head`、`moving_piston` 等瞬时状态时会提示“将预处理”；它们不会单独放置，伸出活塞会改为未伸出底座。

### 脚手架与漏斗

- 寻路优先使用已建地板、楼梯下半砖/台阶和建筑表面；站在临时脚手架上的 A* 代价约为普通行走的 8 倍。普通寻路到不了高处时才会尝试搭脚手架，脚手架材料固定为 `minecraft:scaffolding`，最大高度 48 格。
- **雪层**：1 层雪直接替换，2–7 层雪在允许破坏时清理，8 层雪/雪块作为完整支撑在其上方放置；放后检查确实是脚手架，失败会给出 `SNOW_LAYER_BLOCKED` 原因。
- **脚手架上升**：寻路支持柱内向上节点；假人先对齐柱中心，再按住跳跃上升，到达顶层后松开跳跃/潜行并横向迈上平台，只有完全站稳平台才继续放置。即使 `fakeplayerPrinterAllowScaffold=false`，也能攀爬已有脚手架。
- **脚手架下降**：寻路支持沿连续脚手架柱垂直上下，下降代价低于绕路/新搭脚手架和危险跳落；目标位置优先选择非脚手架站位。假人会先对齐柱中心，再潜行下降到目标层，停在层上并水平走出脚手架到平台后才允许放置，不会滑到底或停在柱中。
- 下降和走出柱体期间会暂停该柱的拆/搭与回收，避免拆掉脚下脚手架。只有本任务登记的临时脚手架会被回收，世界/地形/投影中的脚手架不会被误拆。
- 同层或上一层目标隔着空气缺口时，会尝试“跳跃搭桥”：先跳上脚下第一格脚手架，再沿水平桥走到交互距离内。每格都会登记到同一个 `ScaffoldTracker`，目标完成后从桥尾逐格回收。受原版脚手架横向链最多 7 格限制，过长的悬空桥会失败并延后目标。
- 放置完一个目标后**不会立刻拆脚手架**：只要假人还能从当前脚手架够到其它可放置目标（`LAYER_ASC` 下包括继续推进到下一层后复用），就会保留；没有可达目标、脚手架挡住目标位置、需要去远处区域或整个任务结束时才回收。
- 脚手架会记录在任务内的临时脚手架表中；同一柱位短时间内拆了又建会被记录为抖动，并临时提高保留优先级，减少反复拆搭。
- 脚手架目前**不会**自动从补给点补充，需要事先放进假人背包；创造模式不消耗也不回收。
- 漏斗或漏斗矿车附近会启用更谨慎的拆除方式，物品直接进假人背包；背包空间不足或外部破坏脚手架时会等待或报告。

### 多假人协作

- 一个任务使用 `/fakeplayerprint join <成员> <主假人>` 加入协作。成员必须在线、同一维度，并沿用主任务的投影、锚点/选区、构建顺序和锚点范围。
- 同一任务共享 `CollabTaskContext`：目标独占租约、脚手架柱独占预约、`FluidFlowCache`、红石侦测器分析和逐层屏障。目标/脚手架租约超时后，其他健康假人可以接管；暂停会释放目标租约并保留已搭脚手架。
- `SECTOR` 模式按当前层有效目标数量切成相邻小簇并优先处理本区；`NEAREST_SPREAD` 用最近目标加“附近其他活跃假人越多代价越高”的密度惩罚。两种模式都支持工作窃取：本区无目标或目标被占用时，可以去认领其他未占用目标。
- 同一 tick 内按“脚手架移动/出口 > 关键放置 > 租约数量 > UUID”顺序裁决；目标/脚手架抢占冲突用 `waitingFor` 记录，等待超过阈值后释放/切换。
- `LAYER_ASC` 下所有健康成员共享同一个当前层；只有整层目标全部按世界状态完成、允许的跨层 SOFT 等待之外没有缺口时才推进。一个成员离线、暂停、缺料或卡住不会永久拖住其他人：其租约会过期/让出，健康成员接管该目标，任务继续逐层校验。
- 寻路会把其他活跃假人的当前格、面向下一格和正在处理的目标当作软障碍，鼓励绕行而不是硬挤；门口/脚手架井的死锁由租约、等待超时和独占柱位共同规避。

### 自动补货

- 生存模式下会统计假人背包里的材料；缺料且允许补货时会按“距离 + 是否有货”选择一个补给点，再在该点周围搜索箱子、陷阱箱、木桶和潜影盒方块。
- 直接库存优先；直接库存不足时，会通过 1.21+ 的 `CONTAINER` 数据组件读取并提取周围容器中潜影盒物品里的材料。潜影盒本身不会被拿走，材料数量会同步写回其组件。
- 只取当前缺口对应的物品，不会顺手清空箱子；补给后仍有缺口会继续重试，直到成功或阻塞。
- `fakeplayerPrinterSupplySearchRadius` 控制搜索半径，默认 4 格；旧版 `supply <假人> <x> <y> <z>` 仍兼容，但会清除该假人的其它补给点。

### 寻路、防顶头与区块

- 假人通过服务端动作真实行走、跳跃；起跳和向上搭脚手架前会严格检查头顶净空（`feet + 2`），不会在天花板正下方原地反复顶头。
- 遇到 1–3 格宽的安全缺口时会尝试助跑跳跃，要求对岸可站立且起跳/落点有足够净空；路径代价会提高岩浆、火、灵魂火、仙人掌、甜浆果丛、岩浆块、细雪等危险格的权重，能绕就绕。
- 多目标可选时，会适当降低假人正上方 1–2 格目标的当前优先级，减少提前把自己封在屋顶下方的概率；若目标方块与假人自身位置重合，会先尝试在交互半径内让位到替代站位。大面积水平层按离层中心的距离由内向外推进，最后从边缘退出。
- 当某个目标因头顶受阻、位移停滞或脚手架无法起跳而暂时不可达时，会自动标记为延后可达（`DEFERRED_REACH`），立即切换打印其它可达方块，等冷却结束或假人换位后再自动回填。连续多次不可达（或逐层校验反复失败）会记录为当前层阻塞，保持任务运行并约每 10 秒重试；不会当作空层直接封顶。
- 目标超出可搜索范围或需要跨越未加载区块时会等待/延后，把假人放近通常能解决。
- 任务会为投影目标所在区块申请临时区块加载票据，任务结束或停止时释放。

### 持久化、HUD 与打印前预览

- 运行中/暂停的任务会周期性保存到 `world/carpet_litematica_ai/tasks.json`，暂停、正常关服和任务完成时也会更新。保存内容包含投影文件名、维度、原点、玩家位置、构建顺序、当前层、进度、选区、延后/阻塞队列与补给点。
- 服务器重启后，假人上线时会收到恢复提示；先 `/player <假人> spawn`，再 `/fakeplayerprint resume <假人>`。恢复时会自动把假人传送到保存位置，并以世界中的实际方块状态重新核对进度。
- `fakeplayerPrinterShowHud` 开启时，每 10 tick 通过 ActionBar 向同维度真实玩家（以及主控假人自身）发送状态、进度、速度与 ETA。它不会打开 GUI 窗口。
- `/fakeplayerprint gui <假人>` 在聊天栏输出可点击的暂停/继续/校验/状态/停止按钮；RCON/控制台只看到文字。
- `/fakeplayerprint preview [假人]` 是只读预检：统计待放置数、风险项、缺料 Top 8 和耗时；缺料对比会同时计算假人背包与所有补给点容器/潜影盒库存。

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
- 或设置补给点：`/fakeplayerprint supply add X x y z [label]`，并保持 `fakeplayerPrinterAllowRestock` 开启；`supply list X` 可查看当前点；
- 补给点周围会搜索箱子、陷阱箱、木桶和潜影盒（半径 `fakeplayerPrinterSupplySearchRadius`）；容器里的潜影盒物品也能读取内部材料；
- `status` 会显示具体缺料；`preview X` 会对比背包 + 补给点库存给出缺料 Top 8；
- 创造模式不需要材料，可执行 `/gamemode creative X`。

**服务器重启后任务丢了？**
先确认投影文件仍在 `config/carpet_litematica_ai/schematics/`，然后生成同维度假人并执行 `/fakeplayerprint resume <假人>`。任务保存在 `world/carpet_litematica_ai/tasks.json`；已完成方块以世界状态为准重新核对。关服或崩溃前的最后几 tick 不保证已落盘。

**想看进度/耗时，或者像 GUI 一样操作？**
`/fakeplayerprint preview [假人]` 做只读预检；`/fakeplayerprint status <假人>` 查看速度与剩余时间；`/fakeplayerprint gui <假人>` 显示可点击按钮。ActionBar HUD 由规则 `fakeplayerPrinterShowHud` 控制。

**开启流体后一直延后？**
说明按当前世界和投影方案，水/岩浆仍可能流到未就位的固体、易碎件或计划外区域。检查围堵是否完整；也确认已执行 `/carpet fakeplayerPrinterAllowFluid true`。

**最终 BLOCKED，但看起来方块都对？**
用 `/fakeplayerprint status` 查看 HARD/等待项和“无法还原”表，常见原因有缺料、权限关闭、未注册方块、瞬时状态、流动流体没有源等。只有动态属性差异时任务应是 `DONE_WITH_WARNINGS`。

**假人不动，或被别的插件控制？**
`start` 会清空该假人的 ActionPack 动作。启动后不要再手动 `/player <name>` 控制同一个假人，也不要同时运行其它假人控制器；需要接管时先 `stop`。

**服务器卡顿？**
流体模拟已按源缓存并做局部失效，但开放水面仍可能展开数千格；可减少投影中的流体源、增大 `fakeplayerPrinterPlaceDelayTicks`，或把投影拆小。

**启动崩溃，提示找不到 Carpet 类 / 规则不出现？**
确认 Carpet 是 1.21.11 的对应版本（1.4.194 或兼容更新），Fabric Loader ≥ 0.18.2；本模组对 Carpet 有硬依赖。规则在 `/carpet` 的 `Litematica AI` 分类下。

---

## 📌 当前进度、限制与免责声明

### 当前进度

这是 `0.0.9-beta` 测试版本，在 `0.0.8-beta` 基础上修复雪地脚手架、多个假人争抢同一脚手架、已有脚手架无法登顶平台，并加入目标/脚手架独占租约、动态分区/工作窃取、共享层屏障与确定性优先级的多假人协作。`0.0.9-beta` 已在无头开发服验证：1/3/8 层雪与雪块、三假人脚手架争抢、三假人 5 层 160 目标建筑、缺料/离线接管、已有脚手架登上平台，以及 0.0.8 的流体/含水/下降回归。详细记录见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

### 已知限制

1. **只打印非空气目标**；投影中的空气格不会主动清空。
2. **方块实体覆盖范围有限**：已实测箱子物品、四种告示牌形态与旧版文本转换；模组/版本差异较大的 NBT、物品动态组件、展示框/实体数据仍可能不完整。容器内容写回后还会受游戏逻辑影响；非 OP 假人写入命令方块/刷怪笼时会剥离高危字段。
3. **伸出活塞不是原样还原**：只放置未伸出底座并跳过 `piston_head`/`moving_piston`，需要红石电路随后把活塞伸出；最终状态不会强行保持伸出。
4. **流动流体不逐个放置**：只放源，依赖扩散；只有流动格没有源的投影可能无法补齐。海带、海草等水生植物不会创造水，必须等目标格已有水源/流动水；含水方块需要水桶，且水化只改 `waterlogged`，不会凭空造水。
5. **其它瞬时/生成状态仍未支持**：如 `bubble_column`、传送门、`fire/soul_fire`、`tall_seagrass` 等，非世界中已有状态仍可能导致 `BLOCKED`。
6. **成对方块依赖主半格**：床必须有 `FOOT` 目标、门/双格花必须有 `LOWER` 目标才会自动补全；SUBSET 模式下副半格不在选区内时会拒绝放置主半格。低矮空间内若假人被已打印底层包围，仍可能无法跳出让位。
7. **脚手架限制**：固定消耗 `minecraft:scaffolding`，塔高最多 48 格、不会自动从补给点补充。水平桥只适用于同层或上一层目标，且大段悬空脚手架链最多 7 格，超过会延后。柱体上升/下降要求目标层有可走出的落脚平台；断裂、悬空或平台被围住的脚手架柱会使攀爬失败并延后。8 层雪按服务端 14/16 碰撞面处理，脚手架放在它上方一格；雪块/8 层雪不会被替换。
8. **单维度**：任务绑定启动时维度；假人换维度后任务停住，不会跨维度追赶。
9. **补给搜索范围有限**：只搜索补给点周围 `fakeplayerPrinterSupplySearchRadius` 格内的箱子、陷阱箱、木桶和潜影盒方块；不搜索漏斗、熔炉等其它容器。多个补给点覆盖同一批容器时，`preview` 的合计库存可能重复计算。
10. **任务持久化不是自动执行**：需要在服务器重启后让假人上线并手动 `resume`；必须保留原投影文件并使用同一维度。已完成方块以世界状态重新核对，关服/崩溃前最后几 tick 的进度可能未写入；玩家不在线时保存的快照没有恢复位置。协作租约、脚手架柱预约和共享层状态不写入存档，重启后需重新 `join`。
11. **寻路范围有限**：A* 每步最多下落 3 格，跑酷只处理 1–3 格安全缺口，水平桥需要可生成的安全路径；过远或复杂地形仍可能等待/失败。已支持站立在建筑地板、楼梯和半砖/台阶上；自动攀爬梯子尚未实现，梯子较多的建筑仍可能需要脚手架或手动引导。
12. **流体缓存不是全局事务**：任务自身的放置/破坏、脚手架变化和玩家破坏事件会使附近缓存 dirty；其它模组或命令直接 `setBlock` 的外部修改可能不会被立即感知，必要时重启任务。
13. **不是完整 Baritone**：没有实现自由挖掘隧道、鞘翅、矿物扫描等与投影打印无关的功能。
14. **直接服务端放置**：不保证兼容禁止直接 `setBlock` 的反作弊服务器。
15. **界面语言**：规则名称/描述提供中英双语；自定义命令输出目前为中文。
16. **HUD 是 ActionBar 文本**：`gui` 也只是聊天面板，不是独立 GUI 窗口；ActionBar 只发给同维度真实玩家和主控假人，RCON/控制台看不到。
17. **子区域模式只处理选区内目标**：不会校验/清理选区外方块，最终校验也只检查选区内目标。
18. **选区是服务器全局的**：所有操作者共用当前选区；多人同时框选会互相覆盖。
19. **NEAREST_FIRST / CLUSTER_BFS 不做逐层校验**：它们是全局顺序，只做最终全量校验；需要逐层校验请使用 LAYER_ASC。
20. **区域预览是粒子边框**：不会保存为持续显示的区域；重新执行 `region preview` 才会再显示。
21. **协作范围有限**：协作上下文只在当前服务器进程内有效，成员必须与主任务同维度、同投影/锚点/选区；重启后需重新加入。柱位独占期间其他假人不直接复用同一根正在使用的脚手架，而是排队、另选基座或分流；跨服务器、信号通信和自定义玩家间消息未实现。

### 以后可能做（尚未实现）

- 更完整的 Baritone Movement 子集（自由挖掘隧道、鞘翅、矿物扫描等）
- 服务器启动后自动恢复任务，以及更完整的已完成位置快照
- 真正的客户端 GUI 屏幕、BossBar 多任务面板
- 覆盖更多 BlockEntity/物品组件类型与模组数据
- 更细粒度的补给容器搜索与库存去重
- 全局方块变化事件驱动的流体缓存失效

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

- `build/libs/carpet_litematica_ai-0.0.9-beta.jar`
- `build/libs/carpet_litematica_ai-0.0.9-beta-sources.jar`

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
