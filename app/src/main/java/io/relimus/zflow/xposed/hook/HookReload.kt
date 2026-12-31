package io.relimus.zflow.xposed.hook

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.Display
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import io.github.kyuubiran.ezxhelper.core.finder.MethodFinder
import io.github.kyuubiran.ezxhelper.core.util.ClassUtil.loadClass
import io.github.kyuubiran.ezxhelper.xposed.dsl.HookFactory.`-Static`.createHook
import io.relimus.zflow.utils.cast
import io.relimus.zflow.xposed.hook.utils.XLog
import io.relimus.zflow.xposed.services.FreeformManager
import java.lang.reflect.Method
import java.util.Collections


object HookReload {

    private const val TAG = "HookReload"
    private const val RELAUNCH_SUPPRESSION_TIMEOUT_MS = 5000L

    // 类加载失败不能在 object 初始化时抛：那会冒泡出 handleLoadPackage，
    // 在 system_server 里等于软重启。拿不到就降级为「本功能不可用」。
    private val activityRecordClass: Class<*>? by lazy {
        runCatching { loadClass("com.android.server.wm.ActivityRecord") }.getOrNull()
    }
    private val recreatePolicyClass: Class<*>? by lazy {
        runCatching {
            loadClass("com.android.server.wm.AppCompatRecreateOnConfigChangePolicy")
        }.getOrNull()
    }

    private val trackedTaskIds = Collections.synchronizedSet(mutableSetOf<Int>())

    /**
     * 跨屏迁移时要求强制重建的任务（用过输入法，IME 会话绑在旧屏）。
     * 命中一次判定即消费，避免窗口期内反复 relaunch。
     */
    private val forceRelaunchTaskIds = Collections.synchronizedSet(mutableSetOf<Int>())
    private val mainHandler = Handler(Looper.getMainLooper())

    fun suppressNextRelaunch(taskId: Int) {
        if (taskId <= 0) return
        trackedTaskIds.add(taskId)
        mainHandler.postDelayed(
            { trackedTaskIds.remove(taskId) },
            RELAUNCH_SUPPRESSION_TIMEOUT_MS
        )
    }

    fun cancelRelaunchSuppression(taskId: Int) {
        trackedTaskIds.remove(taskId)
    }

    /**
     * 登记一次跨屏强制重建：迁移带来的配置分发里把判定改成 relaunch，
     * 让客户端 IME 会话在新屏重新绑定。同时清掉该任务的抑制登记，
     * 两条规则不能同时生效。5 秒内没等到配置分发就过期（迁移没产生
     * 配置变化时靠 ImeRetrigger.forceRelaunchTopActivity 的
     * forceNewConfig 兜底，日志会写明哪条路生效）。
     */
    fun requestForceRelaunch(taskId: Int) {
        if (taskId <= 0) return
        trackedTaskIds.remove(taskId)
        forceRelaunchTaskIds.add(taskId)
        mainHandler.postDelayed(
            { forceRelaunchTaskIds.remove(taskId) },
            RELAUNCH_SUPPRESSION_TIMEOUT_MS
        )
    }

    fun isForceRelaunchPending(taskId: Int): Boolean =
        taskId > 0 && forceRelaunchTaskIds.contains(taskId)

    fun init() {
        if (inited && hookGeneration == HookRegistry.generation) return
        hookGeneration = HookRegistry.generation
        inited = false

        // 热重载时清空运行期状态
        trackedTaskIds.clear()
        forceRelaunchTaskIds.clear()

        hookRelaunchMethod()

        inited = true
    }

    private var inited = false
    private var hookGeneration = -1L

