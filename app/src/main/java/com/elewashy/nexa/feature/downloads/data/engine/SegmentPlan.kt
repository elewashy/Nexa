package com.elewashy.nexa.feature.downloads.data.engine

/**
 * Fixed disjoint ranges avoid per-buffer splitting locks and unbounded request churn.
 *
 * Segment counts are chosen to keep each connection busy for roughly
 * [TARGET_SEGMENT_BYTES] while bounding the number of parallel connections to
 * [MAX_SEGMENTS]. Measured on a per-connection-throttled server, moving a 32 MiB
 * transfer from 4 to 8 ranges roughly doubled aggregate throughput; larger
 * ranges do not reduce total bytes and avoid extra TCP/TLS handshakes on fast
 * links (fast single-stream sources never reach this planner).
 */
object SegmentPlan {
    const val MAX_SEGMENTS = 8
    const val TARGET_SEGMENT_BYTES = 4L * 1024 * 1024
    const val MIN_SPLIT_BYTES = 1L * 1024 * 1024

    fun segmentCount(totalSize: Long, maxSegments: Int = MAX_SEGMENTS): Int {
        require(totalSize > 0)
        val cap = maxSegments.coerceIn(1, MAX_SEGMENTS)
        if (totalSize < MIN_SPLIT_BYTES || cap == 1) return 1
        val target = (totalSize + TARGET_SEGMENT_BYTES - 1) / TARGET_SEGMENT_BYTES
        return target.coerceIn(2L, cap.toLong()).toInt()
    }

    fun createSegments(
        totalSize: Long,
        startOffset: Long = 0L,
        startId: Int = 0,
        maxSegments: Int = MAX_SEGMENTS,
    ): List<DownloadSegment> {
        require(totalSize > 0)
        val count = segmentCount(totalSize, maxSegments)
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
