package io.relimus.zflow.xposed.hook

import android.content.pm.ActivityInfo

/**
 * `shouldRelaunchLocked` 抑制判定的纯逻辑，不依赖任何 Android 运行时对象
 * （[ActivityInfo] 的 CONFIG_* 是编译期内联常量），可直接单测。
 *
 * 背景：旧实现只要 Activity 在受管虚拟屏上就无条件返回 false，解决小窗
 * 重载/闪刷；但 Android 16 QPR2 上小窗内第一次调用软键盘后输入法再也
 * 唤不出来（放大到主屏也然，须锁屏等手动配置变更才恢复），QPR0 正常。
 * 无条件抑制把键盘相关的配置变更也一并吞掉了，那次变更没走原生 relaunch
 * 路径，输入法状态就此卡住。
 *
 * 收窄原则：只抑制「窗口形状」类变更。判断对象是 unhandled
 * （changes 里 Activity 没有声明处理的那部分），不是 changes 原始值——
 * changes 里可能混着已被声明处理的 keyboardHidden 位（微信 ChattingUI
 * 就声明了 keyboardHidden|orientation|screenSize），拿原始值一刀切会把
 * 本该抑制的大图页场景也放行，重载闪刷就回来了。
 */
object ReloadSuppressionPolicy {

    enum class Path {
        /** Activity 位于受管虚拟屏（小窗）上。 */
        MANAGED,

        /** suppressNextRelaunch 登记的跨屏迁移 5 秒窗内。 */
        TRACKED
    }

    data class Decision(
        val suppress: Boolean,
        val unhandled: Int,
        val reason: String
    )

    /**
     * 窗口尺寸类：小窗开合、贴边、TaskFragment 创建（微信大图页）下发的
     * 就是这一组。抑制后 Activity 走 onConfigurationChanged 承接，不重建。
     */
    private const val SIZE_MASK =
        ActivityInfo.CONFIG_ORIENTATION or
            ActivityInfo.CONFIG_SCREEN_SIZE or
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
            ActivityInfo.CONFIG_SCREEN_LAYOUT or
            ActivityInfo.CONFIG_DENSITY

    /**
     * 显示能力类：跨屏迁移时新旧屏的触摸/导航/键盘类型/色彩模式/uiMode
     * 本就不同，这组位是迁移本身带出来的，不抑制就会在展开/收起瞬间
     * relaunch（闪一下、页面状态重载），所以迁移窗内允许。
     *
     * 注意 CONFIG_KEYBOARD（键盘类型）与 CONFIG_KEYBOARD_HIDDEN
     * （键盘显隐）是两回事：前者是屏的能力属性，后者正是软键盘调用时
     * 变化的那一位。keyboardHidden、locale、fontScale、assetsPaths 等
     * 其余位在两条路径都不抑制，放行原生判定——输入法正确性优先，
     * 代价至多是那一次配置变更闪一下重载。
     */
    private const val DISPLAY_CAPABILITY_MASK =
        ActivityInfo.CONFIG_TOUCHSCREEN or
            ActivityInfo.CONFIG_NAVIGATION or
            ActivityInfo.CONFIG_KEYBOARD or
            ActivityInfo.CONFIG_COLOR_MODE or
            ActivityInfo.CONFIG_UI_MODE

    private const val TRACKED_MASK = SIZE_MASK or DISPLAY_CAPABILITY_MASK

    /**
     * @param changes shouldRelaunchLocked 的第一个参数，全部变化位。
     * @param handled Activity 已声明处理的掩码（getRealConfigChanged，
     *   失败时回退 info.configChanges）。
     */
    fun decide(changes: Int, handled: Int, path: Path): Decision {
        val unhandled = changes and handled.inv()
        if (unhandled == 0) {
            // 原生判定本就不会 relaunch（调用方也只在原结果为 true 时进来，
            // 这里再兜一层，避免把「无未处理变更」误报成抑制）。
            return Decision(false, unhandled, "no-unhandled")
        }
        val allowedMask = when (path) {
            Path.MANAGED -> SIZE_MASK
            Path.TRACKED -> TRACKED_MASK
        }
        val sensitive = unhandled and allowedMask.inv()
        return if (sensitive == 0) {
            Decision(
                true,
                unhandled,
                when (path) {
                    Path.MANAGED -> "size-only"
                    Path.TRACKED -> "migration-size-or-display-capability"
                }
            )
        } else {
            Decision(false, unhandled, "sensitive-bits:${decode(sensitive)}")
        }
    }

    /** 把变化位解码成可读名，供判别日志一次看清是哪一位在变。 */
    fun decode(mask: Int): String {
        if (mask == 0) return "none"
        val names = ArrayList<String>()
        var known = 0
        for ((bit, name) in BIT_NAMES) {
            if (mask and bit != 0) {
                names.add(name)
                known = known or bit
            }
        }
        val unknown = mask and known.inv()
        if (unknown != 0) {
            names.add("unknown(0x${unknown.toString(16)})")
        }
        return names.joinToString("|")
    }

    private val BIT_NAMES: List<Pair<Int, String>> = listOf(
        ActivityInfo.CONFIG_MCC to "mcc",
        ActivityInfo.CONFIG_MNC to "mnc",
        ActivityInfo.CONFIG_LOCALE to "locale",
        ActivityInfo.CONFIG_TOUCHSCREEN to "touchscreen",
        ActivityInfo.CONFIG_KEYBOARD to "keyboard",
        ActivityInfo.CONFIG_KEYBOARD_HIDDEN to "keyboardHidden",
        ActivityInfo.CONFIG_NAVIGATION to "navigation",
        ActivityInfo.CONFIG_ORIENTATION to "orientation",
        ActivityInfo.CONFIG_SCREEN_LAYOUT to "screenLayout",
        ActivityInfo.CONFIG_UI_MODE to "uiMode",
        ActivityInfo.CONFIG_SCREEN_SIZE to "screenSize",
        ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE to "smallestScreenSize",
        ActivityInfo.CONFIG_DENSITY to "density",
        ActivityInfo.CONFIG_LAYOUT_DIRECTION to "layoutDirection",
        ActivityInfo.CONFIG_COLOR_MODE to "colorMode",
        ActivityInfo.CONFIG_FONT_SCALE to "fontScale",
        ActivityInfo.CONFIG_ASSETS_PATHS to "assetsPaths"
    )
}
