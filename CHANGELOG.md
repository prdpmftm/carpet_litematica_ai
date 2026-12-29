# 更新日志

## 0.0.31-beta

### 修复

- **修复假人掉进已建投影内部 1×1 漏斗/箱子/铁轨竖井且头部占据最后目标格导致全队死锁**：
  - `ScaffoldManager.startEscapeTower()` 扩展支持在脚下为漏斗/箱子/铁轨等无法支撑脚手架的方块时，自动检测水平相邻的可站立完整支撑格作为脱困脚手架基座，并放宽狭窄井口边缘候选回退。
  - `PrinterJob` 新增 `tryEscapeTrappedPit()` 竖井/凹槽两级脱困兜底：当假人陷入四周已建投影墙体围困的 1×1 漏斗/箱子竖井（或 `SELF_OCCUPANCY` 头部占据本层最后目标格且无法让位），普通寻路、脱困挖掘与脚手架脱困均不可用但头顶存在连续无阻挡竖直净空柱时，沿竖井上方边缘自动寻找安全可站立且不与目标重合的井口平台脱困，避免阻塞队友与层推进；同时已接入 `tickActive()`（`NO_PATH` 与 `SELF_OCCUPANCY`）及 `tickPreClear()`（`NO_PATH`），并补充临时诊断日志 `[PIT_ESCAPE]`（`TODO(release)`，正式版后删除）。

## 0.0.30-beta

### 修复

- **修复在已建好部分结构的同一位置重新 `/fpgo` 时，预清理误拆已建好的蓝冰/灵魂沙/石头并卡死在深层**：
  - `PrinterJob` 新增 `freshSitePreClear` 场地自动识别（同步至 `CollabTaskContext` 全体队友）：启动时检测投影范围内是否已有 `≥ 5` 个非天然地形的投影方块就位（如熔炉、漏斗、箱子、玻璃、红石、铁轨等）。
  - **全新场地（`freshSitePreClear=true`）**：预清理彻底清空区域内所有非空气方块，杜绝残留悬空石头/泥土/积雪；
  - **半成品续建点（`freshSitePreClear=false`）**：预清理严格保留所有已满足投影的方块（包括蓝冰、浮冰、灵魂沙、陶瓦、石头等），不再误拆底下已被上层封住的已建机器层而触发大量 `CLEAR_NO_PATH` 卡死。
- **修复预清理阶段卡顿超时过长与掉坑无法脱困**：
  - `PrinterJob.tickPreClear()` 单目标超时由 1200 tick（60 秒）缩短为 300 tick（15 秒），避免个别假人弹跳停滞拖死整组清场层屏障；同时接入 `ScaffoldManager.startEscapeTower()`，清场期掉进半成品凹槽/竖井也可原地搭临时脚手架脱困。

## 0.0.29-beta

### 修复

- **修复多假人协作在层屏障空等后永久“秒让”全部目标而全员罢工（致命 Bug）**：
  - `PrinterJob.selectAndStart()` 此前仅在 `collabLastProgressAt <= 0` 时才初始化无进展计时器；导致任意假人在层屏障空等超过 `collabLeaseTicks` 后，进入下一层每认领一个新目标，都会在下一个 tick 尚未执行 `tickActive()` 前就被 `tickCollab()` 立刻判定“长时间无进展，让出租约”秒让，0.8 秒内把整层上百个目标全部让空并永久停止工作。
  - 现改为每次认领新目标无条件重置 `collabLastProgressAt` 与 `collabStalled`，且 `tickCollab()` 仅在当前目标本身已持续执行超过 `collabLeaseTicks` 且无进展时才让出租约；升层同步时一并清空陈旧的 `layerGateNote` 与等待状态。
- **修复假人掉进已建投影内部竖井/凹槽后无法出坑而卡层**：
  - 新增 `ScaffoldManager.startEscapeTower()` 竖井脱困脚手架：当假人被四周已建投影墙体围困（普通寻路、接入塔、作业塔、搭桥与脱困挖掘全部不可用）但头顶存在净空空气柱时，允许在脚下原位（豁免狭窄三面墙限制）垂直搭起临时脚手架爬出井口登上外侧楼板，脱困后由既有脚手架机制自动回收，全程不破坏任何已建投影方块。
- **修复旧矮接入塔随升层长期滞留**：
  - `PrinterJob.tickCollab()` 升层同步与 `selectAndStart()` 空候选分支中，若假人已离开接入塔且塔顶比新楼层低 4 格以上，自动回收旧矮接入塔，避免带着低层 1 格接入塔停滞至高层。

## 0.0.28-beta

### 修复

- **修复区域预清理/清场挖不干净（残留悬空自然地形块、薄雪与旧脚手架）**：
  - `PrinterJob.needsClearAt()` 不再在预清理时跳过薄雪（`isThinSnow`），不再把上次残留的外部/旧脚手架当作当前任务脚手架跳过（仅豁免本任务及协作队友追踪中的活跃脚手架 `ScaffoldManager.isManagedBlock()`），并且对天然地形方块（石头、深板岩、泥土、草方块、沙子、砂砾、雪、树叶、原木、陶瓦、冰、圆石等）一律彻底挖除，彻底消除因天然石头恰好与投影重合而在清场坑里留下悬空零散块的问题。
  - 在 `finishPreClear()` 中增加临时诊断采样 `[CLEAR_REMAIN]`（`TODO(release)`，正式版后删除），清场结束若仍有残留方块将直接记录坐标与方块 ID。
- **修复铁轨放置后形状被掰弯/放错且一直拖到收尾才修**：
  - `PrinterJob.placeBlock()` 在写入铁轨后立刻调用 `lockRailShape()`（使用 `Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE` 锁定投影精确 `RailShape`，同时保留 `WATERLOGGED` 与 `POWERED` 状态），并在放置任意方块（铁轨或普通邻块）后立即调用 `restoreAdjacentRailShapes()` 修复周边被原版 `BaseRailBlock.onPlace()` / `neighborChanged()` 波及掰弯的已放置投影铁轨。
  - `PrinterJob.processRailChecks()` 不再因为上层未建（`hasUnbuiltCrossLayerNeighbor`）就直接跳过铁轨形状修正，改为当场锁定精确形状，仅在多次被邻居改写后才延后到后续层与最终校验。
- **修复多假人协作互相封进墙体/楼板以及 `SELF_OCCUPANCY` 永久卡死**：
  - 新增 `PlayerOccupancy.otherPlayerIntersectsSolid()` 真实碰撞箱检测，并在 `PrinterJob.selectAndStart()` 与 `tickActive()` 放置任何实体方块（含成对门/床）前拦截与队友碰撞箱重合的放置，彻底杜绝协作队友把假人封进上层实心块导致“当前站位空间受阻，无法寻路”。
  - `PrinterJob.tickActive()` 将 `ACTIVE_STALL_TIMEOUT` 提升至顶层统一兜底，并为 `SELF_OCCUPANCY` 新增 60 tick（3 秒）让位超时与边缘微调（`ServerNavigator.nudgeToCellCenter()`），彻底消除假人站在相邻格边界（如 `-135.0` 擦到 `-136`）时无限触发 `SELF_OCCUPANCY` 占住协作租约拖死全队的问题。
  - 细化 `ServerNavigator` 边缘潜行策略（向安全内侧格撤回时不再被原版潜行边缘锁死），并扩展 `ServerPathfinder.resolveStandableFeet()` 的邻域脱困兜底（兼容 `side.above()`、`side.below()` 与对角格）。

## 0.0.27-beta

### 修复

