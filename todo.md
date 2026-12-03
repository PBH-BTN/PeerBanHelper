# 用 Java 25 FFM 替换 Swing WebUI 的 SWT 浏览器

目标是在 Windows、macOS 和 Linux 的 x86-64、AArch64 原生 JVM 上，在 PeerBanHelper 主窗口内打开现有 WebUI。保留静默登录、键盘输入、窗口缩放、托盘隐藏与恢复，系统切换亮暗时原地更新页面。发行包移除 SWT，继续使用平台浏览器引擎。第 1–7 节保留设计和验收依据，实际执行结果见第 8 节。

## 1. 平台、运行条件与体积

| 平台 | JVM 架构 | 浏览器与运行条件 | PBH 随包分发 |
| --- | --- | --- | --- |
| Windows | x86-64、AArch64 | Win32 + WebView2 Evergreen Runtime，保留当前 Windows build 门槛和安装器的 Runtime 安装步骤 | 对应架构的微软 Loader 和许可证 |
| macOS | Intel x86-64、Apple Silicon AArch64 | 系统 AppKit、WebKit.framework、Objective-C runtime，在 Cocoa 主线程操作 WKWebView | 同一份 Java 类 |
| Linux | x86-64、AArch64 | 有图形界面的 JDK、GTK 3、WebKitGTK 4.1，以及可用的 X11 显示；Wayland 会话可走 XWayland | 同一份 Java 类，图形运行库由发行版提供 |

