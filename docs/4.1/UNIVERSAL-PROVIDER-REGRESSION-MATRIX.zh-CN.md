# Universal Provider 回归矩阵

## 自动化门禁

| 项目 | 命令 | 结果 |
|---|---|---|
| 通用 Provider 单元测试 | `:universal-provider:testDebugUnitTest` | 通过 |
| v5 Provider 全矩阵 | `testV5Matrix` | 通过，455 tasks |
| 通用 Provider Debug 构建 | `:universal-provider:assembleDebug` | 通过 |

## 真机矩阵

设备：ColorOS 16 / Android 16，Salt Music，`com.salt.music`。

| 场景 | 预期 | 当前证据 |
|---|---|---|
| 冷启动，首曲，蓝牙歌词关闭 | 首曲直接出现歌词 | 已验证 |
| 冷启动，首曲，蓝牙歌词开启 | 不切歌，等待取词后出现歌词 | 已验证 |
| 蓝牙歌词滚动 | title 变化不增加 generation | 已验证，generation 保持不变 |
| 蓝牙歌词滚动 | 不重复发起网络请求 | 已验证，同 generation 无重复请求 |
| 暂停后恢复 | 保持同一 track identity 和 lyricInfo | 待设备复测 |
| 同曲 seek/repeat | 不误判为换歌 | 待设备复测 |
| 真实切歌 | generation 增加并加载新歌词 | 已验证，artist 变化和 position reset 可触发 |
| 快速连续切歌 | 旧请求不得覆盖新曲，也不阻塞新曲取词：已离开曲目的排队请求记录 `FETCH_SKIPPED superseded stage=queued`，进行中的在下一个来源前停止（`stage=network`） | 单元测试覆盖替代规则与中途停止；待设备复测 |
| Amazon Music 换歌前后的无标题占位 metadata | 只查缓存不联网，记录 `FETCH_SKIPPED placeholder`；真实曲目的取词不再排在占位请求之后 | 单元测试覆盖判定；待设备复测 |
| 缓存命中 | 不联网并直接附加 lyricInfo | 已验证 |
| 网络失败 | 保持无歌词并按退避重试 | 已验证日志路径，需补设备复测 |
| 手动绑定歌词 | 切歌返回后仍使用绑定结果 | 待设备复测 |
| 恢复自动获取（误设“确认无词”或手动歌词后） | 清除该曲的手动设置、缓存和本曲微调，撤下当前 lyricInfo 并重新自动获取，日志 `AUTO_LYRIC_RESTORED hadBinding=true songTunes=… refetch=true`；切走再切回不再使用旧设置；播放器自带的 lyricInfo 不被撤下 | 2026-12-12 Amazon Music 设备验证：`hadBinding=true hadCache=true songTunes=1 refetch=true`，约 3 s 后恢复歌词，无需切歌。播放中途“确认无词”时 Bridge 会把无歌词的 lyricInfo 当作同曲短暂缺失而保留当前歌词，要等该曲重新加载才撤下，需 Bridge 侧配合 |
| 纯音乐/无歌词 | 保持无歌词大封面 | 待设备复测 |
| B 站/视频应用未勾选 | 不注入 lyricInfo | 已有白名单门禁，待复测 |
| 关闭“优先使用逐字时间轴”，保留 rawLyric | 发布逐行 `rawLyric`，Bridge 渲染逐行 + 翻译，不回退官方渲染 | 单元测试覆盖 payload；待设备复测 |
| 处理开关关闭后重新开启 | 缓存保存完整 payload，下一首起恢复逐字/翻译，无需清理缓存 | 待设备复测 |
| 取词完成时 App 在后台或锁屏 | 近期歌词缓存行更新为最终状态，不停留在“正在获取” | 2026-09-25 设备复现：App 被冻结或未运行时收不到快照广播，列表不更新；已改为 system_server 维护最近行，待设备复测 |
| 安装新版并重启后，在 App 未运行期间连续播放多首，再打开 App | 列表按最新在前列出这些歌曲及最终状态；旧版本留下的“正在获取”行在收到 system_server 列表后被清除 | 单元测试覆盖合并与清理；待设备复测 |
| UAPP 类粗粒度进度，逐字开启 | 约 7 s 后出现 `CLOCK_QUALITY_CHANGED verdict=COARSE`，当前曲目改为逐行 + 翻译，首页提示“已自动逐行” | 单元测试覆盖判定；待设备复测 |
| 关闭“进度粒度粗时自动逐行” | UAPP 恢复逐字（下一首起），`RAW_LYRIC_POLICY clockFallback=false` | 待设备复测 |
| Salt 等事件驱动播放器 | 不出现 `COARSE` 判定，逐字不受影响 | 待设备复测 |
| UAPP 连续快切 5–10 次 | 每次切歌 generation 只增 1，不出现旧标题歌词；`IDENTITY_GATE` 记录被拦截的撕裂 payload | 单元测试覆盖两种到达顺序；待设备复测 |
| UAPP 类粗粒度进度 + 当前 Bridge（行号时钟对齐） | 行边界不回跳，官方行号与逐字填充同时切换；Bridge 日志含 `Hooked lyric position controller`，renderer debug 下 `NATIVE_CLOCK_ALIGNED` 的 `\|deltaMs\|` ≤ 600 | Bridge 单元测试含粗粒度锚点模拟；2026-09-25 设备日志（自动逐行开启）：`controllerHooked=true`，`deltaMs` −174..+251，行号采样单调 |
| 上一行场景下关闭“进度粒度粗时自动逐行” | 逐字模式下行切换不回跳，高亮行与逐字填充一致（不闪回上一行满填充） | 待设备复测 |
| 播放器歌词时间偏移（如 Amazon Music 设 +500 ms） | 保存后当前曲目立即重发 lyricInfo，不重新搜索，日志 `LYRIC_OFFSET_CHANGED republished=true`；逐行、逐字、翻译和 TTML 时间一起延后；切歌、暂停恢复、拖进度后仍保持 | 2026-12-12 Amazon Music 设备验证：+500 ms 立即重发（`republished=true`），Bridge 约 70 ms 后重解析同曲，用户确认与声音对齐，下一首从缓存发布同样带偏移；暂停恢复、拖进度待复测 |
| 偏移只作用于设置的播放器 | 其他播放器的 lyricInfo 不变；偏移为 0 时发布内容与之前完全一致；PlaybackState 不被改写 | 单元测试覆盖零偏移；待设备复测 |
| 本曲歌词时间微调（歌词搜索页） | 显示“播放器 + 本曲 = 实际”，保存后当前曲目立即重发，日志 `LYRIC_OFFSET_CHANGED scope=song`；换成别的歌词（重新搜索、手动换歌词、缓存失效后取到别的版本）后微调不再生效；恢复自动获取时一并清除 | 2026-12-12 设备验证：本曲 +50 ms 立即重发，用户确认对齐；恢复自动获取时 `songTunes=1` 一并清除；换歌词后失效由单元测试覆盖，待设备复测 |