- **修复假人站在箱子/漏斗/地毯/关闭活板门等非完整方块上无法寻路而彻底僵死**：
  - `ServerPathfinder.isStandable()` / `hasSolidSupport()` 改为基于真实碰撞箱（`VoxelShape`）判定，全面支持箱子（`0.875`）、漏斗（`1.0`）、灵魂沙、泥巴、耕地/土径、关闭活板门、地毯、红石中继器/比较器、睡莲等可安全站立与通行的方块，同时继续排除栅栏/墙/栅栏门、打开的活板门、玻璃板/铁栏杆、堆肥桶与炼药锅。
  - `ServerNavigator.tickNavigation()` 修正脚部格 `Y + 0.25` 换算并结合 `ServerPathfinder.surfaceTopY()` 判断 `needsJump`，消除在箱子/漏斗/下半砖上平走时误判起跳或误报“头顶受阻”的问题。
- **修复 `ServerPathfinder` 静态预算标志残留导致清场与新任务全员僵死 60 秒**：
  - `ServerPathfinder.beginBotTick()` 与 `ServerNavigator.recompute()` 启动前主动清空 `lastSearchBudgetLimited`，并移除 `PrinterJob.tickPreClear()` 中冗余的静态标志短路，防止某次寻路耗尽预算或起点受阻提前返回后导致后续清场乃至新启动的任务全部卡死。
- **修复接入塔刚建好就被立刻拆除、原地无限反复搭拆及漏斗旁拆塔 `nav=ASC` 12 秒死锁**：
  - `PrinterJob.tryProactiveAccess()` 仅在存在比当前塔顶更高的接入平台时才拆除旧接入塔，彻底消除刚搭到最高楼板就在下一 tick 被立刻拆掉重搭的死循环。
  - `PrinterJob.tickActive()` 与 `tickPreClear()` 在脚手架 `READY` 后仍遇 `NO_PATH` 且无法原地加高时，同步延后当前目标（`deferReach` / `deferClearTarget`），不再停留在同一不可达目标上反复原址重搭。
  - `ScaffoldManager.tickTeardown()` 拆塔时立即停止残留的脚手架攀爬/下降导航状态，仅在假人位于塔柱上时等待落地，且漏斗安全模式下直接将脚手架安全回收进背包而不强行让已离塔假人爬回塔顶，彻底消除 `nav=ASC + TEARING_DOWN` 12 秒卡死。
- **修复未真正被困时脱困挖掘破坏投影外天然地形**：
  - `PrinterJob.tryStartEscapeDig()` 在假人头顶空旷且四周未被三面围堵时，仅允许挖掘投影/清场工作区内的障碍块，不再在投影外空地上胡乱挖坑。
- **增强临时诊断日志（`TODO(release)`，正式版后删除）**：
  - 心跳快照新增 `wait=总计(HARD/DEFER/SOFT)` 分类统计与 `navFail=[...]` 失败原因，`waitSample` 优先采样 `HARD` 与 `DEFERRED_REACH`，并新增清场阶段 `CLEAR_NO_PATH` 节流记录。

## 0.0.26-beta

### 新增（临时调试功能，正式版后删除）

- **新增测试期临时诊断日志（`TempDebugLog`）**：
  - 独立输出至 `logs/carpet_litematica_ai-temp-debug.log`（超过 5 MB 自动轮转备份为 `.old`），默认开启，可通过 Carpet 规则 `/carpet fakeplayerPrinterTempDebugLog false` 随时关闭。
  - 自动记录任务启停/协作加入/读档恢复、阶段与层推进、脚手架状态切换、寻路 `NO_PATH`、防封进平台自占让位、`DEFERRED_REACH` / 阻塞项、脱困挖掘、未捕获异常堆栈，以及状态变化或停滞时的心跳快照（含坐标、落脚/水中状态、当前目标、层门禁与等待/阻塞样本），并在 `/fakeplayerprint status` 中显示日志路径。
  - 全部代码均标注 `TODO(release)`，待正式版发布后统一移除。

## 0.0.25-beta

### 修复

- **全面修复假人卡死、被封进上层平台、脚手架互锁与寻路失灵**：
  - **防止假人被封进上层楼板/门/床窒息**：`PrinterJob` 放置实体方块前取消了“存在脚手架计划时跳过自占检查”的漏洞，改为对目标格及成对方块（门/床）另一半做真实碰撞箱（`VoxelShape` AABB）重合检测；`ServerNavigator.tickTowardsExcluding()` 同步校验让位后碰撞箱不再相交，站在塔上重合时自动让位/回收。
  - **修复 `tryProactiveAccess()` 无限回传循环与高耗卡顿**：`tryProactiveAccess()` 增加 15 tick 扫描节流，回传接入塔顶前先经 `ScaffoldManager.canExtendTowerForAccess()` 校验加高条件并在回传后立即进入 `BUILDING`，彻底消除每 tick 原地循环传送；同时修正 `hasOpenAccessShaft()` 空气井高度下界（`Math.min` → `Math.max`）并过滤高处浅凹坑。
  - **修复 `ServerPathfinder` 预算锁死脚手架与假人无限弹跳**：提高每 tick/单假人 A* 节点与搜索预算，避免 `NO_PATH` 后立即耗尽预算导致后续所有脚手架尝试全部失败；`ServerNavigator` 在 `stepJumpAirborne` 空中帧正常累加 `noMoveTicks`，并在攀爬/离塔时精确判定脚手架顶面高度，解决在 1 格台阶/脚手架塔顶反复跳动 60 秒卡死的问题；支持从水中直接起寻（`resolveStandableFeet(..., true)`），半砖/灵魂沙/地毯等低碰撞箱表面正确换算落脚格且禁止从半砖起跳 1.5 格。
  - **修复脚手架回收互锁与悬空桥跌落**：`requestScaffoldTeardown()` 在无活跃任务时一并清理残留的攀爬/下降/离塔导航状态，`finishActive()` 与清场完成同步调用 `stopNavigation()`；`ServerPathfinder` 豁免脚手架柱体本身被狭窄三面墙过滤、禁止向深坑悬空脚手架桥向下步进；`ScaffoldManager` 移除 `startToward()` 中错误的目标格窄墙过滤，并在 `forceCleanup()` 传送前搜索安全落脚点。
- **全面修复无法打到下一层、流体/铁轨/侦测器/协作收尾死锁**：
  - **修复 `setWait()` 锁死与不可达重试无限循环**：移除 `setWait()` 禁止 `HARD → SOFT` 降级的守卫，避免补料/区块加载完成后旧 `HARD` 等待永久锁死本层；`canSkipForLayerAdvance()` 放行已超重试上限标记为“已跳过，稍后回填”的目标，打破 `deferReach` 反复唤醒死循环（最终校验仍全量核对）。
  - **修复铁轨反复拆放、白嫖水化与收尾顺序错误**：`tickActive()` 等待 `railCheckDue` 复查期间不再误挖铁轨，跨层影响铁轨正确挂起 `SOFT` 等待且不跳过水化阶段；`processRailChecks()` 与 `finalizeStep()` 修正形状时保留当前 `WATERLOGGED` 状态，且 `finalizeStep()` 改为先执行普通 `UPDATE_ALL` 修正再锁定铁轨 `UPDATE_KNOWN_SHAPE`；协作收尾检查提前至 `finalSoftCorrected` 之前，防止队友尚未完工时提前报错 `BLOCKED`。
  - **修复流体未加载区块永久缓存与三方死锁**：`FluidSimulator` 遇到未加载区块标记 `deferred=true`，`FluidFlowCache` 不再缓存 `deferred` 结果；`FluidTargets` 允许灵魂沙/岩浆块上的水源接受气泡柱满足；`collectWaterReachThroughLayer()` 仅纳入本层已就位或安全可放的水源，打破“水源等上层围墙—水生植物等水源—本层等植物”三方死锁；修复顶层含水方块无法进入收尾、水源覆写流动水被误当障碍、以及 `MiningHelper` 对流体格空手拟真挖 15000 tick 的卡顿。
  - **修复成对双格方块与侦测器/支撑跨层依赖死锁**：主半格不在选区或不可还原的 `DOUBLE_UPPER` / `BED_HEAD` 自动标为 `hardBlocked`；`frontReady()` 对选区外/不可还原/仅 `SOFT` 差异的方块放行，`observerDependsOnUpperLayer()` 与 `supportDependsOnUpperLayer()` 传递穿透并增加环路防护。
