package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.repo.RepoManager
import com.cncverse.stremiobridge.state.RepoState
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import com.cncverse.stremiobridge.state.ServerState
import com.cncverse.stremiobridge.state.writeTextAtomic
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * The add-on's configure page: what Stremio opens from the add-on's "Configure" button.
 *
 * It edits the stream settings and the extension list (install, remove, switch on / off,
 * repositories) from any browser on the same device or local network. Everything it does is
 * the same code the app's screens call: [BridgeRuntime] for the extensions,
 * [StremioServer.updateStreamPrefs] for the settings.
 *
 * Anyone with the add-on's link can open it and see the settings and extensions. Saving any change
 * needs the configure password the owner sets in the app (Settings), unless the browser is on this
 * device or the local network, or already logged in to the website version. The password is never
 * sent to the page, and the page cannot change it: it is only set in the app.
 */
object WebConfigure {

    // ── the configure password (set in the app only) ──────────────────────────

    @Serializable
    data class Prefs(val password: String = "")

    private val prefsJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    @Volatile var prefs: Prefs = Prefs()
        private set
    private var file: File? = null

    fun load(cacheDir: String) {
        val f = File(cacheDir, "configure_prefs.json")
        file = f
        prefs = runCatching { prefsJson.decodeFromString<Prefs>(f.readText()) }.getOrDefault(Prefs())
    }

    /** Sets the password (4+ characters), or clears it with "" (then nobody outside the local network can save). */
    fun updatePassword(pw: String): String? {
        val p = pw.take(100)
        if (p.isNotEmpty() && p.trim().length < 4) return "Use at least 4 characters"
        prefs = Prefs(p)
        runCatching { file?.writeTextAtomic(prefsJson.encodeToString(prefs)) }
            .onFailure { ServerState.warn("Failed to save configure_prefs.json: ${it.message}") }
        return null
    }

    // 5 wrong passwords lock that address out for a minute
    private class Tries(var count: Int = 0, var until: Long = 0L)
    private val tries = ConcurrentHashMap<String, Tries>()

    /** The visitor's address: the one Cloudflare's tunnel reports (it arrives from this device), else the real one. */
    private fun ApplicationCall.who(): String {
        val remote = request.local.remoteAddress
        val viaTunnel = remote == "127.0.0.1" || remote == "localhost" || remote == "::1" || remote == "0:0:0:0:0:0:0:1"
        return if (viaTunnel) request.headers["CF-Connecting-IP"] ?: remote else remote
    }

    /** null when this request may save; else why not. Checks the X-Configure-Password header of a visitor. */
    private suspend fun ApplicationCall.saveRefusal(): String? {
        if (fromAnotherSite()) return "Open the configure page itself to change settings"
        if (isOwner()) return null
        val pw = prefs.password
        if (pw.length < 4) return "The owner has not set a configure password yet, so changes can only be saved from their own network"
        val given = request.headers["X-Configure-Password"].orEmpty()
        if (given.isEmpty()) return "Enter the configure password to save"
        val who = who()
        if (tries.size > 2_000) tries.entries.removeIf { System.currentTimeMillis() >= it.value.until }
        if (tries.size > 10_000) tries.clear()
        val t = tries.getOrPut(who) { Tries() }
        val allowed = synchronized(t) {
            val now = System.currentTimeMillis()
            when {
                now < t.until -> false
                ++t.count > 5 -> { t.count = 0; t.until = now + 60_000; false }
                else -> true
            }
        }
        if (!allowed) return "Too many wrong passwords - wait a minute"
        if (!MessageDigest.isEqual(given.toByteArray(), pw.toByteArray())) {
            kotlinx.coroutines.delay(800)
            return "Wrong configure password"
        }
        tries.remove(who)
        return null
    }

