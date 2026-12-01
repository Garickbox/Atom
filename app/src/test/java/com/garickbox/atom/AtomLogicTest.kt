package com.garickbox.atom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomLogicTest {

    @Test
    fun `parseQrWifi parses standard Atom QR payload`() {
        val creds = WifiNetworkConnector.parseQrWifi("WIFI:T:WPA;S:DIRECT-xy-Atom;P:secret123;IP:192.168.49.1;;")
        assertNotNull(creds)
        assertEquals("DIRECT-xy-Atom", creds!!.ssid)
        assertEquals("secret123", creds.passphrase)
        assertEquals("192.168.49.1", creds.ip)
    }

    @Test
    fun `formatQrWifi and parseQrWifi roundtrip escaped delimiters`() {
        val raw = WifiNetworkConnector.formatQrWifi("My;Net:1\\2", "p;a:s\\s,1", "192.168.43.1")
        val creds = WifiNetworkConnector.parseQrWifi(raw)
        assertNotNull(creds)
        assertEquals("My;Net:1\\2", creds!!.ssid)
        assertEquals("p;a:s\\s,1", creds.passphrase)
        assertEquals("192.168.43.1", creds.ip)
    }

    @Test
    fun `parseQrWifi handles missing T field and rejects invalid input`() {
        val withoutType = WifiNetworkConnector.parseQrWifi("WIFI:S:AtomSpot;P:12345678;IP:192.168.49.1;;")
        assertNotNull(withoutType)
        assertEquals("AtomSpot", withoutType!!.ssid)
        assertEquals("12345678", withoutType.passphrase)

        assertNull(WifiNetworkConnector.parseQrWifi("https://example.com"))
        assertNull(WifiNetworkConnector.parseQrWifi("WIFI:T:WPA;S:;P:123;IP:192.168.49.1;;"))
        assertNull(WifiNetworkConnector.parseQrWifi("WIFI:T:WPA;S:Atom;P:123;;"))
    }

    @Test
    fun `humanDeclineReason maps protocol codes accurately`() {
        assertTrue(SenderHandshake.humanDeclineReason("busy").contains("занят"))
        assertTrue(SenderHandshake.humanDeclineReason("no_space").contains("места"))
        assertTrue(SenderHandshake.humanDeclineReason("tid_conflict").contains("Конфликт"))
        assertTrue(SenderHandshake.humanDeclineReason("bad_size").contains("размер"))
        assertTrue(SenderHandshake.humanDeclineReason("declined").contains("отклонил"))
        assertTrue(SenderHandshake.humanDeclineReason("timeout").contains("Нет ответа"))
        assertEquals("Ошибка передачи", SenderHandshake.humanDeclineReason("unexpected"))
    }

    @Test
    fun `AtomFormat formats bytes speed eta ago and plurals`() {
        assertEquals("0 Б", AtomFormat.bytes(-5))
        assertEquals("512 Б", AtomFormat.bytes(512))
        assertEquals("1.5 КБ", AtomFormat.bytes(1536))
        assertEquals("2.0 МБ", AtomFormat.bytes(2L * 1024 * 1024))
        assertEquals("1.0 ГБ", AtomFormat.bytes(1024L * 1024 * 1024))

        assertEquals("…", AtomFormat.speed(0))
        assertEquals("500 КБ/с", AtomFormat.speed(500L * 1024))
        assertEquals("10.0 МБ/с", AtomFormat.speed(10L * 1024 * 1024))

        assertEquals("0:10", AtomFormat.eta(500, 1500, 100))
        assertEquals("1:01:05", AtomFormat.eta(0, 3665, 1))
        assertEquals("…", AtomFormat.eta(100, 100, 50))

        val now = 10_000_000L
        assertEquals("сейчас", AtomFormat.ago(now - 5_000L, now))
        assertEquals("45 сек назад", AtomFormat.ago(now - 45_000L, now))
        assertEquals("3 мин назад", AtomFormat.ago(now - 180_000L, now))

        assertEquals("файлов", AtomFormat.pluralFiles(0))
        assertEquals("файл", AtomFormat.pluralFiles(1))
        assertEquals("файла", AtomFormat.pluralFiles(2))
        assertEquals("файлов", AtomFormat.pluralFiles(11))
        assertEquals("файл", AtomFormat.pluralFiles(21))
    }
}
