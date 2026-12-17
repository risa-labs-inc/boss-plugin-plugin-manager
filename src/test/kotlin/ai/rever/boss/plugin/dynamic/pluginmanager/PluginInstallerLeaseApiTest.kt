package ai.rever.boss.plugin.dynamic.pluginmanager

import ai.rever.boss.plugin.api.InaccessiblePluginInfo
import ai.rever.boss.plugin.api.LoadedPluginInfo
import ai.rever.boss.plugin.api.PluginLoaderDelegate
import ai.rever.boss.plugin.dynamic.pluginmanager.api.InstallResult
import ai.rever.boss.plugin.dynamic.pluginmanager.api.UninstallResult
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.PluginManagerAPIImpl
import com.risaboss.toolbox.downloadcenter.TransferReporter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

// Compatibility tests set global System properties and restore them in finally. Keep tests
// serial within each JVM if test parallelism is configured in the future.
/** Exercise real API routes against isolated disk/delegate state and in-memory HTTP responses. */
class PluginInstallerLeaseApiTest {
    private companion object {
        const val ID = "test.plugin"
        const val JAR_URL = "https://fixture.invalid/incoming.jar"
        const val GOOD_SIGNATURE = "fixture-signature"
    }

    private class MemoryConnection(bytes: ByteArray, private val status: Int = 200) :
        HttpURLConnection(URL("https://fixture.invalid/response")) {
        private val payload = bytes
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = status
        override fun getInputStream() = ByteArrayInputStream(payload)
        override fun getErrorStream() = ByteArrayInputStream(payload)
        override fun getContentLengthLong(): Long = payload.size.toLong()
    }

    private class Reporter : TransferReporter {
        override val busyIds = MutableStateFlow<Set<String>>(emptySet())
        var begins = 0
        override fun begin(key: String, title: String, isUpdate: Boolean, onCancel: () -> Unit): Boolean {
            begins++
            busyIds.value += key
            return true
        }
        override fun progress(key: String, fraction: Float) = Unit
        override fun downloading(key: String) = Unit
        override fun installing(key: String) = Unit
        override fun end(key: String) { busyIds.value -= key }
    }

    private class Delegate(val directory: File) : PluginLoaderDelegate {
        var loaded = emptyList<LoadedPluginInfo>()
        var reads = 0
        var unloads = 0
        var loads = 0
        var onRead: (() -> Unit)? = null
        var allowUnload = true
        var failLoad = false
        var loadFailure: Throwable? = null
        var onLoad: ((String) -> Unit)? = null
        var rejects: (String) -> Boolean = { false }
        override fun getLoadedPlugins(): List<LoadedPluginInfo> {
            reads++
            onRead?.invoke()
            return loaded
        }
        override suspend fun loadPlugin(jarPath: String): LoadedPluginInfo? {
            loads++
            onLoad?.invoke(jarPath)
            loadFailure?.let { throw it }
            if (failLoad || rejects(jarPath)) return null
            val version = if (jarPath.endsWith("installed.jar")) "1.0.0" else "2.0.0"
            return LoadedPluginInfo(ID, "Fixture", version, jarPath = jarPath).also { loaded = listOf(it) }
        }
        override suspend fun unloadPlugin(pluginId: String): Boolean {
            unloads++
            if (allowUnload) loaded = loaded.filterNot { it.pluginId == pluginId }
            return allowUnload
        }
        override suspend fun reloadPlugin(pluginId: String): LoadedPluginInfo? = null
        override fun isPluginLoaded(pluginId: String) = loaded.any { it.pluginId == pluginId }
        override fun getPluginsDirectory() = directory.path
        override fun getBundledPluginsDirectory() = directory.path
        override fun isCurrentUserAdmin() = false
        override suspend fun enablePlugin(pluginId: String) = true
        override suspend fun disablePlugin(pluginId: String) = true
        override fun getAccessToken() = ""
        override fun getRunningInstanceCount(pluginId: String) = 0
        override fun getInaccessiblePlugins(): List<InaccessiblePluginInfo> = emptyList()
    }

    private class Fixture(val directory: File) {
        val plugins = File(directory, "plugins").apply { mkdirs() }
        val original = File(plugins, "installed.jar").apply { writeText("irreplaceable installed bytes") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val delegate = Delegate(plugins).apply { loaded = listOf(info("1.0.0", original)) }
        val reporter = Reporter()
        val requests = mutableListOf<String>()
        var connection: (String) -> HttpURLConnection = { error("Unexpected installer network request: $it") }
        val api = PluginManagerAPIImpl(scope, delegate, reporter) { url ->
            requests += url
            connection(url)
        }

        fun info(version: String, jar: File = original, locked: Boolean = false, url: String = "") =
            LoadedPluginInfo(ID, "Fixture", version, jarPath = jar.path,
                isSystemPlugin = locked, canUnload = !locked, url = url)

        fun assertNoMutation() {
            assertEquals("irreplaceable installed bytes", original.readText())
            assertEquals(0, delegate.unloads)
            assertEquals(0, delegate.loads)
        }

        fun github(bytes: ByteArray) {
            connection = { url ->
                when {
                    url.endsWith("/releases/latest") -> MemoryConnection(
                        """{"browser_download_url":"https://fixture.invalid/incoming.jar"}""".toByteArray())
                    url == "https://fixture.invalid/incoming.jar" -> MemoryConnection(bytes)
                    else -> error("Unexpected request $url")
                }
            }
        }
    }

    private suspend fun fixture(block: suspend Fixture.() -> Unit) {
        val directory = Files.createTempDirectory("toolbox-lease-api").toFile()
        val f = Fixture(directory)
        try { f.block() } finally { f.scope.cancel(); directory.deleteRecursively() }
    }

