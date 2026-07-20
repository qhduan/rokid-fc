package com.risenav.rokid.fc

import com.ym.library.base.BaseEmulatorActivity

/**
 * 自定义模拟器界面：继承 BaseEmulatorActivity，仅提供填充布局。
 *
 * 方向由 EmulatorManager.Settings.SCREEN_ORIENTATION 控制
 * （BaseEmulatorActivity 会据此 setRequestedOrientation 并通知 native 渲染）。
 */
class FcEmulatorActivity : BaseEmulatorActivity() {
    override fun getLayoutResId(): Int = R.layout.activity_nes_emulator
}
