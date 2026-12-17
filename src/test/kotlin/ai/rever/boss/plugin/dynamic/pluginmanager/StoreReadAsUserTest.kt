package ai.rever.boss.plugin.dynamic.pluginmanager

import ai.rever.boss.plugin.api.PluginLoaderDelegate
import ai.rever.boss.plugin.dynamic.pluginmanager.impl.PluginManagerAPIImpl
import com.risaboss.toolbox.downloadcenter.TransferReporter
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.postgrest.Postgrest
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.ByteArrayInputStream
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

/**
 * Store lookups for install, update and app_install read as the signed-in user, so an org-visible plugin (hidden from
 * the anonymous read by RLS) is found; the anonymous read stays the fallback. Live repro 2026-12-15: app_install of
 * the org-visible Groups Max app said "Plugin not found" while the catalogue listed it.
 */
class StoreReadAsUserTest {
    private class Conn(url: String, private val status: Int, private val body: String) : HttpURLConnection(URL(url)) {
        var down = false
        val headers = mutableMapOf<String, String>()
        override fun setRequestProperty(key: String, value: String) { headers[key] = value }
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode(): Int = if (down) throw java.net.SocketTimeoutException("connect timed out") else status
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
    }

    private class Fixture(val token: String, val userStatus: Int = 200, val storeDown: Boolean = false, val userPlugins: String, val userVersions: String,
                          val anonPlugins: String = "[]", val anonVersions: String = "[]") {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val anonTables = mutableListOf<String>()
        val userRequests = mutableListOf<Conn>()
        val client = createSupabaseClient("https://fixture.invalid", "fixture-key") {
            httpEngine = MockEngine { request ->
                val table = request.url.encodedPath.substringAfterLast('/')
                anonTables += table
                val body = if (table == "plugins") anonPlugins else anonVersions
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            install(Postgrest) { maxRetries = 0 }
        }
        private val loader = Proxy.newProxyInstance(PluginLoaderDelegate::class.java.classLoader,
            arrayOf(PluginLoaderDelegate::class.java)) { _, method, _ ->
            when (method.name) {
                "getAccessToken" -> token
                "getLoadedPlugins" -> emptyList<Any>()
                "getPluginsDirectory" -> System.getProperty("java.io.tmpdir")
                else -> error("Unexpected loader call: ${method.name}")
            }
        } as PluginLoaderDelegate
        private val reporter = object : TransferReporter {
            override val busyIds = MutableStateFlow<Set<String>>(emptySet())
            override fun begin(key: String, title: String, isUpdate: Boolean, onCancel: () -> Unit) = true
            override fun progress(key: String, fraction: Float) = Unit
            override fun downloading(key: String) = Unit
            override fun installing(key: String) = Unit
            override fun end(key: String) = Unit
        }
        val api = PluginManagerAPIImpl(scope, loader, reporter, client) { url ->
            val body = if ("/rest/v1/plugins?" in url) userPlugins else userVersions
            Conn(url, userStatus, body).also { it.down = storeDown; userRequests += it }
        }
        suspend fun close() { scope.cancel(); client.close() }
    }

    private val orgApp = """[{"id":"uuid-g","plugin_id":"ai.rever.maxapp.groups","display_name":"Groups","kind":"max-app","published":true}]"""
    private val versions = """[{"id":"v2","plugin_id":"uuid-g","version":"1.0.1"},{"id":"v1","plugin_id":"uuid-g","version":"1.0.0"}]"""

    @Test
    fun `missing or false publication metadata never authorizes app uninstall`() = runBlocking {
        for (row in listOf(orgApp.replace(",\"published\":true", ""), orgApp.replace("\"published\":true", "\"published\":false"))) {
            val f = Fixture(token = "user-jwt", userPlugins = row, userVersions = versions)
            try {
                assertEquals(false, f.api.fetchPluginDetails("ai.rever.maxapp.groups").getOrThrow().published)
            } finally { f.close() }
        }
    }

    @Test
    fun `an org-visible Max app is found by reading as the signed-in user`() = runBlocking {
        val f = Fixture(token = "user-jwt", userPlugins = orgApp, userVersions = versions)
        try {
            val item = f.api.fetchPluginDetails("ai.rever.maxapp.groups").getOrThrow()
            assertEquals("max-app", item.kind)
            assertTrue(item.published, "details must carry explicit publication to the uninstall gate")
            assertEquals("1.0.1", item.latestVersion)
            assertEquals(listOf("1.0.1", "1.0.0"), f.api.fetchPluginVersions("ai.rever.maxapp.groups").getOrThrow().map { it.version })
            assertTrue(f.anonTables.isEmpty(), "the anonymous read is only a fallback: ${f.anonTables}")
            f.userRequests.forEach {
                assertEquals("Bearer user-jwt", it.headers["Authorization"])
                assertTrue(it.headers["apikey"].orEmpty() != "user-jwt", "apikey stays the anon key")
            }
            val versionUrl = f.userRequests.first { "plugin_versions" in it.url.toString() }.url.toString()
            listOf("plugin_id=eq.uuid-g", "review_status=eq.approved", "channel=eq.stable", "sha256=neq.pending", "jar_size=gt.0")
                .forEach { assertTrue(it in versionUrl, "versions read as user keeps the published-only filter $it: $versionUrl") }
        } finally { f.close() }
    }

    @Test
    fun `a failed user read falls back to the anonymous read`() = runBlocking {
        val f = Fixture(token = "user-jwt", userStatus = 401, userPlugins = orgApp, userVersions = versions)
        try {
            val r = f.api.fetchPluginDetails("ai.rever.maxapp.groups")
            assertEquals("Plugin not found: ai.rever.maxapp.groups", r.exceptionOrNull()?.message)
            assertEquals(listOf("plugins"), f.anonTables)
        } finally { f.close() }
    }

    @Test
    fun `signed out reads anonymously and sends no user request`() = runBlocking {
        val f = Fixture(token = "", userPlugins = "[]", userVersions = "[]",
            anonPlugins = """[{"id":"uuid-p","plugin_id":"pub","display_name":"Pub","kind":"plugin"}]""",
            anonVersions = """[{"id":"v","plugin_id":"uuid-p","version":"2.0.0"}]""")
        try {
            val item = f.api.fetchPluginDetails("pub").getOrThrow()
            assertEquals("2.0.0", item.latestVersion)
            assertTrue(f.userRequests.isEmpty())
            assertEquals(listOf("plugins", "plugin_versions"), f.anonTables)
        } finally { f.close() }
    }

    @Test
    fun `a user read with no versions falls back to the anonymous versions`() = runBlocking {
        val f = Fixture(token = "user-jwt", userPlugins = orgApp, userVersions = "[]", anonVersions = versions)
        try {
            assertEquals("1.0.1", f.api.fetchPluginDetails("ai.rever.maxapp.groups").getOrThrow().latestVersion)
            assertEquals(listOf("plugin_versions"), f.anonTables)
        } finally { f.close() }
    }

    @Test
    fun `an unreachable store is reported as unreachable, not as plugin not found`() = runBlocking {
        val f = Fixture(token = "user-jwt", storeDown = true, userPlugins = orgApp, userVersions = versions)
        try {
            val r = f.api.fetchPluginDetails("ai.rever.maxapp.groups")
            val msg = r.exceptionOrNull()?.message.orEmpty()
            assertTrue(msg.startsWith("Plugin store unreachable"), msg)
            assertTrue(f.anonTables.isEmpty(), "no anonymous fallback that would say not found: ${f.anonTables}")
            assertTrue(f.api.fetchPluginVersions("ai.rever.maxapp.groups").isFailure)
        } finally { f.close() }
    }
}