- **修复挖掘工具/物资安全、补货超时、持久化与资源泄漏等致命问题**：
  - **物资与容器安全**：`MaterialHelper` 与 `SupplyPointManager` 拒绝将装有物品的潜影盒当作普通建筑方块消耗，消耗限定主背包 36 格（绝不误吃穿戴护甲/副手），并修复取料遍历遇到单格满容提前 `break` 的问题；`canSafelyDigObstruction()` 无条件保护所有非空容器、待水化干放方块及跨层铁轨；`needsClearAt()` 在投影清场模式保留已正确建好的投影方块；修复 `MiningHelper.selectBestTool()` 低耐久保护被非工具物品绕过的问题。
  - **补货防卡死与任务失败退避**：`tickRestock()` 新增满包预检与 600 tick 超时中止；`tickActive()` 在挖掘/放置报错时加入 40 tick 冷却退避并将永久错误转入 `hardBlocked`，消除每 2 tick 空转死循环。
  - **持久化与生命周期清理**：`TaskPersistence` 持久化投影旋转（`rotation`）与镜像（`mirror`）并在假人离线时保留上次 `resumePos`，`PrinterManager.resumeSavedTask()` 恢复传送前校验安全地面防止摔死；假人离线/死亡/跨维度时自动释放 512 区块加载票据与协作租约，`PrinterManager.shutdown()` 彻底重置全部静态状态；`CollabTaskContext` 钳制共享层号范围。

## 0.0.24-beta

### 修复

- **修复高层存在延后流体 + 就位脚手架时 `handleNoCandidate()` 被主动接入提前截断导致卡层**：
  - `handleNoCandidate()` 的主动接入塔维护原先遍历所有 `waitReasons`（包括数百个延后流体、流动水与侦测器等 `SOFT` 等待项），在已有就位脚手架时不断命中 `tryProactiveAccess()` 并提前返回，永远无法进入本层流体门禁与升层逻辑。现严格限定仅对真正“暂时不可达（`DEFERRED_REACH`）”或阻塞目标触发主动接入维护。
- **修复空闲状态下残留 `scaffoldExitRequired` 导致脚手架回收互锁**：
  - `requestScaffoldTeardown()` 在当前已无任何活跃移动目标时，会自动清理 `ServerNavigator` 残留的离塔标志位，防止脚手架一直停留在“就位”状态卡住升层。
- **修复多层侦测器链（含跨层侦测器与流体围堵交互）卡死当前层**：
  - `canSkipForLayerAdvance()` 新增沿侦测器链传递判定的 `observerDependsOnUpperLayer()`，整条最终指向更高层方块的侦测器链都会正常放行升层并在上层完成后按序回填；`blockLayerForCurrentFluid()` 同步通过 `isBlockerDeferredToUpperLayer()` 跳过此类上层依赖的侦测器/附着方块围堵。
- **增强 `/fakeplayerprint status` 卡层诊断**：
  - 运行状态输出新增「当前目标」与「层推进」状态行，可直接显示正在等待的队友、脚手架阶段或层屏障原因。

## 0.0.23-beta

### 修复

- **彻底修复含水方块（海泡菜/含水铁轨/活板门/告示牌等）水化自锁卡死**：
  - 修复 `FluidSimulator.simulate()` 向相邻格扩散再回溯到源格 `source` 自身时，对非完整碰撞体的已干放可含水方块（如 `minecraft:sea_pickle` 海泡菜，原版 `canBeReplaced(WATER)` 为 `true`）误触发“含水方块等待本层围挡 @ 自身坐标”的死锁悖论。
  - `FluidSimulator` 现会在扩散回溯时跳过源格自身，并将已放置在世界中的可含水方块（无论干放或已含水）正确识别为原版水流阻挡边界，不再误判为未就位围堵。
- **修复气泡柱（`minecraft:bubble_column`）无法还原并连带阻塞水道与含水方块**：
  - 将 `minecraft:bubble_column` 纳入水源目标支持（消耗水桶并归还空桶、在灵魂沙/岩浆块上方按普通水源放置由原版自动转为气泡柱），`LayerVerifier` 与 `PrinterJob` 同步兼容水源与气泡柱校验；同时 `FluidSimulator` 不再将活塞头/瞬时不可放置状态误当成待建实体围堵墙。
- **修复多假人被困在大型浮空平台下方无法登顶协助施工**：
  - `PrinterJob.findAccessCandidates()` 新增 `hasOpenAccessShaft()` 空气井边缘预过滤并将搜索半径从 ±8 格扩大至 ±14 格，彻底避免假人在浮空层正下方时只选中四周全实心的平台中心格而反复失败；同时提高多假人边缘接入尝试上限，使浮空层下方的多个假人能够自动走到平台边缘搭脚手架登顶施工。

## 0.0.22-beta

### 修复

- **修复多假人协作清场残留墙块不干净**：
  - `CollabTaskContext.tryAdvanceClearLayer()` 新增当前清理层真实世界复核（`hasUnresolvedClearBlockInLayer`）与队友层号校验，彻底杜绝某个假人先清完自己分区就提前降层、遗留侧墙/边角方块的问题。
  - 协作清场扫至底层后现同样自动执行全区域自顶向下多轮扫尾（最多 6 轮），并双向同步 `clearLayer` 与全员扫尾重置。
  - 清场阶段放宽坑内脚手架禁区，允许假人在深坑内临时搭脚手架挖除高处残留墙块；打印前预清理忽略自然飘落的 1 层薄雪，避免雪地里死循环扫雪。
- **修复清场后打印至浮空层/第 2 层卡死不动**：
  - **跨层/浮空层支撑放行**：当本层存在依赖上一层/浮空层才能附着的方块（吊挂告示牌、顶面拉杆/按钮、灯笼、藤蔓等）时，`canSkipForLayerAdvance()` 与本层流体门禁自动识别上层支撑依赖并放行升层，待浮空层建好后自动回填，不再触发“逐层校验连续失败”永久锁死本层。
  - **雪地水道死锁修复**：`FluidSimulator` 不再把飘落在投影空气区/规划水道中的自然 1 层薄雪误判为易碎红石设施；流动流体格被薄雪或可破坏方块占用时不再直接挂死 `HARD` 等待，改为自动忽略薄雪或主动挖除阻塞方块。
  - **深坑与浮空层脚手架接入优化**：`findAccessCandidates()` 放宽至 `dy >= 2` 且支持登顶浮空层表面；在四面围墙的深坑内若建筑外围找不到脚手架基座，自动回退允许借用尚未开建的高层空气柱临时搭塔（升层后自动回收），避免假人被困在浮空层下方。
  - `handleNoCandidate()` 新增已满足等待项清理（`pruneResolvedWaits`），防止协作队友补齐方块后遗留的过期 `HARD` 等待卡住层推进。

## 0.0.21-beta

### 修复

