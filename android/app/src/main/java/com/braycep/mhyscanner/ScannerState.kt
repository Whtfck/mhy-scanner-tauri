package com.braycep.mhyscanner

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 每流程独立状态：flowId="screen" 为屏幕扫码，其余为直播行 id。
 * 状态只放短值（不超过 4 字），详情走通知（notify）。
 */
object ScannerState {
    data class FlowInfo(
        @Volatile var status: String = "未开始",
        @Volatile var running: Boolean = false,
        @Volatile var rowNo: Int = 0
    )

    data class Notice(val text: String, val type: String)

    const val SCREEN = "screen"

    private val flows = ConcurrentHashMap<String, FlowInfo>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val noticeListeners = CopyOnWriteArrayList<(Notice) -> Unit>()

    fun flow(flowId: String): FlowInfo = flows.getOrPut(flowId) { FlowInfo() }

    fun statusOf(flowId: String): String = flows[flowId]?.status ?: "未开始"

    fun isRunning(flowId: String): Boolean = flows[flowId]?.running == true

    val screenScanning: Boolean get() = isRunning(SCREEN)

    val liveScanning: Boolean
        get() = flows.entries.any { it.key != SCREEN && it.value.running }

    val scanning: Boolean get() = flows.values.any { it.running }

    val runningLiveCount: Int
        get() = flows.entries.count { it.key != SCREEN && it.value.running }

    val status: String
        get() = when {
            screenScanning && liveScanning -> "屏幕+直播"
            screenScanning -> "屏幕监视"
            liveScanning -> "直播监视"
            else -> flows[SCREEN]?.status?.takeIf { it != "未开始" } ?: "未开始"
        }

    val liveLabel: String
        get() = flows.entries
            .filter { it.key != SCREEN && it.value.running }
            .sortedBy { it.value.rowNo }
            .joinToString("、") { "直播行${it.value.rowNo}" }

    fun setFlow(
        flowId: String,
        status: String? = null,
        running: Boolean? = null,
        rowNo: Int? = null
    ) {
        val info = flow(flowId)
        if (status != null) info.status = status
        if (running != null) info.running = running
        if (rowNo != null) info.rowNo = rowNo
        listeners.forEach { runCatching { it() } }
    }

    fun runningLiveFlows(): List<Pair<String, Int>> = flows.entries
        .filter { it.key != SCREEN && it.value.running }
        .map { it.key to it.value.rowNo }
        .sortedBy { it.second }

    fun removeFlow(flowId: String) {
        flows.remove(flowId)
        listeners.forEach { runCatching { it() } }
    }

    /** 顶部通知：前台由主界面渲染堆叠条，后台由服务发系统通知/Toast 兜底 */
    fun notify(text: String, type: String = "info") {
        val notice = Notice(text, type)
        noticeListeners.forEach { runCatching { it(notice) } }
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    fun addNoticeListener(listener: (Notice) -> Unit) {
        noticeListeners += listener
    }

    fun removeNoticeListener(listener: (Notice) -> Unit) {
        noticeListeners -= listener
    }
}