    fun Route.configureRoutes() {
        get("/configure") { call.respondConfigure() }
        get("/u/{profileId}/configure") { call.respondConfigure() }
        get("/configure/api/state") { call.json(stateJson(locked = !call.isOwner())) }
        post("/configure/api/settings") {
            call.configureApi {
                val f = call.form()
                fun text(key: String, old: String) = f[key]?.trim()?.take(500) ?: old
                fun bool(key: String, old: Boolean) = f[key]?.let { it == "1" || it == "true" } ?: old
                fun one(key: String, old: String, allowed: Set<String>) =
                    f[key]?.takeIf { it in allowed } ?: old
                StremioServer.changeStreamPrefs { p -> p.copy(
                    minResolution = text("minResolution", p.minResolution),
                    maxResolution = text("maxResolution", p.maxResolution),
                    hideHlsLinks = bool("hideHlsLinks", p.hideHlsLinks),
                    hideDirectFiles = bool("hideDirectFiles", p.hideDirectFiles),
                    hideHeaderLinks = bool("hideHeaderLinks", p.hideHeaderLinks),
                    waitForAll = bool("waitForAll", p.waitForAll),
                    searchLoad = one("searchLoad", p.searchLoad, setOf("gentle", "balanced", "fast", "superfast")),
                    subtitleLangs = text("subtitleLangs", p.subtitleLangs),
                    audioLangs = text("audioLangs", p.audioLangs),
                    groupBy = one("groupBy", p.groupBy, setOf("default", "provider")),
                    sortBy = one("sortBy", p.sortBy, setOf("default", "size")),
                    combineTv = bool("combineTv", p.combineTv),
                    combineShortDrama = bool("combineShortDrama", p.combineShortDrama),
                ) }
                call.json("""{"ok":true}""")
            }
        }
        post("/configure/api/plugin") {
            call.configureApi {
                val f = call.form()
                val action = f["action"].orEmpty()
                val name = f["internalName"].orEmpty()
                if (name.isBlank()) return@configureApi call.json("""{"ok":false,"error":"No extension name"}""")
                val error: String? = try {
                    when (action) {
                        "enable" -> { StremioServer.setPluginDisabled(name, false); null }
                        "disable" -> { StremioServer.setPluginDisabled(name, true); null }
                        "install" -> {
                            val repo = f["repoUrl"].orEmpty()
                            val ap = RepoState.availablePlugins.value.firstOrNull {
                                it.plugin.internalName == name && (repo.isEmpty() || it.repoEntry.url == repo)
                            }
                            if (ap == null) "Extension not found in the repositories"
                            else if (BridgeRuntime.installPlugin(ap)) null else "The install failed"
                        }
                        "uninstall" -> { BridgeRuntime.uninstallPlugin(name); null }
                        else -> "Unknown action"
                    }
                } catch (e: Throwable) {
                    e.message ?: e.javaClass.simpleName
                }
                call.json(if (error == null) """{"ok":true}""" else buildJsonObject {
                    put("ok", false); if (error != null) put("error", error)
                }.toString())
            }
        }
        post("/configure/api/repo") {
            call.configureApi {
                val f = call.form()
                val action = f["action"].orEmpty()
                val url = f["url"].orEmpty().trim().take(500)
                val error: String? = try {
                    when (action) {
                        "add" -> {
                            if (url.isBlank()) "Paste a repository address"
                            else {
                                val entry = BridgeRuntime.addRepo(url, autoInstallAll = false, disableNewPluginsByDefault = false)
                                entry?.error
                            }
                        }
                        "remove" -> { BridgeRuntime.removeRepo(url); null }
                        "refresh" -> { RepoManager.refreshAllRepos(); null }
                        else -> "Unknown action"
                    }
                } catch (e: Throwable) {
                    e.message ?: e.javaClass.simpleName
                }
                call.json(if (error == null) """{"ok":true}""" else buildJsonObject {
                    put("ok", false); if (error != null) put("error", error)
                }.toString())
            }
        }
    }

    // ── access ─────────────────────────────────────────────────────────────────

    private val PRIVATE_IP = Regex("^(10\\.|192\\.168\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.|169\\.254\\.|fe80:|f[cd][0-9a-f]{2}:)")

    /**
     * True when a different website's page sent this request. A browser on the local network needs no password, so any page open in
     * it could have changed the settings or installed an extension behind its owner's back.
     */
    private fun ApplicationCall.fromAnotherSite(): Boolean {
        if (request.headers["Sec-Fetch-Site"]?.lowercase() in setOf("cross-site")) return true
        val origin = request.headers[HttpHeaders.Origin] ?: return false
        val from = origin.substringAfter("://", "").lowercase()
        val here = listOfNotNull(request.headers[HttpHeaders.Host], request.headers["X-Forwarded-Host"]?.substringBefore(',')?.trim()).map { it.lowercase() }
        return from.isEmpty() || here.none { it.substringBefore(':') == from.substringBefore(':') }
    }

