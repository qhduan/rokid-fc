package com.risenav.rokid.fc

import android.util.Log
import com.ym.library.base.BaseEmulatorActivity
import com.ym.library.base.JniBridge
import java.io.File
import java.lang.reflect.Field

/**
 * 自定义模拟器界面：继承 BaseEmulatorActivity，提供即时存档/读档。
 *
 * 库的 EmulatorManager 没暴露存档 API，且不能 new JniBridge
 * （新实例会建第二套 native 模拟器，占内存导致进程被杀）。
 * 正确做法：反射拿到 BaseEmulatorActivity 内部【正在运行的】模拟器引擎
 * 持有的那个 JniBridge，调它的 saveState/loadState。
 *
 * 字段名被混淆，通过字段类型递归查找 JniBridge 实例。
 */
class FcEmulatorActivity : BaseEmulatorActivity() {

    override fun getLayoutResId(): Int = R.layout.activity_nes_emulator

    companion object {
        var currentRomPath: String? = null
        var current: FcEmulatorActivity? = null
            private set
    }

    override fun onResume() {
        super.onResume()
        current = this
    }

    override fun onPause() {
        if (current === this) current = null
        super.onPause()
    }

    /**
     * 即时存档/读档。
     * @param slot 存档位
     * @param save true=存档, false=读档
     */
    fun quickState(slot: Int, save: Boolean): Boolean {
        val romPath = currentRomPath ?: return false
        return try {
            val bridge = findRunningBridge() ?: run {
                Log.e("QuickState", "running JniBridge not found")
                return false
            }
            // saveState/loadState 的第一个参数是【完整存档文件路径】，不是目录。
            // 库内部路径格式: <dir>/<rom文件名>.<slot>.state
            val romName = File(romPath).name
            val stateDir = File(filesDir, "states").apply { mkdirs() }
            val stateFile = File(stateDir, "$romName.$slot.state")
            bridge.setBaseDir(stateDir.absolutePath)
            val ok = if (save) {
                bridge.saveState(stateFile.absolutePath, slot)
            } else {
                bridge.loadState(stateFile.absolutePath, slot)
            }
            Log.d("QuickState", "${if (save) "save" else "load"} ${stateFile.absolutePath} -> $ok")
            ok
        } catch (e: Exception) {
            Log.e("QuickState", "error", e)
            false
        }
    }

    /**
     * 反射查找当前 Activity 内部正在运行的 JniBridge。
     * 遍历 this 的所有字段，对引用类型字段递归向下找，
     * 直到找到 JniBridge 类型的实例。限制递归深度防循环引用。
     */
    private fun findRunningBridge(): JniBridge? {
        return findFieldByType(this, JniBridge::class.java, depth = 0, maxDepth = 4) as? JniBridge
    }

    private fun findFieldByType(
        obj: Any, targetType: Class<*>, depth: Int, maxDepth: Int,
        visited: MutableSet<Int> = mutableSetOf()
    ): Any? {
        if (depth > maxDepth) return null
        // 防循环引用（用对象 identity hash 去重）
        val id = System.identityHashCode(obj)
        if (!visited.add(id)) return null

        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                // 命中目标类型
                if (targetType.isAssignableFrom(field.type)) {
                    try {
                        field.isAccessible = true
                        val value = field.get(obj)
                        if (value != null) {
                            Log.d("QuickState", "found bridge at depth $depth: ${cls.simpleName}.${field.name}")
                            return value
                        }
                    } catch (e: Exception) { }
                }
            }
            // 递归引用类型字段（跳过基本类型/String/系统类/枚举/静态）
            for (field in cls.declaredFields) {
                if (field.type.isPrimitive || field.type == String::class.java ||
                    java.lang.reflect.Modifier.isStatic(field.modifiers) ||
                    field.type.name.startsWith("java.") ||
                    field.type.name.startsWith("android.") ||
                    field.type.isEnum
                ) continue
                try {
                    field.isAccessible = true
                    val value = field.get(obj) ?: continue
                    val found = findFieldByType(value, targetType, depth + 1, maxDepth, visited)
                    if (found != null) return found
                } catch (e: Exception) { }
            }
            cls = cls.superclass
        }
        return null
    }
}
