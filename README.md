# Carpet Litematica AI

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.11-3f9b47?style=flat-square)
![Fabric](https://img.shields.io/badge/Fabric-Loader%20%E2%89%A50.18.2-9b6a3f?style=flat-square)
![License](https://img.shields.io/badge/License-MIT-blue?style=flat-square)
![Version](https://img.shields.io/badge/Version-0.0.25--beta-orange?style=flat-square)

**让 Carpet 假人看懂 `.litematic` 投影，在服务端自动寻路、搭脚手架、挖掘清场、补货并协作施工。**

> - **服务端必需，客户端可选**：逻辑全部运行在服务端，不依赖 Litematica 或 Baritone 运行时代码；客户端装同版本 jar 可获得仿 Litematica 快捷控制面板，并可自动读取 Litematica 已放置投影位置（无额外网络包，兼容专用服与其它 Carpet 附加包）。
> - **当前版本：`0.0.25-beta`（测试版）**，建议先在测试存档体验。完整变更见 [CHANGELOG.md](CHANGELOG.md)，技术细节见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

---

## ✨ 核心特性

- **📂 直读 Litematica 投影与放置位置**：优先读取 `schematics/` 目录；用 Litematica 放置好投影后，直接站进投影范围执行 `/fpgo` 或点 `/fpui` 的「投影内启动」即可自动同步文件、坐标、旋转与镜像，无需手动选点。
- **🎛️ 客户端快捷面板（可选）**：支持自定义快捷键（默认未绑定）或 `/fpui`、`/fakeplayerprintui` 打开仿 Litematica 的 4 分页面板（任务控制 / 投影选择 / 选区定位 / 规则配置），支持在线假人 `◀/▶` 切换、投影关键词搜索分页、一键清场与规则切换。
- **⛏️ 生存拟真挖掘与受困脱困**：打印前自动自上而下清理投影区域并多轮扫尾，也支持 `/fpclear`、`/fakeplayerprint clear` 独立/多假人分区清场；受阻或被困时自动挖除障碍（严禁破坏已完成投影与邻岩浆方块）；自动切背包最优工具、消耗耐久、低耐久保护与满包自动暂停提示。
- **🤝 多假人连续分区协作**：`/fakeplayerprint join` 支持 2–8+ 假人协作同一投影（含清场与打印阶段），按长轴/2D 网格划分连续领地、共享目标与脚手架租约、自动防扎堆与掉线接管。
- **🧭 服务端安全寻路与脚手架**：自动避开深坑/虚空边缘（边缘自动潜行防跌落、禁止跨虚空切角与跑酷）、支持水中上浮脱困、优先沿已建楼板施工、高层自动搭接入塔/作业塔与水平桥，漏斗附近贴身回收脚手架。
- **🎯 精确方块与安全防护**：支持 `LAYER_ASC` / `NEAREST_FIRST` / `CLUSTER_BFS`、逐层校验、铁轨跨层形状锁定、含水方块两阶段水化、告示牌/容器/旗帜等 NBT 还原、流体扩散预演防冲毁与侦测器红石防误触发。
- **📦 多补给点、潜影盒与持久化**：支持多补给点自动搜箱/木桶/潜影盒取料，支持选区对齐/子区裁剪、ActionBar HUD、打印前预览与重启后 `resume` 恢复。

---

## 📦 环境要求

| 项目 | 要求 |
|---|---|
| Minecraft | `1.21.11` |
| Fabric Loader / API | Loader `≥ 0.18.2`，Fabric API `≥ 0.140.0+1.21.11` |
| Carpet | `1.4.194+`（1.21.11 对应版本） |
| Java | `21` |

---

## 🚀 快速上手

1. **安装模组**：从 [Releases](https://github.com/prdpmftm/carpet_litematica_ai/releases) 下载正式包 `carpet_litematica_ai-0.0.25-beta.jar`（无需 `-sources.jar`），放入服务端 `mods/`（单人/想用快捷面板与自动读投影位置则同步放入客户端 `mods/`）。
2. **放好投影**：直接用 Litematica 把 `.litematic` 投影放到世界里（文件位于 `schematics/` 目录）。
3. **启动打印 / 清场**：
   - **免选点一键启动（推荐）**：走进 Litematica 投影范围内，输入 `/fpgo Builder`（或打开 `/fpui` 点击 **投影内启动 / 投影内清场**），自动同步位置、旋转与镜像并开始施工！
   - **纯指令方式**：
     ```mcfunction
     /player Builder spawn
     /fakeplayerprint load my_build.litematic
     /fakeplayerprint start Builder ~ ~ ~
     ```
4. **多假人协作（可选）**：再生成假人后执行 `/fakeplayerprint join Builder2 Builder` 即可自动分区协作（打印与挖掘清场均支持）。
5. **放置水/岩浆（默认关闭）**：若投影含水/岩浆源，需先执行 `/carpet fakeplayerPrinterAllowFluid true`（模组仍会自动模拟围堵，防止冲毁红石）。

---

## 🔧 常用指令

| 指令 | 说明 |
|---|---|
| `/fpgo [假人]` / `/fpclear [假人]` | 站在 Litematica 投影范围内直接一键启动打印或挖掘清场（自动同步旋转/镜像） |
| `/fpui` / `/fakeplayerprintui` | 打开客户端仿 Litematica 快捷控制面板（需客户端安装） |
| `/fakeplayerprint load <file>` | 加载投影（支持 Tab 补全、中文、空格与子目录） |
| `/fakeplayerprint start <假人> [x y z]` | 按选区或指定坐标（投影最小角）启动打印（可自动先预清场地） |
| `/fakeplayerprint clear <假人> [x y z]` | 独立启动自上而下挖掘清场（投影空气/错位区或 `pos1/pos2` 选区） |
| `/fakeplayerprint place / placeclear <假人> <x> <y> <z> <旋转> <镜像> <file>` | 一步加载并按指定坐标、旋转与镜像启动打印/清场（`/fpgo` 底层指令） |
| `/fakeplayerprint join <假人> <主假人>` | 加入主假人的多假人协作打印或挖掘清场任务 |
| `/fakeplayerprint pause / resume / stop <假人>` | 暂停、恢复（支持重启后读档恢复）或停止并清理脚手架 |
| `/fakeplayerprint status [假人]` | 查看全局或单个假人的进度、等待/阻塞项与协作状态 |
| `/fakeplayerprint preview [假人]` | 打印前只读预检（方块数、缺料、流体/红石风险与耗时） |
| `/fakeplayerprint verify <假人> [layerY]` | 手动校验当前层、指定层或全投影 |
| `/fakeplayerprint gui <假人>` | 打开聊天栏可点击控制面板（纯服务端也可用） |
| `/fakeplayerprint pos1 / pos2 [x y z]` | 框选对齐或子区域角点 |
| `/fakeplayerprint region <info\|preview\|clear\|mode\|origin>` | 选区信息、粒子预览、切换 `align`/`subset` 与原点 |
| `/fakeplayerprint supply <add\|list\|remove> <假人> ...` | 管理多补给点（自动搜索周围箱子、木桶与潜影盒） |

---

## ⚙️ Carpet 规则（`litematica_ai` 分类）

常用修改示例：`/carpet fakeplayerPrinterAllowFluid true`、`/carpet fakeplayerPrinterPreClearAir false`。

<details>
<summary>展开全部 24 项 Carpet 规则与默认值</summary>

| 规则 | 默认值 | 说明 |
|---|---:|---|
| `fakeplayerPrinterEnabled` | `true` | 总开关 |
| `fakeplayerPrinterAllowMove` | `true` | 允许行走、跳跃与前往补给点/脚手架 |
| `fakeplayerPrinterAllowPlace` | `true` | 允许放置方块 |
| `fakeplayerPrinterAllowBreak` | `true` | 允许破坏错误占位方块与挖掘清场 |
| `fakeplayerPrinterPreClearAir` | `true` | 打印前自动由上至下清理投影内空气区与错位方块（保留已正确方块，含多轮扫尾） |
| `fakeplayerPrinterAutoDigEscape` | `true` | 寻路受阻或被困时自动挖除障碍非投影方块 |
| `fakeplayerPrinterRealisticMining` | `true` | 生存拟真挖掘（自动切最优工具、渐进破坏、扣耐久、满包/低耐久暂停） |
| `fakeplayerPrinterToolMinDurability` | `5` | 工具低耐久保护阈值（剩余耐久 ≤ 该值时停止使用并暂停提示） |
| `fakeplayerPrinterAllowFluid` | **`false`** | 允许放置水/岩浆源（流体防冲毁模拟始终开启） |
| `fakeplayerPrinterAllowScaffold` | `true` | 允许自动搭拆临时脚手架与脚手架桥 |
| `fakeplayerPrinterAllowRestock` | `true` | 允许前往补给点（含潜影盒）自动补货 |
| `fakeplayerPrinterAllowBlockEntityNbt` | `true` | 允许写回告示牌、容器、旗帜等方块实体数据 |
| `fakeplayerPrinterShowHud` | `true` | 在 ActionBar 显示实时进度、速度与 ETA |
| `fakeplayerPrinterVerifyEachLayer` | `true` | `LAYER_ASC` 下每层完成后校验再推进 |
| `fakeplayerPrinterRedstoneSafety` | `true` | 启用侦测器链分析与后置放置 |
| `fakeplayerPrinterHopperSafeScaffold` | `true` | 漏斗/漏斗矿车附近贴身逐格回收脚手架 |
| `fakeplayerPrinterAllowCollab` | `true` | 允许 `/fakeplayerprint join` 多假人协作 |
| `fakeplayerPrinterCollabMode` | `SECTOR` | `SECTOR` 连续空间分区 / `NEAREST_SPREAD` 就近防扎堆 |
| `fakeplayerPrinterCollabLeaseTicks` | `100` | 协作目标租约无进展超时（tick） |
| `fakeplayerPrinterCollabClusterSize` | `4` | 协作小簇参数 |
| `fakeplayerPrinterCollabMaxWaitTicks` | `60` | 协作让出后的重试间隔（tick） |
| `fakeplayerPrinterSupplySearchRadius` | `4` | 补给点周围搜索容器半径（0–8） |
| `fakeplayerPrinterBuildOrder` | `LAYER_ASC` | `LAYER_ASC` 逐层 / `NEAREST_FIRST` 最近 / `CLUSTER_BFS` 连通簇 |
| `fakeplayerPrinterPlaceDelayTicks` | `2` | 每次放置/破坏后的间隔（0–100 tick） |

</details>

---

## ❓ 常见问题

- **怎么免选点直接按投影模组位置开始？** 用 Litematica 放置好投影后，直接走进投影范围（或边缘 2 格内），输入 `/fpgo [假人]`（或 `/fpclear [假人]`），也可打开 `/fpui` 点击「投影内启动 / 投影内清场」；会自动同步文件名、坐标、旋转与镜像。
- **挖掘清场时假人暂停了怎么办？** 开启生存拟真挖掘（`fakeplayerPrinterRealisticMining=true`）时，工具剩余耐久 `≤ 5`、缺少必需工具或主背包 36 格已满会自动暂停并广播提示；清理背包或补充工具后执行 `/fakeplayerprint resume <假人>`（或在 `/fpui` 点「继续任务」）即可恢复。
- **为什么不放水/岩浆？** 默认 `fakeplayerPrinterAllowFluid=false`，需手动设为 `true`；含水方块会先干放本体，开启流体权限后再安全水化。
- **假人提示缺料停在当前层？** 生存假人需要背包或补给点中有对应方块（搭高还需要 `minecraft:scaffolding`）；设置补给点后会自动取料。
- **多人服里为什么找不到投影？** 投影由**服务端**读取，请将 `.litematic` 放在服务端的 `schematics/` 目录（使用 `/fpgo` 或客户端快捷面板时，请保持客户端与服务端 `schematics/` 下的相对路径一致）。
- **下载哪个 jar？** 游戏游玩请下载 `carpet_litematica_ai-<版本>.jar`，不要把 `-sources.jar` 放入 `mods/`。

---

## 🛠 构建与开源协议

<details>
<summary>开发者构建与文档说明</summary>

需要 JDK 21：

```bash
./gradlew build
```

产物位于 `build/libs/`；架构、状态机、寻路与测试回归说明见 [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)。

</details>

- 本项目采用 **MIT** 许可证，见 [LICENSE](LICENSE)。
- 感谢 Fabric、Carpet、Litematica 与 Baritone 社区的生态与启发（无运行时依赖、无源码复制）。