- **修复「投影内启动 / 投影内清场」及 `/fpgo` / `/fpclear` 无法识别 Litematica 1.21.11 投影位置**：
  - Litematica `1.21.11`（`sakura-ryoko/litematica`）已注释掉旧版无参 `getAllSubRegionBoxes()`，且外包围盒默认未开启渲染时为 `null`。现改为优先调用 `getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.ANY)` 读取真实世界子区域包围盒，并支持 `getSchematic().getFile()` 路径兜底。
  - 当玩家未站在已放置投影范围内点击「投影内启动 / 投影内清场」时，面板底部直接提示最近已放置投影的坐标，不再误报“没有完整选区”。

## 0.0.20-beta

### 新增

- **免手动选点：直接读取 Litematica 已放置投影位置**：
  - 新增零编译依赖的 `LitematicaBridge`，自动识别玩家当前站立位置（含 ±2 格边缘容差）所处的 Litematica 已启用投影放置，自动读取 `.litematic` 文件路径、世界包围盒最小角、旋转（`Rotation`）与镜像（`Mirror`）。
  - `LitematicSchematic.transformed(Rotation, Mirror)` 完整支持先镜像后旋转的坐标与方块状态变换，与 Litematica 世界放置精确重合。
  - 新增客户端一键指令 `/fpgo [假人名]`（站进投影内直接启动打印）与 `/fpclear [假人名]`（站进投影内直接启动挖掘清场）；`/fpui` 任务页顶部自动显示绿色定位提示，并提供「投影内启动」与「投影内清场」一键按钮。

### 修复

- **修复清场后打印完第 1 层永久卡死**：
  - 修复 `selectAndStart()` 扫描出空候选后设置的 `nextSelectionScanTick = tickCount + 5` 与 `handleNoCandidate()` 的节流守卫互锁，改为独立标志位 `lastSelectWasThrottled`，避免层完成后永远跳过逐层校验与层推进。
  - 修复 `handleNoCandidate()` 中保留窗口到期后未实际调用 `requestScaffoldTeardown()` 的死循环，以及 `finishPreClear()` 结束预清理进入打印前未先回收遗留脚手架的问题。
- **修复自上而下挖掘清场不干净**：
  - 预清理阶段同步清除投影范围内“本应为空气”及“与目标不符的错误占位方块”（保留已建好的正确投影方块），避免留下悬空土柱或沙砾塌方。
  - 补全预清理阶段的脚手架接入塔/作业塔/加高/旧塔回收逻辑；优先挖周围格再挖脚下支撑格，避免提前掉坑漏挖本层；暂时不可达方块不再 4 次即永久丢弃，并在自上而下扫完全区域后自动执行多轮扫尾（最多 6 轮）直至彻底清净。

## 0.0.19-beta

### 修复

- **修复启动崩溃（`NullPointerException: No language key provided for carpet.rule.fakeplayerPrinterPreClearAir.desc`）**：补全 `0.0.18-beta` 新增 4 条挖掘相关 Carpet 规则在 `en_us.json` 与 `zh_cn.json` 中的中英文翻译键（`.name` / `.desc`）。

## 0.0.18-beta

### 新增

- **生存拟真挖掘系统（`MiningHelper`）**：
  - 自动从假人主背包 36 格挑选最合适工具并切入主手（按必需采集工具、挖掘速度与剩余耐久排序），按原版 `getDestroyProgress` 逐 tick 累积挖掘进度、播报破坏裂纹与挥手动画，支持工具附魔掉落物（时运/精准采集）直接入包并正常消耗耐久。
  - 新增低耐久保护（`fakeplayerPrinterToolMinDurability`，默认 `5`，剩余耐久低于阈值自动停用并暂停广播，防止损坏附魔工具）与满包保护（主背包 36 格装不下掉落物时自动暂停并广播提示，清理背包或换工具后 `/fakeplayerprint resume` 继续）。
- **投影空气区预清理与纯选区挖掘清场**：
  - 开启 `fakeplayerPrinterPreClearAir`（默认 `true`）时，启动打印前会自动由上至下（`maxY → minY`）清理投影范围内本应为空气的原有方块，再自下而上逐层打印。
  - 新增 `/fakeplayerprint clear <假人> [x y z]` 指令：已加载投影时仅清理投影空气区；未加载投影但已框选 `pos1/pos2` 时可全量挖空选区。
  - 支持 `/fakeplayerprint join` 多假人连续空间分区协作挖掘（共享自上而下清场层屏障与目标租约）。
- **障碍清理与受困脱困挖掘**：
  - 开启 `fakeplayerPrinterAutoDigEscape`（默认 `true`）时，当假人寻路受阻（`NO_PATH`）、头顶低矮卡住或被围困时，会自动在交互距离内挖除阻碍路径的非投影方块脱困。
  - 严格安全防护：绝不破坏已完成放置的投影方块、绝不挖自己脚下支撑格、绝不挖开毗邻岩浆的方块、绝不随意破坏投影外非空容器。
- **快捷面板 `/fpui` 集成与新 Carpet 规则**：
  - 任务页新增 `选区挖掘清场`、`脚下清场 (投影空气)` 快捷按钮；规则页新增 `预清空气`、`脱困挖掘`、`拟真挖掘`、`破坏权限` 一键开关。
  - 新增 Carpet 规则：`fakeplayerPrinterPreClearAir`、`fakeplayerPrinterAutoDigEscape`、`fakeplayerPrinterRealisticMining`、`fakeplayerPrinterToolMinDurability`。

## 0.0.17-beta

### 修复

- **修复含水方块无法放置/无法水化**：
  - `FluidSimulator` 补全原版碰撞面流体遮挡判定（`LeavesBlock`、`Block.isFaceFull`、`Shapes.mergedFaceOccludes`），修复含水树叶、半砖、楼梯、活板门、铜格栅等含水方块被误判为“水流从封闭面溢出”而无法水化的问题。
  - 解耦含水方块干放阶段与流体权限：即使尚未开启 `fakeplayerPrinterAllowFluid`，假人也会先干放方块本体，仅在第二阶段水化时校验流体权限。
  - 实体/含水方块放置在已有水域或岩浆格时支持直接覆盖，避免反复破坏无限水导致死循环。
- **修复被上一层/下一层水卡住（流体校验与水中脱困）**：
  - `FluidSimulator` 遵循原版垂直落水规则：下方悬空或为流动水时垂直下落，不再在瀑布/水柱顶部误判四周“空中溢出”；投影范围内无红石/易碎物且无待建围堵的空气格不再死锁（仍严格拦截红石/易碎物冲毁、未就位围堵与投影范围外溢出）。
  - `PrinterJob` 逐层流体检查不再被下层遗留或跨层依赖的未就绪水体永久卡死在当前层，支持放行推进并在后续层/最终阶段自动回填；同时尊重 `HARD` / `DEFERRED_REACH` 状态避免死循环覆盖。
  - `ServerPathfinder` 与 `ServerNavigator` 新增水中脱困与兜底涉水能力：假人落入下层水池或被上层落水淋到时不再因 `!onGround()` / 非干燥格而瘫痪，会主动上浮、爬出水面或高代价穿过浅水渠，且头顶 2 格上方有水时不再阻挡起跳。
- **修复多假人协作误报“逐层校验连续失败”刷屏并卡死**：
  - 修复 `selectAndStart()` 处于扫描节流窗口（`tickCount < nextSelectionScanTick`）或队友仍在当前层施工/持有目标租约时，`handleNoCandidate()` 误触发 `verifyLayer` 并把队友正在建造的方块全部标为 `blockingIssues` 刷屏广播的问题。
  - 自动清理已被队友修好或落后于当前层的过期 `blockingIssues`，并对阻塞聊天广播增加每假人 100 tick 节流。
