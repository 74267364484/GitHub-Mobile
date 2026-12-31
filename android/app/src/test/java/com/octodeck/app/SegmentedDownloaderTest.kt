package com.octodeck.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentedDownloaderTest {

    @Test
    fun parsesContentRangeTotal() {
        assertEquals(1234L, SegmentedDownloader.parseContentRange("bytes 0-0/1234"))
        assertEquals(1L, SegmentedDownloader.parseContentRange("bytes 0-0/1"))
        assertNull(SegmentedDownloader.parseContentRange("bytes 0-0/*"))
        assertNull(SegmentedDownloader.parseContentRange(null))
        assertNull(SegmentedDownloader.parseContentRange("invalid"))
    }

    @Test
    fun parsesFullContentRangeWindow() {
        val range = SegmentedDownloader.parseContentRangeFull("bytes 100-199/1000")
        assertEquals(100L, range?.start)
        assertEquals(199L, range?.end)
        assertEquals(1000L, range?.total)

        val unknownTotal = SegmentedDownloader.parseContentRangeFull("bytes 0-9/*")
        assertEquals(0L, unknownTotal?.start)
        assertEquals(9L, unknownTotal?.end)
        assertNull(unknownTotal?.total)
    }

    @Test
    fun rejectsMalformedContentRange() {
        assertNull(SegmentedDownloader.parseContentRangeFull("bytes 200-100/1000"))
        assertNull(SegmentedDownloader.parseContentRangeFull("bytes=0-100/1000"))
        assertNull(SegmentedDownloader.parseContentRangeFull("100-200/1000"))
        assertNull(SegmentedDownloader.parseContentRangeFull(""))
    }

    @Test
    fun planCoversWholeFileWithoutGaps() {
        val total = 10_000_000L
        val plan = SegmentedDownloader.plan(total, 4)
        assertTrue(plan.isNotEmpty())
        assertEquals(0L, plan.first().start)
        assertEquals(total - 1, plan.last().end)
        for (i in 1 until plan.size) {
            assertEquals(plan[i - 1].end + 1, plan[i].start)
        }
        assertEquals(total, plan.sumOf { it.end - it.start + 1 })
    }

    @Test
    fun planRespectsMinimumSegmentSize() {
        // 512 KB minimum per segment: a 2.5 MB file can only be split 5 ways.
        val plan = SegmentedDownloader.plan(2_500_000L, 16)
        assertTrue(plan.size <= 5)
        assertTrue(plan.all { it.end >= it.start })
        assertTrue(plan.dropLast(1).all { it.end - it.start + 1 >= 512L * 1024 })
    }

    @Test
    fun planHandlesSmallAndInvalidTotals() {
        assertTrue(SegmentedDownloader.plan(0, 4).isEmpty())
        assertEquals(1, SegmentedDownloader.plan(10, 8).size)
        assertEquals(8, SegmentedDownloader.plan(100_000_000L, 8).size)
    }
}