    private fun hookRelaunchMethod() {
        // 优先 ActivityRecord 上的方法；新版 AOSP 把判定挪到了
        // AppCompatRecreateOnConfigChangePolicy，ActivityRecord 上就没有了。
        // 只 Hook 命中的那一个，两个都 Hook 会重复判定、重复打日志。
        val onActivityRecord = findRelaunchMethod(activityRecordClass)
        val target = onActivityRecord ?: findRelaunchMethod(recreatePolicyClass)
        if (target == null) {
            XLog.e(
                "$TAG: shouldRelaunchLocked not found on ActivityRecord or " +
                    "AppCompatRecreateOnConfigChangePolicy, reload suppression disabled"
            )
            return
        }
        val fromPolicy = onActivityRecord == null
        XLog.i("$TAG: hooked shouldRelaunchLocked on ${target.declaringClass.name}")
        target.createHook {
            after { param ->
                // 判定里任何反射失败都不能冒泡进 system_server 的配置分发，
                // 失败就保持原生结果。
                runCatching { handleRelaunchDecision(param, fromPolicy) }
                    .onFailure { XLog.e("$TAG: decision failed, keep native result", it) }
            }
        }
    }

    private fun findRelaunchMethod(clazz: Class<*>?): Method? {
        clazz ?: return null
        return runCatching {
            MethodFinder.fromClass(clazz)
                .filterByName("shouldRelaunchLocked")
                .filterByParamCount(2)
                .filterByParamTypes(
                    Int::class.javaPrimitiveType,
                    Configuration::class.java
                )
                .toList()
                .firstOrNull()
        }.getOrNull()
    }

    private fun handleRelaunchDecision(param: XC_MethodHook.MethodHookParam, fromPolicy: Boolean) {
        val changes = param.args.getOrNull(0) as? Int ?: return

        // 强制重建登记优先于一切：原结果为 false 也要改成 true。
        // 现场日志证明迁移时原结果根本不为 true（微信声明处理了大部分
        // 配置位），只放开抑制等于什么都不做，必须主动要求 relaunch。
        // 没有登记时走快路径，不给绝大多数调用加反射开销。
        if (forceRelaunchTaskIds.isNotEmpty()) {
            val record = activityRecordOf(param, fromPolicy)
            val forceTaskId = record?.let { taskIdOf(it) } ?: -1
            if (forceTaskId > 0 && forceRelaunchTaskIds.remove(forceTaskId)) {
                XLog.i(
                    "$TAG: pkg=${record?.let { packageNameOf(it, null) }} " +
                        "display=${record?.let { displayIdOf(it) }} task=$forceTaskId " +
                        "changes=0x${changes.toString(16)}" +
                        "(${ReloadSuppressionPolicy.decode(changes)}) " +
                        "original=${param.result} decision=force-relaunch " +
                        "reason=ime-used-cross-display"
                )
                param.result = true
                return
            }
        }

        // 只在原生判定要 relaunch 时干预；原结果为 false 时什么都不改，
        // 也不打日志（那是绝大多数调用）。
        if (param.result != true) return

        val activityRecord = activityRecordOf(param, fromPolicy) ?: return

        val displayId = displayIdOf(activityRecord)
        val managed = displayId > Display.DEFAULT_DISPLAY &&
            FreeformManager.isManagedDisplay(displayId)
        val taskId = taskIdOf(activityRecord)
        val tracked = taskId > 0 && trackedTaskIds.contains(taskId)
        if (!managed && !tracked) return

        // 小窗（受管虚拟屏）上抑制尺寸类 relaunch 的根因（微信大图页）：
        // ChattingUI 只声明了 configChanges="keyboardHidden|orientation|screenSize"，
        // 打开半透明的 ImageGalleryUI 时系统在同一 task 内创建 TaskFragment
        // 并下发配置变化，处理不了的那部分位会让 ChattingUI 被整体 relaunch
        // （销毁+重建），重建空档里虚拟屏没有稳定内容，表现为闪一下像刷新。
        // 但无条件抑制会把键盘显隐等敏感位也吞掉：Android 16 QPR2 上小窗内
        // 第一次调软键盘后输入法再也唤不出来（放大主屏也然，须锁屏触发
        // 配置变更才恢复）。所以按 unhandled 变化位收窄，见
        // ReloadSuppressionPolicy。
        //
        // tracked 迁移窗优先于 managed：任务刚搬进虚拟屏时 displayId 可能
        // 已经是受管屏，但这次变更是迁移带出来的显示能力位差异，按迁移
        // 规则判才不会在展开/收起瞬间 relaunch；keyboardHidden 在迁移
        // 规则里同样放行，不影响输入法。
        val path = if (tracked) {
            ReloadSuppressionPolicy.Path.TRACKED
        } else {
            ReloadSuppressionPolicy.Path.MANAGED
        }

        val info = runCatching {
            XposedHelpers.getObjectField(activityRecord, "info").cast<ActivityInfo>()
        }.getOrNull()
        val handled = handledConfigMask(info)
        val decision = ReloadSuppressionPolicy.decide(changes, handled, path)

        // 判别日志：原结果为 true 且命中受管屏/tracked 时一行打全。
        // QPR2 真机第一次调键盘时看这行，就能确认是哪一位在变、
        // 是被抑制还是放行，不用再猜一轮。
        XLog.i(
            "$TAG: pkg=${packageNameOf(activityRecord, info)} display=$displayId " +
                "task=$taskId path=${path.name.lowercase()} managed=$managed tracked=$tracked " +
                "changes=0x${changes.toString(16)}(${ReloadSuppressionPolicy.decode(changes)}) " +
                "handled=0x${handled.toString(16)} " +
                "unhandled=0x${decision.unhandled.toString(16)}" +
                "(${ReloadSuppressionPolicy.decode(decision.unhandled)}) " +
                "decision=${if (decision.suppress) "suppress" else "pass"} " +
                "reason=${decision.reason}"
        )

        if (!decision.suppress) return

        if (managed && info != null) {
            // 只在真正抑制受管小窗重载时才放开 resize；ActivityInfo 是
            // 共享的，每次调用都改会把默认屏上的同一 Activity 也改掉。
            runCatching { XposedHelpers.setIntField(info, "resizeMode", 2) }
        }
        param.result = false
    }

