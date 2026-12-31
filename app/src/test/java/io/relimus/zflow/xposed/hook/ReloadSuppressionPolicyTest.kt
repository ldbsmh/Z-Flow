package io.relimus.zflow.xposed.hook

import android.content.pm.ActivityInfo
import io.relimus.zflow.xposed.hook.ReloadSuppressionPolicy.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖 ReloadSuppressionPolicy 的收窄规则：
 * 受管小窗只抑制尺寸类 unhandled 变更，键盘显隐等敏感位放行原生判定
 * （Android 16 QPR2 小窗调一次软键盘后输入法失效的修复点）；
 * 跨屏迁移窗额外允许显示能力位，但 keyboardHidden 仍然放行。
 */
class ReloadSuppressionPolicyTest {

    // 微信 ChattingUI 声明的 configChanges。
    private val weChatHandled =
        ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
            ActivityInfo.CONFIG_ORIENTATION or
            ActivityInfo.CONFIG_SCREEN_SIZE

    @Test
    fun managedPureSizeUnhandledSuppresses() {
        val changes =
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
                ActivityInfo.CONFIG_SCREEN_LAYOUT or
                ActivityInfo.CONFIG_DENSITY
        val decision = ReloadSuppressionPolicy.decide(changes, weChatHandled, Path.MANAGED)
        assertTrue(decision.suppress)
        assertEquals(changes, decision.unhandled)
    }

    @Test
    fun managedSizePlusHandledKeyboardHiddenSuppresses() {
        // keyboardHidden 已被 Activity 声明处理，不进 unhandled，
        // 不能因为 changes 原始值里有它就放行——大图页场景靠这条抑制。
        val changes =
            ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
                ActivityInfo.CONFIG_ORIENTATION or
                ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
        val decision = ReloadSuppressionPolicy.decide(changes, weChatHandled, Path.MANAGED)
        assertTrue(decision.suppress)
        assertEquals(ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE, decision.unhandled)
    }

    @Test
    fun managedSizePlusUnhandledKeyboardHiddenPasses() {
        // QPR2 软键盘场景：keyboardHidden 没被声明处理时必须放行原生
        // relaunch，否则输入法状态卡住、放大主屏也恢复不了。
        val changes =
            ActivityInfo.CONFIG_SCREEN_SIZE or ActivityInfo.CONFIG_KEYBOARD_HIDDEN
        val decision = ReloadSuppressionPolicy.decide(
            changes,
            ActivityInfo.CONFIG_SCREEN_SIZE,
            Path.MANAGED
        )
        assertFalse(decision.suppress)
        assertEquals(ActivityInfo.CONFIG_KEYBOARD_HIDDEN, decision.unhandled)
        assertTrue(decision.reason.contains("keyboardHidden"))
    }

    @Test
    fun managedLocaleAndFontScalePass() {
        val locale = ReloadSuppressionPolicy.decide(
            ActivityInfo.CONFIG_LOCALE or ActivityInfo.CONFIG_SCREEN_SIZE,
            0,
            Path.MANAGED
        )
        assertFalse(locale.suppress)

        val fontScale = ReloadSuppressionPolicy.decide(
            ActivityInfo.CONFIG_FONT_SCALE,
            0,
            Path.MANAGED
        )
        assertFalse(fontScale.suppress)
    }

    @Test
    fun managedDisplayCapabilityBitsPass() {
        // 受管屏常驻期间 touchscreen/navigation/keyboard/uiMode/colorMode
        // 变化不是小窗形状变化，不抑制。
        val changes =
            ActivityInfo.CONFIG_TOUCHSCREEN or
                ActivityInfo.CONFIG_NAVIGATION or
                ActivityInfo.CONFIG_KEYBOARD or
                ActivityInfo.CONFIG_UI_MODE or
                ActivityInfo.CONFIG_COLOR_MODE
        val decision = ReloadSuppressionPolicy.decide(changes, 0, Path.MANAGED)
        assertFalse(decision.suppress)
    }

    @Test
    fun trackedMigrationDisplayCapabilitySuppresses() {
        // 跨屏迁移时新旧屏能力差异带出的位，抑制避免展开/收起瞬间重载。
        val changes =
            ActivityInfo.CONFIG_SCREEN_SIZE or
                ActivityInfo.CONFIG_DENSITY or
                ActivityInfo.CONFIG_TOUCHSCREEN or
                ActivityInfo.CONFIG_NAVIGATION or
                ActivityInfo.CONFIG_KEYBOARD or
                ActivityInfo.CONFIG_COLOR_MODE or
                ActivityInfo.CONFIG_UI_MODE
        val decision = ReloadSuppressionPolicy.decide(changes, 0, Path.TRACKED)
        assertTrue(decision.suppress)
    }

    @Test
    fun trackedKeyboardHiddenPasses() {
        val changes =
            ActivityInfo.CONFIG_SCREEN_SIZE or ActivityInfo.CONFIG_KEYBOARD_HIDDEN
        val decision = ReloadSuppressionPolicy.decide(changes, 0, Path.TRACKED)
        assertFalse(decision.suppress)
        assertTrue(decision.reason.contains("keyboardHidden"))
    }

    @Test
    fun trackedLocaleFontScaleAssetsPathsPass() {
        for (bit in listOf(
            ActivityInfo.CONFIG_LOCALE,
            ActivityInfo.CONFIG_FONT_SCALE,
            ActivityInfo.CONFIG_ASSETS_PATHS,
            ActivityInfo.CONFIG_LAYOUT_DIRECTION
        )) {
            val decision = ReloadSuppressionPolicy.decide(
                bit or ActivityInfo.CONFIG_SCREEN_SIZE,
                0,
                Path.TRACKED
            )
            assertFalse("bit=0x${bit.toString(16)} should pass", decision.suppress)
        }
    }

    @Test
    fun noUnhandledDoesNotSuppress() {
        val changes = ActivityInfo.CONFIG_KEYBOARD_HIDDEN or ActivityInfo.CONFIG_SCREEN_SIZE
        for (path in Path.values()) {
            val decision = ReloadSuppressionPolicy.decide(changes, changes, path)
            assertFalse(decision.suppress)
            assertEquals(0, decision.unhandled)
        }
    }

    @Test
    fun decodeNamesBits() {
        assertEquals("none", ReloadSuppressionPolicy.decode(0))
        assertEquals(
            "keyboardHidden|screenSize",
            ReloadSuppressionPolicy.decode(
                ActivityInfo.CONFIG_KEYBOARD_HIDDEN or ActivityInfo.CONFIG_SCREEN_SIZE
            )
        )
    }
}
