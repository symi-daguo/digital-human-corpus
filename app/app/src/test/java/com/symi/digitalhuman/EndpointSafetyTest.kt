package com.symi.digitalhuman

import com.symi.digitalhuman.data.AppSettings
import com.symi.digitalhuman.data.TriggerMode
import com.symi.digitalhuman.sync.Endpoints
import com.symi.digitalhuman.sync.LinkEndpoint
import com.symi.digitalhuman.sync.MacClient
import java.io.File
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * 0.1.12 回归：全新安装未填 Mac 地址（BuildConfig.DEFAULT_MAC_HOST=""）时，
 * 切到设置页会并发触发 listIndustries / listSpeakers / listBackups / fetchSummary。
 * 此前 fetchSummary 把 Request.Builder.url() 写在 try 外、InsightsCard 又在主线程
 * LaunchedEffect 直接调用，抛 `IllegalArgumentException: Invalid URL host: ""` 直接杀进程，
 * 连带前台采集服务死亡并重启会话。
 *
 * 这里直接用真实 OkHttp 在 JVM 上跑所有公开网络方法，确保任何空/坏地址都只走受控降级。
 */
class EndpointSafetyTest {

    @Before
    fun setUp() {
        Endpoints.invalidate()
    }

    @After
    fun tearDown() {
        Endpoints.invalidate()
    }

    private fun settings(
        macIp: String = "",
        macPort: Int = 8766,
        token: String = "test-token",
        relay: String = "",
    ) = AppSettings(
        macIp = macIp,
        macPort = macPort,
        token = token,
        btMac = "",
        processMinuteOfDay = 1050,
        retentionDays = 7,
        maxStorageMb = 0,
        probeIntervalSec = 30,
        paused = false,
        triggerMode = TriggerMode.MANUAL,
        pinnedCertSha256 = "",
        realtimeUpload = true,
        realtimeIntervalMin = 15,
        relayAddress = relay,
        ownerName = "",
        tenantId = "",
    )

    @Test
    fun normalizeHostHandlesSchemesPortsAndIpv6() {
        assertEquals("", Endpoints.normalizeHost(""))
        assertEquals("", Endpoints.normalizeHost("   "))
        assertEquals("192.0.2.10", Endpoints.normalizeHost(" 192.0.2.10 "))
        assertEquals("192.0.2.10", Endpoints.normalizeHost("http://192.0.2.10:8766/"))
        assertEquals("example.com", Endpoints.normalizeHost("https://example.com/api/v1?x=1"))
        assertEquals("2001:db8::1", Endpoints.normalizeHost("[2001:db8::1]:8766"))
        assertEquals("2001:db8::1", Endpoints.normalizeHost("2001:db8::1"))
        assertEquals("", Endpoints.normalizeHost(":8766"))
    }

    @Test
    fun isValidHostRejectsEmptyAndMalformed() {
        assertFalse(Endpoints.isValidHost(""))
        assertFalse(Endpoints.isValidHost("   "))
        assertFalse(Endpoints.isValidHost("bad host"))
        assertFalse(Endpoints.isValidHost("a/b"))
        assertFalse(Endpoints.isValidHost("user@host"))
        assertTrue(Endpoints.isValidHost("192.0.2.10"))
        assertTrue(Endpoints.isValidHost("nas.local"))
        assertTrue(Endpoints.isValidHost("2001:db8::1"))
    }

    @Test
    fun relayRejectsBlankOrBadHostAndParsesIpv6() {
        assertNull(Endpoints.relay(settings(relay = "")))
        assertNull(Endpoints.relay(settings(relay = ":8766")))
        assertNull(Endpoints.relay(settings(relay = "bad host:8766")))
        assertNull(Endpoints.relay(settings(relay = "example.com:99999")))
        assertNull(Endpoints.relay(settings(relay = "example.com")))

        val r1 = Endpoints.relay(settings(relay = "relay.example.com:9443"))
        assertEquals(LinkEndpoint("relay.example.com", 9443, true), r1)
        val r2 = Endpoints.relay(settings(relay = "https://[2001:db8::1]:9443"))
        assertEquals(LinkEndpoint("2001:db8::1", 9443, true), r2)
    }

    @Test
    fun tcpAliveNeverTreatsBlankHostAsLocalhost() {
        // Java InetSocketAddress("", port) 默认解析到回环；必须直接返回 false 而不是连手机自己
        assertFalse(Endpoints.tcpAlive(LinkEndpoint("", 8766, false)))
        assertFalse(Endpoints.tcpAlive(LinkEndpoint("   ", 8766, false)))
        assertFalse(Endpoints.tcpAlive(LinkEndpoint("bad host", 8766, false)))
        assertFalse(Endpoints.tcpAlive(LinkEndpoint("192.0.2.10", 0, false)))
    }