- **雪地直接替换薄雪**：将 1 层薄雪（`minecraft:snow[layers=1]`）视为可直接覆盖的非障碍物，雪地施工无需反复先破坏降雪再放方块。

## 0.0.16-beta

### 修复

- **严格逐层完结门禁**：
  - 修复单人/多假人逐层打印时把 `DEFERRED_REACH`、普通等待或队友仍在施工的本层方块一并跳过校验、导致上一层未建完就提前进入下一层的问题；逐层推进前仅允许跳过真正不可还原（`hardBlocked`）、流动流体及明确依赖上层的目标，且协作层屏障会等待仍在处理本层的活跃队友，并对当前层残留冷却目标主动唤醒补齐。
- **放水与含水方块严格防溢出**：
  - 修复 `FluidSimulator` 对流向计划外空气格（`planned == null`）只计数而不记为危险，导致水流溢出到其他房间/下层冲毁红石元件的问题；现将计划外溢出统一判为不安全并等待围堵就位，并补全地毯/雪层/蜘蛛网/头颅/草丛等易碎方块识别。
  - 补齐含水方块水化阶段（`WaterloggedPlacement.Phase.WATERLOG`）的流体扩散模拟与层门禁校验，并在实际放置水源与水化前增加即时安全复检，杜绝行走期间环境变化导致水淹红石。
- **脚手架高度不一致与矮塔卡死修复**：
  - 修复旧接入塔或作业塔高度低于目标层且无法原地加高时被永久保留、既不拆除也无法新建高塔导致假人卡在低层的问题；遇到旧矮塔无法够到且无法加高时自动拆除重选高处基座。
  - 修复脚手架拆除等待落地超时直接放弃剩余方块导致场景残留多座高低不一孤立脚手架的问题，改为触发安全清理回收。
- **狭窄空间防卡死与多假人隔离保护**：
  - 寻路禁止穿行三面封堵的 1×1 狭窄夹缝/死胡同，对 1 格下落也强制校验脱困出口（避免掉入低矮死槽），大幅提高窄道与低顶代价，并优先选择开阔安全站位。
  - 引入**单假人每 tick 独立寻路配额**（全局 24000 节点 / 16 次，单假人上限 4000 节点 / 2 次），彻底杜绝 1 个假人卡住后耗尽全局寻路预算拖垮所有队友。
  - 修复被困假人反复重选不可达目标时误重置无进展计时器的问题；超时无进展会自动标记 `collabStalled`，让健康队友立即接管其分区继续施工。

## 0.0.15-beta

### 修复

- **崩溃与死锁修复**：
  - 修复 `PrinterJob.processRailChecks()` 边遍历边重入 `railCheckDue` 导致的 `ConcurrentModificationException` 任务崩溃。
  - 修复协作脚手架租约过期后的无限拆除死锁与每秒 20 次刷屏（`ScaffoldManager` / `ScaffoldReservationManager`），并修复过期/无主脚手架无法被 `forceCleanup` 清理的问题。
  - 修复无当前目标（`activeTarget == null`）时搭脚手架或接入塔永不推进的卡死，以及非分层模式（`NEAREST_FIRST`/`CLUSTER_BFS`）下接入塔与 `finalizing` 互锁的问题。
  - 修复默认关闭 `fakeplayerPrinterAllowFluid` 或存在 `hardBlocked` 方块时，多假人协作层屏障永久卡死以及队友仍在收尾时提前 `BLOCKED` 的问题；修复 `pause()` 未清空协作目标导致 `resume()` 立刻判定租约失效的问题。
- **寻路与脚手架稳定性**：
  - 修复脚手架攀爬总是少爬 1 格并在顶部出口卡死/走下塔的问题；禁止在空气中攀爬悬空脚手架，并限制脚手架寻路失败重试次数避免无限重算 A*。
  - 修复 `edgeSneak` 阻止假人迈上边缘脚手架或导致潜行穿模掉落的问题；修复脚手架下降越层检测失效与对齐阶段绕过超时的问题；修复短路径到达节点后因 `repathCooldown` 误报 `NO_PATH` 的问题。
  - 修复脚手架基座允许搭在半砖/楼梯上、搭桥悬浮脚手架 1 tick 后碎裂、负 Y 坐标（`Y < 0`）下 `currentTopY = -1` 哨兵错乱、漏斗安全拆除回滚导致跟踪器失同步，以及超时失败时残留移动输入把假人推下塔的问题。
- **物品安全、流体与校验**：
  - 修复主背包容量误把护甲/副手槽计入（41 格→36 格）、容器取料回放覆盖剩余物品，以及从潜影盒补货时可能发生的物品复制/永久丢失 bug。
  - 修复缺料和区块加载中在 `LAYER_ASC` 被误判为可跳过导致整层直接跳过的问题；修复未加载补给点区块不会自动加载、增删补给点未刷新任务缓存及 `negativeReach` 误报阻塞的问题。
  - 修复含水方块因邻居软属性变化陷入 10 次拆放死循环且水化后不触发流体刻的问题；修复细雪桶不归还空桶及垂泪藤/缠怨藤/大型垂滴叶茎/竹笋无法映射到生存物品的问题。
  - 修复高度 >4 格瀑布流体缓存不失效、世界底部（`minY`）水流误报区块未加载、计划内易碎方块被误当成实心围挡以及水误判铁轨/压力板为易碎方块的问题。
  - 修复半砖 `type`（上/下/双层）及藤蔓/多面方块/巨型蘑菇朝向面被误判为 `SOFT` 导致校验漏检的问题。
- **客户端 UI、指令与存档恢复**：
  - 修复 `PrinterQuickScreen` 搜索框每打一个字就失去焦点且同步扫盘卡顿、低分辨率屏幕面板底部被截断，以及手动选择假人名 `Builder` 在切页时被覆盖的问题。
  - 修复子目录投影在断线/重启后 `resume` 找不到原文件的问题；修复跨维度设置 `region origin` 误拦截及选区粒子 `sampleAxis` 整数溢出风险。

## 0.0.14-beta

### 修复

- **防跌落虚空**：修复对角线寻路仅检查身体净空而未检查两侧落脚点导致跨虚空切角掉落的问题；禁止跨越深坑/虚空跑酷（跑酷上限收紧至 2 格浅缺口）；临近深坑/虚空边缘同层移动时自动取消冲刺并启用原版潜行防坠落，寻路优先走平台内侧。
- **修复平台与脚手架原地乱跳**：将上一格起跳触发距离从 2.2 格收紧至 1.35 格，并在起跳滞空期间保持朝目标格轻推，避免半空急停落回原位反复起跳；脚手架攀爬检测偏离柱体时立即终止上升，出口高度阈值收紧至 `-0.02` 且不在柱内反复起跳。
- **消除单人打印折返跑**：`LAYER_ASC` 不再按精确距中心半径排序，改为优先清空 4.5 格臂展内方块、再按就近清扫推进（仅保留极轻微中心偏向），彻底消除跨图同心圆折返跑。
- **重构多假人协作分工**：将原本 4 格轮询打散的分片逻辑改为按长轴/2D 连续矩形网格分区，每个假人独占一块完整连续领地，且目标排序优先严守自身分区，完成后再支援其他区域，大幅减少多假人交叉折返与扎堆碰撞。

## 0.0.13-beta

### 变更

