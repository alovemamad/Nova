package app.novavpn.data.store

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import app.novavpn.domain.model.GeoResourceFormat
import app.novavpn.domain.model.GeoResourceStatus
import app.novavpn.domain.model.GeoSourceType
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.GeoDatParserTest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GeoResourceRepositoryTest {

    private lateinit var tempDir: File
    private lateinit var repo: GeoResourceRepository

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        File(ctx.filesDir, "geo_resources").deleteRecursively()
        tempDir = createTempDirectory("geo_repo_test").toFile()
        repo = GeoResourceRepository(ctx)
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `validateUrl enforces http or https and valid host`() {
        assertTrue(GeoResourceRepository.validateUrl("").isFailure)
        assertTrue(GeoResourceRepository.validateUrl("ftp://example.com/geosite.dat").isFailure)
        assertTrue(GeoResourceRepository.validateUrl("https://").isFailure)
        assertTrue(GeoResourceRepository.validateUrl("https://cdn.example.com/geosite.dat").isSuccess)
    }

    @Test
    fun `isValidGeoFileName accepts dat srs db txt yaml acl case insensitively and rejects others`() {
        assertTrue(GeoResourceRepository.isValidDatFileName("geosite.dat"))
        assertTrue(GeoResourceRepository.isValidDatFileName("GEOIP.DAT"))
        assertTrue(GeoResourceRepository.isValidDatFileName("geosite-ir.srs"))
        assertTrue(GeoResourceRepository.isValidDatFileName("geoip.db"))
        assertTrue(GeoResourceRepository.isValidDatFileName("geosite.txt"))
        assertTrue(GeoResourceRepository.isValidDatFileName("clash_rules.yaml"))
        assertTrue(GeoResourceRepository.isValidDatFileName("hysteria.acl"))
        assertFalse(GeoResourceRepository.isValidDatFileName("payload.exe"))
        assertFalse(GeoResourceRepository.isValidDatFileName("archive.zip"))
        assertFalse(GeoResourceRepository.isValidDatFileName("no_extension"))
    }

    @Test
    fun `importFromUri imports valid dat file and rejects invalid HTML or non-dat file`() = runBlocking {
        val validDat = File(tempDir, "iran.dat").apply {
            writeBytes(GeoDatParserTest.buildGeoIpList("IR" to listOf("185.143.232.0" to 22)))
        }
        val okRes = repo.importFromUri(Uri.fromFile(validDat))
        assertTrue(okRes.isSuccess)
        val item = okRes.getOrThrow()
        assertEquals("iran.dat", item.name)
        assertEquals(GeoSourceType.LOCAL_FILE, item.sourceType)
        assertEquals(GeoResourceStatus.READY, item.status)
        assertEquals(GeoResourceFormat.V2RAY_GEOIP, item.format)
        assertEquals(1, item.entryCount)
        assertTrue(repo.resolveResourceFile(item).exists())

        val wrongExt = File(tempDir, "bad.txt").apply { writeText("hello") }
        assertTrue(repo.importFromUri(Uri.fromFile(wrongExt)).isFailure)

        val htmlSpoof = File(tempDir, "spoof.dat").apply { writeText("<!DOCTYPE html><html>err</html>") }
        assertTrue(repo.importFromUri(Uri.fromFile(htmlSpoof)).isFailure)
    }

    @Test
    fun `failed batch update preserves previous healthy dat file intact`() = runBlocking {
        val healthyPayload = GeoDatParserTest.buildGeoSiteList(
            "CATEGORY-ADS-ALL" to listOf(2 to "ads.example.com")
        )
        val requestCount = AtomicInteger(0)

        val server = ServerSocket(0)
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                val reqNo = requestCount.incrementAndGet()
                runCatching {
                    socket.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = s.getOutputStream()
                        if (reqNo == 1) {
                            val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${healthyPayload.size}\r\nConnection: close\r\n\r\n"
                            out.write(headers.toByteArray())
                            out.write(healthyPayload)
                        } else {
                            val errBody = "<!DOCTYPE html><html>502 Bad Gateway</html>".toByteArray()
                            val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${errBody.size}\r\nConnection: close\r\n\r\n"
                            out.write(headers.toByteArray())
                            out.write(errBody)
                        }
                        out.flush()
                    }
                }
            }
        }

        try {
            val url = "http://127.0.0.1:${server.localPort}/geosite.dat"
            val added = repo.addFromUrl(url)
            assertTrue(added.isSuccess)
            val created = added.getOrThrow()
            val storedFile = repo.resolveResourceFile(created)
            assertArrayEquals(healthyPayload, storedFile.readBytes())

            // Trigger second fetch returning invalid HTML -> should mark ERROR yet keep original healthy bytes!
            val summary = repo.updateAllUrlResources()
            assertEquals(1, summary.totalUrlResources)
            assertEquals(0, summary.updatedCount)
            assertEquals(1, summary.failedCount)

            val afterUpdate = repo.resources.value.firstOrNull { it.id == created.id }
            assertNotNull(afterUpdate)
            assertEquals(GeoResourceStatus.ERROR, afterUpdate!!.status)
            assertNotNull(afterUpdate.lastError)
            assertArrayEquals(healthyPayload, storedFile.readBytes())

            // Deleting item removes both index entry and stored .dat file
            repo.deleteResource(created.id)
            assertTrue(repo.resources.value.isEmpty())
            assertFalse(storedFile.exists())
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    @Test
    fun `findUnresolvedGeoTags reports category-ads-all until matching geosite dat is imported`() = runBlocking {
        val profile = VpnProfile(
            id = "p-geo",
            name = "Geo",
            directRules = "geoip:private\n*.ir",
            blockRules = "geosite:category-ads-all"
        )

        val before = repo.findUnresolvedGeoTags(listOf(profile))
        assertEquals(listOf("geosite:category-ads-all"), before)

        val geositeFile = File(tempDir, "geosite.dat").apply {
            writeBytes(GeoDatParserTest.buildGeoSiteList("CATEGORY-ADS-ALL" to listOf(2 to "doubleclick.net")))
        }
        assertTrue(repo.importFromUri(Uri.fromFile(geositeFile)).isSuccess)

        val after = repo.findUnresolvedGeoTags(listOf(profile))
        assertTrue(after.isEmpty())
    }

    @Test
    fun `loadInitial recovers from corrupt index using backup and falls back to disk scan`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        val storageDir = File(ctx.filesDir, "geo_resources")

        val dat1 = File(tempDir, "geoip_first.dat").apply {
            writeBytes(GeoDatParserTest.buildGeoIpList("IR" to listOf("185.143.232.0" to 22)))
        }
        val dat2 = File(tempDir, "geosite_second.dat").apply {
            writeBytes(GeoDatParserTest.buildGeoSiteList("ADS" to listOf(2 to "ads.example.com")))
        }
        val first = repo.importFromUri(Uri.fromFile(dat1)).getOrThrow()
        assertTrue(repo.importFromUri(Uri.fromFile(dat2)).isSuccess)

        // Ensure index.json.bak exists with valid snapshot of [first], then corrupt index.json
        val indexFile = File(storageDir, "index.json")
        val indexBackup = File(storageDir, "index.json.bak")
        assertTrue(indexBackup.exists())
        indexFile.writeText("{corrupt_json")

        val freshRepoFromBak = GeoResourceRepository(ctx)
        freshRepoFromBak.loadInitial()
        assertTrue(freshRepoFromBak.resources.value.any { it.id == first.id })
        assertTrue(freshRepoFromBak.resources.value.any { it.name == "geosite_second.dat" })

        // Now corrupt both index.json AND index.json.bak -> reconstructs valid geo files on disk!
        indexFile.writeText("not json")
        indexBackup.writeText("also not json")

        val freshRepoFromDisk = GeoResourceRepository(ctx)
        freshRepoFromDisk.loadInitial()
        val reconstructedNames = freshRepoFromDisk.resources.value.map { it.name }.toSet()
        assertTrue(reconstructedNames.contains("geoip_first.dat"))
        assertTrue(reconstructedNames.contains("geosite_second.dat"))
        assertTrue(freshRepoFromDisk.resources.value.all { it.status == GeoResourceStatus.READY })
    }

    @Test
    fun `loadInitial repairs READY items with missing files and cleans part or invalid orphans while adopting valid orphan`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        val storageDir = File(ctx.filesDir, "geo_resources")

        val dat = File(tempDir, "iran_base.dat").apply {
            writeBytes(GeoDatParserTest.buildGeoIpList("IR" to listOf("185.143.232.0" to 22)))
        }
        val imported = repo.importFromUri(Uri.fromFile(dat)).getOrThrow()
        // Delete backing binary so READY item becomes orphaned on disk
        assertTrue(repo.resolveResourceFile(imported).delete())

        // Create leftover .part, .tmp, invalid orphan, and valid orphan geo file
        val partLeftover = File(storageDir, "stale.dat.part").apply { writeText("partial") }
        val tmpLeftover = File(storageDir, "stale.tmp").apply { writeText("tmp") }
        val invalidOrphan = File(storageDir, "bad_garbage.dat").apply { writeText("<!DOCTYPE html>oops") }
        val validOrphan = File(storageDir, "orphan_rules.dat").apply {
            writeBytes(GeoDatParserTest.buildGeoSiteList("OTHER" to listOf(2 to "aparat.com")))
        }

        val reloaded = GeoResourceRepository(ctx)
        reloaded.loadInitial()

        val repaired = reloaded.resources.value.firstOrNull { it.id == imported.id }
        assertNotNull(repaired)
        assertEquals(GeoResourceStatus.ERROR, repaired!!.status)
        assertNotNull(repaired.lastError)

        assertFalse(partLeftover.exists())
        assertFalse(tmpLeftover.exists())
        assertFalse(invalidOrphan.exists())
        assertTrue(validOrphan.exists())
        assertTrue(reloaded.resources.value.any { it.localFileName == "orphan_rules.dat" && it.status == GeoResourceStatus.READY })
    }

    @Test
    fun `chunked HTML or JSON error payload rejected cleanly while keeping healthy stored binary`() = runBlocking {
        val healthyPayload = GeoDatParserTest.buildGeoSiteList(
            "IR" to listOf(2 to "aparat.com")
        )
        val requestCount = AtomicInteger(0)

        val server = ServerSocket(0)
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                val reqNo = requestCount.incrementAndGet()
                runCatching {
                    socket.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = s.getOutputStream()
                        if (reqNo == 1) {
                            val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${healthyPayload.size}\r\nConnection: close\r\n\r\n"
                            out.write(headers.toByteArray())
                            out.write(healthyPayload)
                        } else {
                            // JSON API rate-limit body sent with misleading application/octet-stream header
                            val jsonErr = """{"message":"API rate limit exceeded"}""".toByteArray()
                            val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${jsonErr.size}\r\nConnection: close\r\n\r\n"
                            out.write(headers.toByteArray())
                            out.write(jsonErr.sliceArray(0 until 4))
                            out.flush()
                            Thread.sleep(20)
                            out.write(jsonErr.sliceArray(4 until jsonErr.size))
                        }
                        out.flush()
                    }
                }
            }
        }

        try {
            val url = "http://127.0.0.1:${server.localPort}/geosite-ir.srs"
            val created = repo.addFromUrl(url, customName = "geosite-ir.dat").getOrThrow()
            val storedFile = repo.resolveResourceFile(created)
            assertArrayEquals(healthyPayload, storedFile.readBytes())

            val updateRes = repo.updateSingleUrlResource(created.id)
            assertTrue(updateRes.isFailure)
            assertArrayEquals(healthyPayload, storedFile.readBytes())
            val after = repo.resources.value.first { it.id == created.id }
            assertEquals(GeoResourceStatus.ERROR, after.status)
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    @Test
    fun `catalog disk cache respects 6h TTL and expired cache still acts as silent fallback`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        val cacheFile = File(File(ctx.filesDir, "geo_resources"), "srs_catalog_cache.json").apply {
            parentFile?.mkdirs()
        }
        val staleTimestamp = System.currentTimeMillis() - (7L * 60L * 60L * 1000L)
        cacheFile.writeText(
            """
            {
              "fetchedAtMs": $staleTimestamp,
              "plugins": [
                {
                  "id": "c4u_dyn_srs_test",
                  "fileName": "geosite-test.srs",
                  "downloadUrl": "https://raw.githubusercontent.com/Chocolate4U/Iran-sing-box-rules/rule-set/geosite-test.srs",
                  "categoryName": "UTILITY",
                  "tagsSummary": ".srs · test",
                  "hasDirectRules": false,
                  "customTitle": "geosite-test",
                  "customDesc": "Cached test"
                }
              ]
            }
            """.trimIndent()
        )

        assertTrue(repo.loadCachedChocolate4uSrsCatalog(allowExpired = false).isEmpty())
        val fallback = repo.loadCachedChocolate4uSrsCatalog(allowExpired = true)
        assertEquals(1, fallback.size)
        assertEquals("geosite-test.srs", fallback.first().fileName)

        // Fresh cache within 6 hours is returned directly without expiry
        val freshTimestamp = System.currentTimeMillis() - (1L * 60L * 60L * 1000L)
        cacheFile.writeText(cacheFile.readText().replace(staleTimestamp.toString(), freshTimestamp.toString()))
        val fresh = repo.loadCachedChocolate4uSrsCatalog(allowExpired = false)
        assertEquals(1, fresh.size)
    }
}
