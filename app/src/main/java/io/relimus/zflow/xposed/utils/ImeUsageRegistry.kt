package io.relimus.zflow.xposed.utils

import java.util.Collections

/**
 * 哪些任务已经建立过 IME 会话。
 *
 * 现场结论：IME 会话绑在先服务的那块屏上。任务跨屏迁移时 Activity 不重建，
 * 客户端 IME 状态就和系统错位，另一边点输入框键盘唤不出来（双向都成立，
 * 服务端重算目标救不回来，见 ImeRetrigger 注释）。所以跨屏迁移时：
 * 用过输入法的任务放开并强制重建一次，让会话在新屏重新绑定；
 * 没用过的保持抑制重载、迁移不闪。
 *
 * 登记时机：键盘真正显示时（HookImeInsetsBridge 观察到 IME 源可见），
 * 以及迁移前源屏 IME 目标正指向该任务时。登记后不主动过期——会话在
 * 进程存活期间一直存在，每次跨屏都要重建；任务移除时清掉。
 * taskId 解析不到时退回包名登记（同包多用户/分身可能误伤一次重建，
 * 代价只是一次闪烁，日志里会写明证据来源）。
 */
object ImeUsageRegistry {

    private val usedTaskIds = Collections.synchronizedSet(mutableSetOf<Int>())
    private val usedPackages = Collections.synchronizedSet(mutableSetOf<String>())

    fun markUsed(taskId: Int, packageName: String?) {
        if (taskId > 0) usedTaskIds.add(taskId)
        if (!packageName.isNullOrEmpty()) usedPackages.add(packageName)
    }

    /** 返回证据来源描述，未登记返回 null。 */
    fun evidence(taskId: Int, packageName: String?): String? = when {
        taskId > 0 && usedTaskIds.contains(taskId) -> "registry-task"
        !packageName.isNullOrEmpty() && usedPackages.contains(packageName) -> "registry-package"
        else -> null
    }

    fun clearTask(taskId: Int) {
        usedTaskIds.remove(taskId)
    }

    fun clearAll() {
        usedTaskIds.clear()
        usedPackages.clear()
    }
}