- 直读 Litematica `schematics/` 目录（含子目录），旧 `config/carpet_litematica_ai/schematics/` 继续作为兼容目录；`load` 补全和投影列表同时覆盖两处。
- 客户端快捷面板改为仿 Litematica 的深色青蓝 4 分页：任务控制、投影选择、选区定位、规则配置；支持在线假人 `◀/▶` 选择、宿主 `/fakeplayerprint join` 选择、关键词搜索/刷新/分页/点击加载投影。
- 修复高层接入塔在 2–3 层附近停住的问题：接入点优先选最接近目标层的楼板边缘/走道/转角，支持连续搭脚手架爬到第 4 层以上。
- 修复跨层斜坡/弯道铁轨导致 `LAYER_ASC` 卡层：下层铁轨暂时受上层未完成方块/铁轨影响时先放行，后续与最终校验再锁定准确 `shape`；未放置的跨层铁轨不再被反复拆放。
- 最终校验失败时补充显示首项阻塞原因与等待原因，便于定位。

## 0.0.12-beta

### 新增

- 新增可选的客户端快捷操作面板 `PrinterQuickScreen`：支持加载投影、生成/传送到假人、加入协作、选区/脚下启动、暂停/继续/停止、查看状态、手动校验、脚下补给、选区定位和常用 Carpet 规则按钮。
- 客户端入口 `CarpetLitematicaAiClient` 注册无默认按键的快捷键分类 `carpet_litematica_ai:main`；`/fpui` 与 `/fakeplayerprintui` 客户端指令在聊天界面关闭后安全打开面板。
- 所有按钮通过 `minecraft.player.connection.sendCommand(...)` 发送标准 `/fakeplayerprint`、`/player`、`/carpet` 指令；模组 `environment` 保持 `*`，不引入自定义网络包，专用服务端仍可正常加载。
- 面板静态记住上次假人名、投影文件名和协作主机名；补充中英文分类/快捷键翻译键。

## 0.0.11-beta

### 修复

- 修复 `DEFERRED_REACH` 目标多次延后被当作永久 `HARD` 阻塞，导致 `LAYER_ASC` 单假人或多假人协作层屏障永久停住、无法回填的卡层死锁。
- 多次暂时不可达目标改为“先跳过当前层、保留后续回填”的短暂延后；`hasPendingDeferredRetry` 只等待当前层首次冷却中的目标，跳过跨层旧目标与已多次失败的重试，避免屏障无限阻塞。
- 目标仍保留延迟重试机会，成功后正常清除等待并纳入最终校验。

## 0.0.10-beta

### 新增与重构

- **四级脚手架策略**：
  - Level 0 普通寻路优先；Level 1 短接入塔（≤16 格、建筑边缘已建楼板、最矮最近）；Level 2 外侧作业塔（≤48 格）兜底；Level 3 狭窄竖井/低矮夹层/三面围堵禁止搭脚手架并延后。
  - 主动接入塔：目标高于假人一层以上且已有可走楼板时，先搭塔登楼，避免先从低处砌墙封死入口。
  - 接入塔跨层保留：塔顶在新楼板处原地加高；玩家在建筑上时优先回到旧塔加高，不再从地面重建；任务结束/明确不需要时回收。
  - 回塔路径失败时，仅允许安全回到自建接入塔顶继续加高，不跨越目标格或墙体。
- **脚手架执行加固**：
  - 起跳前水平偏离柱中心 >0.25 格时先关闭冲刺低速校准，不再轻微偏移即拆塔。
  - 拆除超时由 1200 tick 缩短为约 300 tick；漏斗安全模式 40 tick 未对齐先尝试微调，160 tick 仍不行中止等待。
  - 修复未搭任何脚手架时 `currentTopY=-1` 被误判为有 60 格脚手架，导致状态/拆除死循环的 bug。
  - 目标连续延后 60→160→320 tick；柱位连续失败 100→200→400 tick 退避并跳过。
- **狭窄空间防卡死**：
  - 2–3 格下落必须存在同层出口或 1 格跳出出口（`hasPitEscape`）；1×1 死坑不再可选。
  - A* 对两侧以上实心阻挡、头顶净空不足节点增加移动代价；目标/基座按连续上下竖井和三面围堵判断窄空间。
  - 窄道/转角/非满格支撑/上一步时自动关闭冲刺、降低前进速度，并把路径点到达半径收紧到 0.30。
- **MSPT / 主线程保护**：
  - 单次 A* 上限由 9000 降到 3500；普通寻路先 1200 节点低预算，再按需 3500 高预算。
  - 每个游戏 tick 全局最多 12000 节点、8 次 A*；超预算搜索中止并下 tick 继续。
  - 接入/塔基搜索每 tick 最多尝试 2 个候选；失败目标按 4×4×4 区域负缓存 80 tick，移动/方块变化失效。
  - 无候选时选择扫描间隔 5 tick；流体模拟每缓存每 tick 最多 2 个源，超预算返回“预算用尽，稍后重试”；重复延后日志只在首次/原因变化时输出。

### 版本与文档

- 版本号更新为 `0.0.10-beta`；新增 `test_highrise.litematic`（10×10×21，5 层楼板塔）与 `test_one.litematic`（单方块目标）。
- `README.md`、`CHANGELOG.md`、`docs/DEVELOPMENT.md` 更新脚手架分级、窄道/深坑、MSPT 预算和已知限制。

### 验证

- 单假人 10×10×21 五层楼板塔：500/500 完成，HARD=0、SOFT=0；接入塔 5→10→15 格逐层加高，最终回收，未反复从地面重搭。
- 1 格宽 2 格高低矮走廊：目标正常完成，HARD=0、SOFT=0，未在窄道冲刺卡死。
- 全封闭 1 格宽走廊 + 2 格深 1×1 死坑：假人保持在上方、未跳入坑；目标延后，脚手架被窄空间规则拒绝。
- 9×9×9 密封区域压力测试：3 假人、160 目标投影在无法触达的密封层内阻塞于第 2/5 层；MSPT 平均约 17.9ms（P95 56.3ms、P99 191.6ms），日志仅 7 条 `DEFERRED_REACH`，无主线程卡死；P99 尖峰仍列入已知性能边界。

## 0.0.9-beta

### 新增

- **雪地脚手架**：
  - 细分 1 层薄雪、2–7 层厚雪、8 层雪和雪块；薄雪直接替换，厚雪只在 `fakeplayerPrinterAllowBreak=true` 时清理，否则安全跳过。
  - 8 层雪/雪块作为完整支撑，脚手架放在其上方一格；1.21.11 的 8 层雪实际碰撞面为 14/16，已特殊处理。
  - 放置后校验方块确实是 `minecraft:scaffolding`；失败原因带 `SNOW_LAYER_BLOCKED` 诊断。
- **多假人脚手架仲裁**：
  - 新增 `CollabTaskContext`、`TaskReservationManager`、`ScaffoldReservationManager`，按 `(x,z)` 柱位独占脚手架搭建/使用 owner，维护 TTL、`activeUsers` / `dependentUsers` 与方向。
  - 基座搜索避开其他假人预约的柱位；目标/脚手架服务前检查其他玩家占用；不再拆他人正在使用或本任务未登记的脚手架。
- **脚手架上升与登顶平台**：
  - 寻路补全柱内向上节点；`ServerNavigator` 增加 `ALIGN_CENTER → CLIMB_UP → EXIT_PLATFORM`，到顶层后松开跳跃/潜行并横向走出到平台。
  - `fakeplayerPrinterAllowScaffold=false` 时仍可攀爬已有脚手架；上升/下降/待离开期间禁止提前到达/放置，并暂停该柱拆搭回收。
