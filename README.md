<p align="center">
  <img src="icon.png" width="128" alt="BiliSponsorSkip 图标">
</p>

<h1 align="center">BiliSponsorSkip</h1>
<p align="center">在 Android 版哔哩哔哩中提示并自动跳过社区标记的特殊片段。</p>
<div align="center">
<img src="https://count.getloli.com/get/@bilisponsorskip?theme=moebooru" alt="访问统计" />
</div>

<div align="center">
<img alt="GitHub release" src="https://img.shields.io/github/v/release/makabaka11/BiliSponsorSkip?style=flat-square&color=blue">
&nbsp;
<img alt="main repo downloads" src="https://img.shields.io/github/downloads/makabaka11/BiliSponsorSkip/total?style=flat-square&color=green&label=Github%20Repo%20Downloads">
&nbsp;
<img alt="Xposed repo downloads" src="https://img.shields.io/github/downloads/Xposed-Modules-Repo/io.github.makabaka11.bilisponsorskip/total?style=flat-square&color=yellow&label=Xposed%20Repo%20Downloads">
&nbsp;
<img alt="License" src="https://img.shields.io/github/license/makabaka11/BiliSponsorSkip?style=flat-square">
</div>


> [!IMPORTANT]
> 本项目基于 Xposed/LSPosed Hook 技术实现，目标应用更新可能导致 Hook 点变化，从而出现功能异常或无法加载。
>
> 如果遇到版本不兼容问题，请提交 Issue，并提供对应版本的 B 站客户端安装包（APK）、Android 版本、Hook 框架信息以及相关日志，方便进行适配测试。

## 功能

- 打开视频后查询“小电视空降助手 / BilibiliSponsorBlock”的公开片段数据。
- 在视频详情标题、竖屏播放器下方标题和横屏播放器上方标题前显示分类标签，并以网页端分类颜色标识。
- 在普通播放器和 Story 播放器的竖屏、横屏进度条中，用分类颜色标出特殊片段区间。
- 检测到已选择的片段时显示 Toast；实际跳过后显示分类和大致时长。
- 支持十类片段并可为每类分别设置禁用、仅进度条显示、手动跳过或自动跳过：赞助/恰饭、无偿/自我推广、三连/互动提醒、过场/开场动画、鸣谢/结束画面、回顾/概要、离题闲聊/玩笑、填充内容/前黑/后黑、音乐中的非音乐部分，惊吓。
- 支持总开关、自动跳过、提示开关、请求失败提示、最短片段时长、“快进到片段中间时仍跳过”，以及隐藏桌面图标（保留从 B 站内嵌模块设置重新显示入口）。
- 可在设置中开启播放器控制栏的提交按钮：
  - 在菜单中记录片段起止点并提交；
  - 按分类使用受支持的动作类型，其中“惊吓”片段以静音型片段提交；
  - 对当前分 P 的已有片段赞同或反对；
  - 普通播放器与短视频模式均会按各自控制栏布局注入。
- 首次打开模块设置会生成随机的 36 位提交者 ID，也可自行替换。该 ID 仅用于空降助手 API 的提交和投票。

## 工作原理

1. Hook `PlayerMoss` 请求/响应，读取当前分 P 的 `bvid` 和 `cid`。
2. 请求以下接口，优先读取本地 TTL 缓存；没有命中时再访问网络。只保留当前分 P、分类已启用，且动作类型为 `skip` 或受“允许片段静音而不是跳过”开关控制的 `mute` 片段：

   ```text
   https://bsb.prts.cc/api/skipSegments/{SHA256(bvid)[0..4]}
   ```

3. 使用 DexKit 按稳定字符串动态定位播放器的状态、进度、时长和 seek 方法，不依赖易变化的混淆类名；首次定位成功后按宿主版本缓存方法签名，后续启动直接复用，不再重新扫描 dex。
4. 播放器进入片段范围时调用原生 seek，跳转至片段末尾。
5. 对于 `mute` 片段，进入范围时通过播放器公开的音量接口保存左右声道音量并设为 0，离开片段、切换视频、关闭设置或用户自行改音量时按上游语义恢复或放弃接管；不会跳转进度，也不计入跳过片段统计。
6. 通过资源名、标题文本和播放器控件类型定位详情页、竖屏和横屏播放器中的标题及进度条：
   - 标题标签使用 `CompoundDrawable`；
   - 进度色块使用 `ViewOverlay`；
   - 不拦截宿主触摸事件。
