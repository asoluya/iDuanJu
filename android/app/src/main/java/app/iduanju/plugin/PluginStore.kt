package app.iduanju.plugin

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import app.iduanju.core.plugin.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Installed idj1 plugins (iOS PluginStore): files/plugins/<id>/{bundle.idjplugin,storage.json}; index in prefs. */
class PluginStore(private val ctx: Context,
    // Injectable only as an app-code dependency for deterministic native storage tests.
    // Production callers keep the HTTPS/NetGuard/capped downloader below.
    private val subscriptionLoader: (String) -> String = { download(it) }
) {
    data class Installed(
        val id: String, val name: String, val type: String, val adult: Boolean, val version: String, val enabled: Boolean, val origin: String,
        val extraDomains: List<String> = emptyList(),
    ) {
        fun toJSON() = JSONObject().put("id", id).put("name", name).put("type", type).put("adult", adult).put("version", version).put("enabled", enabled).put("origin", origin)
            .apply { if (extraDomains.isNotEmpty()) put("extraDomains", JSONArray(extraDomains)) }
        companion object {
            fun of(o: JSONObject): Installed {
                val arr = o.optJSONArray("extraDomains")
                val extra = if (arr != null) {
                    (0 until arr.length()).mapNotNull { idx -> DomainRule.parse(arr.optString(idx))?.text }.distinct()
                } else emptyList()
                return Installed(o.optString("id"), o.optString("name"), o.optString("type"), o.optBoolean("adult"), o.optString("version"), o.optBoolean("enabled", true), o.optString("origin"), extra)
            }
        }
    }

    private val sp = ctx.getSharedPreferences("idj", Context.MODE_PRIVATE)
    private val root = File(ctx.filesDir, "plugins")
    val plugins = mutableStateListOf<Installed>()
    private val live = HashMap<String, PluginVideo>()
    val logs = HashMap<String, ArrayDeque<String>>()

    init { try { val a = JSONArray(sp.getString(KEY, "[]")); for (i in 0 until a.length()) plugins.add(Installed.of(a.getJSONObject(i))) } catch (_: Exception) {} }
    private fun save() { sp.edit().putString(KEY, JSONArray(plugins.map { it.toJSON() }).toString()).apply() }

    fun log(id: String, m: String) {
        android.util.Log.i("idj-plugin", "[$id] $m")
        synchronized(logs) { val q = logs.getOrPut(id) { ArrayDeque() }; q.addLast(m); while (q.size > 200) q.removeFirst() }
    }

    /** Validates + test-loads in a fresh engine before saving (a broken plugin never gets installed). */
    fun install(text: String, origin: String = "manual"): Installed {
        val b = PluginBundle.parse(text)
        val dir = File(root, b.manifest.id)
        val probe = PluginInstance(b, PluginHost(b.manifest, dir, log = { log(b.manifest.id, it) }), ::QuickJSEngine)
        probe.close()
        dir.mkdirs(); File(dir, "bundle.idjplugin").writeText(text)
        synchronized(live) { live.remove(b.manifest.id)?.inst?.close() }
        val m = b.manifest
        val prev = plugins.firstOrNull { it.id == m.id }
        val rec = Installed(m.id, m.name, m.typeRaw, m.adult, m.version, prev?.enabled ?: true, origin, prev?.extraDomains.orEmpty())
        val i = plugins.indexOfFirst { it.id == m.id }
        if (i >= 0) plugins[i] = rec else plugins.add(rec)
        save(); log(m.id, "✓ 已安装 ${m.name} ${m.version}")
        return rec
    }

    fun remove(id: String) {
        synchronized(live) { live.remove(id)?.inst?.close() }
        app.iduanju.ui.components.DomainAuthHost.clearDenials(id)
        File(root, id).deleteRecursively(); plugins.removeAll { it.id == id }; save()
    }

    /** User-granted extra domains for a plugin (persisted on the install record). */
    fun extraDomains(id: String): List<String> = plugins.firstOrNull { it.id == id }?.extraDomains.orEmpty()

    /** The plugin's declared manifest, parsed from its bundle file (no live instance is created). */
    fun manifest(id: String): PluginManifest? = runCatching {
        val text = File(root, "$id/bundle.idjplugin").takeIf { it.exists() }?.readText() ?: return null
        PluginBundle.parse(text).manifest
    }.getOrNull()

    fun addDomain(id: String, domain: String): Boolean {
        val rule = DomainRule.parse(domain) ?: return false
        val i = plugins.indexOfFirst { it.id == id }
        if (i < 0) return false
        val cur = plugins[i]
        val next = if (rule.text in cur.extraDomains) cur.extraDomains else (cur.extraDomains + rule.text)
        plugins[i] = cur.copy(extraDomains = next)
        save()
        synchronized(live) { live[id]?.inst?.host?.addExtraDomain(rule.text) }
        app.iduanju.ui.components.DomainAuthHost.clearDenials(id)
        log(id, "✓ 已授权域名 ${rule.text}")
        return true
    }

    fun removeDomain(id: String, domain: String) {
        val normalized = DomainRule.parse(domain)?.text ?: domain.trim().lowercase()
        synchronized(live) { live.remove(id)?.inst?.close() }
        val i = plugins.indexOfFirst { it.id == id }
        if (i >= 0) {
            val cur = plugins[i]
            plugins[i] = cur.copy(extraDomains = cur.extraDomains.filterNot { it == normalized })
            save()
        }
        app.iduanju.ui.components.DomainAuthHost.clearDenials(id)
        log(id, "已移除授权域名 $normalized")
    }

    /** One-time auto-install of the plugins bundled in assets/plugins: each bundled id is seeded at most once (recorded in prefs), so a plugin the user removes is never resurrected. Blocking; call off the main thread. */
    fun seedBundled() {
        val done = sp.getStringSet("bundledSeeded", emptySet())!!.toMutableSet()
        var changed = false
        for (f in bundled()) {
            val text = runCatching { bundledText(f) }.getOrNull() ?: continue
            val id = runCatching { PluginBundle.parse(text).manifest.id }.getOrNull() ?: continue
            if (id in done) continue
            if (plugins.none { it.id == id }) runCatching { install(text, "内置") }
            done += id; changed = true
        }
        if (changed) sp.edit().putStringSet("bundledSeeded", done).apply()
        // One-time: the patched subscription Hongguo (com.iduanju.hongguo, now the bundled file) replaces the legacy bundled Hongguo.
        if (!sp.getBoolean("hongguoSwapped", false)) {
            val legacy = plugins.firstOrNull { it.id == "com.idj.bundled.hongguo" }
            if (legacy != null && legacy.origin == "内置" && plugins.any { it.id == "com.iduanju.hongguo" }) {
                runCatching { remove(legacy.id) }
            }
            sp.edit().putBoolean("hongguoSwapped", true).apply()
        }
        // Bundled updates: a bundled plugin still installed from us (origin 内置) is
        // refreshed in place when the shipped bundle is newer. Plugins the user removed
        // are not in the list and stay removed; manual/subscription installs of the
        // same id are untouched. install() preserves the enabled state.
        for (f in bundled()) {
            val text = runCatching { bundledText(f) }.getOrNull() ?: continue
            val m = runCatching { PluginBundle.parse(text).manifest }.getOrNull() ?: continue
            val cur = plugins.firstOrNull { it.id == m.id } ?: continue
            if (cur.origin != "内置") continue
            if (versionNewer(m.version, cur.version)) runCatching { install(text, "内置") }
        }
    }

    private fun versionNewer(a: String, b: String): Boolean {
        val pa = a.split('.'); val pb = b.split('.')
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i)?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.toIntOrNull() ?: 0
            if (x != y) return x > y
        }
        return false
    }

    /** One-time seed of the official plugin subscription: added once (recorded in prefs); if the user removes it, it never comes back. A failed fetch leaves the seed pending so the next launch retries. Blocking; call off the main thread. */
    fun seedDefaultSubscription() {
        if (sp.getBoolean("defaultSubSeeded", false)) return
        if (subscriptions.any { it.url == DEFAULT_SUB_URL }) { sp.edit().putBoolean("defaultSubSeeded", true).apply(); return }
        runCatching { addSubscription(DEFAULT_SUB_URL) }
            .onSuccess { sp.edit().putBoolean("defaultSubSeeded", true).apply() }
    }

    fun setEnabled(id: String, on: Boolean) { val i = plugins.indexOfFirst { it.id == id }; if (i >= 0) { plugins[i] = plugins[i].copy(enabled = on); save() } }

    fun visible(adultUnlocked: Boolean) = plugins.filter { it.enabled && (!it.adult || adultUnlocked) }

    /** Loaded video/shortdrama provider (lazily creates the QuickJS instance on the caller's IO thread). */
    fun video(id: String): PluginVideo = synchronized(live) {
        live[id]?.takeIf { it.inst.broken == null }?.let { return it }
        val text = File(root, "$id/bundle.idjplugin").takeIf { it.exists() }?.readText() ?: throw PluginException("E_INTERNAL", "插件未安装")
        val b = PluginBundle.parse(text)
        val initialExtra = extraDomains(id)
        val host = PluginHost(b.manifest, File(root, id), extraDomains = initialExtra, log = { log(id, it) }).apply {
            onVerifyRequired = { url ->
                app.iduanju.ui.components.SiteVerifyHost.requestUserVerificationBlocking(b.manifest.name, url) { rawCookies, ua ->
                    if (ua.isNotBlank()) learnedUA = ua
                    importCookies(url, rawCookies)
                }
            }
            onDomainPermissionRequired = { reqHost ->
                app.iduanju.ui.components.DomainAuthHost.requestApprovalBlocking(
                    pluginId = id,
                    pluginName = b.manifest.name,
                    rawHost = reqHost,
                    isAlreadyAllowed = { DomainPolicy(b.manifest.httpDomains + currentExtraDomains()).allows(reqHost) },
                    onGrant = { ruleText ->
                        addExtraDomain(ruleText)
                        addDomain(id, ruleText)
                    },
                )
            }
        }
        val v = PluginVideo(PluginInstance(b, host, ::QuickJSEngine), extraDomains = initialExtra)
        live[id] = v; v
    }

    /** Comic plugin as a manga provider (shares the QuickJS instance with [video]). */
    fun comic(id: String): app.iduanju.core.plugin.PluginComic {
        val v = video(id); val m = v.inst.bundle.manifest
        return app.iduanju.core.plugin.PluginComic(v.inst, m.name, m.description ?: "JS 插件")
    }
    /** Media allow-list for idjimg:// refs (manifest media + http + user-granted domains); null when the plugin is missing or disabled. */
    fun mediaPolicy(id: String): app.iduanju.core.plugin.DomainPolicy? {
        if (plugins.none { it.id == id && it.enabled }) return null
        return runCatching { video(id).inst.bundle.manifest }.getOrNull()?.let { app.iduanju.core.plugin.DomainPolicy(it.mediaDomains + it.httpDomains + extraDomains(id)) }
    }

    // MARK: subscriptions (iOS PluginStore.subscriptions, key stv.plugins.subscriptions)
    val subscriptions = mutableStateListOf<PluginSubscription>().also { l ->
        runCatching { val a = JSONArray(sp.getString(SUBS, "[]")); for (i in 0 until a.length()) l.add(PluginSubscription.fromJSON(a.getJSONObject(i))) }
    }
    private fun saveSubs() { sp.edit().putString(SUBS, JSONArray(subscriptions.map { it.toJSON() }).toString()).apply() }
    fun addSubscription(url: String): PluginSubscription {
        val u = url.trim()
        val sub = PluginSubscription.apply(subscriptionLoader(u), u)
        subscriptions.removeAll { it.url == u }; subscriptions.add(sub); saveSubs(); return sub
    }
    fun refreshSubscriptions() {
        for (i in subscriptions.indices) {
            val s = subscriptions[i]
            subscriptions[i] = runCatching { PluginSubscription.apply(subscriptionLoader(s.url), s.url) }.getOrElse { s.copy(error = (it as? PluginException)?.friendly ?: it.message) }
        }
        saveSubs()
    }
    fun removeSubscription(url: String) { subscriptions.removeAll { it.url == url }; saveSubs() }

    sealed class Pasted {
        data class Plugin(val rec: Installed) : Pasted()
        data class Subscription(val sub: PluginSubscription) : Pasted()
    }
    /** iOS PluginInstaller.interpret: an https manifest / .idjplugin / subscription / M3U URL, or a pasted bundle or M3U. Blocking. */
    fun interpret(text: String, origin: String? = null, name: String? = null): Pasted {
        val t = text.trim()
        if (M3UImport.isChannelList(t)) return Pasted.Plugin(installM3U(t, null, name, origin ?: "paste"))
        if (!t.startsWith("https://") && !t.startsWith("http://")) {
            return Pasted.Plugin(install(t, origin ?: "paste"))
        }
        val body = download(t)
        if (M3UImport.isChannelList(body)) return Pasted.Plugin(installM3U(body, t, name, origin ?: t))
        val o = runCatching { JSONObject(body) }.getOrNull() ?: throw PluginException("E_INSTALL", "这个链接不是插件 manifest / .idjplugin / 订阅列表 / M3U")
        return when {
            PluginSubscription.isSubscription(o) -> Pasted.Subscription(addSubscription(t))
            o.has("manifest") -> Pasted.Plugin(install(body, origin ?: t))
            o.has("schema") -> {
                val entry = o.optString("entry")
                if (!Regex("^[A-Za-z0-9_-]+\\.js$").matches(entry)) throw PluginException("E_INSTALL", "entry 地址无效")
                val js = download(java.net.URI(t).resolve(entry).toString())
                Pasted.Plugin(install(PluginSubscription.bundleFromManifest(body, js), origin ?: t))
            }
            else -> throw PluginException("E_INSTALL", "这个链接不是插件 manifest / .idjplugin / 订阅列表")
        }
    }

    /** A reviewed M3U channel list becomes a static video plugin, under the same rules as scripts/source-compat/m3u_to_idj.py. */
    private fun installM3U(text: String, url: String?, name: String?, origin: String): Installed {
        val channels = try { M3UImport.parse(text, url) } catch (e: M3UImport.Rejected) { throw PluginException("E_INSTALL", "M3U 导入失败：${e.message}") }
        val title = name?.trim()?.takeIf { it.isNotEmpty() } ?: url?.let(M3UImport::nameFromUrl) ?: "M3U 频道列表"
        return install(M3UImport.bundle(channels, title, M3UImport.importId(url ?: text), author = "M3U 导入"), origin)
    }

    /** iOS bundles adult comic plugins under 推荐插件 (never auto-installed). */
    fun bundled(): List<String> = runCatching { ctx.assets.list("plugins")?.filter { it.endsWith(".idjplugin") }?.sorted() ?: emptyList() }.getOrDefault(emptyList())
    fun bundledText(name: String): String = ctx.assets.open("plugins/$name").use { it.readBytes().toString(Charsets.UTF_8) }
    /** (file, manifest) for 推荐插件; unparsable files are skipped. */
    fun bundledManifests(): List<Pair<String, PluginManifest>> = bundled().mapNotNull { f -> runCatching { f to PluginBundle.parse(bundledText(f)).manifest }.getOrNull() }

    companion object {
        const val KEY = "stv.plugins.index"
        const val SUBS = "stv.plugins.subscriptions"
        const val DEFAULT_SUB_URL = "https://raw.githubusercontent.com/my-name-is-alan/iDuanJu/plugin/subscription.json"
        private val http = okhttp3.OkHttpClient.Builder().callTimeout(20, java.util.concurrent.TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()

        fun checkedDownloadURL(value:String):okhttp3.HttpUrl {
            val u=value.toHttpUrlOrNull()?:throw PluginException("E_INSTALL","插件地址无效")
            if(u.scheme!="https"||u.username.isNotEmpty()||u.password.isNotEmpty()||u.port!=443||app.iduanju.core.util.NetGuard.isIPLiteral(u.host))throw PluginException("E_INSTALL","插件/订阅地址只支持无凭证的 HTTPS 公网域名和443端口")
            return u
        }
        /** Validate every redirect BEFORE fetching it; no implicit HTTPS downgrade or private target. */
        fun download(url:String):String {
            var next=url
            for(hop in 0..5){
                val u=checkedDownloadURL(next)
                if(app.iduanju.core.util.NetGuard.resolvesToBlocked(u.host))throw PluginException("E_INSTALL","插件/订阅地址解析到本机或内网，已拦截")
                http.newCall(okhttp3.Request.Builder().url(u).build()).execute().use{r->
                    val location=r.header("Location")
                    if(r.code in listOf(301,302,303,307,308)&&location!=null){
                        if(hop==5)throw PluginException("E_INSTALL","插件跳转过多")
                        next=u.resolve(location)?.toString()?:throw PluginException("E_INSTALL","跳转地址无效")
                    }else{
                        if(!r.isSuccessful)throw PluginException("E_INSTALL","下载失败 HTTP ${r.code}")
                        val b=r.body?.byteStream()?.use{PluginHost.readCapped(it,(2 shl 20)+1)}?:ByteArray(0)
                        if(b.size>2 shl 20)throw PluginException("E_INSTALL","插件文件超过 2MB")
                        return String(b,Charsets.UTF_8)
                    }
                }
            }
            throw PluginException("E_INSTALL","插件跳转过多")
        }
    }
}
