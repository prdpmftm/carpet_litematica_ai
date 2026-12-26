# 更新日志

## 0.0.4-beta

### 修复

- 修复 `/fakeplayerprint load` 无法直接加载包含空格、中文、连字符、括号或子目录的投影文件名的问题。
  - `load` 的 `<file>` 参数改为 Brigadier `greedyString()`，空格不会被当作多余参数截断。
  - 文件名解析会先去除首尾空白，剥离成对的首尾双引号或单引号，再把 `\` 统一替换为 `/`，并在缺少 `.litematic` 后缀时自动补全。
  - 保留 `Path.normalize()` 与投影根目录边界校验，阻止 `../` 越界读取。
  - 文件不存在时，错误信息会显示实际尝试读取的规范化路径。
- 投影文件名 Tab 补全改为返回完整的相对路径（统一 `/`），并按输入前缀做不区分大小写过滤。

### 变更

- 版本号更新为 `0.0.4-beta`。
- 修复 `CarpetLitematicaAiExtension.version()` 仍返回旧版本号的问题。
- 同步更新 `README.md` 中的 `load` 文件名说明与示例。

### 验证

- 在无头开发服（Minecraft 1.21.11 / Fabric Loader 0.18.2 / Fabric API 0.140.0 / Carpet 1.4.194）实测通过：`my house.litematic`、`生电 机器-v1`（省略 `.litematic` 后缀）、`"Quoted (test).litematic"`（带引号）、`sub\my build.litematic`（反斜杠）、`sub/my build`（子目录 + 省略后缀）均能正确加载。
- 不存在的 `missing file` 会显示实际尝试读取的规范化路径；`../outside.litematic` 被目录边界校验拒绝。

## 0.0.3-beta

### 修复

- 修复假人被头上方块挡住后原地起跳卡死并停止打印的问题：
  - `ServerPathfinder` 向上跳一格时严格校验头顶净空（`pos.above(2)`），下落时补全水平迈出高度（`pos.y + 1`）的净空检查，并新增避开指定站位的替代站位搜索 `findPathExcluding`。
  - `ServerNavigator` 起跳前校验 `feet + 2` 净空，头顶受阻时禁止原地反复起跳并立即重算绕行；新增位移停滞检测（连续 `50 tick` 位移不足触发重算，连续 `2` 次仍无进展即返回 `NO_PATH`）。
  - `ScaffoldManager` 限制脚手架起跳失败重试次数（最多 3 次）并补全搭顶落地超时保护，防止头顶/边缘阻挡时无限起跳；撤退时仍遵循 `ScaffoldTracker` 与漏斗安全拆除。
  - `PrinterJob` 新增 `DEFERRED_REACH` 临时延后状态与日志记录，遇到头顶受阻/位移停滞/脚手架失败时立即切换打印其它可达目标，冷却结束或假人换位 ≥ 2 格后自动回填。
  - 降低假人正上方 1–2 格目标的当前优先级，减少提前自封头顶；当待放置实体方块与假人当前站位重合时，优先侧移让位到交互半径内的替代站位。

### 变更

- 版本号更新为 `0.0.3-beta`。
- 同步更新 `README.md`（补充防头顶阻挡说明与低矮空间排查建议，核对全部指令与规则表）。

## 0.0.2-beta

### 新增

- 新增 Carpet 规则 `fakeplayerPrinterBuildOrder`，支持三种构建顺序：
  - `LAYER_ASC`：从下往上逐层（默认，保留逐层校验）
  - `NEAREST_FIRST`：最近目标优先
  - `CLUSTER_BFS`：按 26 邻域连通簇推进，簇内 BFS
- 新增框选与区域系统：
  - `/fakeplayerprint pos1 [x y z]`、`/fakeplayerprint pos2 [x y z]`
  - `/fakeplayerprint region info|clear|preview`
  - `/fakeplayerprint region mode align|subset`
  - `/fakeplayerprint region origin <x> <y> <z>`
  - `/fakeplayerprint start <假人>` 不写坐标时使用当前选区
- 对齐定位模式：以选区最小角作为投影原点，并输出完整覆盖边界。
- 子区域裁剪模式（SUBSET）：只打印/校验选区内的投影目标；支持用显式 `start <假人> <x> <y> <z>` 指定投影原点。
- 新增 `ScaffoldTracker`：记录脚手架坐标、服务过的目标与重建历史。

### 修复

- 脚手架不再放置一个目标就立即拆除：同一工作区有可复用目标时保留脚手架；`LAYER_ASC` 下当前层没有其它可放目标时可保留脚手架跨层推进；没有可达目标、脚手架占据目标位置、前往远处区域或任务结束时才回收。
- 同一柱位在短时间内拆除后重建会被记为抖动并写入 WARN 日志，同时获得短暂保留窗口，减少反复拆搭。
- `LAYER_ASC` 当前层遇到暂时无法到达、缺料、区块未加载、流体或侦测器延后时，会跳过并继续处理其它目标，条件满足后回填；权限关闭等不可跳过的等待仍会暂停任务。
- 漏斗安全拆除升级为检查曼哈顿距离 3 格内以及正下方 5 格柱体内的漏斗/漏斗矿车。
- 防止脚手架占用投影目标位置：搭脚手架时会避开所有本次任务范围内的目标坐标。
- 规则翻译键改为 Carpet 当前支持的 `carpet.rule.*` / `carpet.category.*` 格式，消除启动时的 outdated translation keys 警告。

### 变更

- 版本号更新为 `0.0.2-beta`。
- 子区域模式下，候选选择、材料统计、进度、自动/手动校验和最终验收都只处理选区内目标。
- `NEAREST_FIRST` / `CLUSTER_BFS` 是全局顺序，不做逐层校验，最终执行全量校验；需要逐层校验请使用 `LAYER_ASC`。
- 选区为服务器全局选区，所有操作者共用。

### 已知注意事项

- 0.0.2-beta 已在开发服实测通过：规则/指令注册、选区 ALIGN/SUBSET、三种构建顺序完成 `test_small`（11/11）、高空脚手架连续服务 10 个目标（9 格脚手架）并在完成后清理。
- 尚未完成完整回归：`LAYER_ASC` 缺料/不可达跳过、漏斗附近拆除、流体/侦测器在 0.0.2-beta 下未重新全跑；建议先在测试存档验证。
- 0.0.1-beta 已实现的流体延后、侦测器链防护、漏斗安全拆除与逐层验证机制仍然保留；`LAYER_ASC` 跳过的目标会在后续轮次回填，并在最终验收中再次检查。