7. 各安装阶段通过 `HookHealthTracker` 记录真实结果；宿主在全部检查结束后上报最终快照，独立设置页也会在打开时向正在运行的宿主主动查询。内嵌菜单直接订阅当前宿主进程的实时状态。

> [!NOTE]
> DexKit 的 native library 必须在 APK 中保持未压缩和页对齐，供 LSPosed 模块 ClassLoader 直接加载。请勿将 `jniLibs.useLegacyPackaging` 改回 `true`。

## 兼容性

| 项目 | 要求或状态 |
| --- | --- |
| Android | 7.0（API 24）及以上 |
| Hook 框架 | LSPosed，Xposed API 82 及以上 |
| 模块包名 | `com.retrsoft.bilisponsorskip` |
| 已真机验证 | 粉版 `tv.danmaku.bili` 9.4.0、9.5.0 |
| 声明作用域 | 粉版、概念版、Play 版、HD 版 |

其他版本虽然包含在作用域内，但播放器实现可能随客户端更新而变化。遇到问题请附带下方诊断日志。

## 安装与使用

本项目支持三种运行方式。

### 方式一：LSPosed 框架加载（需要 Root）

适用于已经安装 Magisk、KernelSU 等 Root 环境，并配置 LSPosed 框架的设备。

1. 从 [Releases](https://github.com/makabaka11/BiliSponsorSkip/releases) 下载模块 APK 并安装。
2. 打开 LSPosed 管理器。
3. 在“模块”列表中启用 BiliSponsorSkip。
4. 在作用域（Scope）中选择需要支持的 B 站客户端：
   - 粉版；
   - 概念版；
   - Play 版；
   - HD 版。
5. 强制停止 B 站客户端并重新打开。

首次启动后，可以点击桌面上的“哔哩空降助手”图标进入设置。

在“服务器连接”中可选择预置地址 A（默认，`https://bsb.prts.cc`）、地址 B（`https://bsb.mugendaimewtype.com`），或填写自定义 HTTP/HTTPS 服务器根地址。点击“测试连通性与延迟”会实际读取片段 API 响应，显示完整 HTTP 请求耗时；保存后片段查询、提交、投票、用户名和贡献统计均使用所选地址。内嵌设置中需再点击外层“保存”。

服务器连接弹窗采用无滚动视图的紧凑布局：说明文案精简为两至三行，预置地址与操作按钮保持单行并按可用宽度自动调整字号，“恢复默认”和“测试连通性与延迟”并排，底部仅保留“取消 / 保存”；测试状态显示后全部控件仍完整位于同一屏内。独立 MD3 与内嵌宿主样式均已应用该布局。

### 方式二：LSPatch 加载（无需 Root）

适用于没有 Root 权限，但希望使用 Xposed 模块功能的设备。

1. 安装 LSPatch。
2. 准备 BiliSponsorSkip 模块 APK 和对应版本的 B 站客户端 APK。
3. 使用 LSPatch 修补 B 站客户端：
   - 添加本项目作为模块；
   - 完成重新打包。
4. 安装生成后的 APK。
5. 启动 B 站客户端。

> [!NOTE]
> LSPatch 兼容性可能受到目标应用签名校验、完整性检测影响。部分 B 站版本可能需要关闭应用自动更新。如果重新打包失败，请确认 LSPatch 版本与 Android 系统版本兼容。

### 方式三：内嵌模块版本（无需 Root）

适用于没有 Root、不希望安装 LSPatch，或希望直接安装使用的用户。内嵌版本与 LSPatch 方式原理一致，仅提前完成模块注入。

获取方式：

1. 自行使用 LSPatch 将模块嵌入目标版本的 B 站客户端；
2. 从项目 [Telegram 发布频道](https://t.me/bilisponsorskip) 获取已经打包好的版本。

> [!TIP]
> 默认仅启用“赞助/恰饭”。建议首次使用时保持默认设置，确认跳过行为正常后再开启其他分类。

## 日志与排错

模块同时输出 LSPosed 日志和一份持久诊断文件。粉版日志路径为：

```text
/sdcard/Android/data/tv.danmaku.bili/files/BiliSponsorSkip.log
```

通过 ADB 查看最新日志：

```shell
adb shell tail -n 200 /sdcard/Android/data/tv.danmaku.bili/files/BiliSponsorSkip.log
```

其他客户端请将路径中的包名替换为对应作用域包名。

日志可能包含：

- BVID；
- CID；
- 播放器混淆类名；
- 异常堆栈。

日志不会包含：

- 登录凭据；
- Cookie；
- 账号信息。

### 常见问题

#### 只有“检测到片段”但不跳过

检查日志中是否出现：

```text
player hook installed
first player position received
skipped
```

#### 出现 `couldn't find libdexkit.so`

请确认：

- APK 未被二次打包；
- native library 未被压缩。

#### 设置没有变化

依次尝试：

1. 重新打开视频；
2. 强制停止 B 站；
3. 重新启动应用。

#### 标题有标签但进度条没有色块

展开播放控制栏，并检查日志中是否出现：

```text
progress marker attached
```

## 本地构建

构建环境要求：

- JDK 17；
- Android SDK 35。

执行测试和 Debug 构建：

```shell
./gradlew testDebugUnitTest assembleDebug
```

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。Release 构建若未提供签名参数，会生成未签名 APK。

## 开发与贡献

提交改动前请运行：

```shell
./gradlew testDebugUnitTest
```

并完成 Debug 构建。请避免提交：

- `local.properties`；
- 签名文件；
- 构建产物。

详细约定见 [CONTRIBUTING.md](CONTRIBUTING.md)，版本记录见 [CHANGELOG.md](CHANGELOG.md)。

## 来源、隐私与许可

- 广告跳过流程和 BV/AV 转换代码提取、改写自 [BiliRoaming](https://github.com/yujincheng08/BiliRoaming)。
- API 行为和分类参考 [BilibiliSponsorBlock](https://github.com/hanydd/BilibiliSponsorBlock)。
- 片段数据由第三方公共服务提供，本项目不保证其准确性、可用性或持续运营。
- 本项目与哔哩哔哩、SponsorBlock 官方均无隶属关系。

### 安全性声明

本项目遵循 GNU General Public License v3.0（GPL-3.0）。为了保证项目透明性与可验证性：

- 项目完整源代码公开；
- 所有构建流程通过 CI 自动完成；
- Release 发布版本由 CI 自动构建生成；
- 不包含隐藏代码、闭源模块或无法审计的第三方组件。

用户可以自由查看、修改、编译和分发本项目代码，但必须遵守 GPL-3.0 协议要求。

请注意：

- 请尽量从项目官方 Release 或可信渠道获取 APK；
- 不建议安装来源不明的二次修改版本；
- 第三方重新打包版本的安全性由发布者自行负责。

本项目不会：

- 收集账号信息；
- 收集设备唯一标识；
- 上传观看历史；
- 在后台运行额外服务。

模块运行所需数据仅用于本地功能实现。

## 版本适配反馈

B 站客户端持续更新，其内部类结构、资源名称和播放器实现均可能发生变化。

如果出现模块无法加载、视频播放无效果、自动跳过异常或进度条标记消失等问题，请[提交 Issue](https://github.com/makabaka11/BiliSponsorSkip/issues)，并附带：

- B 站客户端版本；
- 对应 APK 文件；
- Android 系统版本；
- LSPosed / LSPatch 版本；
- LSPosed 日志；
- 模块诊断文件。

如果条件允许，请直接提供出现问题版本的安装包，方便进行本地适配测试。

上述项目与本项目均采用 GPL-3.0 协议，详见 [LICENSE](LICENSE)。DexKit 使用其自身的 Apache-2.0 / LGPL-3.0 双许可证。
