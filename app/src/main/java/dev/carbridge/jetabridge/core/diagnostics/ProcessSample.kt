package dev.carbridge.jetabridge.core.diagnostics

/** Cumulative process CPU time and current allocations. No blocking system memory queries. */
internal fun processSample(): String {
    val runtime = Runtime.getRuntime()
    val heap = (runtime.totalMemory() - runtime.freeMemory()) / 1024
    return "elapsedMs=${android.os.SystemClock.elapsedRealtime()} cpuMs=${android.os.Process.getElapsedCpuTime()} " +
        "javaKiB=$heap nativeKiB=${android.os.Debug.getNativeHeapAllocatedSize() / 1024}"
}
