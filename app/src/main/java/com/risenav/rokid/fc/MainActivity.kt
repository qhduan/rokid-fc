package com.risenav.rokid.fc

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.ym.library.sdk.EmulatorManager
import java.io.File

/**
 * 主活动：ROM 列表（首页）+ 启动模拟器 + 手机网页手柄服务。
 *
 * 流程:
 *   首页显示游戏列表（滚轮选择，确认启动）→ EmulatorManager.startGame 起模拟器
 *   手机浏览器打开手柄页 → 按键经 /key 推到这里 → pressKey/unPressKey 注入模拟器
 *   BACK 键 / 手柄网页上的退出 → 回游戏列表
 *
 * 模拟器画面用库默认渲染（startGame 不指定自定义 Activity），
 * 输入全部由网页手柄注入，眼镜端无需手柄 UI。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var container: FrameLayout
    private lateinit var romStore: RomStore
    private var controllerServer: ControllerServer? = null
    private var romListView: RomListView? = null

    /** 模拟器是否在前台（此时滚轮/按键交给模拟器，网页手柄仍在工作） */
    private var emulatorRunning = false

    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { c ->
            c.hide(WindowInsetsCompat.Type.systemBars())
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        romStore = RomStore(this)
        // 必须先初始化 SDK，否则 getInstance 抛异常
        com.ym.library.sdk.EmulatorSDK.init(applicationContext)
        EmulatorManager.getInstance()
            .set(EmulatorManager.Settings.SHOW_CONTROLLER, false)   // 不显示屏幕手柄
            // 不强制全屏：保持原始宽高比，避免拉伸（FC 原生 256:240 近 4:3）
            .set(EmulatorManager.Settings.FORCE_FULL_SCREEN, false)
            .set(EmulatorManager.Settings.SCREEN_ORIENTATION,
                EmulatorManager.EmulatorScreenOrientation.VERTICAL)

        container = FrameLayout(this)
        setContentView(container)
        showHome()
        startControllerServer()
    }

    // ---------- 首页（ROM 列表） ----------

    private fun showHome() {
        emulatorRunning = false
        container.removeAllViews()
        val view = RomListView(
            this,
            romStore.load(),
            controllerServer?.localAddress() ?: "",
            onStart = { rom -> startRom(rom) }
        )
        romListView = view
        container.addView(view, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun startRom(rom: RomStore.Rom) {
        val file = File(android.net.Uri.parse(rom.uri).path ?: return)
        if (!file.exists()) {
            Toast.makeText(this, "ROM 文件不存在", Toast.LENGTH_SHORT).show()
            return
        }
        emulatorRunning = true
        try {
            // 记录当前 ROM 路径，供即时存档/读档使用
            FcEmulatorActivity.currentRomPath = file.absolutePath
            // 用自定义 Activity 起游戏（manifest 锁竖屏，让 native 渲染方向正确）
            EmulatorManager.getInstance().startGame(this, FcEmulatorActivity::class.java, file)
        } catch (e: Exception) {
            emulatorRunning = false
            Toast.makeText(this, "启动失败: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        // 游戏 Activity 退出后回到这里：重置标志并刷新首页（含新上传的 ROM）
        emulatorRunning = false
        showHome()
    }

    // ---------- 手柄服务器 ----------

    private fun startControllerServer() {
        try {
            val server = ControllerServer(filesDir, romStore, 8000,
                onKeyEvent = { key, action -> injectKey(key, action) },
                onRomChanged = {
                    // 上传/删除 ROM 后无条件刷新首页（首页可见时才刷新，游戏中不打断）
                    runOnUiThread { if (!emulatorRunning) showHome() }
                })
            // 网页音量键 → 调系统音量
            server.onVolume = { direction -> adjustVolume(direction) }
            // 网页即时存档/读档 → 操作模拟器
            server.onState = { action -> quickState(action) }
            server.start()
            controllerServer = server
        } catch (e: Exception) {
            Toast.makeText(this, "手柄服务启动失败: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** 即时存档/读档（存档位 0，转发给运行中的模拟器 Activity），成功时提示 */
    private fun quickState(action: String): Boolean {
        val activity = FcEmulatorActivity.current ?: return false
        val ok = activity.quickState(0, action == "save")
        runOnUiThread {
            val msg = if (ok) {
                if (action == "save") "✓ 已存档" else "✓ 已读档"
            } else {
                if (action == "save") "✗ 存档失败" else "✗ 读档失败"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        return ok
    }

    /** 调系统音量（媒体音量，直接设值确保生效） */
    private fun adjustVolume(direction: String) {
        val audio = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
        val stream = android.media.AudioManager.STREAM_MUSIC
        val current = audio.getStreamVolume(stream)
        val max = audio.getStreamMaxVolume(stream)
        val target = if (direction == "up") {
            (current + 1).coerceAtMost(max)
        } else {
            (current - 1).coerceAtLeast(0)
        }
        android.util.Log.d("VolumeCtrl", "volume $current -> $target (max $max)")
        audio.setStreamVolume(stream, target, android.media.AudioManager.FLAG_SHOW_UI)
    }

    /**
     * 把网页按键事件注入模拟器。
     * pressKey/unPressKey 是 JNI 调用，native 层自带同步，
     * 直接在 WebSocket 接收线程调用，不切主线程——
     * 避免高频按键时 runOnUiThread 队列堆积造成延迟/阻塞。
     */
    private fun injectKey(key: String, action: String) {
        val controllerKey = keyToControllerKey(key) ?: return
        if (action == "down") {
            EmulatorManager.getInstance()
                .pressKey(EmulatorManager.Player.PLAYER1, controllerKey)
        } else {
            EmulatorManager.getInstance()
                .unPressKey(EmulatorManager.Player.PLAYER1, controllerKey)
        }
    }

    private fun keyToControllerKey(key: String): EmulatorManager.ControllerKey? {
        return when (key.uppercase()) {
            "UP" -> EmulatorManager.ControllerKey.UP
            "DOWN" -> EmulatorManager.ControllerKey.DOWN
            "LEFT" -> EmulatorManager.ControllerKey.LEFT
            "RIGHT" -> EmulatorManager.ControllerKey.RIGHT
            "A" -> EmulatorManager.ControllerKey.A
            "B" -> EmulatorManager.ControllerKey.B
            "START" -> EmulatorManager.ControllerKey.START
            "SELECT" -> EmulatorManager.ControllerKey.SELECT
            else -> null
        }
    }

    // ---------- 眼镜端输入（滚轮=首页导航） ----------

    private fun logEvent(tag: String, msg: String) {
        android.util.Log.d("RokidInput", "[$tag] $msg")
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL) {
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (v != 0f && !emulatorRunning) {
                if (v > 0) romListView?.moveDown() else romListView?.moveUp()
                return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        logEvent("KEY", "action=${event.action} code=${event.keyCode} " +
                "name=${KeyEvent.keyCodeToString(event.keyCode)}")
        return dispatchKeyEventInternal(event)
    }

    private fun dispatchKeyEventInternal(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode == KeyEvent.KEYCODE_NOTIFICATION) return true
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                // 首页 BACK = 退出（双击同理，BACK 键即滚轮按压）
                if (!emulatorRunning) {
                    finish()
                    return true
                }
                // 模拟器运行时 BACK 交给模拟器自己处理（库会拦截退出游戏）
                return super.dispatchKeyEvent(event)
            }
            return true
        }

        // 眼镜滚轮的 UP/DOWN 仅在首页用于导航
        if (!emulatorRunning) {
            val isNavKey = keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                    keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                    keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                    keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                    keyCode == KeyEvent.KEYCODE_ENTER ||
                    keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    keyCode == KeyEvent.KEYCODE_SPACE
            if (!isNavKey) return super.dispatchKeyEvent(event)
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> romListView?.moveUp()
                    KeyEvent.KEYCODE_DPAD_DOWN -> romListView?.moveDown()
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_SPACE -> romListView?.confirm()
                }
            }
            return true
        }
        // 模拟器运行时，按键全部交给模拟器（它自己处理物理按键）
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        controllerServer?.stop()
        super.onDestroy()
    }
}