    @Test
    fun urlBuilderProducesCanonicalUrlsAndControlledIOException() {
        val lan = MacClient(settings(macIp = "192.0.2.10", relay = ""))
        assertEquals(
            "https://192.0.2.10:8766/api/upload/1?device=a%20b&install=xyz",
            lan.url("/api/upload/1?device=a%20b&install=xyz"),
        )

        val pasted = MacClient(settings(macIp = "https://example.com/api/", relay = ""))
        assertEquals(
            "https://example.com:8766/api/health",
            pasted.url("/api/health"),
        )

        val v6 = MacClient(settings(macIp = "", relay = "[2001:db8::1]:8766", token = "tok"))
        assertEquals(
            "https://[2001:db8::1]:8766/api/agent/summary/2026-12-28",
            v6.url("/api/agent/summary/2026-12-28"),
        )

        val empty = MacClient(settings(macIp = "", relay = ""))
        try {
            empty.url("/api/agent/summary/2026-12-28")
            fail("空 host 必须抛出受控异常")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("服务端地址"))
        } catch (e: IllegalArgumentException) {
            fail("不允许泄漏 OkHttp IllegalArgumentException: ${e.message}")
        }
    }

    @Test
    fun blankHostNeverThrowsFromAnyPublicMacClientMethod() {
        val tmpDir = java.nio.file.Files.createTempDirectory("dh_endpoint_test").toFile()
        try {
            val wav = File(tmpDir, "sample.wav").apply { writeBytes(ByteArray(64) { 0 }) }
            val zip = File(tmpDir, "backup.zip").apply { writeBytes(ByteArray(64) { 1 }) }
            val dest = File(tmpDir, "out.zip")
            val c = MacClient(settings(macIp = "", relay = ""))

            assertNull(c.fetchSummary("2026-12-28"))   // 原崩溃点
            assertNull(c.listIndustries())
            assertNull(c.listSpeakers())
            assertNull(c.fetchReport("2026-12-28"))
            assertNull(c.fetchRelayHint())
            assertNull(c.capability())
            assertNull(c.fetchAppUpdateInfo(1))
            assertNull(c.postPhoneTelemetry("{}"))
            assertNull(c.talkReply("t1"))
            assertNull(c.downloadTalkAudio("/api/talk/audio/x.wav"))
            assertNull(c.talkAudio("t1", wav))

            assertFalse(c.uploadSegment(1L, 1L, 1000L, 1000L, 0.8f, wav))
            assertFalse(c.notifyUploadDone("2026-12-28").ok)
            assertFalse(c.registerVoiceprint(wav, "测试角色").first)
            assertFalse(c.setIndustry("smart_home").first)
            assertFalse(c.deleteSpeaker("测试角色").first)
            assertFalse(c.checkReachable().first)
            assertFalse(c.fetchCertFingerprint().first)
            assertFalse(c.triggerBackup().first)
            assertFalse(c.listBackups().first)
            assertFalse(c.downloadBackup("b.zip", dest).first)
            assertFalse(c.restoreBackup(zip).first)
            assertFalse(c.fetchTtsPreview().ok)
            assertFalse(c.markNow("2026-12-28", "12:00:00").first)
            assertFalse(c.talkStart("s1", "").let { it is MacClient.StartResult.Ok })
            assertFalse(c.talkEnd("t1", 100L))

            try {
                c.openApkDownload(0L).close()
                fail("空地址下载 APK 应抛受控 IOException")
            } catch (e: IOException) {
                // 预期：IOException 由 AppUpdater 的 catch (Exception) 捕获并提示重试
            } catch (e: IllegalArgumentException) {
                fail("openApkDownload 不得抛 IllegalArgumentException")
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun malformedHostsAlsoNeverThrow() {
        val tmpDir = java.nio.file.Files.createTempDirectory("dh_endpoint_bad").toFile()
        try {
            val wav = File(tmpDir, "s.wav").apply { writeBytes(ByteArray(64)) }
            val badHosts = listOf("", "   ", "http://", "https://", ":8766", "bad host", "host/path", "user@host")
            for (h in badHosts) {
                Endpoints.invalidate()
                val c = MacClient(settings(macIp = h, relay = ""))
                assertNull("host=<$h> fetchSummary 应返回 null", c.fetchSummary("2026-12-28"))
                assertNull("host=<$h> fetchReport 应返回 null", c.fetchReport("2026-12-28"))
                assertNull("host=<$h> listIndustries 应返回 null", c.listIndustries())
                assertFalse("host=<$h> uploadSegment 应返回 false", c.uploadSegment(1, 1, 0, 1000, 1f, wav))
                assertFalse("host=<$h> checkReachable 应返回 false", c.checkReachable().first)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
