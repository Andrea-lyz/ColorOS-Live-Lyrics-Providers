# 4.0 Phase 4 QQ 音乐迁移报告

记录日期：2026-08-27  
仓库：`ColorOS-Live-Lyrics-Providers`（分支 `4.0`）  
模块：`player-qq`  
逆向依据：`PlayerSource/QQMusic/QQ-MUSIC-NATIVE-LYRICINFO-INVESTIGATION.md`  
样本：QQ 音乐 `20.7.5.8`（`com.tencent.qqmusic`，versionCode 7308）  
方法模板：`:player-kugou` 官方 lyricInfo 追加、`:kuwo-music` 官方 encoder  
真机日志：`logs/lyrics-log-20260827-073906.txt`、`081124.txt`、`083716.txt`（PJZ110；用户确认通过）

## 交付边界

- 新建 `player-qq`，`namespace` / `applicationId` 均为
  `io.github.andrealtb.coloroslyrics.provider.qq`，`versionCode=1` /
  `versionName=1.0.0`。
- 只覆盖官方版 `com.tencent.qqmusic`，只 hook `:QQPlayerService`。
  不要 hook 主 UI 进程。不要改写宿主 `setPlaybackState`。
  翻译按钮仍走 Bridge 5 槽收藏覆盖，不注入公开 `ACTION_TOGGLE_TRANSLATION`。
- 官方 `lyricInfo` 已经有 `lyric` / `songName` / `artist` / `songId`，但
  `transLyric` 被硬编码为空、缺少 `rawLyric`。`QqOfficialLyricInfoEncoder`
  就地修补（`source=qqmusic-internal`）；`lyric` 自 2026-12-29 起不再沿用宿主值，见
  “单一歌词文档”一节。不要改成
  `NativeLyricInfoPublisher` / Bridge envelope，也不要发送 v4 广播或挂载词幕。
- `RemoteLyricController#onLoadSuc` 暂存 `LyricLoadBean`（原文 `c()`、翻译
  `h()`）。`MediaSessionUpdateController#h`（DexKit：`lyricInfo` +
  `transLyric`，参数 Compat.Builder / SongInfo / `com.lyricengine.base.k`）
  afterHook 把修补后的 JSON `putString` 回官方 Builder。歌词晚到时平台
  `MediaSession#setMetadata` 每代最多 replay 一次。
- 罗马音（`LyricLoadBean.e()`）不得进入 `translationLyric` / `transLyric`。
- `lyricInfo` 原地追加进宿主 metadata，不复制、不重绘封面（4.1 起，见 `docs/4.1/LYRICINFO-APPEND-ONLY.zh-CN.md`）。
  官方字段取自 QQ 自己写在该对象上的 `lyricInfo`。
  不 HTTP 拉封面、不 snapshot、不发明封面。
- 调试开关复用 `provider-core`：`ProviderId.QQ`、prefs
  `qq_provider_debug_prefs`、`MODE_WORLD_READABLE` 写入 + Yuki
  `Context.prefs()` 读取。
- 已删除旧 `:qq-music` 与 `:qq-music-hd` 词幕模块。QQ HD
  （`com.tencent.qqmusicpad`）不在 4.0 适配范围。Bridge 已去掉 v4
  `lyricprovider/qq-music` 绑定，并从翻译设置 / `BRIDGE_PLAYER_PACKAGES`
  移除 HD。4.0 不适配 NPatch。旧 `LyricProvider` 仓库仍留给 3.x 发布。

## 单一歌词文档（2026-12-29）

状态：**本地单测、debug 构建、R8 与离线回放通过；用户已设备确认（2026-12-29，debug 包）**。

SystemUI 按 `lyric` 列行，Bridge 再按时间和文本把每行接到 `rawLyric`；接不上的行保留高度但
不绘制。QQ 的宿主 `lyric` 与 Provider 的 `lines` 来自同一个 `com.lyricengine.base.k`
（`onLoadSuc` 与 `s#h` 收到的是同一对象），不是网易云那样的两份文档；但两条轨各自序列化，
仍会对不上（宿主行为依据 20.7.5.8 反编译）：

- 时间：`k.z()` 用 `SimpleDateFormat("mm:ss.SS")`，把 45 ms 写成 `.45`，读回为 450 ms。每秒前
  99 ms 内开始的行（约 10%）因此晚最多 891 ms，个别行与邻行撞到同一时间戳而消失。
- 转义：宿主 JSON 类 `com.tencent.xffects.base.xml2json.b` 把 U+2000–U+20FF（`’ “ ” … ―`）
  写成 `\uXXXX`，原正则读取时只去掉反斜杠，`“星の…”` 变成 `u201c星の…u201d`。
- 空格：解码器逐词去空白，`rawLyric` 的 `너와 나` 变成 `너와나`，约 25% 的行与 `lyric` 不同文。

现在由 `provider-core` 的 `LyricDocument` 统一产出 `lyric`、`rawLyric`、`translationLyric` / `transLyric`，不再
读取宿主 `lyric`，并保证：

- 每行都有可见文本；逐字行文本恒等于各词拼接。词间空格只有一种写法：前一词尾的单个半角空格。
  QRC 的空白词就是空格，YRC 用空白音节表示停顿，其差异在 `YrcParser` 内消化。
- 行按时间排列。逐字行至少相隔 10 ms，逐行歌词至少相隔 160 ms；同一时间戳的逐行双语保持原样。
- 词起点严格递增且不早于行起点，行尾晚于末词起点；以 `[` 开头的歌词前置零宽空格。

宿主 JSON 改用 kotlinx-serialization 读取，`songName` / `artist` 中的转义字符也随之还原。