    /** Local machine or local network, or a browser already logged in to the website version: saves without a password. */
    private fun ApplicationCall.isOwner(): Boolean {
        // A tunnel request arrives from cloudflared on this device, but carries the visitor's address.
        // (any other forwarding service on this device names the visitor in X-Forwarded-For)
        val forwardedFor = request.headers["X-Forwarded-For"]?.substringBefore(',')?.trim()
        if (request.headers["CF-Connecting-IP"] == null && (forwardedFor.isNullOrEmpty() || PRIVATE_IP.containsMatchIn(forwardedFor) || forwardedFor.startsWith("127."))) {
            val host = request.local.remoteAddress
            if (host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
            if (PRIVATE_IP.containsMatchIn(host)) return true
        }
        // Through the tunnel: only for someone who already logged in at /home.
        return WebSite.isAuthedCookie(request.cookies[WebSite.AUTH_COOKIE])
    }

    private suspend fun ApplicationCall.respondConfigure() {
        response.header(HttpHeaders.CacheControl, "no-store")
        respondText(HTML, ContentType.Text.Html)
    }

    /** The posted form; empty when it cannot be read (it was answered with "500", and the page said nothing). */
    internal suspend fun ApplicationCall.form(): Parameters = try { receiveParameters() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { Parameters.Empty }

    private suspend fun ApplicationCall.configureApi(block: suspend () -> Unit) {
        saveRefusal()?.let { why ->
            json(buildJsonObject { put("ok", false); put("error", why); put("needPassword", true) }.toString())
            return
        }
        response.header(HttpHeaders.CacheControl, "no-store")
        block()
    }

    private suspend fun ApplicationCall.json(body: String) {
        response.header(HttpHeaders.CacheControl, "no-store")
        respondText(body, ContentType.Application.Json)
    }

    // ── state ──────────────────────────────────────────────────────────────────

    private fun stateJson(locked: Boolean): String {
        val installed = RepoState.installedPlugins.value
        val available = RepoState.availablePlugins.value
        val repos = RepoState.repos.value
        val disabled = StremioServer.disabledPlugins.toSet()
        val p = StremioServer.streamPrefs
        return buildJsonObject {
            // whether saving needs the configure password (never the password itself)
            put("locked", locked)
            put("passwordSet", prefs.password.length >= 4)
            put("repos", buildJsonArray {
                repos.forEach { r ->
                    add(buildJsonObject {
                        put("url", r.url)
                        put("name", r.name)
                        r.error?.let { put("error", it) }
                        put("count", available.count { it.repoEntry.url == r.url })
                    })
                }
            })
            put("installed", buildJsonArray {
                installed.sortedBy { it.displayName.lowercase() }.forEach { i ->
                    add(buildJsonObject {
                        put("internalName", i.internalName)
                        put("name", i.displayName)
                        put("version", i.version)
                        put("repoUrl", i.repoUrl)
                        put("enabled", i.internalName !in disabled)
                        i.iconUrl?.let { put("icon", it) }
                        i.language?.let { put("language", it) }
                        put("types", buildJsonArray { i.tvTypes.forEach { add(it) } })
                    })
                }
            })
            put("available", buildJsonArray {
                available.sortedBy { it.plugin.name.lowercase() }.forEach { a ->
                    add(buildJsonObject {
                        put("internalName", a.plugin.internalName)
                        put("name", a.plugin.name)
                        put("version", a.plugin.version)
                        put("repoUrl", a.repoEntry.url)
                        put("repoName", a.repoEntry.name.ifBlank { a.repoEntry.url })
                        put("installed", RepoState.isInstalled(a.plugin.internalName))
                        a.plugin.iconUrl?.let { put("icon", it) }
                        a.plugin.language?.let { put("language", it) }
                        a.plugin.description?.let { put("description", it.take(300)) }
                        put("types", buildJsonArray { a.plugin.tvTypes.orEmpty().forEach { add(it) } })
                    })
                }
            })
            put("settings", buildJsonObject {
                put("minResolution", p.minResolution)
                put("maxResolution", p.maxResolution)
                put("hideHlsLinks", p.hideHlsLinks)
                put("hideDirectFiles", p.hideDirectFiles)
                put("hideHeaderLinks", p.hideHeaderLinks)
                put("waitForAll", p.waitForAll)
                put("searchLoad", p.searchLoad)
                put("subtitleLangs", p.subtitleLangs)
                put("audioLangs", p.audioLangs)
                put("groupBy", p.groupBy)
                put("sortBy", p.sortBy)
                put("combineTv", p.combineTv)
                put("combineShortDrama", p.combineShortDrama)
            })
        }.toString()
    }

    // ── the page ───────────────────────────────────────────────────────────────

    private val HTML = """<!doctype html>
<html lang="en"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>CNCVerse Bridge - Configure</title>
<style>
:root{--bg:#0a1215;--s1:#101c20;--s2:#17272c;--line:#223539;--tx:#e8efec;--mut:#8aa09b;--lamp:#ffb23e;--bad:#ff8a7a;--ok:#7ee0a0}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--tx);font:15px/1.45 system-ui,-apple-system,Segoe UI,sans-serif}
header{padding:22px 20px 10px;border-bottom:1px solid var(--line)}h1{margin:0;font-size:24px}h1 i{font-style:normal;color:var(--lamp)}
header p{margin:6px 0 0;color:var(--mut)}
main{max-width:900px;margin:0 auto;padding:16px 20px 60px}
section{margin-top:22px}h2{font-size:19px;margin:0 0 10px}
.card{background:var(--s1);border:1px solid var(--line);border-radius:8px;padding:12px 14px;margin:8px 0}
.row{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
.row .grow{flex:1;min-width:180px}
.name{font-weight:650}.meta{color:var(--mut);font-size:12.5px}
.badge{font-size:11px;padding:2px 8px;border-radius:99px;background:var(--s2);color:var(--mut)}
.badge.on{background:#15301f;color:var(--ok)}.badge.off{background:#331a1a;color:var(--bad)}
button{cursor:pointer;border:1px solid var(--line);border-radius:6px;background:var(--s2);color:var(--tx);padding:7px 12px;font:inherit;font-size:13px}
button:hover{border-color:var(--lamp)}button.primary{background:var(--lamp);color:#1a1204;border-color:var(--lamp);font-weight:650}
button.danger{color:var(--bad)}input[type=text],input[type=password],select{background:var(--s2);border:1px solid var(--line);color:var(--tx);border-radius:6px;padding:8px 10px;font:inherit;min-width:0}
label.f{display:flex;align-items:center;gap:10px;margin:7px 0}label.f span{flex:0 0 210px;color:var(--mut)}
label.f select,label.f input[type=text]{flex:1}
label.c{display:flex;align-items:center;gap:8px;margin:7px 0}
.group{margin:12px 0}.group h3{margin:8px 0;font-size:15px;color:var(--lamp)}
#msg{position:fixed;left:50%;bottom:18px;transform:translateX(-50%);background:var(--s2);border:1px solid var(--line);padding:9px 14px;border-radius:8px;display:none;max-width:90vw}
.hint{color:var(--mut);font-size:12.5px;margin:4px 0 8px}
</style></head><body>
<header><h1>CNCVerse <i>Bridge</i></h1><p>Configure the add-on: extensions and stream settings.</p>
<div id="lock" class="row" style="display:none;margin-top:10px"><input type="password" id="cpw" placeholder="Configure password (needed to save)" class="grow" autocomplete="current-password"><span class="meta" id="locknote"></span></div></header>
<main>
<section>
 <h2>Extensions</h2>
 <p class="hint">Installed extensions can be switched on or off and removed. Extensions from the repositories can be installed here.</p>
 <div id="repos"></div>
 <div id="installed"></div>
 <div id="available"></div>
</section>
<section>
 <h2>Stream settings</h2>
 <form id="sf" onsubmit="return false"><div id="fields" class="card"></div><button class="primary" id="save">Save settings</button></form>
</section>
</main>
<div id="msg"></div>
<script>
var state=null;
function h(tag,cls,text){var e=document.createElement(tag);if(cls)e.className=cls;if(text!=null)e.textContent=text;return e}
function toast(t,bad){var m=document.getElementById('msg');m.textContent=t;m.style.borderColor=bad?'#a33':'#223539';m.style.display='block';clearTimeout(toast.t);toast.t=setTimeout(function(){m.style.display='none'},3500)}
function pw(){var e=document.getElementById('cpw');return e?e.value:''}
function post(path,params){var b=new URLSearchParams();Object.keys(params).forEach(function(k){b.append(k,params[k])});
 var hd={'Content-Type':'application/x-www-form-urlencoded'};if(pw())hd['X-Configure-Password']=pw();
 return fetch(path,{method:'POST',credentials:'same-origin',headers:hd,body:b.toString()}).then(function(r){return r.json()}).then(function(d){if(!d.ok){if(d.needPassword)document.getElementById('cpw').focus();throw new Error(d.error||'Failed')}return d})}
function load(){return fetch('configure/api/state',{credentials:'same-origin'}).then(function(r){return r.json()}).then(function(s){state=s;drawLock();draw()})}
function drawLock(){var l=document.getElementById('lock');l.style.display=state.locked?'flex':'none';
 document.getElementById('locknote').textContent=state.passwordSet?'Anyone can look; saving needs the password set in the app.':'Saving is only possible from the owner\'s own network.'}
function action(path,params,msg){post(path,params).then(function(){toast(msg);return load()}).catch(function(e){toast(e.message,true);return load()})}
function draw(){drawRepos();drawInstalled();drawAvailable();drawSettings()}
function drawRepos(){var box=document.getElementById('repos');box.textContent='';
 var c=h('div','card');c.appendChild(h('div','name','Repositories'));
 state.repos.forEach(function(r){var row=h('div','row');var n=h('div','grow');n.appendChild(h('div','name',r.name||r.url));n.appendChild(h('div','meta',r.url+'  ·  '+r.count+' extension(s)'+(r.error?'  ·  '+r.error:'')));
  row.appendChild(n);var rm=h('button','danger','Remove');rm.onclick=function(){if(confirm('Remove this repository and its extensions?'))action('configure/api/repo',{action:'remove',url:r.url},'Repository removed')};row.appendChild(rm);c.appendChild(row)});
 var add=h('div','row');var inp=document.createElement('input');inp.type='text';inp.placeholder='Repository URL or short code';inp.className='grow';add.appendChild(inp);
 var ab=h('button','primary','Add repository');ab.onclick=function(){if(!inp.value.trim())return;action('configure/api/repo',{action:'add',url:inp.value.trim()},'Repository added')};add.appendChild(ab);
 var rb=h('button',null,'Refresh all');rb.onclick=function(){action('configure/api/repo',{action:'refresh'},'Repositories refreshed')};add.appendChild(rb);
 c.appendChild(add);box.appendChild(c)}
function drawInstalled(){var box=document.getElementById('installed');box.textContent='';
 var c=h('div','card');c.appendChild(h('div','name','Installed ('+state.installed.length+')'));
 if(!state.installed.length)c.appendChild(h('div','meta','No extension installed yet.'));
 state.installed.forEach(function(i){var row=h('div','row');var n=h('div','grow');n.appendChild(h('div','name',i.name+'  '));
  n.appendChild(h('div','meta','v'+i.version+'  ·  '+(i.types||[]).join(', ')+(i.language?'  ·  '+i.language:'')));
  var b=h('span','badge '+(i.enabled?'on':'off'),i.enabled?'On':'Off');n.appendChild(b);row.appendChild(n);
  var tg=h('button',null,i.enabled?'Switch off':'Switch on');tg.onclick=function(){action('configure/api/plugin',{action:i.enabled?'disable':'enable',internalName:i.internalName},i.enabled?'Extension switched off':'Extension switched on')};row.appendChild(tg);
  var rm=h('button','danger','Remove');rm.onclick=function(){if(confirm('Remove '+i.name+'?'))action('configure/api/plugin',{action:'uninstall',internalName:i.internalName},'Extension removed')};row.appendChild(rm);
  c.appendChild(row)});box.appendChild(c)}
function drawAvailable(){var box=document.getElementById('available');box.textContent='';
 var by={};state.available.forEach(function(a){if(a.installed)return;(by[a.repoUrl]=by[a.repoUrl]||[]).push(a)});
 var total=0;Object.keys(by).forEach(function(k){total+=by[k].length});
 var c=h('div','card');c.appendChild(h('div','name','Available ('+total+')'));
 var flt=document.createElement('input');flt.type='text';flt.placeholder='Filter by name';flt.style.width='100%';flt.style.margin='8px 0';
 c.appendChild(flt);var list=h('div');c.appendChild(list);
 var drawList=function(){list.textContent='';var q=flt.value.toLowerCase();var n=0;
  Object.keys(by).sort().forEach(function(rk){var arr=by[rk].filter(function(a){return !q||a.name.toLowerCase().indexOf(q)>=0});if(!arr.length)return;
   var grp=h('div','group');grp.appendChild(h('h3',null,(arr[0].repoName||rk)+' ('+arr.length+')'));
   arr.forEach(function(a){if(n++>400)return;var row=h('div','row');var t=h('div','grow');t.appendChild(h('div','name',a.name));t.appendChild(h('div','meta','v'+a.version+'  ·  '+(a.types||[]).join(', ')+(a.language?'  ·  '+a.language:'')));row.appendChild(t);
    var b=h('button','primary','Install');b.onclick=function(){action('configure/api/plugin',{action:'install',internalName:a.internalName,repoUrl:a.repoUrl},'Installing '+a.name+'...')};row.appendChild(b);grp.appendChild(row)});
   list.appendChild(grp)})};
 flt.oninput=drawList;drawList();box.appendChild(c)}
var FIELDS=[
 ['minResolution','Minimum resolution','select',[['','Any'],['360p','360p'],['480p','480p'],['720p','720p'],['1080p','1080p'],['2160p','2160p']]],
 ['maxResolution','Maximum resolution','select',[['','No cap'],['480p','480p'],['720p','720p'],['1080p','1080p'],['2160p','2160p']]],
 ['hideHlsLinks','Hide HLS links','bool'],
 ['hideDirectFiles','Hide direct files','bool'],
 ['hideHeaderLinks','Hide links that need headers','bool'],
 ['waitForAll','Show results once, after all extensions answered','bool'],
 ['searchLoad','Search load','select',[['gentle','Gentle (4)'],['balanced','Balanced (8)'],['fast','Fast (12)'],['superfast','Superfast (16)']]],
 ['subtitleLangs','Subtitle languages (in order)','text'],
 ['audioLangs','Audio languages (in order)','text'],
 ['groupBy','Group links by','select',[['default','Quality'],['provider','Extension']]],
 ['sortBy','Order inside a group','select',[['default','Default'],['size','File size']]],
 ['combineTv','One combined TV catalog','bool'],
 ['combineShortDrama','One combined short-drama catalog','bool']
];
function drawSettings(){var box=document.getElementById('fields');box.textContent='';var s=state.settings;
 FIELDS.forEach(function(f){var k=f[0],label=f[1],kind=f[2],v=s[k];
  if(kind==='bool'){var l=h('label','c');var cb=document.createElement('input');cb.type='checkbox';cb.checked=!!v;cb.dataset.k=k;l.appendChild(cb);l.appendChild(h('span',null,label));box.appendChild(l);return}
  var l2=h('label','f');l2.appendChild(h('span',null,label));
  if(kind==='select'){var sel=document.createElement('select');sel.dataset.k=k;f[3].forEach(function(o){var op=document.createElement('option');op.value=o[0];op.textContent=o[1];if(String(v)===o[0])op.selected=true;sel.appendChild(op)});l2.appendChild(sel)}
  else{var inp=document.createElement('input');inp.type='text';inp.value=v||'';inp.dataset.k=k;l2.appendChild(inp)}
  box.appendChild(l2)});
 function form(){var p={};FIELDS.forEach(function(f){var el=document.querySelector('[data-k="'+f[0]+'"]');if(!el)return;p[f[0]]=f[2]==='bool'?(el.checked?'1':'0'):el.value});return p}
 // only what was changed on this page is sent: what the app changed since the page was opened stays
 var was=form();document.getElementById('save').onclick=function(){var p=form();Object.keys(p).forEach(function(k){if(p[k]===was[k])delete p[k]});action('configure/api/settings',p,'Settings saved')}}
load().catch(function(){document.getElementById('msg').textContent='Could not read the settings. Reload the page.';document.getElementById('msg').style.display='block'});
</script>
</body></html>"""
}