## ColorOS 17（Android 17）适配

`MediaSessionRecord$SessionStub` 在 ColorOS 16 → 17 之间重构：旧 ROM 使用合成字段 `this$0` 强引用
外层 `MediaSessionRecord`，C17 改为持有 `mRecord`（`WeakReference`）。原实现硬编码按名查找
`this$0`，在 C17 上必然抛 `NoSuchFieldException`；异常发生在 `onSystemServerStarting` 最前面且未被
捕获，setMetadata / setPlaybackState / pushSessionDestroyed 等 hook 全部没有装上。表现是模块已启用、
作用域正确、绑定正常，但对所有播放器零响应，日志里没有任何 hook 事件。

1.1.1 起按 `this$0` → `mRecord` 逐名解析，再按字段类型兜底（指向 record 的 `WeakReference`），读取
统一拆包；ColorOS 16 及更早仍优先 `this$0`，行为不变。

真机证据（PR #3）：一加 PJZ110，ColorOS 17 / Android 17 `PJZ110_17.0.0.101(SP02CN01)`，
LSPosed v2.20-it (7887)，模块作用域 = 系统框架。修复前每次开机必现 `NoSuchFieldException`；修复后
开机无异常，Spotify 播放链路完整（`SET_METADATA_HOOK_ENTERED` → `METADATA_OBSERVED_BEFORE` →
`LYRIC_INFO_ATTACHED`），provider 快照为 `boundPlayer=true / lyricStatus=success`。

## 已知缺陷：蓝牙/车载歌词冲突

部分播放器会把当前歌词行持续写入 `MediaMetadata.TITLE`，将标准 MediaSession 的歌曲标题字段当作蓝牙/车载歌词显示通道。通用 Provider 无法在首次播放且没有稳定 media ID、queue ID、media URI 或历史缓存时可靠恢复真实歌名。

发布说明必须明确提醒：**使用通用 Provider 时，请关闭播放器内的蓝牙歌词、车载歌词或类似功能。两者同时启用可能导致首曲无歌词、识别延迟、错误匹配或频繁切换歌词。**

该问题已按用户决定标记为已知缺陷，不作为当前发布阻断项；后续除非重新明确排期，不继续扩展播放器特定的蓝牙歌词识别规则。

## 设备复测命令

```powershell
.\scripts\capture-lyrics-log.ps1 -Provider all
```

每个场景单独抓取一次，日志至少应包含 `SET_METADATA_HOOK_ENTERED`、`METADATA_OBSERVED_BEFORE`、`LYRIC_INFO_ATTACHED`、`TRACK_CHANGED`、`FETCH_STARTED` 和 `FETCH_FINISHED` 中与场景对应的事件；粗粒度进度与快切场景另需 `CLOCK_QUALITY_CHANGED`、`IDENTITY_GATE` 和 `RAW_LYRIC_POLICY`。日志不得包含完整歌词、原始 media ID 或私人路径。
