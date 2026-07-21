# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 项目概述

Rokid 智能眼镜的 FC(NES）模拟器：眼镜显示游戏画面，手机浏览器作手柄（局域网实时按键）。纯 Android (Kotlin, minSdk 28)。目标设备是**单色衍射光波导屏**——首页黑底白字；游戏画面彩色但单色屏显示为灰度。

## 构建与安装

```bash
# 需要 Android Studio 的 JBR（系统无独立 JDK）
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"

./gradlew assembleDebug      # debug APK
./gradlew assembleRelease    # 签名 release APK（需 rokid-fc.keystore，被 .gitignore 忽略）

adb install -r app/build/outputs/apk/debug/app-debug.apk
# release 与 debug 签名不同，覆盖安装前先 adb uninstall com.risenav.rokid.fc
```

无测试、无 lint（`lint.checkReleaseBuilds=false`)。

**模拟器内核是本地 AAR**:`app/libs/NesEmulator-1.0.1.aar`（基于 NostalgiaLite，含 `libnes.so`，支持 arm64-v8a/armeabi-v7a/x86)。它**不在任何公开 maven 仓库**(repo1/jitpack 都 404)，是从阿里云 maven 镜像下载的，**必须入库**，否则换机器/CI 无法构建。

## 关键架构

### 模拟器集成：NesEmulator 库（闭源 AAR，混淆）

- **必须先 `EmulatorSDK.init(appContext)`**，否则 `getInstance()` 抛 `RuntimeException`(README 第一步，漏了会崩）。
- 启动游戏：`EmulatorManager.startGame(activity, FcEmulatorActivity::class.java, romFile)`，用自定义 `FcEmulatorActivity`（继承 `BaseEmulatorActivity`)。
- 输入注入：`pressKey(Player.PLAYER1, key)` / `unPressKey(...)`，**线程安全（JNI 自带同步），直接在 WebSocket 接收线程调，不要 `runOnUiThread`**——高频按键时主线程队列堆积会造成延迟/阻塞。
- 方向问题：库的 native 渲染器按**系统报告的 Activity 方向**输出帧。`BaseEmulatorActivity` 会自己 `setRequestedOrientation()` 覆盖 manifest。**游戏 Activity 锁 portrait**，在眼镜横屏上画面才是正的；首页 MainActivity 也 portrait（两个正方向一致，相差 90° 的误解曾导致反复调试）。
- 反射注意：库被混淆，字段名是 `e.v` 等，反射按**类型**查找（`findFieldByType` 递归），不要按字段名。

### 即时存档/读档（易踩坑）

- 库的 `EmulatorManager` 没暴露存档 API。`JniBridge.saveState(path, slot)`/`loadState(path, slot)` 是 public 构造，但**不能 new JniBridge**——新实例建第二套 native 模拟器，占内存导致进程被 signal 9 杀掉。
- 正确做法：`FcEmulatorActivity` 反射拿 `BaseEmulatorActivity` 内部**正在运行的** JniBridge（字段 `e.v`,depth 2)。
- `saveState` 第一个参数是**完整存档文件路径**（格式 `<dir>/<rom文件名>.<slot>.state`),**不是目录**——传目录会返回 true 但实际不写盘（反编译 engine `b/e.class` 的 `b/g.c()` 路径构造函数确认的）。

### 局域网服务器：手写零依赖 HTTP + WebSocket

`ControllerServer` 手写极简 HTTP（不引 NanoHTTPD——曾拉不下来）。**关键坑**: 请求解析全程原始字节流按 `\r\n\r\n` 切分 headers/body，绝不能用 `BufferedReader.readLine()`——内部缓冲区吞 body 字节，按 Content-Length 读不满导致阻塞超时（浏览器 `ERR_EMPTY_RESPONSE`)。

**手柄延迟优化**(HTTP 逐请求 → WebSocket):
- `WsKeyChannel` 手写 RFC6455 子集（握手 + 文本帧解析），手柄按键走 `ws://` 持久连接，格式 `"down:UP"`/`"up:A"`。无 HTTP 头开销、无浏览器 6 连接数限制、TCP 天然有序（不会 up/down 乱序）。
- HTTP 侧：keep-alive（连接复用）+ `tcpNoDelay`（禁 Nagle)+ `/key` 返回 204（零响应体）。GET 无 body 时读到 headers 结束就返回（不等 contentLength)。
- 所有响应加 `Cache-Control: no-cache`，手机浏览器每次拿最新页面（改 HTML 后立即生效）。

**WiFi 不稳定排查**（眼镜间歇性断网）:`ping <眼镜IP>` 不通→重启眼镜 WiFi(`adb shell svc wifi disable && sleep 3 && adb shell svc wifi enable`)+ 重启 App。表现：ping 100% 丢包、所有端口 Host is down，但眼镜自己能出网（单向防火墙/省电策略）。

### 输入映射（眼镜滚轮，与系列其他项目一致）

滚一下 = `NOTIFICATION` + `RIGHT/LEFT` + `DOWN/UP` 四个键，滚轮按压 = `KEYCODE_BACK`。`dispatchKeyEvent` 里 `NOTIFICATION`/`RIGHT/LEFT` 消费不响应，只用 `UP/DOWN` 驱动。模拟器运行时按键全交库处理。调试：`adb logcat -d | grep RokidInput`。

### 页面结构

- `/` = 游戏库管理页（默认，上传/删除 ROM)
- `/gamepad` = 手柄页（全屏，音量/存档/方向/AB/START/SELECT)
- `/library` = 同 `/`（兼容）
- API: `/api/roms`、`/upload`、`/delete/*`、`/volume/up|down`、`/state/save|load`、`/ws`(WebSocket)

ROM 上传后首页自动刷新（`onRomChanged` → `showHome()`)。音量调的是**眼镜本地** STREAM_MUSIC（直接 `setStreamVolume` 设绝对值，`adjustStreamVolume` 相对调整在该设备无效——蓝牙音频层拦截）。

## 修改时的注意事项

- **类注释里别写 `*/`**:`/delete/*` 这类端点文档会提前闭合注释块导致编译失败，用 `xx` 代替。
- **Kotlin 三引号字符串里的 JS 模板字面量**:`${'$'}{...}` 中第二个 `{}` 会被 Kotlin 当模板表达式 → 编译错误。JS 里改用字符串拼接，别用模板字面量。
- **中文文件名**:multipart `filename=` 字段浏览器可能发 UTF-8 原始字节或百分号编码，`decodeFileName()` 两种都兼容（先 URLDecoder，再 latin-1→UTF-8 重解码）。
- **单色屏 UI**：新增 UI 用 `Color.BLACK` 背景 + `Color.WHITE` 文字，高亮只白色描边，不要灰色填充。
- keystore 密码硬编码在 `app/build.gradle.kts`（个人项目），仓库公开前挪到环境变量。

## 关联项目

同属 rokid 眼镜系列（`/Users/qhduan/Work/`)，共享输入映射、单色屏绘制、手写 HTTP 服务器经验：`rokid-reader`(阅读器）、`rokid-browser`（网页浏览）、`rokid-llm`（视觉问答）、`rokid-timer`（秒表）。