建议两个 Windows Loader 固定取自同一版 Microsoft.Web.WebView2 SDK。已核对版本 1.0.4370.26，x64 文件 195,424 字节，ARM64 文件 180,064 字节，两份共 375,488 字节，约 367 KiB。用于替换的 Windows SWT JAR 为 3,002,971 字节，另有两个约 2.6 MiB 的 macOS 禁用 JAR。这个预算只计算 PBH 分发的文件；Linux 首次安装 WebKitGTK 的磁盘开销取决于发行版和已有系统组件。[微软 SDK](https://www.nuget.org/packages/Microsoft.Web.WebView2/1.0.4370.26) · [Loader 与 Runtime 的分发方式](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/distribution)

Linux 的嵌入条件以**当前 AWT 和 GTK 实际使用的显示后端**为准。GTK 3 的 GtkPlug/XEmbed 需要 X11，原生 Wayland AWT 与纯 Wayland 环境不在这条嵌入路径内。缺图形运行库或没有兼容宿主时，桌面仍可通过现有菜单在系统浏览器打开 WebUI。控制台、systemd 和容器启动保持按需加载，安装服务不要求安装桌面 WebKit。[GTK 3 的 X11 嵌入说明](https://docs.gtk.org/gtk3/x11.html)

## 2. 现有入口与逐文件改动

以下 Swing 文件位于 `src/main/java/com/ghostchu/peerbanhelper/gui/impl/swing/` 下。浏览器组件及三个后端放在独立的 `com.ghostchu.peerbanhelper.gui.webview` 包中，由主窗口作为调用方，三个平台分别维护自己的 FFM 声明。按操作系统分文件，两种 CPU 共用对应实现。

| 文件 / 函数 | 原实现 → 拟改动 | 对应需求 |
| --- | --- | --- |
| `mainwindow/component/swtembed/SwtBrowserCanvas.java` → `gui/webview/NativeWebViewCanvas.java` | SWT Display、Shell、Browser 和 50 ms 定时器 → 保留 Canvas，按组件事件投递创建、导航、尺寸、可见性、焦点、主题和释放操作。沿用构造参数、`setUrl()`、`isTerminated()`，增加 `setDarkMode(boolean)` | 让现有 Swing 标签继续驱动一个真实的内嵌浏览器 |
| 新增 `webview/WindowsWebView.java` | 实现 WebView2 的 Win32 消息循环、COM 调用和回调 | Windows 浏览器创建、输入、缩放和释放需要这些原生接口 |
| 新增 `webview/MacWebView.java` | 实现主窗口内容视图中的 WKWebView 与标签可见区域同步 | macOS Canvas 没有可直接承载 WKWebView 的独立 NSView |
| 新增 `webview/LinuxWebView.java` | 连接 AWT XEmbed 宿主、GTK 3 GtkPlug 与 WebKitWebView | 让 WebKitGTK 在 Swing 标签内显示并接收键盘焦点 |
| `mainwindow/component/WebUITab.java` | `ensureBrowser()` 创建新 Canvas；`onLAFReload()` 读取 `event.isDarkMode()` 并更新已有实例；沿用 `onStarted()`、`getBrowserUrl()`、`onWindowHide()` 和 `onWindowShow()` 的职责 | 保留启动与静默登录时序，避免主题事件销毁当前页面，保留收进托盘时释放浏览器的行为 |
| `mainwindow/SwingMainWindow.java` | `registerTabs()` 内 SWT 类探测 → 平台后端可用性判断。先判 `pbh.swingui.webuiTab`；Windows 沿用现有 build > 14393 条件 | 删除 SWT 后仍能在支持的桌面注册 WebUI，关闭开关时跳过加载 |
| `build.gradle.kts` | 删除 SWT 的 `compileOnly` 和 Manifest 显式追加的 `libraries/swt.jar`，保留其余 Class-Path 及 `Enable-Native-Access`，按实际取句柄路径配置模块开放 | 清除编译与启动依赖，使可执行 JAR 能调用对应宿主 |
| `platform-natives/`、`install4j/project.install4j` 和 `.github/workflows/build_portable.yml` | 从按平台附带 SWT 改为 Windows 按 JVM 架构选择 Loader；清理已无内容的 macOS SWT fileset 引用 | 安装包、便携包及 NoJava 包都能按自身布局找到正确文件 |

沿用 `SwingGuiImpl.updateTheme(boolean)`、`PBHLookAndFeelNeedReloadEvent` 和前端 `webui/src/components/pageHeader.vue` 的 `useDark()`。后者使用 `dark-theme-config` 保存偏好。自动模式由浏览器的 `prefers-color-scheme` 驱动，显式选择亮或暗时继续使用网页自身的设定。

**实现时确认的细节**

- 通用入口为 `src/main/java/com/ghostchu/peerbanhelper/gui/webview/NativeWebViewCanvas.java`。调用方在 EDT 检查 `available()`，用 `create(dark, url)` 取得可加入容器的 AWT 组件。导航与主题分别调用 `setUrl()`、`setDarkMode()`。移除组件会释放该宿主，恢复窗口时创建新实例。这个包只依赖 JDK，PBH 的 URL、令牌、事件订阅和托盘策略由 `WebUITab` 管理。
- 三个后端通过包内的 `NativeCalls.java` 声明 FFM 函数签名和回调。Windows 在查询 WebView2 Runtime 版本成功后才提供组件；两个 UI 线程共享输入状态，隐藏浏览器时将原生焦点交回 AWT 窗口。这个改动修复了日志页已经获得 Swing 焦点却收不到键盘输入的问题。
- Linux 为每个 WebView 创建自己的 WebKit context，并在 GTK 线程上释放。在原生 x64、AArch64 测试中，使用默认单例会在窗口交互全部正常后，由 JVM 退出线程析构 WebKit 并触发 SIGABRT。XEmbed 的 JVM 属性只在创建该 Canvas peer 时临时设置，随后恢复原值。
- `test/webview/WebViewSmoke.java` 用独立 Swing 窗口、真实渲染像素和键鼠事件验证通用组件。`PackagedWebUiSmoke.java` 运行带正式 Vue 资源的 PBH，等待内嵌浏览器加载 JavaScript 并成功请求受认证的 `/api/downloaders`，再实际修改临时桌面账户的系统亮暗偏好，检查 Swing 状态及仪表盘渲染。`installed_gui.py` 在临时环境安装或挂载发行介质，启动其 GUI 入口并检查浏览器成功登录记录。
- 可通过 `.github/workflows/webview.yml` 复测组件。在已有的 Java CI 中手动勾选 `verify_embedded_gui`，会使用同一次构建的 JAR、libraries 和 install4j 产物运行发行版验收。Windows ARM 使用原生 Microsoft JDK 25；Linux 同时测试 Xvfb 上的 X11 与 Weston 上的 XWayland。

## 3. 共同的生命周期与线程边界

| 触发点 | Swing EDT 的动作 | 原生端完成条件 |
| --- | --- | --- |
| 窗口首次显示 / 托盘恢复 | 按当前主题及 `getBrowserUrl()` 创建 Canvas，在 `super.addNotify()` 之后取得已实现的宿主 | 在所属 UI 线程创建浏览器，应用最新尺寸、可见性和主题，再导航到最新 URL |
| Web 服务就绪 | `onStarted(bridge)` 在 EDT 保存 bridge，沿用 `getWebUiUrl()` 拼接现有 `silentLogin` 参数；bridge 尚未就绪时沿用 `Main.getPbhServerAddress()` | 如果创建尚未完成，以最新 URL 开始导航；若旧 URL 已加载，则导航到服务就绪后的 URL。URL 含临时凭据，验收记录不抄录完整地址 |
| 改变大小、切换标签、键盘进入/离开浏览器 | 发布当前布局和实际可见性，把焦点交给当前可见控件 | 使用宿主坐标及所属线程更新原生视图，隐藏标签不能拦截日志页的点击或按键 |
| 系统亮暗变化 | 转发 Swing 已检测到的布尔值；窗口隐藏时留待下次按当前值创建 | 在原页面更新颜色偏好，保持当前路由、输入和网页手动偏好 |
| 隐藏到托盘 / 销毁窗口 | 在宿主失效前标记该实例已移除，并通知原生端解除宿主关系 | 旧实例完成释放。异步完成回调按实例归属处理，不能再向已销毁宿主或新实例导航 |

切换标签只需改变可见性；收进托盘沿用现有的释放与重建语义。未提交文本的保留要求适用于切换主题、切换标签，不跨托盘重建。EDT 不同步等待需要 EDT 或窗口消息继续推进的原生操作。FFM 的函数指针、回调 stub 和相关内存须覆盖原生端实际持有它们的时间。具体到 WebView2，异步创建还未返回时就可能收到隐藏操作，这是正常操作顺序中需要处理的一条路径。

## 4. 三个平台的实现思路

### Windows：WebView2

1. **取得宿主。** 在 Canvas 已创建 peer 后取得其 HWND。SWT 原生实现通过 JAWT 接收 `JNIEnv*` 和 Canvas 的 `jobject`。本方案用 JDK 25 的 `Component.peer` 和 `WComponentPeer.getHWnd()` 读取同一类句柄，避免为这一步编译两个 JNI DLL。相应的 GUI 启动入口需开放 `java.desktop/java.awt`、`java.desktop/sun.awt.windows`。这一路径依赖 JDK 内部实现，升级 JDK/JBR 后要复核。[SWT 的原生取句柄实现](https://github.com/eclipse-platform/eclipse.platform.swt/blob/7b462683dcffa7763d937f248b467220c6bd0c1b/bundles/org.eclipse.swt/Eclipse%20SWT%20AWT/win32/library/swt_awt.c)
2. **创建与导航。** 用当前 JVM 的 `os.arch` 映射 x64 或 ARM64，从发行目录按绝对路径加载匹配的 Loader。在有 Win32 消息循环的 STA 线程初始化 COM，依次调用 `CreateCoreWebView2EnvironmentWithOptions`、`CreateCoreWebView2Controller`、`get_CoreWebView2` 和 `Navigate`。显式沿用旧 SWT 的用户数据目录选择：优先核对已有 `org.eclipse.swt.browser.EdgeDataDir` 覆盖，默认与旧版本的 `%LOCALAPPDATA%\SWT` 根目录对齐，避免升级后已有存储和主题偏好消失。[发行版对应的 SWT Edge 实现](https://github.com/eclipse-platform/eclipse.platform.swt/blob/7b462683dcffa7763d937f248b467220c6bd0c1b/bundles/org.eclipse.swt/Eclipse%20SWT%20Browser/win32/org/eclipse/swt/browser/Edge.java) · [WebView2 线程模型](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/threading-model)
3. **尺寸、输入与颜色。** 用宿主 `GetClientRect` 更新控制器 bounds。FFM 按 SDK 原型传递按值的 RECT，COM 指针和窗口句柄使用地址布局，Windows LONG / HRESULT 按 32 位声明。连接控制器的显示及焦点入口，验证从 Swing 用 Tab 进入网页、再退出网页。用 `ICoreWebView2_13.get_Profile` 取得 Profile，在首次导航前及收到主题事件时调用 `put_PreferredColorScheme`。[WebView2 Profile](https://learn.microsoft.com/en-us/microsoft-edge/webview2/reference/win32/icorewebview2profile)
4. **释放。** 在 STA 线程关闭控制器，解除已注册回调并释放本实例持有的 COM 引用。回调对象实现所需的 IUnknown 方法，按 SDK 接口声明核对 IID 和虚表槽位。只有在原生端不再持有回调后，才关闭其 FFM Arena 并结束该线程的 COM 生命周期。

### macOS：WKWebView

1. **取得正确的视图。** SWT Cocoa 的 `new_Shell(Display, Canvas)` 明确不支持这种 AWT 嵌入。使用已实现顶层窗口的 AWT peer，在实际发行 JDK/JBR 25 上验证 `CPlatformWindow.getContentView().getAWTView()` 路径；以窗口内容 NSView 为父视图。只为实际访问的内部包补模块开放参数，记录使用的 JDK 构建。[SWT Cocoa 的限制](https://github.com/eclipse-platform/eclipse.platform.swt/blob/7b462683dcffa7763d937f248b467220c6bd0c1b/bundles/org.eclipse.swt/Eclipse%20SWT%20AWT/cocoa/org/eclipse/swt/awt/SWT_AWT.java) · [OpenJDK 25 的窗口视图](https://github.com/openjdk/jdk/blob/jdk-25-ga/src/java.desktop/macosx/classes/sun/lwawt/macosx/CPlatformWindow.java)
2. **创建与加载。** 通过 FFM 调用系统 Objective-C runtime、AppKit 和 WebKit。在 Cocoa 主队列创建 WKWebView、加入父视图，以 NSURLRequest 加载当前 URL。Swing EDT 与 Cocoa 主线程分开调度；窗口在创建请求排队期间隐藏时，旧请求不能把视图加回窗口。Objective-C 消息按实际签名声明，尤其要核对 CGRect 和 Intel / Apple Silicon 的结构体调用约定。[Apple WebKit 线程与视图要求](https://developer.apple.com/documentation/webkit/webkit-for-appkit-and-uikit?language=objc)
3. **对齐与输入。** 将 WebUI 区域转换成相对窗口内容视图的坐标，用 AppKit 的点设置 frame，处理视图 Y 轴方向。切到日志页时隐藏原生子视图；回到 WebUI 时按当前 frame 显示。验证菜单、弹窗、浏览器文本框、Tab 焦点，以及 Retina 下窗口缩放。这里首先要证明子视图确实与标签同步，这是 macOS 的首项可行性验证。
4. **主题与释放。** 在 Cocoa 主线程给该视图设置 Aqua / Dark Aqua appearance。隐藏到托盘或窗口销毁时移除子视图，释放由本实例持有的 Objective-C 对象和回调。主题事件只改 appearance。[Apple NSAppearance](https://developer.apple.com/documentation/appkit/nsappearance)

### Linux：GTK 3、WebKitGTK 4.1 与 XEmbed

1. **运行条件。** 仅在启用 Swing 内嵌标签时加载 GTK 3 和 `libwebkit2gtk-4.1.so.0` 等实际调用的系统库。典型 Debian 系运行时包为 `libwebkit2gtk-4.1-0`。核对系统提供的 ABI、GTK 当前显示后端和 AWT toolkit。仅有 GTK 4 的 WebKitGTK 6.0 不提供本方案依赖的 GTK 3 GtkPlug。[WebKitGTK 的 ABI 对应关系](https://webkitgtk.org/reference/webkit2gtk/2.39.91/migrating-to-webkitgtk-6.0.html)
2. **建立宿主。** 在 Linux GUI 的目标 Canvas 创建 peer 之前启用 JDK 25 的 `sun.awt.xembedserver`，从已实现的 X11 Canvas peer 取得 XID。这个开关会影响进程内随后创建的 AWT Canvas，核对实际桌面调用点。创建 `gtk_plug_new(xid)`，在其中加入 `webkit_web_view_new()` 创建的控件。生命周期与输入先在 X11 桌面验证，再验证 Wayland 会话中 AWT 和 GTK 均走同一 XWayland 显示的情况。[OpenJDK 25 的 Canvas peer 选择](https://github.com/openjdk/jdk/blob/jdk-25-ga/src/java.desktop/unix/classes/sun/awt/X11/XToolkit.java) · [SWT GTK 的宿主路径](https://github.com/eclipse-platform/eclipse.platform.swt/blob/7b462683dcffa7763d937f248b467220c6bd0c1b/bundles/org.eclipse.swt/Eclipse%20SWT%20AWT/gtk/org/eclipse/swt/awt/SWT_AWT.java)
3. **线程与导航。** 先确认当前 JDK 桌面是否已初始化 GTK 及其主上下文；让创建、`webkit_web_view_load_uri`、尺寸、焦点和销毁都在同一 GTK UI 线程执行。由 EDT 投递命令，避免两个线程竞争驱动同一个 GLib 主上下文。先验证点击输入和 Tab 焦点往返，再接 PBH 的静默登录地址。
4. **主题与退出。** 复用 Swing 事件，在 GTK 线程设置当前 GtkSettings 的 `gtk-application-prefer-dark-theme`。这个属性作用于该 Settings 对应的显示，可能影响同进程其他 GTK 控件。验收要观察网页实际的 `prefers-color-scheme` 与 Arco 主题。隐藏到托盘时销毁本实例的 widget 和回调，保留其他 GTK 使用方持有的主循环。[WebKit 官方 MiniBrowser 的主题处理](https://github.com/WebKit/WebKit/blob/main/Tools/MiniBrowser/gtk/main.c)

## 5. 启动与分发清单

| 产物 / 入口 | 实施动作 |
| --- | --- |
| Gradle JAR 与 IDE 启动 | 从 Manifest 删除 SWT，保留 native access。可执行 JAR 用 Manifest 或其实际启动参数开放所需包；IDE / 类路径启动按所选平台配置同样权限。不要假定 install4j 类路径启动会采用可执行 JAR 的 Manifest 参数。 |
| Windows install4j | 保留现有 x64、ARM64 及 NoJava 产物和 Runtime bootstrapper。调整现有 fileset，使包内 Loader 路径与 Java 的查找路径一致，例如 `libraries/webview2/x64/WebView2Loader.dll` 与 `libraries/webview2/arm64/WebView2Loader.dll`。随 Loader 保留该 SDK 发行许可。安装目录和进程当前工作目录可能不同，按应用位置解析。 |
| Windows 便携包 | 工作流当前先生成 raw ZIP，再加入 x64 平台文件生成 NoJava ZIP，最后加入 x64 JBR。保留 raw ZIP 当前边界。NoJava ZIP 放两份 Loader，带 x64 JBR 的 ZIP 只收 x64；留意这两个 ZIP 目前使用同一暂存目录。在 ARM Windows 上用 x64 JVM 运行时选择 x64 Loader。 |
| macOS 安装包 | 移除 Intel 和 Apple Silicon 的 `libraries/swt.jar.disabled`。同步移除 install4j 对消失目录的引用，检查涉及它们的 fileset、component、media 选择和排除项。GUI 参数按 macOS 宿主路径设置。 |
| Linux 安装包及服务 | GUI 入口按实际 X11 peer 配置模块开放和 XEmbed。WebKitGTK 作为桌面环境可选运行条件；保持 `pkg/deb/DEBIAN/control` 的 headless 安装路径。已有外部浏览器菜单用于缺库或后端不兼容的桌面。 |

`.github/workflows/build_installers.yml` 已接收 Windows ARM64、macOS Intel / Apple Silicon、Linux amd64 / aarch64 的产物。复用这些现有发行目标。打包后检查归档实际内容、Loader 的 PE 架构、许可证以及安装后从正常 GUI 入口启动的结果。

## 6. 实施顺序

**分支交接（2026-12-04 更新）。** 迭代期间使用了临时分支。六个平台验收结束后，已将本任务的源码、测试、发行配置和计划全部移至正式分支。

- [x] 验收结束后，从通过验证的提交新建 `codex/native-webview`，迁入全部 WebView 源码、打包配置、测试及本计划。核对提交树与实测版本，再推送并验证远端分支。
- [x] 核对原主工作树 `D:\IdeaProjects\PeerBanHelper` 的 `new-trackerpush`。本次开工时分支指向 `5d0344fc35e1eb55545f5f5496c6b22c057b6b79`，原有未跟踪的 `docs/` 与 `src/test/java/com/ghostchu/peerbanhelper/trackerpush/` 属于其它工作。将本任务的计划及代码归入新分支，核对原工作树已无本次 WebView 改动；保留期间操作者或其它任务新增的内容。
- [x] 最终交接记录正式分支、已验收的提交、安装包与测试链接，以及 TrackerPush 主工作树的实际核对结果。

- [x] **先验证两个新增宿主。** 在实际发行 JDK/JBR 25 上，macOS 把 WKWebView 放进目标标签并验证遮挡、焦点；Linux 把 GtkPlug 嵌入 AWT 并验证输入、焦点、GTK 主循环和 XWayland。记录可工作的句柄入口、模块参数、系统库版本。先保留可运行的 Windows SWT 路径，避免宿主验证影响现有 GUI。
- [x] **接入共用 Canvas 和 WebUITab。** 在三个后端的正常事件路径上传递最新 URL、主题、可见性和尺寸。先测启动时 Web 服务晚于 Canvas 就绪，再测主题更新保留文本。
- [x] **接入 Windows FFM 后端。** 先在 x64 复核现有 WebUI 行为和已有用户数据，再用同一份 Java 类、ARM64 Loader 和原生 ARM64 JVM 完成对应检查。
- [x] **切换正式发行入口。** 更新 Gradle、install4j 和便携工作流，核对模块参数，删除三个 SWT JAR 和过期的打包引用。检查 `git diff` 与上表范围，保留其它工作区改动。
- [x] **逐格验收。** 按下表记录实际运行结果、JDK/引擎版本及对应产物。执行与本功能有关的 Gradle 编译、JAR 和受影响的发行打包；编译成功与 GUI 验收分别记录。

## 7. 验收用例与记录

1. **启动与登录。** 从发行包 GUI 入口启动，进入内置 WebUI。验证后端就绪后自动登录；再以静默启动收进托盘，从托盘打开窗口并进入 WebUI。
2. **系统主题。** 在跟随系统的 WebUI 中打开子路由，输入一段未提交文本。系统亮 → 暗 → 亮，观察 Swing、网页和浏览器配色，确认 URL、输入和登录状态保留。手动指定网页主题时，验证用户选择得到保留。
3. **输入、布局与标签。** 拉伸窗口，在平台对应的高 DPI / Retina 环境检查边缘对齐和点击位置。用鼠标与 Tab 操作输入框，切到日志再切回，确认日志可点击且焦点能返回网页。
4. **释放与恢复。** 收进托盘再恢复，WebUI 可重新创建并打开。浏览器尚在创建时执行一次相同操作，旧回调不覆盖恢复后的页面。macOS 当前隐藏标签不能遮挡日志；Linux 检查 X11 与 XWayland 的实际嵌入结果。
5. **发行内容与可选功能。** 核对目标包移除了 SWT、Loader 架构正确。禁用 `pbh.swingui.webuiTab` 时 GUI 仍可使用现有外部浏览器入口；Linux 缺 WebKitGTK 时桌面与无界面服务仍可分别启动。

| 系统 | 原生 JVM | 产物 / 环境 | 实测状态 |
| --- | --- | --- | --- |
| Windows | x86-64 | [x64 安装器](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668/artifacts/15781650293)、[带 JBR 的 ZIP](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668/artifacts/15782305587)、[NoJava ZIP](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668/artifacts/15780244873) | 三种发行入口均已登录 |
| Windows | AArch64 | [ARM64 安装器](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668/artifacts/15779404636)、[NoJava ZIP](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668/artifacts/15780244873) | ARM64 安装器与 NoJava 批处理均在原生 ARM64 JVM 上登录 |
| macOS | x86-64 | [Intel DMG](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668/artifacts/15781000879) | 安装后从应用包启动，已登录 |
| macOS | AArch64 | [Apple Silicon DMG](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668/artifacts/15778814858) | 安装后从应用包启动，已登录 |
| Linux | x86-64 | [amd64 安装器](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668/artifacts/15779359585) | 安装后已登录，X11 与 XWayland 均已通过输入、渲染和生命周期验证 |
| Linux | AArch64 | [arm64 安装器](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668/artifacts/15781045852) | 安装后已登录，X11 与 XWayland 均已通过输入、渲染和生命周期验证 |

实际执行时记录系统版本、JDK/JBR 版本、进程架构、引擎版本、用例编号和结果。模拟运行、仅检查二进制文件头、只有打包结果的组合保留“待实机验证”。如提交 PR，按仓库要求由人工撰写 PR 描述。

## 8. 实际验收与交接

交付代码基于 `dev` 的 `088bb194d`。六种原生 JVM 在提交 `e397e0a55` 上通过了独立组件测试，包括实际绘制、鼠标与 Tab 输入、亮暗往返保留文档、调整尺寸、切换日志标签、托盘恢复及创建期间移除组件。Linux 的两个架构均实际运行了 X11 和 XWayland。[六个平台的组件与显示后端测试](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217791354)

Linux x64 本地 Docker 中，实际 PBH 仪表盘完成了受认证的 API 请求，并在桌面亮暗偏好往返时改变渲染。分别关闭 WebUI 开关、使 WebKitGTK 动态库不可加载后，桌面正常启动并仅注册日志标签。Windows x64 上从两种便携 ZIP 解包，通过原有 GUI 批处理启动，均观察到内嵌浏览器成功登录。带 JBR 的 ZIP 含一份 x64 Loader，NoJava ZIP 含 x64、ARM64 两份，两者均无 SWT。

原生测试桌面为 Windows Server 2025 x64、Windows 11 ARM64、macOS 15 Intel / Apple Silicon 和 Ubuntu 24.04 amd64 / arm64。组件测试使用的 JVM 为 25.0.5.1+2-LTS，macOS Intel 为 25.0.4.1+1-LTS。安装器测试使用安装包自带的运行时。三个浏览器引擎分别为 WebView2 Evergreen、系统 WKWebView 和 WebKitGTK 4.1，实际补丁版本随系统更新。

这批 9.6.0 安装包来自应用提交 `e397e0a55`。Windows 只增加对应架构的 Microsoft Loader，macOS、Linux 直接调用系统浏览器。完整发行工作流另有两个失败项：独立 Docker 构建下载依赖时收到 HTTP 429，Synology 打包缺少工具链中的 PkgVersion 文件。桌面安装包及便携包已成功生成。[发行构建和原始产物](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47217818668)

最终六项发行验收全部通过，测试提交为 `f54e62e54`。每个原生桌面都启动了实际安装包的 GUI，验证了内嵌登录。同批 JAR 还验证了仪表盘认证、系统偏好切换、Swing 和网页实际像素；两个原生 Windows JDK 均通过 NoJava 包中的 GUI 批处理完成登录。另在 Windows x64 的发行版内点击 Vue 工具栏主题按钮，显式深色设置和当前路由在浏览器媒体偏好深浅往返后仍保留。窗口缩放及点击按测试桌面的显示比例验证，未逐档测试物理显示器 DPI。[六项发行验收日志](https://github.com/PBH-BTN/PeerBanHelper/actions/runs/47222601000)

正式分支为 `codex/native-webview`，工作树为 `D:\IdeaProjects\PeerBanHelper-ffm-webview`。相对发行提交，后续只改发行验收脚本、CI 任务依赖和本计划。六份安装器与两种 Windows 便携包保存在工作树的 `build/verified-webview/`，已逐份核对 GitHub 产物的 SHA-256。[正式分支](https://github.com/PBH-BTN/PeerBanHelper/tree/codex/native-webview) · [相对 dev 的完整 diff](https://github.com/PBH-BTN/PeerBanHelper/compare/dev...codex/native-webview)

原工作树已核对：`new-trackerpush` 仍指向 `5d0344fc35e1eb55545f5f5496c6b22c057b6b79`，无已跟踪文件变更，原有两处未跟踪目录均保留。本任务早期未跟踪的计划已随此次交接移出原工作树。