    private fun jar(version: String = "2.0.0", id: String = ID, payload: String? = null, floors: String = ""): ByteArray =
        ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/boss-plugin/plugin.json"))
                zip.write("""{"pluginId":"$id","version":"$version","displayName":"Fixture"$floors}""".toByteArray())
                zip.closeEntry()
                if (payload != null) {
                    zip.putNextEntry(ZipEntry("implementation.txt"))
                    zip.write(payload.toByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()

    @Test
    fun `MCP list reads actual host version after an external hot reload`() = runBlocking {
        fixture {
            api.refreshInstalledPlugins()
            val tools = PluginManagerMcpToolProvider("toolbox", api, api::currentInstalledPlugins).tools()
            val list = tools.single { it.name == "plugins_list" }
            assertTrue(list.handler.call(ai.rever.boss.plugin.api.McpToolArgs(emptyMap())).text.contains("1.0.0"))
            delegate.loaded = listOf(info("1.0.1"))
            // Deliberately leave the Toolbox cache stale, as after a host/other-plugin reload.
            assertEquals("1.0.0", api.getInstalledPlugins().single().version)
            val result = list.handler.call(ai.rever.boss.plugin.api.McpToolArgs(emptyMap()))
            assertTrue(result.text.contains("1.0.1"), result.text)
            assertFalse(result.text.contains("1.0.0"), result.text)
            // Reading an updated on-disk manifest must not misreport a staged update as loaded.
            original.writeBytes(jar("9.0.0"))
            assertTrue(list.handler.call(ai.rever.boss.plugin.api.McpToolArgs(emptyMap())).text.contains("1.0.1"))
        }
    }

    @Test
    fun `store MCP mutation rechecks intent within lease`() = runBlocking {
        fixture {
            assertTrue(assertIs<InstallResult.DownloadFailed>(api.installStoreVersion(ID, "2.0.0", update = false)).wasRefused())
            delegate.loaded = emptyList()
            assertTrue(assertIs<InstallResult.DownloadFailed>(api.installStoreVersion(ID, "2.0.0", update = true)).wasRefused())
            delegate.loaded = listOf(info("3.0.0"))
            assertIs<InstallResult.AlreadyInstalled>(api.installStoreVersion(ID, "2.0.0", update = true))
            assertTrue(requests.isEmpty())
            assertNoMutation()
        }
    }

    @Test
    fun `store MCP intent recheck reads live host state, not the cache refreshed at lease entry`() = runBlocking {
        fixture {
            // The cache holds 1.0.0 after the lease-entry refresh; the host has 3.0.0 by the
            // recheck. Latest 2.0.0 must not be installed over it.
            val leaseRefresh = delegate.reads + 1 // the init refresh has already read once
            delegate.onRead = { if (delegate.reads > leaseRefresh) delegate.loaded = listOf(info("3.0.0")) }
            val result = assertIs<InstallResult.AlreadyInstalled>(api.installStoreVersion(ID, "2.0.0", update = true))
            assertEquals("3.0.0", result.currentVersion)
            assertTrue(requests.isEmpty(), requests.toString())
            assertNoMutation()
        }
    }

    @Test
    fun `store MCP intent refuses live appearance or disappearance after the cache refresh`() = runBlocking {
        for (update in listOf(false, true)) fixture {
            delegate.loaded = if (update) listOf(info("1.0.0")) else emptyList()
            val leaseRefresh = delegate.reads + 1
            delegate.onRead = {
                if (delegate.reads > leaseRefresh) {
                    delegate.loaded = if (update) emptyList() else listOf(info("1.0.0"))
                }
            }
            val result = api.installStoreVersion(ID, "2.0.0", update)
            assertTrue(result.wasRefused())
            assertTrue(requests.isEmpty())
            assertNoMutation()
        }
    }

    @Test
    fun `store MCP intent recheck falls back to the leased refresh when the delegate throws`() = runBlocking {
        fixture {
            delegate.loaded = listOf(info("3.0.0"))
            val leaseRefresh = delegate.reads + 1
            delegate.onRead = { if (delegate.reads > leaseRefresh) throw IllegalStateException("mid hot-swap") }
            val result = assertIs<InstallResult.AlreadyInstalled>(api.installStoreVersion(ID, "2.0.0", update = true))
            assertEquals("3.0.0", result.currentVersion)
            assertTrue(requests.isEmpty(), requests.toString())
            assertNoMutation()
        }
    }

    @Test
    fun `store IPC floor refusal is marked refused before any jar download`() = runBlocking {
        fixture {
            val old = System.getProperty("boss.ipc.version")
            try {
                System.setProperty("boss.ipc.version", "1.0.0")
                connection = { MemoryConnection("""{"downloadUrl":"https://fixture.invalid/incoming.jar","version":"2.0.0","minIpcVersion":"1.1.0"}""".toByteArray()) }
                val result = assertIs<InstallResult.DownloadFailed>(api.installStoreVersion(ID, "2.0.0", update = true))
                assertTrue(result.wasRefused(), result.error)
                assertFalse(requests.any { it == "https://fixture.invalid/incoming.jar" })
                assertNoMutation()
            } finally {
                if (old == null) System.clearProperty("boss.ipc.version") else System.setProperty("boss.ipc.version", old)
            }
        }
    }

    @Test
    fun `store MCP install and update use verified version download and host load`() = runBlocking {
        for (update in listOf(false, true)) fixture {
            if (!update) delegate.loaded = emptyList()
            val bytes = jar()
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            connection = { url ->
                if (url == "https://fixture.invalid/incoming.jar") MemoryConnection(bytes)
                else MemoryConnection("""{"downloadUrl":"https://fixture.invalid/incoming.jar","version":"2.0.0","sha256":"$digest","signature":"fixture-signature"}""".toByteArray())
            }
            delegate.onLoad = { path ->
                assertEquals("fixture-signature", File("$path.sig").readText())
                assertContentEquals(bytes, File(path).readBytes())
            }
            val result = assertIs<InstallResult.Success>(api.installStoreVersion(ID, "2.0.0", update))
            assertEquals("2.0.0", result.plugin.version)
            assertEquals(1, delegate.loads)
            assertEquals(if (update) 1 else 0, delegate.unloads)
            assertTrue(requests.first().endsWith("/download/2.0.0"))
            assertFalse(requests.any { it.contains("github.com") })
        }
    }

    private fun sha(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    /** `app_install` as Max calls it: the real tool and installer, a non-admin delegate, and store details of [kind]. */
    private suspend fun Fixture.appInstall(kind: String = "max-app"): ai.rever.boss.plugin.api.McpToolResult {
        val mcpApi = object : ai.rever.boss.plugin.dynamic.pluginmanager.api.PluginManagerAPI by api {
            override suspend fun fetchPluginDetails(pluginId: String) = Result.success(
                ai.rever.boss.plugin.dynamic.pluginmanager.api.PluginStoreItem(pluginId = ID, latestVersion = "2.0.0", kind = kind, published = true))
            override suspend fun fetchPluginVersions(pluginId: String) = Result.success(listOf(
                ai.rever.boss.plugin.dynamic.pluginmanager.api.PluginVersionInfo("2.0.0", "1.0.0",
                    compatibility = ai.rever.boss.plugin.dynamic.pluginmanager.api.IpcCompat.Status.UNKNOWN)))
        }
        return PluginManagerMcpToolProvider("toolbox", mcpApi, api::currentInstalledPlugins)
            .tools().single { it.name == "app_install" }.handler.call(ai.rever.boss.plugin.api.McpToolArgs(mapOf("plugin_id" to ID)))
    }

    /** The store's answer for 2.0.0: [served] bytes, with the hash and signature it claims for them. */
    private fun Fixture.store(served: ByteArray, sha256: String?, signature: String?) {
        fun field(name: String, v: String?) = if (v == null) "" else ",\"$name\":\"$v\""
        connection = { url ->
            if (url == JAR_URL) MemoryConnection(served)
            else MemoryConnection("""{"downloadUrl":"$JAR_URL","version":"2.0.0"${field("sha256", sha256)}${field("signature", signature)}}""".toByteArray())
        }
        // What the host's loader does: a wrong signature never loads, a missing one only warns.
        delegate.rejects = { path -> File("$path.sig").let { it.exists() && it.readText() != GOOD_SIGNATURE } }
    }

    /** Jars, sidecars and part files; not the installer's own lock folder. */
    private fun Fixture.jars() = plugins.listFiles().orEmpty().map { it.name }.filterNot { it == ".plugin-update-locks" }.toSet()

    @Test
    fun `app_install installs and updates a signed Max app`() = runBlocking {
        for (update in listOf(false, true)) fixture {
            if (!update) delegate.loaded = emptyList()
            store(jar(), sha(jar()), GOOD_SIGNATURE)
            val result = appInstall()
            assertFalse(result.isError, result.text)
            assertTrue(result.text.contains(if (update) "\"status\":\"updated\"" else "\"status\":\"installed\""), result.text)
            assertEquals("2.0.0", delegate.loaded.single().version)
            assertEquals(GOOD_SIGNATURE, File("${delegate.loaded.single().jarPath}.sig").readText())
        }
    }

    @Test
    fun `app_install refuses an ordinary plugin, however well signed`() = runBlocking {
        for (update in listOf(false, true)) fixture {
            if (!update) delegate.loaded = emptyList()
            store(jar(), sha(jar()), GOOD_SIGNATURE)
            val result = appInstall(kind = "plugin")
            assertTrue(result.isError)
            assertTrue(result.text.contains("\"status\":\"refused\""), result.text)
            assertTrue(requests.isEmpty(), "nothing may be downloaded: $requests")
            assertNoMutation()
        }
    }

    @Test
    fun `app_install refuses a version with no signature or no hash before downloading it`() = runBlocking {
        for (update in listOf(false, true)) for ((hash, signature) in listOf(
            sha(jar()) to null, sha(jar()) to "", null to GOOD_SIGNATURE, "" to GOOD_SIGNATURE, null to null)) fixture {
            if (!update) delegate.loaded = emptyList()
            val before = jars()
            store(jar(), hash, signature)
            val result = appInstall()
            assertTrue(result.isError, "hash=$hash signature=$signature")
            assertTrue(result.text.contains("\"status\":\"refused\""), result.text)
            assertTrue(result.text.contains("not signed by the plugin store"), result.text)
            assertFalse(JAR_URL in requests)
            assertEquals(before, jars())
            assertNoMutation()
        }
    }

    @Test
    fun `app_install discards a jar that does not match the store's hash`() = runBlocking {
        for (update in listOf(false, true)) fixture {
            if (!update) delegate.loaded = emptyList()
            val before = jars()
            store(served = jar(payload = "tampered"), sha256 = sha(jar()), signature = GOOD_SIGNATURE)
            val result = appInstall()
            assertTrue(result.isError)
            assertTrue(result.text.contains("SHA-256"), result.text)
            assertEquals(before, jars())
            assertNoMutation()
        }
    }

    @Test
    fun `app_install leaves nothing behind when the host rejects the signature`() = runBlocking {
        // The store's hash matches the tampered bytes (a compromised row), so only the signature can tell.
        for (update in listOf(false, true)) fixture {
            if (!update) delegate.loaded = emptyList()
            val before = jars()
            val tampered = jar(payload = "tampered")
            store(tampered, sha(tampered), "signature-for-other-bytes")
            val result = appInstall()
            assertTrue(result.isError)
            assertTrue(result.text.contains("\"status\":\"failed\""), result.text)
            assertEquals(before, jars())
            assertEquals("irreplaceable installed bytes", original.readText())
            // The version that worked is running again, not waiting for a restart.
            assertEquals(if (update) listOf(original.path) else emptyList(), delegate.loaded.map { it.jarPath })
        }
    }

    @Test
    fun `app_install does not load a jar whose signature could not be saved`() = runBlocking {
        fixture {
            delegate.loaded = emptyList()
            store(jar(), sha(jar()), GOOD_SIGNATURE)
            // A directory where the sidecar goes makes the best-effort write fail.
            File(plugins, "test_plugin_2.0.0.jar.sig").mkdirs()
            val result = appInstall()
            assertTrue(result.isError)
            assertTrue(result.text.contains("Could not save the store signature"), result.text)
            assertEquals(0, delegate.loads)
            assertFalse(File(plugins, "test_plugin_2.0.0.jar").exists())
        }
    }

    @Test
    fun `app_install never swaps a system or locked plugin's jar`() = runBlocking {
        fixture {
            delegate.loaded = listOf(info("1.0.0", locked = true))
            store(jar(), sha(jar()), GOOD_SIGNATURE)
            val result = appInstall()
            assertTrue(result.isError)
            assertTrue(result.text.contains("\"status\":\"refused\""), result.text)
            assertTrue(requests.isEmpty())
            assertNoMutation()
        }
    }

    @Test
    fun `the admin route still accepts a version from before store signing`() = runBlocking {
        fixture {
            store(jar(), sha(jar()), signature = null)
            assertIs<InstallResult.Success>(api.installStoreVersion(ID, "2.0.0", update = true))
        }
    }

    @Test
    fun `store mutation reports actual locked path and permits explicit downgrade`() = runBlocking {
        for (locked in listOf(false, true)) fixture {
            api.refreshInstalledPlugins() // cache reports the old unloadability before the lease
            delegate.loaded = listOf(info("3.0.0", locked = locked))
            connection = { url ->
                if (url == "https://fixture.invalid/incoming.jar") MemoryConnection(jar())
                else MemoryConnection("""{"downloadUrl":"https://fixture.invalid/incoming.jar","version":"2.0.0"}""".toByteArray())
            }
            val result = assertIs<InstallResult.Success>(
                api.installStoreVersion(ID, "2.0.0", update = true, allowDowngrade = true))
            assertEquals("2.0.0", result.plugin.version)
            assertEquals(locked, result.needsRestart)
            assertEquals(if (locked) 0 else 1, delegate.loads)
            assertEquals(if (locked) 0 else 1, delegate.unloads)
        }
    }

    @Test
    fun `store manifest floors refuse before replacing regular or locked jars`() = runBlocking {
        for (locked in listOf(false, true)) for (apiFloor in listOf(false, true)) {
            fixture {
                delegate.loaded = listOf(info("1.0.0", locked = locked))
                val property = if (apiFloor) "boss.api.version" else "boss.app.version"
                val old = System.getProperty(property)
                try {
                    System.setProperty(property, if (apiFloor) "1.0.85" else "9.4.22")
                    val floors = if (apiFloor) ",\"minApiVersion\":\"1.0.86\"" else ",\"minBossVersion\":\"9.4.23\""
                    connection = { url ->
                        if (url == "https://fixture.invalid/incoming.jar") MemoryConnection(jar(floors = floors))
                        else MemoryConnection("""{"downloadUrl":"https://fixture.invalid/incoming.jar","version":"2.0.0"}""".toByteArray())
                    }
                    val result = assertIs<InstallResult.DownloadFailed>(api.installStoreVersion(ID, "2.0.0", update = true))
                    assertTrue(result.error.contains(if (apiFloor) "1.0.86" else "9.4.23"), result.error)
                    assertTrue(result.wasRefused(), "a floor refusal must not read as a retryable failure")
                    // Store metadata omits the floor, so only the actual downloaded manifest
                    // discovers this refusal. Verify the complete MCP result as well.
                    val mcpApi = object : ai.rever.boss.plugin.dynamic.pluginmanager.api.PluginManagerAPI by api {
                        override suspend fun fetchPluginDetails(pluginId: String) = Result.success(
                            ai.rever.boss.plugin.dynamic.pluginmanager.api.PluginStoreItem(pluginId = ID, latestVersion = "2.0.0"))
                        override suspend fun fetchPluginVersions(pluginId: String) = Result.success(listOf(
                            ai.rever.boss.plugin.dynamic.pluginmanager.api.PluginVersionInfo("2.0.0", "1.0.0",
                                compatibility = ai.rever.boss.plugin.dynamic.pluginmanager.api.IpcCompat.Status.UNKNOWN)))
                    }
                    val tool = PluginManagerMcpToolProvider("toolbox", mcpApi, api::currentInstalledPlugins)
                        .tools().single { it.name == "plugin_update" }
                    val response = tool.handler.call(ai.rever.boss.plugin.api.McpToolArgs(mapOf("plugin_id" to ID)))
                    assertTrue(response.isError)
                    assertTrue(response.text.contains("\"status\":\"refused\""), response.text)
                    assertNoMutation()
                } finally {
                    if (old == null) System.clearProperty(property) else System.setProperty(property, old)
                }
            }
        }
    }

    @Test
    fun `successful local install removes prior same identity jars and signatures but keeps unrelated plugins`() = runBlocking {
        fixture {
            original.writeBytes(jar("1.0.0"))
            val oldSignature = File("${original.path}.sig").apply { writeText("old signature") }
            val duplicate = File(plugins, "another-old-version.jar").apply { writeBytes(jar("0.9.0")) }
            val duplicateSignature = File("${duplicate.path}.sig").apply { writeText("older signature") }
            val unrelated = File(plugins, "unrelated.jar").apply { writeBytes(jar(id = "other.plugin")) }
            val unrelatedSignature = File("${unrelated.path}.sig").apply { writeText("unrelated signature") }
            val unrelatedBytes = unrelated.readBytes()
            val incoming = File(directory, "local-new-name.jar").apply { writeBytes(jar()) }
            val result = assertIs<InstallResult.Success>(api.installFromFile(incoming.path))
            assertEquals(File(plugins, incoming.name).absolutePath, result.plugin.jarPath)
            assertContentEquals(incoming.readBytes(), File(result.plugin.jarPath).readBytes())
            assertFalse(original.exists())
            assertFalse(oldSignature.exists())
            assertFalse(duplicate.exists())
            assertFalse(duplicateSignature.exists())
            assertContentEquals(unrelatedBytes, unrelated.readBytes())
            assertEquals("unrelated signature", unrelatedSignature.readText())
        }
    }

    @Test
    fun `failed local load preserves the previous jar and signature`() = runBlocking {
        fixture {
            original.writeBytes(jar("1.0.0"))
            val previousBytes = original.readBytes()
            val signature = File("${original.path}.sig").apply { writeText("previous signature") }
            val incoming = File(directory, "local-new-name.jar").apply { writeBytes(jar()) }
            val sourceBytes = incoming.readBytes()
            val unrelated = File(plugins, "unrelated.jar").apply { writeBytes(jar(id = "other.plugin")) }
            val unrelatedBytes = unrelated.readBytes()
            delegate.failLoad = true
            delegate.onLoad = { File("$it.sig").writeText("failed artifact signature") }
            assertIs<InstallResult.LoadFailed>(api.installFromFile(incoming.path))
            assertContentEquals(previousBytes, original.readBytes())
            assertEquals("previous signature", signature.readText())
            assertEquals(1, delegate.loads)
            assertFalse(File(plugins, incoming.name).exists())
            assertFalse(File(plugins, "${incoming.name}.sig").exists())
            assertContentEquals(sourceBytes, incoming.readBytes())
            assertContentEquals(unrelatedBytes, unrelated.readBytes())
        }
    }

    @Test
    fun `thrown local load failures remove only the newly promoted artifact`(): Unit = runBlocking {
        for (failure in listOf(IOException("load fixture"), CancellationException("load cancellation"),
            AssertionError("fatal load fixture"))) {
            fixture {
                original.writeBytes(jar("1.0.0"))
                val previousBytes = original.readBytes()
                val signature = File("${original.path}.sig").apply { writeText("previous signature") }
                val incoming = File(directory, "local-new-name.jar").apply { writeBytes(jar()) }
                val sourceBytes = incoming.readBytes()
                val unrelated = File(plugins, "unrelated.jar").apply { writeBytes(jar(id = "other.plugin")) }
                val unrelatedBytes = unrelated.readBytes()
                delegate.loadFailure = failure
                delegate.onLoad = { File("$it.sig").writeText("failed artifact signature") }
                when (failure) {
                    is CancellationException, is Error -> {
                        val caught = if (failure is CancellationException) {
                            assertFailsWith<CancellationException> { api.installFromFile(incoming.path) }
                        } else {
                            assertFailsWith<AssertionError> { api.installFromFile(incoming.path) }
                        }
                        assertTrue(caught === failure || caught.cause === failure,
                            "Coroutine stack recovery must retain the original cause")
                    }
                    else -> assertIs<InstallResult.DownloadFailed>(api.installFromFile(incoming.path))
                }
                assertContentEquals(previousBytes, original.readBytes())
                assertEquals("previous signature", signature.readText())
                assertContentEquals(sourceBytes, incoming.readBytes())
                assertContentEquals(unrelatedBytes, unrelated.readBytes())
                assertFalse(File(plugins, incoming.name).exists())
                assertFalse(File(plugins, "${incoming.name}.sig").exists())
                PluginUpdateLease.acquire(plugins, ID).getOrThrow().close()
            }
        }
    }

    @Test
    fun `failed local load leaves an existing in directory user source untouched`(): Unit = runBlocking {
        fixture {
            original.writeBytes(jar("1.0.0"))
            val previousBytes = original.readBytes()
            val incoming = File(plugins, "user-source.jar").apply { writeBytes(jar()) }
            val sourceBytes = incoming.readBytes()
            delegate.failLoad = true
            assertIs<InstallResult.LoadFailed>(api.installFromFile(incoming.path))
            assertContentEquals(previousBytes, original.readBytes())
            assertContentEquals(sourceBytes, incoming.readBytes())
        }
    }

    @Test
    fun `same directory local source identity is rechecked after the lease refresh before unload`() = runBlocking {
        for (replacement in listOf("missing manifest".toByteArray(), jar(id = "other.plugin"))) {
            fixture {
                val incoming = File(plugins, "incoming.jar").apply { writeBytes(jar()) }
                delegate.onRead = { incoming.writeBytes(replacement) }
                assertEquals(InstallResult.LoadFailed("Local JAR identity changed before installation"),
                    api.installFromFile(incoming.path))
                assertNoMutation()
                assertContentEquals(replacement, incoming.readBytes())
                PluginUpdateLease.acquire(plugins, ID).getOrThrow().close()
            }
        }
    }

    @Test
    fun `ordinary in lease refresh failures return installer results for every install route`(): Unit = runBlocking {
        for (route in listOf("store", "version", "update", "file", "github")) {
            fixture {
                val incoming = File(directory, "incoming.jar").apply { writeBytes(jar()) }
                if (route == "github") github(jar())
                delegate.onRead = { throw IllegalStateException("private host failure details") }
                val result = when (route) {
                    "store" -> api.installPlugin(ID)
                    "version" -> api.installVersion(ID, "2.0.0")
                    "update" -> api.updatePlugin(ID)
                    "file" -> api.installFromFile(incoming.path)
                    else -> api.installFromGitHub("https://github.com/fixture/plugin")
                }
                assertEquals(InstallResult.DownloadFailed("Could not refresh installed plugins from the host"),
                    result, route)
                assertNoMutation()
                assertEquals(if (route == "github") 2 else 0, requests.size, route)
                assertTrue(reporter.busyIds.value.isEmpty())
                assertFalse(File(plugins, incoming.name).exists())
                PluginUpdateLease.acquire(plugins, ID).getOrThrow().close()
            }
        }
    }

    @Test
    fun `ordinary in lease uninstall refresh failure returns a result without mutation`(): Unit = runBlocking {
        fixture {
            delegate.onRead = { throw IllegalStateException("private host failure details") }
            assertEquals(UninstallResult.Failed("Could not refresh installed plugins from the host"),
                api.uninstallPlugin(ID))
            assertNoMutation()
            PluginUpdateLease.acquire(plugins, ID).getOrThrow().close()
        }
    }

    @Test
    fun `in lease refresh cancellation and fatal errors propagate and release installer leases`(): Unit = runBlocking {
        for (route in listOf("update", "uninstall")) {
            for (failure in listOf(CancellationException("fixture cancellation"), AssertionError("fatal fixture"))) {
                fixture {
                    delegate.onRead = { throw failure }
                    val operation: suspend () -> Any = {
                        if (route == "update") api.updatePlugin(ID) else api.uninstallPlugin(ID)
                    }
                    val caught = if (failure is CancellationException) {
                        assertFailsWith<CancellationException> { operation() }
                    } else {
                        assertFailsWith<AssertionError> { operation() }
                    }
                    assertTrue(caught === failure || caught.cause === failure,
                        "Coroutine stack recovery may copy the exception but must retain its original cause")
                    assertNoMutation()
                    PluginUpdateLease.acquire(plugins, ID).getOrThrow().close()
                }
            }
        }
    }

    @Test
    fun `busy leases stop every known identity route before reads downloads or mutation`() = runBlocking {
        fixture {
            val incoming = File(directory, "incoming.jar").apply { writeBytes(jar()) }
            val reads = delegate.reads
            PluginUpdateLease.acquire(plugins, ID).getOrThrow().use {
                assertTrue(api.installPlugin(ID).wasBusy())
                assertTrue(api.installVersion(ID, "2.0.0").wasBusy())
                assertTrue(api.updatePlugin(ID).wasBusy())
                assertTrue(api.installFromFile(incoming.path).wasBusy())
                assertTrue(api.uninstallPlugin(ID).wasBusy())
            }
            assertEquals(reads, delegate.reads)
            assertEquals(emptyList(), requests)
            assertEquals(0, reporter.begins)
            assertFalse(File(plugins, incoming.name).exists())
            assertNoMutation()
        }
    }

    @Test
    fun `github discovers identity first then busy prevents unload promotion and orphan staging`() = runBlocking {
        fixture {
            github(jar())
            PluginUpdateLease.acquire(plugins, ID).getOrThrow().use {
                assertTrue(api.installFromGitHub("https://github.com/fixture/plugin").wasBusy())
            }
            assertEquals(2, requests.size)
            assertFalse(File(plugins, "incoming.jar").exists())
            assertFalse(plugins.listFiles()!!.any { it.name.endsWith(".part") })
            assertTrue(reporter.busyIds.value.isEmpty())
            assertNoMutation()
        }
    }

    @Test
    fun `ordinary install uses refreshed state inside the lease before any network`() = runBlocking {
        fixture {
            original.writeBytes(jar("2.0.0"))
            val before = original.readBytes()
            delegate.loaded = listOf(info("2.0.0"))
            delegate.onRead = { assertTrue(PluginUpdateLease.acquire(plugins, ID).isFailure) }
            assertEquals(InstallResult.AlreadyInstalled("2.0.0"), api.installPlugin(ID))
            assertEquals("2.0.0", api.getInstalledPlugin(ID)?.version)
            assertEquals(emptyList(), requests)
            assertContentEquals(before, original.readBytes())
            assertEquals(0, delegate.unloads)
            assertEquals(0, delegate.loads)
        }
    }

    @Test
    fun `an explicit current version repairs its jar bytes and reloads instead of returning already installed`() = runBlocking {
        fixture {
            val damaged = jar("2.0.0", payload = "damaged implementation")
            val requested = jar("2.0.0", payload = "replacement implementation")
            val current = File(plugins, "test_plugin_2.0.0.jar").apply { writeBytes(damaged) }
            delegate.loaded = listOf(info("2.0.0", current))
            connection = { url ->
                when {
                    url.endsWith("/download/2.0.0") -> MemoryConnection(
                        """{"downloadUrl":"https://fixture.invalid/repair.jar","version":"2.0.0"}""".toByteArray())
                    url == "https://fixture.invalid/repair.jar" -> MemoryConnection(requested)
                    else -> error("Unexpected request $url")
                }
            }
            val result = api.installVersion(ID, "2.0.0")
            assertIs<InstallResult.Success>(result)
            assertEquals(current.path, result.plugin.jarPath)
            assertContentEquals(requested, current.readBytes())
            assertEquals(2, requests.size)
            assertEquals(1, delegate.unloads)
            assertEquals(1, delegate.loads)
            assertFalse(plugins.listFiles()!!.any { it.name.endsWith(".part") })
        }
    }

    @Test
    fun `an explicit version restores a locked plugins pending disk update even when that version is still loaded`() = runBlocking {
        fixture {
            original.writeBytes(jar("2.0.0"))
            val requested = jar("1.0.0")
            delegate.loaded = listOf(info("1.0.0", locked = true))
            connection = { url ->
                when {
                    url.endsWith("/download/1.0.0") -> MemoryConnection(
                        """{"downloadUrl":"https://fixture.invalid/requested.jar","version":"1.0.0"}""".toByteArray())
                    url == "https://fixture.invalid/requested.jar" -> MemoryConnection(requested)
                    else -> error("Unexpected request $url")
                }
            }
            val result = api.installVersion(ID, "1.0.0")
            assertIs<InstallResult.Success>(result)
            assertEquals("1.0.0", result.plugin.version)
            assertContentEquals(requested, original.readBytes())
            assertEquals(2, requests.size)
            assertEquals(0, delegate.unloads)
            assertEquals(0, delegate.loads)
        }
    }

    @Test
    fun `uninstall refreshes the current jar path while leased instead of deleting a stale path`() = runBlocking {
        fixture {
            val current = File(plugins, "current.jar").apply { writeText("current installed bytes") }
            delegate.loaded = listOf(info("2.0.0", current))
            delegate.onRead = { assertTrue(PluginUpdateLease.acquire(plugins, ID).isFailure) }
            assertEquals(UninstallResult.Success, api.uninstallPlugin(ID))
            assertFalse(current.exists())
            assertTrue(original.exists(), "the cached old path was incorrectly deleted")
            assertEquals(1, delegate.unloads)
            assertTrue(api.getInstalledPlugins().isEmpty())
        }
    }

    @Test
    fun `an update removed by another installer stops after the leased refresh`() = runBlocking {
        fixture {
            delegate.loaded = emptyList()
            assertEquals(InstallResult.DownloadFailed("Plugin not installed: $ID"), api.updatePlugin(ID))
            assertEquals(emptyList(), requests)
            assertNoMutation()
        }
    }

    @Test
    fun `current store latest is terminal before jar download even with a github fallback`() = runBlocking {
        for (locked in listOf(false, true)) fixture {
            delegate.loaded = listOf(info("2.0.0", locked = locked, url = "https://github.com/fixture/plugin"))
            connection = { url ->
                assertTrue(url.endsWith("/download"))
                MemoryConnection("""{"downloadUrl":"https://fixture.invalid/new.jar","version":"2.0.0"}""".toByteArray())
            }
            assertEquals(InstallResult.AlreadyInstalled("2.0.0"), api.updatePlugin(ID))
            assertEquals(1, requests.size, "already-current must not fall through to GitHub or fetch bytes")
            assertNoMutation()
        }
    }

    @Test
    fun `github update uses current installed version under its held identity lease`() = runBlocking {
        fixture {
            github(jar("2.0.0"))
            val githubConnection = connection
            connection = { url -> if (url.endsWith("/download")) MemoryConnection(byteArrayOf(), 503) else githubConnection(url) }
            delegate.loaded = listOf(info("2.0.0", url = "https://github.com/fixture/plugin"))
            delegate.onRead = { assertTrue(PluginUpdateLease.acquire(plugins, ID).isFailure) }
            assertEquals(InstallResult.AlreadyInstalled("2.0.0"), api.updatePlugin(ID))
            assertFalse(File(plugins, "incoming.jar").exists())
            assertNoMutation()
        }
    }

    @Test
    fun `explicit github install permits a same version repair under its discovered lease`() = runBlocking {
        fixture {
            val incoming = jar("2.0.0")
            github(incoming)
            delegate.loaded = listOf(info("2.0.0"))
            delegate.onRead = { assertTrue(PluginUpdateLease.acquire(plugins, ID).isFailure) }
            assertIs<InstallResult.Success>(api.installFromGitHub("https://github.com/fixture/plugin"))
            assertEquals(1, delegate.unloads)
            assertEquals(1, delegate.loads)
            assertContentEquals(incoming, File(plugins, "incoming.jar").readBytes())
        }
    }

    @Test
    fun `github fallback reuses the held update lease and validates its expected identity`() = runBlocking {
        for (matching in listOf(true, false)) fixture {
            // Older APIs report the manifest homepage as fallback provenance; the store remains first.
            delegate.loaded = listOf(info("1.0.0", url = "https://github.com/fixture/plugin"))
            github(jar(id = if (matching) ID else "other.plugin"))
            val githubConnection = connection
            connection = { url -> if (url.endsWith("/download")) MemoryConnection(byteArrayOf(), 503) else githubConnection(url) }
            val result = api.updatePlugin(ID)
            if (matching) {
                assertIs<InstallResult.Success>(result, "a nested lease would incorrectly report busy")
                assertEquals(1, delegate.unloads)
                assertEquals(1, delegate.loads)
            } else {
                assertIs<InstallResult.LoadFailed>(result)
                assertNoMutation()
            }
            assertFalse(plugins.listFiles()!!.any { it.name.endsWith(".part") })
            PluginUpdateLease.acquire(plugins, ID).getOrThrow().close()
        }
    }

    @Test
    fun `local replacement refuses failed unload and preserves destination and staging cleanup`() = runBlocking {
        fixture {
            val incoming = File(directory, original.name).apply { writeBytes(jar()) }
            delegate.allowUnload = false
            assertIs<InstallResult.LoadFailed>(api.installFromFile(incoming.path))
            assertEquals("irreplaceable installed bytes", original.readText())
            assertEquals(0, delegate.loads)
            assertFalse(plugins.listFiles()!!.any { it.name.endsWith(".part") })
            PluginUpdateLease.acquire(plugins, ID).getOrThrow().close()
        }
    }

    @Test
    fun `coroutine cancellation and fatal installer failures propagate and release the disk lease`() = runBlocking {
        for (fatal in listOf(false, true)) fixture {
            val failure = if (fatal) AssertionError("fatal installer failure") else CancellationException("canceled")
            connection = { throw failure }
            if (fatal) assertFailsWith<AssertionError> { api.updatePlugin(ID) }
            else assertFailsWith<CancellationException> { api.updatePlugin(ID) }
            assertNoMutation()
            assertTrue(reporter.busyIds.value.isEmpty())
            PluginUpdateLease.acquire(plugins, ID).getOrThrow().close()
        }
    }

    @Test
    fun `flagged download cancellation remains neutral and never falls through to github`() = runBlocking {
        fixture {
            delegate.loaded = listOf(info("1.0.0", url = "https://github.com/fixture/plugin"))
            connection = { throw DownloadCancelledException() }
            assertTrue(api.updatePlugin(ID).wasCancelled())
            assertEquals(1, requests.size)
            assertNoMutation()
            assertTrue(reporter.busyIds.value.isEmpty())
            PluginUpdateLease.acquire(plugins, ID).getOrThrow().close()
        }
    }


    @Test
    fun `foreign plugin filename collisions never mutate the destination under the wrong lease`() = runBlocking {
        for (route in listOf("local", "github", "store")) fixture {
            val foreignId = "other.plugin"
            val name = if (route == "store") "test_plugin_2.0.0.jar" else "incoming.jar"
            val destination = File(plugins, name).apply { writeBytes(jar("1.0.0", foreignId)) }
            val before = destination.readBytes()
            delegate.loaded = listOf(LoadedPluginInfo(foreignId, "Foreign fixture", "1.0.0", jarPath = destination.path))
            github(jar())
            if (route == "store") connection = { url ->
                when {
                    url.endsWith("/download/2.0.0") -> MemoryConnection(
                        """{"downloadUrl":"https://fixture.invalid/incoming.jar","version":"2.0.0"}""".toByteArray())
                    url == "https://fixture.invalid/incoming.jar" -> MemoryConnection(jar())
                    else -> error("Unexpected request $url")
                }
            }
            PluginUpdateLease.acquire(plugins, foreignId).getOrThrow().use {
                val result = when (route) {
                    "local" -> {
                        val incoming = File(directory, name).apply { writeBytes(jar()) }
                        api.installFromFile(incoming.path)
                    }
                    "github" -> api.installFromGitHub("https://github.com/fixture/plugin")
                    else -> api.installVersion(ID, "2.0.0")
                }
                assertIs<InstallResult.LoadFailed>(result)
                assertContentEquals(before, destination.readBytes())
                assertEquals(0, delegate.unloads)
                assertEquals(0, delegate.loads)
            }
            assertFalse(plugins.listFiles()!!.any { it.name.endsWith(".part") })
        }
    }


    @Test
    fun `a missing or blank offered version still downloads and applies a regular plugin update`() = runBlocking {
        verifyUnknownOfferedVersion(locked = false)
    }

    @Test
    fun `a missing or blank offered version stages a locked update and reports its verified manifest version`() = runBlocking {
        verifyUnknownOfferedVersion(locked = true)
    }

    private suspend fun verifyUnknownOfferedVersion(locked: Boolean) {
        for (offeredVersion in listOf(null, "", " ")) fixture {
            original.writeBytes(jar("1.0.0", payload = "old implementation"))
            val requested = jar("2.0.0", payload = "replacement implementation")
            delegate.loaded = listOf(info("1.0.0", locked = locked))
            connection = { url ->
                when {
                    url.endsWith("/download") -> {
                        val versionField = offeredVersion?.let { ",\"version\":\"$it\"" }.orEmpty()
                        MemoryConnection("""{"downloadUrl":"https://fixture.invalid/update.jar"$versionField}""".toByteArray())
                    }
                    url == "https://fixture.invalid/update.jar" -> MemoryConnection(requested)
                    else -> error("Unexpected request $url")
                }
            }
            val result = api.updatePlugin(ID)
            assertIs<InstallResult.Success>(result, "unknown offered version must not become already-current")
            assertEquals("2.0.0", result.plugin.version)
            assertContentEquals(requested, File(result.plugin.jarPath).readBytes())
            assertEquals(2, requests.size)
            assertEquals(if (locked) 0 else 1, delegate.unloads)
            assertEquals(if (locked) 0 else 1, delegate.loads)
            if (locked) assertEquals("1.0.0", delegate.loaded.single().version)
            assertFalse(plugins.listFiles()!!.any { it.name.endsWith(".part") || it.name.endsWith(".update") })
        }
    }

}