离线回放：233 首公开歌曲，按反编译的 `QrcParser`（含 `adjustSentenceTime`）和 `k.z()` 重建宿主
模型，再依次经过 Provider 解码/编码与 Bridge 的开头清理、规范化、模型装配和逐行绘制判定（未包含
设备上的 RecyclerView 与绘制）。

| | QRC 修改前 | QRC 修改后 | LRC 修改前 | LRC 修改后 |
|---|---:|---:|---:|---:|
| 有空白行的歌曲 | 8 | 0 | 13 | 0 |
| 空白行 | 10 / 14338 | 0 / 14340 | 28 / 14328 | 0 / 14332 |
| 时间偏移 20 ms 以上的行 | 1376 | 0 | 1347 | 0 |
| 两轨文本不同的行 | 3699 | 0 | 39 | 0 |

设备确认（PJZ110，ColorOS 17.0.2.300，QQ 音乐 21.0.0.8，Bridge 5.2.1；1.2.5 基线加本次改动的
debug 包）：用户播放后肉眼确认显示正常。同一窗口的日志中 5 个 hook 全部安装、无崩溃；Bridge 装配
`六等星の夜`（Aimer）50 行、`OMG`（NewJeans）116 行，每行都接到自己的逐字行
（`matchMain=true`，无未映射行），包括修改前离线回放中空白的 01:01 / 02:58 / 04:22 与 02:28。

尚未在设备上单独验证：只有 LRC 的歌曲；正式签名的 R8 包。

## 运行时数据流

```text
TRACK_BOUND (SongInfo.H2 / 平台 metadata)
        ↓ generation++
RemoteLyricController#onLoadSuc
        ↓ LyricLoadBean.c() 原文 k + h() 翻译 k
MediaSessionUpdateController#h afterHook
        ↓ LyricDocument → 修补 lyricInfo JSON（lyric / rawLyric / translationLyric / transLyric）
平台 MediaSession#setMetadata
        ↓ 原地追加；歌词晚到时每代最多 replay 一次（重发宿主同一对象）
NATIVE_LYRICINFO_PATCHED
```

## Bridge 登记

- `PlayerTranslationSettings` 指向
  `io.github.andrealtb.coloroslyrics.provider.qq`，`supportsTranslation=true`，
  仅 `com.tencent.qqmusic`。
- `com.tencent.qqmusic` 留在 `BRIDGE_PLAYER_PACKAGES` 和
  `registeredProviderMayOverrideFavoriteActionWithTranslation`。
- 不为 QQ 新增 v4 `EXTERNAL_SOURCES`。不为 HD 保留翻译槽或历史播放器包名。
- Bridge 不再把 `QqMusicAdapter` 登记为 built-in player hook。

## 自动验证

```text
scripts\dev.cmd provider :player-qq:testDebugUnitTest :player-qq:assembleDebug
scripts\dev.cmd bridge testDebugUnitTest
```

设备验收梯子：

```text
RUNTIME_MODE_RESOLVED
        ↓
DEBUG_CONFIG_APPLIED（reason=enabled 才继续查 DEBUG 事件）
        ↓
DEBUG_LOGGING_ENABLED
        ↓
PROCESS_READY（com.tencent.qqmusic:QQPlayerService）
        ↓
TRACK_BOUND
        ↓
ON_LOAD_SUC_HOOKED / SEEDLING_HOOKED
        ↓
NATIVE_LYRICINFO_PATCHED
        ↓
Accepted bridge lyricInfo / NATIVE_LYRIC_RECEIVED
        ↓
锁屏 / AOD 可见逐字；外语歌可切翻译
```

## 真机收口

- `lyrics-log-20260827-073906.txt` Love Story：主词 54 行，翻译 supplemental 只有
  29 行。`mergeTranslation` 只用 `line.begin` 做 500ms 对齐，而 QQ 翻译轴经常落在
  开唱（首词）时间，QRC `t.b` 会早 600ms 或 2s。未匹配的翻译不会写入
  `translationLyric`。已改为行起点+首词双锚点、邻居间距/2（上限 1500ms）的单调 1:1
  对齐，并消费 `//` 占位。翻译时间戳仍写在 `line.begin`，不要改到首词时间
  （Bridge delayed attach 是 120ms）。
- `lyrics-log-20260827-081124.txt`：翻译 intro 抢跑后在主词开唱时回跳；副歌
  `It's a cruel summer` 在唱到之前占空白行、唱到时弹出且无逐字。Bridge
  `shouldHoldWordTimedReveal`（WORD_TIMED `findWordIndex < 0` 进度 0）+
  `findOfficialAliasLine` 先精确时间再文本（duplicateText 不用 radius-2）。
- `lyrics-log-20260827-083716.txt`：用户确认上述两点已好。句末逐字视觉拖慢是
  QRC 句末标签指向下一句首词，不是时间戳错；Bridge
  `lastWordRevealEndMillis` 按句内间隔中位数封顶 `[80, 400]` ms，再 hold 到
  下一句。不改存储时间戳 / `findWordIndex` / `inferWordLineEndMillis`。
- 2026-08-27 用户确认 QQ 官方版可收尾。不改写宿主 `setPlaybackState`，不注入
  公开 `ACTION_TOGGLE_TRANSLATION`。QQ HD 仍不在范围。

## 明确不做

- 不恢复词幕 / Lyricon / v4 直达广播。
- 不适配 QQ 音乐 HD，不新建 `player-qqhd`。`ProviderId.QQHD` 已从
  `provider-core` 删除。
- 不改写宿主 `setPlaybackState`。
- 不注入公开翻译 CustomAction。
- 不把罗马音写入翻译 lane。
- 不在本切片改 Bridge 统一发布 workflow（仍从旧 `LyricProvider` 编
  `:qq-music`）；4.0 正式发布时再切到本仓库 `:player-qq`。