    private fun activityRecordOf(
        param: XC_MethodHook.MethodHookParam,
        fromPolicy: Boolean
    ): Any? = if (fromPolicy) {
        // policy 对象上 ActivityRecord 在 mActivityRecord 字段里。
        runCatching { XposedHelpers.getObjectField(param.thisObject, "mActivityRecord") }
            .getOrNull()
    } else {
        param.thisObject
    }

    /** Activity 已声明处理的配置掩码：优先 getRealConfigChanged，回退字段。 */
    private fun handledConfigMask(info: ActivityInfo?): Int {
        info ?: return 0
        return runCatching {
            XposedHelpers.callMethod(info, "getRealConfigChanged") as Int
        }.getOrElse { info.configChanges }
    }

    private fun packageNameOf(activityRecord: Any, info: ActivityInfo?): String {
        info?.packageName?.let { return it }
        return runCatching {
            XposedHelpers.getObjectField(activityRecord, "packageName") as? String
        }.getOrNull() ?: "unknown"
    }

    private fun taskIdOf(activityRecord: Any): Int {
        return runCatching {
            val task = XposedHelpers.callMethod(activityRecord, "getTask") ?: return -1
            XposedHelpers.getIntField(task, "mTaskId")
        }.getOrDefault(-1)
    }

    private fun displayIdOf(activityRecord: Any): Int {
        return runCatching {
            XposedHelpers.callMethod(activityRecord, "getDisplayId") as Int
        }.getOrElse {
            runCatching {
                val task = XposedHelpers.callMethod(activityRecord, "getTask")
                val dc = XposedHelpers.callMethod(task, "getDisplayContent")
                XposedHelpers.getIntField(dc, "mDisplayId")
            }.getOrDefault(-1)
        }
    }
}
