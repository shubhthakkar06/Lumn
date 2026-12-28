package com.example.musicapp.data.network

import java.util.concurrent.ConcurrentLinkedDeque
import kotlin.math.ceil

/**
 * Lightweight latency and failure telemetry across search, stream resolution, first-byte, playback ready,
 * and download pipelines. Zero external dependencies so :core benchmarks and Android builds share one schema.
 */
object LatencyTelemetry {

    data class ProviderEvent(
        val provider: String,
        val operation: String,
        val target: String,
        val elapsedMs: Long,
        val httpStatus: Int? = null,
        val success: Boolean,
        val itemCount: Int = 0,
        val errorReason: String? = null,
        val atMs: Long = System.currentTimeMillis()
    )

    data class StageEvent(
        val stage: String,
        val target: String,
        val elapsedMs: Long,
        val detail: String = "",
        val atMs: Long = System.currentTimeMillis()
    )

    private const val MAX_EVENTS = 1000
    private val providerEvents = ConcurrentLinkedDeque<ProviderEvent>()
    private val stageEvents = ConcurrentLinkedDeque<StageEvent>()

    @Volatile
    var logger: ((String) -> Unit)? = null

    fun recordProvider(event: ProviderEvent) {
        providerEvents.addLast(event)
        while (providerEvents.size > MAX_EVENTS) providerEvents.pollFirst()
        logger?.invoke(
            "[${event.operation}] provider=${event.provider} ok=${event.success} " +
                "ms=${event.elapsedMs} http=${event.httpStatus ?: "-"} items=${event.itemCount} " +
                "target=\"${event.target}\" err=${event.errorReason ?: "-"}"
        )
    }

    fun recordStage(stage: String, target: String, elapsedMs: Long, detail: String = "") {
        val event = StageEvent(stage = stage, target = target, elapsedMs = elapsedMs, detail = detail)
        stageEvents.addLast(event)
        while (stageEvents.size > MAX_EVENTS) stageEvents.pollFirst()
        logger?.invoke("[stage:$stage] ms=$elapsedMs target=\"$target\" $detail".trim())
    }

    fun snapshotProviderEvents(): List<ProviderEvent> = providerEvents.toList()

    fun snapshotStageEvents(): List<StageEvent> = stageEvents.toList()

    fun clear() {
        providerEvents.clear()
        stageEvents.clear()
    }

    fun percentile(valuesMs: List<Long>, p: Double): Long {
        if (valuesMs.isEmpty()) return 0L
        val sorted = valuesMs.sorted()
        val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }
}
