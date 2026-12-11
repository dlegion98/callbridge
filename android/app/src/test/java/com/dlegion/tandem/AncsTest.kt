package com.dlegion.tandem

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AncsTest {
    private fun attr(id: Int, v: String): ByteArray {
        val b = v.toByteArray()
        return byteArrayOf(id.toByte(), (b.size and 0xff).toByte(), (b.size shr 8).toByte()) + b
    }

    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    @Test fun parsesNotificationSource() {
        val s = Ancs.parseSource(byteArrayOf(0, (0x08 or 0x10 or 0x04).toByte(), 1, 1) + le32(3_000_000_001))!!
        assertEquals(0, s.event)
        assertEquals(3_000_000_001L, s.uid)
        assertEquals("incoming_call", s.category)
        assertTrue(s.positive && s.negative && s.preexisting)
    }

    @Test fun joinsSplitReplies() {
        val reply = byteArrayOf(0) + le32(42) + attr(0, "net.whatsapp.WhatsApp") + attr(1, "Mum") + attr(2, "") +
            attr(3, "Dinner at 7? 🍝") + attr(5, "20261211T083500") + attr(6, "Reply") + attr(7, "Clear")
        val app = byteArrayOf(1) + "net.whatsapp.WhatsApp".toByteArray() + byteArrayOf(0) + attr(0, "WhatsApp")
        val a = Ancs.Assembler()
        val out = a.feed(reply.copyOfRange(0, 9)) + a.feed(reply.copyOfRange(9, 30)) +
            a.feed(reply.copyOfRange(30, reply.size) + app.copyOfRange(0, 4)) + a.feed(app.copyOfRange(4, app.size))
        assertEquals(2, out.size)
        val n = out[0] as Ancs.Reply.Notification
        assertEquals(42L, n.uid)
        assertEquals("Mum", n.attrs[1])
        assertEquals("Dinner at 7? 🍝", n.attrs[3])
        assertEquals(Ancs.Reply.App("net.whatsapp.WhatsApp", "WhatsApp"), out[1])
        assertNotNull(Ancs.parseDate(n.attrs[5]!!))
    }

    @Test fun encodesCommands() {
        val req = Ancs.getNotificationAttributes(42)
        assertArrayEquals(byteArrayOf(0) + le32(42), req.copyOfRange(0, 5))
        assertEquals(5 + 7 + 3 * 2, req.size) // 7 attribute ids, 3 of them with a 2-byte max length
        assertArrayEquals(byteArrayOf(2) + le32(42) + byteArrayOf(1), Ancs.performAction(42, false))
    }
}

class AmsTest {
    private fun upd(entity: Int, attr: Int, v: String) = byteArrayOf(entity.toByte(), attr.toByte(), 0) + v.toByteArray()

    @Test fun buildsNowPlaying() {
        var s = Ams.State()
        s = Ams.apply(s, upd(0, 0, "Spotify"))
        s = Ams.apply(s, upd(0, 1, "1,1.0,42.5"))
        s = Ams.apply(s, upd(2, 0, "Stormzy"))
        s = Ams.apply(s, upd(2, 2, "Vossi Bop"))
        s = Ams.apply(s, upd(2, 3, "196.3"))
        val np = s.toNowPlaying()!!
        assertEquals("Spotify", np.player)
        assertEquals("Vossi Bop", np.title)
        assertEquals("Stormzy", np.artist)
        assertTrue(np.playing)
        assertEquals(42.5, np.elapsedSec, 0.01)
        assertEquals(196.3, np.durationSec, 0.01)
    }

    @Test fun pausedAndEmpty() {
        assertEquals(null, Ams.State().toNowPlaying())
        val np = Ams.apply(Ams.apply(Ams.State(), upd(2, 2, "Song")), upd(0, 1, "0,0.0,10")).toNowPlaying()!!
        assertTrue(!np.playing)
    }
}