- **2–8+ 假人多假人协作**：
  - 新增 `/fakeplayerprint join <假人> <主假人>`，共享目标/脚手架租约、`FluidFlowCache`、红石分析与共享逐层屏障。
  - 目标独占租约含 owner/过期时间/优先级；暂停、停止、离线、卡死或超时无进展时自动释放，其他健康假人接管。
  - 按当前层有效目标数量划分小簇并均衡分配；`SECTOR` 优先本区，`NEAREST_SPREAD` 用最近目标 + 密度惩罚；支持在本区无目标/被占用时工作窃取。
  - 其他活跃假人的当前格、面向下一格和活动目标作为寻路软障碍；同一 tick 按“脚手架移动/出口 > 关键放置 > 租约数 > UUID”确定顺序。
  - `LAYER_ASC` 共享层只有整层全局校验通过（仅允许跨层 SOFT 等待）才推进；离线/暂停/缺料/卡死成员不会永久拖住屏障。
  - `status` 新增协作状态（`BUILDING/MOVING/RESTOCKING/YIELDING/WAITING/STALLED`）、目标/脚手架租约数、`waitingFor`、柱位占用与方向。

### 规则与指令

- `fakeplayerPrinterAllowCollab`（默认 `true`）
- `fakeplayerPrinterCollabMode`（默认 `SECTOR`，可选 `SECTOR` / `NEAREST_SPREAD`）
- `fakeplayerPrinterCollabLeaseTicks`（默认 `100`）
- `fakeplayerPrinterCollabClusterSize`（默认 `4`）
- `fakeplayerPrinterCollabMaxWaitTicks`（默认 `60`）
- `/fakeplayerprint join <fakeplayerName> <hostFakeplayerName>`

### 变更

- 版本号更新为 `0.0.9-beta`；新增 `test_collab.litematic`、`test_collab_tower.litematic` 两个测试投影。
- `README.md`、`docs/DEVELOPMENT.md` 更新雪层/脚手架上升/协作规则、指令、状态与回归记录。

### 验证

- 雪地：1 层薄雪（关闭破坏）可替换；3 层厚雪（允许破坏）先清理后建塔；3 层厚雪（关闭破坏）安全跳过并给出 `SNOW_LAYER_BLOCKED`；雪块和 8 层雪保持且脚手架在其上方，均完成目标。
- 脚手架争抢：3 个假人同时面对高目标/同一区域脚手架，日志中每根柱位同一时刻只有一个 owner；3 人通过排队/分流完成，无同列重复搭建。
- 脚手架登顶：预建柱体与平台，关闭新建脚手架，假人最终脚部 y=-53 站在平台上并完成目标。
- 多假人大型建筑：`test_collab`（160 目标、5 层）在 `SECTOR` 与 `NEAREST_SPREAD` 下均 3 人完成，最终层 HARD=0、SOFT=0。
- 故障接管：3 人任务中 1 人下线，其余 2 人完成 `test_rails` 50/50；另在 160 目标生存协作中只给 2 人材料（64 + 96）、第 3 人 0 材料，缺料成员放置 0，其余 2 人完成 160/160，逐层与最终校验通过。
- 0.0.8 回归：`test_fluid_order` 79/79、HARD=0、SOFT=0，水源/含水/海带海草顺序保持。

## 0.0.8-beta

### 新增

- **含水方块与水生植物正确分类**：
  - 只有真正的液体方块才登记为流体源/流动流体；楼梯、栅栏等含水方块的主材料恢复为方块本身，附加材料才是水桶。
  - 海带、海草等改为普通方块目标，不再当作液体源或易碎设施；必须先有水再种下。
  - 新增 `.litematic` 位数组跨 64 位边界的正确读取：`LitematicParser` 按 Litematica 的 `<< endOffset` 规则拼接，修复 3 位等调色板投影读取错位。
- **放水顺序与当层门禁**：
  - 含水方块分“干放 → 水化”两步；干姿态被围挡和内部物体使用，水化只修改 `waterlogged`，不破坏/重放方块实体数据，不重复扣主材料，并归还空桶。
  - 当前层存在已具备条件但未放置的水源、待水化的含水方块或等待水流的水生植物时不推进；只有依赖更高层结构的水源才允许留待下一层。最后一层复查下层遗留的水源、含水方块和植物。
  - 模拟统一按“源水/流动水同族”处理；水化与植物阶段检查其他玩家/假人占用，占用的目标会等待。
- **脚手架柱下降**：
  - 寻路增加连续脚手架柱的垂直上下节点，下降代价低于绕路、新搭脚手架和危险跳落，目标站位优先选择非脚手架平台。
  - 假人先对齐柱中心，再潜行下降，停在目标层后水平走出到平台；下降和走出阶段不提前判定到达、不提前放置。脚手架拆/搭与回收在这两个阶段暂停。
  - 只回收本任务登记的临时脚手架，避免误拆投影/世界中的脚手架；拆除前继续检查其他玩家占用。

### 变更

- 版本号更新为 `0.0.8-beta`；未新增 Carpet 规则，继续使用 `fakeplayerPrinter*` 前缀的现有规则。
- 新增 `test_fluid_layer.litematic`、`test_fluid_order.litematic` 两个测试投影及生成脚本。
- `README.md`、`docs/DEVELOPMENT.md` 更新流体分类、放水门禁、脚手架下降和验证记录。

### 验证

- `test_fluid_order`（7×2×7，开启流体）：79/79 完成，HARD=0、SOFT=0。内部固体与含水方块先干放，水源在围挡合拢后放置，楼梯/栅栏随后水化，海带/海草在水域形成后才种下；水源/流动水识别正确。
- `test_fluid_order` 生存无桶：楼梯/栅栏保持干态，任务停在“本层含水方块等待水化”而不提前封顶；补 3 个水桶后完成 79/79，消耗 3 个水桶并归还 3 个空桶。
- `test_fluid_layer`（5×3×5）：47/47 完成；水源在本层围挡合拢后放置，上层平台随后完成，HARD=0、SOFT=0。
- 关闭 `fakeplayerPrinterAllowFluid` 的 `test_water_defer`：保持流体未放置并最终报告 1 个 HARD，不误判完成。
- 脚手架下降：预建 5×5 中间平台与 10 格脚手架柱，假人从柱顶出发、关闭新建脚手架；路径走完整柱体，最终脚部 y=-53 位于目标层平台并完成目标，脚手架柱未被拆。
- 多假人占用：`Guard` 站在水源目标格时任务等待，不冲撞放水；移开后水源立即补放，并完成 47/47。
- 回归：`test_signs` 39/39、`test_rails` 50/50 在修复位数组读取后重新通过。

## 0.0.7-beta

### 新增

- **铁轨精确放置**：
  - 直线、弯道、坡道与动力/探测/激活铁轨按投影 `shape` 精确写入；坡道等待低端支撑与高端抬升方块就位。
  - 弯道铁轨在两端相邻铁轨未就位时降低优先级；放置后延迟 2 tick 复查形状，自动修正被原版邻居重连改写的铁轨。
  - `LayerVerifier` 不再把铁轨 `shape` 当作可忽略的 SOFT 属性，错误连接会阻止层推进。
- **告示牌完整还原**：
  - 站立式、墙面式、天花板悬挂式与墙面悬挂式告示牌按投影朝向/旋转/悬挂状态放置，并检查各自支撑条件。
  - 通过服务端 `SignBlockEntity` 写入正反面文本、颜色与发光状态，最后再设置 `is_waxed`；不触发原版编辑界面。
  - 兼容旧版 `Text1..Text4` / `Color` / `GlowingText` / `IsWaxed`，自动转换为 1.21+ `front_text` / `back_text` / `is_waxed`。
  - 规则开启时校验告示牌文本/样式差异并记为 SOFT，避免因轻微序列化差异反复挖放。
