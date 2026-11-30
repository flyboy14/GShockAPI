package org.avmedia.gshockapi.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * This fork's LifeLog decoder ([H5600LifeLog]) on upstream's complete recording
 * (h5600_lifelog_2026-10-28.txt): with one checksum per 512 data bytes every frame sits exactly
 * where the announcements say. Dropping 2 bytes per notification (the old rule) placed none.
 */
class H5600LifeLogStreamTest {
    private fun recorded(): Pair<List<ByteArray>, LinkedHashMap<Int, Int>> {
        val lines = javaClass.getResourceAsStream("/h5600_lifelog_2026-10-28.txt")!!.bufferedReader().readLines()
        val convoy = mutableListOf<ByteArray>()
        val announced = LinkedHashMap<Int, Int>()
        for (line in lines) {
            val p = line.trim().split(" ")
            when (p[0]) {
                "A" -> announced[p[1].toInt(16)] = p[2].toInt()
                "N" -> convoy += p[1].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            }
        }
        return convoy to announced
    }

    @Test fun everyFrameIsWhereTheAnnouncementsSay() {
        val (convoy, announced) = recorded()
        val s = H5600LifeLog.stream(convoy, announced)
        assertEquals(announced.values.sum(), s.size)
        var off = announced.getValue(0)
        for ((tag, len) in announced.entries.drop(1)) {
            assertEquals("tag at $off", tag, s[off].toInt() and 0xFF)
            assertEquals("length of 0x%02x".format(tag), len, ByteBuffer.wrap(s, off + 1, 4).order(ByteOrder.LITTLE_ENDIAN).int)
            off += len
        }
    }

    @Test fun decodesTheRecordedDay() {
        val (convoy, announced) = recorded()
        val r = H5600LifeLog.decode(convoy, announced)
        assertNotNull(r)
        assertEquals(5353, r!!.headerSteps) // upstream's decoder and the watch agree on 5353
        assertTrue(r.slots.isNotEmpty())
    }
}
