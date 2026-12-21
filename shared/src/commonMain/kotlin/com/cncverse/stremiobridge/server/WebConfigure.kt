package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.repo.RepoManager
import com.cncverse.stremiobridge.state.RepoState
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*

/**
 * The add-on's configure page: what Stremio opens from the add-on's "Configure" button.
 *
 * It edits the stream settings and the extension list (install, remove, switch on / off,
 * repositories) from any browser on the same device or local network. Everything it does is
 * the same code the app's screens call: [BridgeRuntime] for the extensions,
 * [StremioServer.updateStreamPrefs] for the settings.
 *
 * It is deliberately only reachable from the local machine or the local network: the add-on
 * link itself may be exposed through a tunnel, and a settings page open to the internet would
 * let anybody change this device's bridge.
 */
object WebConfigure {

    fun Route.configureRoutes() {
        get("/configure") { call.respondConfigure() }
        get("/u/{profileId}/configure") { call.respondConfigure() }
        get("/configure/api/state") { call.configureApi { call.json(stateJson()) } }
        post("/configure/api/settings") {
            call.configureApi {
                val f = call.receiveParameters()
                val p = StremioServer.streamPrefs
                fun text(key: String, old: String) = f[key]?.trim()?.take(500) ?: old
                fun bool(key: String, old: Boolean) = f[key]?.let { it == "1" || it == "true" } ?: old
                fun one(key: String, old: String, allowed: Set<String>) =
                    f[key]?.takeIf { it in allowed } ?: old
                val np = p.copy(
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
                )
                StremioServer.updateStreamPrefs(np)
                call.json("""{"ok":true}""")
            }
        }
        post("/configure/api/plugin") {
            call.configureApi {
                val f = call.receiveParameters()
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
                val f = call.receiveParameters()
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

    /** Local machine or local network, or a browser already logged in to the website version. */
    private fun ApplicationCall.mayConfigure(): Boolean {
        // A tunnel request arrives from cloudflared on this device, but carries the visitor's address.
        if (request.headers["CF-Connecting-IP"] == null) {
            val host = request.local.remoteHost
            if (host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
            if (PRIVATE_IP.containsMatchIn(host)) return true
        }
        // Through the tunnel: only for someone who already logged in at /home.
        return WebSite.isAuthedCookie(request.cookies[WebSite.AUTH_COOKIE])
    }

    private suspend fun ApplicationCall.respondConfigure() {
        if (!mayConfigure()) {
            respondText(
                "The configure page can only be opened on the device running CNCVerse Bridge, from the same local " +
                    "network, or through the tunnel after logging in at /home (website version).",
                ContentType.Text.Plain, HttpStatusCode.Forbidden,
            )
            return
        }
        response.header(HttpHeaders.CacheControl, "no-store")
        respondText(HTML, ContentType.Text.Html)
    }

    private suspend fun ApplicationCall.configureApi(block: suspend () -> Unit) {
        if (!mayConfigure()) {
            json("""{"ok":false,"error":"Open the configure page on the local network, or log in at /home first"}""")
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

    private fun stateJson(): String {
        val installed = RepoState.installedPlugins.value
        val available = RepoState.availablePlugins.value
        val repos = RepoState.repos.value
        val disabled = StremioServer.disabledPlugins.toSet()
        val p = StremioServer.streamPrefs
        return buildJsonObject {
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
<header><h1>CNCVerse <i>Bridge</i></h1><p>Configure the add-on: extensions and stream settings.</p></header>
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
function post(path,params){var b=new URLSearchParams();Object.keys(params).forEach(function(k){b.append(k,params[k])});
 return fetch(path,{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:b.toString()}).then(function(r){return r.json()}).then(function(d){if(!d.ok)throw new Error(d.error||'Failed');return d})}
function load(){return fetch('configure/api/state',{credentials:'same-origin'}).then(function(r){return r.json()}).then(function(s){state=s;draw()})}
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
 var wait=document.getElementById('save');wait.onclick=function(){var p={};FIELDS.forEach(function(f){var el=document.querySelector('[data-k="'+f[0]+'"]');if(!el)return;p[f[0]]=f[2]==='bool'?(el.checked?'1':'0'):el.value});action('configure/api/settings',p,'Settings saved')}}
load().catch(function(){document.getElementById('msg').textContent='Could not read the settings. Reload the page.';document.getElementById('msg').style.display='block'});
</script>
</body></html>"""
}
