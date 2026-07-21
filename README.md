# 眼镜FC (Rokid FC)

Rokid 智能眼镜的 FC(NES）模拟器：眼镜显示游戏画面，手机浏览器变手柄，局域网实时操控。

## 使用方式

```
眼镜端                        手机端
─────────────────────────────────────────
打开 App → 游戏列表             浏览器打开眼镜地址
├─ 显示 http://192.168.x.x:8000  ↓
│                              游戏库管理页(默认)
│                              上传 .nes 游戏
│                              点「进入手柄模式」
│                                ↓
│  选中游戏启动  ←────────────  手柄页(全屏)
│  画面在眼镜    ←────────────  方向键/A/B/START
│                               音量/即时存档
└─ 双击返回游戏库
```

## 功能

- **FC 游戏运行**：上传 `.nes` ROM 即玩（NesEmulator 内核，支持常见 Mapper)
- **手机网页手柄**：方向键 + A/B + START/SELECT,vw/vh 自适应任意手机屏幕
- **低延迟按键**:WebSocket 持久连接，连续按键不卡顿不丢键
- **即时存档/读档**：一键保存/恢复游戏进度（按游戏独立存档）
- **音量控制**：手柄页直接调眼镜音量
- **游戏库管理**：网页上传/删除 ROM，眼镜自动刷新列表

## 手柄页说明

| 区域 | 按键 |
|---|---|
| 顶部中央 | 音量减 🔉 / 音量加 🔊，即时存档 / 即时读档 |
| 左侧 | 十字方向键 |
| 右侧 | A（右上）、B（左下），斜排 |
| 底部中央 | SELECT、START |

提示：手机浏览器打开手柄页后**添加到主屏幕**，从桌面图标进入是全屏无地址栏，体验最接近实体手柄。

## 构建

```bash
# 需要 Android SDK（见 local.properties）和 Android Studio 的 JBR
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"

./gradlew assembleDebug       # debug 版
./gradlew assembleRelease     # 签名正式版
```

安装：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
# 正式版与 debug 签名不同，覆盖安装前先卸载：
# adb uninstall com.risenav.rokid.fc
```

## 技术要点

- **内核**: NesEmulator（基于 NostalgiaLite)，本地 AAR 含 `libnes.so`
- **手柄通道**: 手写零依赖 HTTP 服务器 + WebSocket(RFC6455 子集）实时按键
- **即时存档**: 反射获取运行中的 JniBridge，`saveState/loadState` 按 ROM 独立存档
- **画面方向**: 游戏 Activity 锁竖屏，让 native 渲染在眼镜横屏上输出正向
- minSdk 28 / targetSdk 36,Kotlin

## 常见问题

**手机打不开手柄页** → 眼镜 WiFi 间歇性断网，排查：
```bash
ping <眼镜IP>    # 不通则重启眼镜 WiFi:
adb shell svc wifi disable && sleep 3 && adb shell svc wifi enable
# 然后重启 App
```

**游戏画面方向躺倒** → 已知问题已修复（游戏 Activity 锁竖屏），如仍异常检查是否最新版。

## 项目结构

```
app/src/main/java/com/risenav/rokid/fc/
├── MainActivity.kt       — 游戏列表 + 启动模拟器 + 按键注入 + 音量/存档
├── FcEmulatorActivity.kt — 模拟器界面（方向修正 + 即时存档）
├── ControllerServer.kt   — HTTP 服务器（手柄页/游戏库/上传/音量/存档）
├── WsKeyChannel.kt       — WebSocket 按键通道（握手 + 帧解析）
├── RomListView.kt        — 游戏列表首页（Canvas 自绘）
└── RomStore.kt           — ROM 库存储
app/libs/
└── NesEmulator-1.0.1.aar — 模拟器内核（必须入库，公开仓库没有）
```
