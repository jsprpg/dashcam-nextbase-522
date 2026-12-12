package com.dashsync.nb522

import com.dashsync.nb522.core.Channel
import com.dashsync.nb522.core.FileNameParser
import com.dashsync.nb522.core.TimedClip
import com.dashsync.nb522.core.TripBuilder
import com.dashsync.nb522.gps.NmeaExtractor
import com.dashsync.nb522.mega.MegaCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.time.LocalDateTime
import java.time.ZoneOffset

class FileNameParserTest {
    private val utc = ZoneOffset.UTC
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int) =
        LocalDateTime.of(y, mo, d, h, mi, s).toInstant(utc).toEpochMilli()

    @Test fun nextbaseSeries2() {
        val p = FileNameParser.parse("200815_142301_037_FH.MP4", utc)
        assertEquals(ms(2020, 8, 15, 14, 23, 1), p.startMs)
        assertEquals(Channel.FRONT, p.channel)
        assertEquals(Channel.REAR, FileNameParser.parseChannel("200815_142301_038_RH.MP4"))
    }

    @Test fun oldNextbase() {
        val p = FileNameParser.parse("FILE170101-120000F.MP4", utc)
        assertEquals(ms(2017, 1, 1, 12, 0, 0), p.startMs)
        assertEquals(Channel.FRONT, p.channel)
    }

    @Test fun novatek() {
        assertEquals(ms(2020, 8, 15, 14, 23, 1), FileNameParser.parseStart("2020_0815_142301_001.MP4", utc))
    }

    @Test fun invalid() {
        assertNull(FileNameParser.parseStart("video.mp4", utc))
        assertEquals(Channel.UNKNOWN, FileNameParser.parseChannel("video.mp4"))
    }

    @Test fun protectedPaths() {
        assert(FileNameParser.isProtectedPath("/DCIM/Protected/x.MP4"))
        assert(FileNameParser.isProtectedPath("A:\\CARDV\\EVENT\\x.MP4"))
        assert(!FileNameParser.isProtectedPath("/DCIM/Movie/x.MP4"))
    }
}

class TripBuilderTest {
    data class C(override val name: String, override val startTimeMs: Long, override val channel: Channel = Channel.FRONT,
                 override val durationMs: Long? = null) : TimedClip

    @Test fun splitsOnGaps() {
        val min = 60_000L
        val clips = listOf(
            C("a", 0), C("b", min), C("c", 2 * min),            // trajet 1 : 0 → 3 min
            C("d", 20 * min), C("e", 21 * min),                  // trajet 2 après 17 min de pause
            C("r", 0, Channel.REAR),                             // caméra arrière : trajet séparé
        )
        val trips = TripBuilder.build(clips, min, 5 * min)
        val front = trips.filter { it.channel == Channel.FRONT }.sortedBy { it.startMs }
        assertEquals(2, front.size)
        assertEquals(listOf("a", "b", "c"), front[0].clips.map { it.name })
        assertEquals(3 * min, front[0].endMs)
        assertEquals(listOf("d", "e"), front[1].clips.map { it.name })
        assertEquals(1, trips.count { it.channel == Channel.REAR })
    }

    @Test fun locate() {
        val min = 60_000L
        val trip = TripBuilder.build(listOf(C("a", 0), C("b", min), C("c", 3 * min)), min, 5 * min).single()
        assertEquals(0 to 30_000L, TripBuilder.locate(trip, 30_000, min))
        assertEquals(1 to 15_000L, TripBuilder.locate(trip, min + 15_000, min))
        assertEquals(2 to 0L, TripBuilder.locate(trip, 2 * min + 30_000, min)) // dans le trou -> clip suivant
    }
}

class NmeaTest {
    @Test fun parsesRmcInBinaryNoise() {
        val noise = ByteArray(5000) { (it * 31).toByte() }
        val nmea = "\$GPRMC,142301.500,A,5130.1234,N,00007.5678,W,30.0,90.0,150820,,,A*6C\r\n".toByteArray()
        val data = noise + nmea + noise + nmea // doublon fusionné
        val pts = NmeaExtractor.extract(ByteArrayInputStream(data))
        assertEquals(1, pts.size)
        val p = pts[0]
        assertEquals(51.0 + 30.1234 / 60, p.lat, 1e-9)
        assertEquals(-(7.5678 / 60), p.lon, 1e-9)
        assertEquals(55.56f, p.speedKmh, 0.01f)
        assertEquals(LocalDateTime.of(2020, 8, 15, 14, 23, 1, 500_000_000).toInstant(ZoneOffset.UTC).toEpochMilli(), p.timeMs)
    }

