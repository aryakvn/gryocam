package com.gyrocam.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class SegmentLogTest {
    private val ms = 1_000_000L
    private val t0 = 5_000 * ms

    @Test
    fun writesJoinedCsvAndCompleteJson() {
        val json = ByteArrayOutputStream()
        val csv = ByteArrayOutputStream()
        val log = SegmentLog(json, csv, "{\"format\":\"gyrocam-sensors\",\"version\":1}", 50, t0, t0)
        val gyro = floatArrayOf(0f, 0f, Math.toRadians(90.0).toFloat())

        log.frame(t0 + 5 * ms)                       // before the video started: not in the file
        log.started = true
        log.frame(t0 + 10 * ms)
        log.frame(t0 + 43 * ms)
        log.fix(Fix(t0 + 40 * ms, 52.123456, 21.654321, 12.5, 90, 4))
        assertTrue(log.sample(t0 + 12 * ms, 0.21f, 9.81f, 0.44f, gyro))
        assertTrue(!log.sample(t0 + 20 * ms, 0f, 0f, 0f, gyro))   // under the 20 ms (50 Hz) interval
        assertTrue(log.sample(t0 + 40 * ms, 0f, 0f, 0f, floatArrayOf(Float.NaN, Float.NaN, Float.NaN)))

        log.flush(t0 + 1000 * ms)                    // younger than LOG_LAG: nothing yet
        assertEquals(SegmentLog.CSV_HEAD + "\n", csv.toString())

        log.finish(1.234)
        val rows = csv.toString().trim().lines()
        assertEquals(3, rows.size)
        assertEquals("12,0,0.21,9.81,0.44,90,0,0,52.123456,21.654321,12.5,90", rows[1])
        assertEquals("40,0.033,0,0,0,,,,52.123456,21.654321,12.5,90", rows[2])

        val j = json.toString()
        assertTrue(j.startsWith("{\"format\":\"gyrocam-sensors\",\"version\":1,\n\"samples\":["))
        assertTrue(j.contains("{\"t\":40,\"ax\":0,\"ay\":0,\"az\":0,\"ra\":null,\"rb\":null,\"rg\":null}"))
        assertTrue(j.contains("\"frames\":[\n{\"t\":10,\"media_time\":0},\n{\"t\":43,\"media_time\":0.033}\n]"))
        assertTrue(j.contains("{\"t\":40,\"lat\":52.123456,\"lon\":21.654321,\"spd\":12.5,\"hdg\":90,\"acc\":4}"))
        assertTrue(j.contains("\"received_samples\":2"))
        assertTrue(j.trim().endsWith("\"duration_s\":1.23}"))
        assertEquals(j.count { it == '{' }, j.count { it == '}' })
        assertEquals(j.count { it == '[' }, j.count { it == ']' })
    }

    @Test
    fun r3() {
        assertEquals("9.81", SegmentLog.r3(9.8104))
        assertEquals("0", SegmentLog.r3(-0.0001))
        assertEquals("-1", SegmentLog.r3(-1.0))
        assertEquals("", SegmentLog.r3(Double.NaN))
    }
}
