package com.braycep.mhyscanner

import java.util.concurrent.CopyOnWriteArrayList

object ScannerState {
    @Volatile var screenScanning: Boolean = false
        private set
    @Volatile var liveScanning: Boolean = false
        private set
    @Volatile var status: String = "待机"
        private set
    @Volatile var liveLabel: String = ""
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    val scanning: Boolean get() = screenScanning || liveScanning

    fun update(
        screen: Boolean = screenScanning,
        live: Boolean = liveScanning,
        newStatus: String = status,
        newLiveLabel: String = liveLabel
    ) {
        screenScanning = screen
        liveScanning = live
        status = newStatus
        liveLabel = newLiveLabel
        listeners.forEach { runCatching { it() } }
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }
}