    @Test fun ignoresInvalidFix() {
        assertNull(NmeaExtractor.parseRmc("GPRMC,142301,V,,,,,,,150820,,,N"))
    }
}

class MegaCryptoTest {
    @Test fun chunkLayout() {
        val c = MegaCrypto.chunks(10L * 1024 * 1024)
        assertEquals(0L to 0x20000, c[0])
        assertEquals(0x20000L to 0x40000, c[1])
        assertEquals(10L * 1024 * 1024, c.sumOf { it.second.toLong() })
        assert(c.all { it.second <= 0x100000 })
        assertEquals(listOf(0L to 5), MegaCrypto.chunks(5))
    }

    @Test fun ctrSeekMatchesSequential() {
        val key = MegaCrypto.randomBytes(16)
        val nonce = MegaCrypto.randomBytes(8)
        val plain = MegaCrypto.randomBytes(100_000)
        val enc = MegaCrypto.ctrCipher(key, nonce, 0, encrypt = true).doFinal(plain)
        for (pos in listOf(0L, 1L, 15L, 16L, 17L, 12_345L, 99_999L)) {
            val part = MegaCrypto.ctrCipher(key, nonce, pos).doFinal(enc.copyOfRange(pos.toInt(), enc.size))
            assertArrayEquals(plain.copyOfRange(pos.toInt(), plain.size), part)
        }
    }

    @Test fun chunkMacEqualsBlockwiseCbcMac() {
        val key = MegaCrypto.randomBytes(16)
        val nonce = MegaCrypto.randomBytes(8)
        val data = MegaCrypto.randomBytes(1000)
        var mac = nonce + nonce
        MegaCrypto.padTo(data, 16).toList().chunked(16).forEach { block ->
            mac = MegaCrypto.ecbEncrypt(key, MegaCrypto.xor(mac, block.toByteArray()))
        }
        assertArrayEquals(mac, MegaCrypto.chunkMac(key, nonce, data, data.size))
    }

    @Test fun attributesRoundTrip() {
        val key = MegaCrypto.randomBytes(16)
        val enc = MegaCrypto.encryptAttributes("{\"n\":\"200815_142301_037_FH.MP4\"}", key)
        assertEquals("{\"n\":\"200815_142301_037_FH.MP4\"}", MegaCrypto.decryptAttributes(enc, key))
        assertNull(MegaCrypto.decryptAttributes(enc, MegaCrypto.randomBytes(16)))
    }

    @Test fun pbkdf2Sha512KnownVector() {
        // RFC 6070-style vecteur pour PBKDF2-HMAC-SHA512 ("password", "salt", 1 itération)
        val dk = MegaCrypto.pbkdf2Sha512("password".toByteArray(), "salt".toByteArray(), 1, 64)
        assertEquals(
            "867f70cf1ade02cff3752599a3a53dc4af34c7a669815ae5d513554e1c8cf252" +
                "c02d470a285a0501bad999bfe943c08f050235d7d68b1da55e63f73b60a57fce",
            dk.joinToString("") { "%02x".format(it) },
        )
        // Cohérence avec l'implémentation JCE
        val f = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
        val ref = f.generateSecret(javax.crypto.spec.PBEKeySpec("motdepasse".toCharArray(), "sel-sel-sel".toByteArray(), 1000, 256)).encoded
        assertArrayEquals(ref, MegaCrypto.pbkdf2Sha512("motdepasse".toByteArray(), "sel-sel-sel".toByteArray(), 1000, 32))
    }

    @Test fun mpiParsing() {
        val v = java.math.BigInteger("123456789abcdef", 16)
        val bytes = v.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        val mpi = byteArrayOf((v.bitLength() shr 8).toByte(), v.bitLength().toByte()) + bytes
        assertEquals(v, MegaCrypto.readMpis(mpi, 1)[0])
        assertNotNull(MegaCrypto.b64e(bytes))
    }
}
