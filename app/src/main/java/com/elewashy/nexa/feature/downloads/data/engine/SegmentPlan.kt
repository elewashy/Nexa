package com.elewashy.nexa.feature.downloads.data.engine

/** Fixed disjoint ranges avoid per-buffer splitting locks and unbounded request churn. */
object SegmentPlan {
    fun createSegments(totalSize: Long, startOffset: Long = 0L, startId: Int = 0): List<DownloadSegment> {
        require(totalSize > 0)
        val count = when {
            totalSize < 1024 * 1024 -> 1
            totalSize < 10 * 1024 * 1024 -> 2
            totalSize < 50 * 1024 * 1024 -> 4
            else -> 8
        }
        val size = totalSize / count
        return List(count) { index ->
            val start = startOffset + index * size
            val end = if (index == count - 1) startOffset + totalSize - 1 else start + size - 1
            DownloadSegment(startId + index, start, end)
        }
    }

    fun createSingleSegment(totalSize: Long, startOffset: Long = 0L, startId: Int = 0): List<DownloadSegment> =
        listOf(DownloadSegment(startId, startOffset, if (totalSize >= 0) startOffset + totalSize - 1 else Long.MAX_VALUE))
}
