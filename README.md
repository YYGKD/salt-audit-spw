# 盐检 · SaltAudit — 真假无损检测与智能歌单

基于 [`Moriafly/spw-workshop-api`](https://github.com/Moriafly/spw-workshop-api) (`0.1.0-dev23`) 开发的 Salt Player for Windows 曲库体检、真假无损频谱鉴伪与智能动态歌单插件（已实测适配 SPW 1.19.3 / 1.20.0）。

## 核心功能

1. **SPW 原生左侧栏无缝嵌入（支持独立窗口回退）**
   - 通过 JDK 25 `java.lang.classfile` 字节码结构特征动态发现（无硬编码混淆类名），在 SPW 左侧导航栏「音乐库」下方挂载「盐检」入口，点击后直接在主内容区原生渲染，完整保留左侧栏、深浅色主题与底部迷你播放器。
   - 若未授予类变换权限，仍可通过快捷键 `Ctrl + Alt + A` 或插件设置中的按钮打开独立工作台窗口。

2. **复用宿主 BASS 引擎的流式 FFT 真假无损鉴伪（零外部 FFmpeg 依赖）**
   - 使用 Java 25 FFM 直接调用 SPW 自带的 `bass.dll` 及全套解码插件（`bassflac` / `bassalac` / `bassape` / `bassdsd` / `bassopus` / `bass_dts`），0 MB 额外体积、零系统环境污染。
   - 专为 SPW `-Xmx512M` 内存约束设计：流式按 2/3/5 个内部采样点各抽取 2 秒浮点 PCM 做 4096 点 Hann 窗 Radix-2 Welch FFT 频谱分析，识别真 Hi-Res、真无损、CD 升频假 Hi-Res、16kHz/18kHz/20kHz 有损转无损砖墙截断，并在界面内实时绘制 0–48kHz 频谱截止图。
   - 非 Windows 或无 BASS 环境下自动回退至纯 JVM WAV/AIFF 解码与 FLAC `STREAMINFO` 解析。

3. **曲库多维体检、两级查重与安全隔离区**
   - 按 `路径 + 大小 + 修改时间` 增量缓存，大曲库二次扫描秒级完成。
   - 两级查重：精确音频哈希/局部 SHA-256 重复 + 规范化「歌名 + 歌手 + 时长相近」重复，自动按综合音质评分推荐保留副本。
   - 检测失效死链、缺失/低清/超大封面及缺年份/流派/专辑，所有清理操作先移入**安全隔离区**（支持一键还原原路径，不直接硬删）。

4. **规则驱动智能动态歌单 + SPW 1.19.3 原生歌单实时同步**
   - 内置 6 套发烧友精选预设：真 Hi-Res 无损精选、疑似假无损待核查、重复曲目对比清单、最近 30 天新增无损、冷宫捞歌（从未播放）、元数据待完善。
   - 可视化 `AND / OR` 规则编辑器，支持普通标签 + 采样率/位深/码率/格式 + 无损鉴伪结论 + 播放次数 + 体检问题 + 入库天数，支持排序与曲数上限。
   - 动态发现 SPW 1.19.3 的 `PlaylistRepository` 与 `TrackRepository`，完整兼容 1.19.3 云同步数据库结构实现原生歌单新建与差量刷新（仅托管 `[盐检] ` 前缀歌单，绝不误伤用户手动歌单），并同步导出标准 `.m3u8` 备份。

## 权限说明

- `library-read`：读取本地曲库歌曲列表、元数据与内嵌封面。
- `key-bindings`：注册打开工作台快捷键（默认 `Ctrl + Alt + A`）。
- `class-transform`：用于在 SPW 原生左侧栏与主内容区无缝嵌入界面。

## 构建与安装

```powershell
.\gradlew.bat clean check plugin
```

构建完成后，在 SPW 中打开 **创意工坊 → 模组管理 → 导入模组**，选择：
`build/libs/plugin-com.saltaudit.spw.audit-1.0.8.spmod`

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