- **中心空层修复**：
  - 中心/不可达目标达到重试上限后不再加入“无法还原”并直接推进；改为当前层阻塞，保持任务运行并广播世界坐标与原因。
  - 只有当前层可补全目标全部就位、跨层依赖/暂时延后项全部处理后才允许推进；清障后约每 10 秒重试，可自动恢复。
  - 跨度大于 6×6 的水平层采用由中心向外的填充顺序，最后从边缘退出。
  - 逐层校验连续失败不再静默封顶，改为阻塞当前层；任务最后仍无法通过最终校验时才结束为 `BLOCKED`。
- **建筑表面优先寻路**：
  - 已建地板、楼梯、半砖/台阶可作为可行走表面；站在临时脚手架上的 A* 代价约为普通行走的 8 倍。
  - 大面积层仍保留跑酷、水平脚手架桥和危险方块绕行；中心目标优先处理。

### 变更

- 版本号更新为 `0.0.7-beta`。
- 新增测试投影 `test_rails.litematic`、`test_signs.litematic`，生成脚本同步更新。
- 不可达目标由“重试后结束任务”改为“停在当前层、周期重试”；清障后可继续，状态新增“当前层阻塞”和“铁轨形状复查”。
- `README.md`、`docs/DEVELOPMENT.md` 更新功能、测试步骤、已知限制和验证记录。

### 验证

- 无头开发服验证通过：铁轨直线/弯道/坡道/动力/探测/激活最终形状与支撑正确；四种告示牌形态、正反面文本/颜色/发光/上蜡与旧版字段转换正确；封闭不可达目标延后重试后停在当前层并输出世界坐标，清障后自动回填；假人沿楼梯登上半砖平台完成目标且未使用脚手架。

## 0.0.6-beta

### 新增

- **方块实体数据还原**：解析 `.litematic` 的 `TileEntities` / `BlockEntities`，放置后用 1.21+ `ValueInput` / components 接口写回。新增规则 `fakeplayerPrinterAllowBlockEntityNbt`（默认 `true`）；非 OP 假人写入命令方块指令或刷怪笼配置时自动剥离高危字段，并在日志/状态中提示。
- **成对方块与活塞预处理**：
  - 床绑定 `FOOT`/`HEAD`，门、双格花等绑定 `LOWER`/`UPPER`；只从主半格触发一次放置并自动补全另一半，副半格不重复消耗材料。
  - 伸出活塞改为放置保持正确朝向的未伸出底座；`piston_head` / `moving_piston` 不再单独放置或校验。
- **多补给点与潜影盒检索**：
  - `supply add/list/remove` 支持给假人绑定多个命名/编号补给点；旧版单位置语法继续兼容。
  - 补给点周围按规则 `fakeplayerPrinterSupplySearchRadius`（默认 `4`）搜索箱子、陷阱箱、木桶和潜影盒。
  - 自动选择最近且有货的补给点；通过 `DataComponents.CONTAINER` 读取并提取潜影盒内部材料，不破坏潜影盒本体。
- **任务持久化**：活跃/暂停任务写入 `world/carpet_litematica_ai/tasks.json`，保存投影、维度、原点、玩家位置、构建顺序、选区、进度、延后/阻塞队列与补给点。重启后 `/fakeplayerprint resume <假人>` 可恢复，假人上线时也会收到提示。
- **HUD / GUI / 预览**：
  - 规则 `fakeplayerPrinterShowHud`（默认 `true`）通过 ActionBar 向同维度真实玩家和主控假人显示状态、进度、层数、速度与 ETA。
  - 新增 `/fakeplayerprint gui <假人>`，提供带可点击暂停/继续/校验/状态/停止按钮的聊天面板。
  - 新增 `/fakeplayerprint preview [假人]`，只读预检待放置数、缺料 Top 8、流体/红石/预处理风险和耗时预估。
- **进阶移动**：
  - 服务端寻路支持 1–3 格安全缺口跑酷，并检查起跳/落点净空。
  - 支持水平脚手架桥，自动登记到 `ScaffoldTracker`，完成后沿桥回收。
  - 岩浆、火、灵魂火、仙人掌、甜浆果丛、岩浆块、细雪等危险格加入路径代价/不可通行评估。
- **流体缓存**：新增 `FluidFlowCache`，按源缓存模拟结果；方块变化时只把水平 8 格、垂直 ±4 格内的条目设为 dirty，按需重算。`status` 显示命中率、重算与 dirty 统计。

### 修复

- 修复连续切换精确寻路目标时，`repathCooldown` 尚未结束就被误判为 `NO_PATH` 的问题，保证水平脚手架桥可以逐格推进。
- 修正预处理的活塞头/移动块仍被计入“无法用物品还原”的统计问题。
- 加载与指令输出补充方块实体、成对目标、活塞预处理统计。

### 变更

- 版本号更新为 `0.0.6-beta`。
- 新增测试投影 `test_nbt`、`test_pairs`、`test_restock`、`test_parkour`、`test_bridge`。
- `README.md` 与 `docs/DEVELOPMENT.md` 更新全部指令、规则、限制与回归记录。

### 验证

- 无头开发服验证通过：箱子物品/告示牌文本还原、关闭规则后跳过、非 OP 命令方块/刷怪笼字段剥离。
- 床、门、双格花、伸出活塞成对/预处理通过；生存模式每种材料只消耗 1 个。
- 多补给点选择、补给半径搜索、潜影盒组件提取、旧版单点兼容通过。
- 暂停/重启/恢复验证通过：子区域、补给点、玩家位置、延后队列与构建顺序均恢复。
- 3 格跑酷、7 格水平脚手架桥与完整回收、流体缓存统计通过。
- 真实大型投影 `Unnamed.litematic` 加载成功：23106 个方块实体数据可还原，761 个伸出活塞被预处理。

## 0.0.5-beta

### 修复

- 修复 `DEFERRED_REACH` 目标在冷却结束前就被提前放弃的问题：
  - 当目标因头顶受阻、位移停滞或脚手架不可用被暂时延后后，只要还有可重试的延后项，任务不再提前进入逐层校验或最终校验，也不会在 `LAYER_ASC` 下提前推进到下一层。
  - 冷却期间若障碍清除或假人换位，延后目标会被重新选取并补齐；修复前这种目标可能直接以 HARD 差异结束。
  - 每个目标记录延后次数，最多重试 3 次（第 4 次失败后标记为无法还原），避免永久不可达时无限重试。
  - 目标成功放置后清理延后计数。

### 变更

- 版本号更新为 `0.0.5-beta`。
- 新增 `test_defer`、`test_head`、`test_tower` 三个游戏内回归投影，并补充开发文档中的回归记录。

### 验证

- 在无头开发服（Minecraft 1.21.11 / Fabric Loader 0.18.2 / Fabric API 0.140.0 / Carpet 1.4.194）验证：
  - 临时阻挡清除后，`NEAREST_FIRST` 和 `LAYER_ASC` 均能回填延后目标并完成 2/2。
  - 永久不可达目标重试 3 次后停止，任务以明确的 HARD 差异结束，不再无限重试。
  - 2 格高屋顶下，高处目标会记录“头顶受阻/暂时不可达”，低处目标正常完成；未出现原地反复起跳。
  - 低矮空间内从投影外围打印 `test_small` 完成 11/11；缺 1 块石头时先打印其余目标，补料后完成 11/11。
  - 流体围堵、侦测器环、漏斗附近拆脚手架等既有安全路径通过回归；漏斗为空，32 个脚手架全部回到假人背包。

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
