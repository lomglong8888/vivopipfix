# VivoPipFix

修复 vivo OriginOS 上，播放视频时**直接上滑回桌面**，原生画中画（PiP）小窗跟着桌面一起被划走的问题。

这是一个 [LSPosed](https://github.com/LSPosed/LSPosed) 模块，使用 libxposed **modern API**（`io.github.libxposed.api`），不依赖已废弃的 `de.robv.android.xposed`。

## 问题现象

在支持自动进入 PiP 的播放器（如 PiliPlus、Disney+）中播放视频，直接上滑回桌面：小窗出现的瞬间会跟着桌面手势动画一起滑出屏幕

同样的 App，用播放器内的画中画按钮进入 PiP 完全正常；上滑**悬停**进多任务再自动进入 PiP 也正常。

另外，当某个 App 已经处在 PiP 小窗时，从桌面点击它的图标，桌面仍会播放「图标展开」开屏动画，而系统此时也在把 PiP 小窗展开成全屏，两套动画会重叠在一起。

## 原因

vivo 桌面（`com.bbk.launcher2`）在判断本次上滑手势的目标任务已开启 `PictureInPictureParams.isAutoEnterEnabled()` 时，会为它挑选一条**桌面自己的 PiP 专用动画**（`FloatingUtil.isToPip` → `AbsFloatingAnimationStrategy` 的 `TO_PIP` 分支）。

这条动画和系统的 PiP 转场并行驱动同一个任务图层：桌面动画以「全屏」为起点移动该任务的 leash，而系统此时已经把它变成了小窗，于是小窗被桌面动画带着一起划走。

悬停进多任务的路径不会走这条专用动画——桌面转场先结束，PiP 入场完全由系统完成，所以表现正常。

## 修复方式

模块只在 `com.bbk.launcher2` 主进程拦截 `FloatingUtil.isToPip` 的返回值，让桌面放弃这条专用动画，改走它自己的普通回桌面手势动画；PiP 的创建与入场仍然完全交给系统原生流程。

对于「PiP 已存在时点击桌面图标」的场景，模块在桌面判断是否执行图标开屏动画（`ShortcutIcon` 中参数为 `(boolean, 条目信息)` 的实例方法，按签名匹配，不依赖混淆名）时，检测被点击的 App 当前是否正处在 PiP 小窗中；如果是，就让桌面跳过自己的开屏动画，只保留系统把 PiP 小窗展开成全屏的原生动画。

- 不修改任何 App 的 PiP 参数，自动进入 PiP 的能力保持不变
- 不注入 SystemUI，不干预系统 PiP 状态机
- 不改动多任务动画的目标列表，上滑悬停进多任务的行为不受影响
- 桌面改版导致找不到对应内部成员时，挂钩静默失效并保留系统原有行为，不会影响桌面启动

## 兼容性

- 实测环境：vivo OriginOS 7 / Android 17，桌面 `com.bbk.launcher2`，LSPosed 2.2.1（API 102），KernelSU
- 挂钩点是 vivo 桌面的**私有实现**，桌面或系统更新后可能失效，需要重新验证
- 作用范围不限于单个 App：所有走这条动画分支的自动进入 PiP 场景都会生效
- 需要 root + LSPosed（或兼容 modern API 的框架）

## 下载

从 [Releases](../../releases) 下载 `VivoPipFix.apk`。

从使用旧签名的版本升级到 v1.1.1 时，请先卸载旧版，再安装新版并重新启用 LSPosed 模块、设置「vivo 桌面」作用域。

## 安装部署

以下命令假设设备已通过 ADB 授权 `su` 与 `lspctl`，且 LSPosed 未处于安全模式（`lspctl status` 中 `Safe mode: no`）。用户 ID 以 0 为例。

```bash
adb push VivoPipFix.apk /data/local/tmp/VivoPipFix.apk
adb shell 'su -c "pm install -r /data/local/tmp/VivoPipFix.apk"'
adb shell 'su -c "lspctl scope add --user=0 io.github.zxlia.pipfix com.bbk.launcher2"'
adb shell 'su -c "lspctl module enable --user=0 io.github.zxlia.pipfix"'
adb shell 'su -c "killall com.bbk.launcher2"'
adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME
```

也可以在 LSPosed 管理器里勾选模块、把作用域设为「vivo 桌面」，然后重启桌面。

桌面会短暂重启，**不需要重启 SystemUI 或整机**。

## 回退

停用模块并重新加载桌面即可恢复 vivo 原有行为，无需卸载其他模块。

```bash
adb shell 'su -c "lspctl module disable --user=0 io.github.zxlia.pipfix"'
adb shell 'su -c "killall com.bbk.launcher2"'
adb shell am start -a android.intent.action.MAIN -c android.intent.category.HOME
```

## 从源码构建

Windows PowerShell 或 Linux 上的 PowerShell 7，需要：

- Android Studio 自带的 JBR 或 JDK 17 及以上版本
- Android SDK Platform 37（Android 17，提供 `android.jar`；目录名为 `android-37.0`）
- Android SDK Build-Tools 36.0.0（`d8` / `aapt2` / `zipalign` / `apksigner`）

在项目根目录创建本地 `keystore.properties`：

```properties
storeFile=keystore/your-release.jks
storePassword=密钥库密码
keyAlias=密钥别名
keyPassword=密钥密码
```

`storeFile` 支持绝对路径和相对于项目根目录的路径。每行设置一个字段，值直接填写，无需引号。Git 会忽略本地签名配置和密钥文件。

Windows 上在本目录执行：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

产物为 `dist/VivoPipFix.apk`（`compileSdkVersion=37`、`targetSdkVersion=37`、`minSdkVersion=29`）。工具链路径与默认值不同时用参数指定：

```powershell
.\build.ps1 -JbrHome "D:\Android\jbr" -Sdk "D:\Android\Sdk"
# 或改用其他平台 / 构建工具版本
.\build.ps1 -Platform "android-37.0" -BuildTools "36.0.0"
```

Linux 上用实际路径替换以下示例：

```bash
pwsh -NoProfile -File ./build.ps1 -JbrHome /path/to/jdk -Sdk /path/to/android-sdk
```

## 项目结构

```
AndroidManifest.xml                          模块清单（包名 io.github.zxlia.pipfix）
META-INF/xposed/module.prop                  libxposed 元数据：minApiVersion=101 targetApiVersion=102 staticScope=true
META-INF/xposed/scope.list                   静态作用域：com.bbk.launcher2
META-INF/xposed/java_init.list               模块入口类
libs/libxposed-api.jar                       libxposed API（仅编译期依赖）
res/values/strings.xml                       模块显示名
src/io/github/zxlia/pipfix/PipFixModule.java  全部修复逻辑
build.ps1                                    构建、对齐、签名、验签
```

## 致谢

- [LSPosed](https://github.com/LSPosed/LSPosed)
- [libxposed API](https://github.com/libxposed/api)（Apache-2.0，`libs/libxposed-api.jar` 仅作为编译期依赖随仓库分发）

## 许可证

[MIT](LICENSE)
