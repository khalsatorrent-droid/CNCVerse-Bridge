package com.cncverse.stremiobridge.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.cncverse.stremiobridge.state.*

private data class CardRow(
    val id: String,
    val name: String,
    val requests: Int,
    val okPct: Int,
    val avgLinks: Double,
    val avgMs: Long,
    val lastOkMs: Long,
    val lastError: String?,
    val grade: String,
    val noMatch: Int,
    val off: Boolean,
    /** average / latest time of each step in ms (-1 = not timed yet) */
    val msSearch: Long, val msLoad: Long, val msLinks: Long,
    val lastSearch: Long, val lastLoad: Long, val lastLinks: Long,
    val verdict: Verdict,
    val answers: Int, val sole: Int, val firstPick: Int,
    val linksFound: Int, val linksShown: Int, val linksDuplicate: Int, val linksFiltered: Int,
)

private fun secs(ms: Long): String = if (ms < 0) "-" else if (ms < 1000) "$ms ms" else "${ms / 100 / 10.0} s"

private fun ago(ms: Long): String {
    if (ms <= 0) return "never"
    val d = (currentTimeMillis() - ms) / 1000
    return when {
        d < 90 -> "just now"
        d < 3600 -> "${d / 60} min ago"
        d < 86400 -> "${d / 3600} h ago"
        else -> "${d / 86400} d ago"
    }
}

private fun buildRows(plugins: List<LoadedPluginInfo>): List<CardRow> =
    plugins.filter { it.apiRegistered && (com.cncverse.stremiobridge.server.Profiles.showNsfw || !com.cncverse.stremiobridge.server.Profiles.isNsfwTypes(it.tvTypes)) }.distinctBy { it.internalName }.map { p ->
        val st = StreamTracker.totalsOf(p.internalName)
        val nm = st?.noMatch ?: 0
        // Only answers where the extension had the title count: a title that is not in its catalog is not its fault
        val req = ((st?.totalRequests ?: 0) - nm).coerceAtLeast(0)
        val ok = st?.successRequests ?: 0
        val pct = if (req > 0) ok * 100 / req else 0
        val avgMs = st?.avgMs() ?: -1L
        CardRow(
            id = p.internalName,
            name = p.displayName,
            requests = req,
            okPct = pct,
            avgLinks = if (ok > 0) (st?.totalStreams ?: 0).toDouble() / ok else 0.0,
            avgMs = avgMs,
            lastOkMs = st?.lastSuccessTime ?: 0L,
            lastError = st?.lastError,
            grade = StreamTracker.gradeOf(st),
            noMatch = nm,
            // the same check as the Extensions list (it also knows the per-source and alias entries)
            off = com.cncverse.stremiobridge.server.StremioServer.isIdGloballyDisabled(p.internalName),
            msSearch = st?.avgSearchMs() ?: -1L, msLoad = st?.avgLoadMs() ?: -1L, msLinks = st?.avgLinksMs() ?: -1L,
            lastSearch = st?.lastSearchMs ?: -1L, lastLoad = st?.lastLoadMs ?: -1L, lastLinks = st?.lastLinksMs ?: -1L,
            verdict = if (com.cncverse.stremiobridge.server.StremioServer.loadedApis.any { it.isMusic && it.pluginInternalName == p.internalName })
                Verdict("Music", "Used by the music add-on (Eclipse), not judged here", false, 2)
            else Usefulness.of(st, currentTimeMillis() - (StreamTracker.statOf(p.internalName)?.firstSeen ?: currentTimeMillis())),
            answers = st?.answers ?: 0, sole = st?.soleSource ?: 0, firstPick = st?.firstPick ?: 0,
            linksFound = st?.linksFound ?: 0, linksShown = st?.linksShown ?: 0,
            linksDuplicate = st?.linksDuplicate ?: 0, linksFiltered = st?.linksFiltered ?: 0,
        )
    }.sortedWith(compareBy({ it.off }, { it.grade == "?" }, { -it.okPct }, { if (it.avgMs < 0) Long.MAX_VALUE else it.avgMs }))

private fun verdictColor(level: Int): Color = when (level) {
    3 -> Green400
    2 -> Violet400
    0 -> Red400
    else -> TextMuted
}

private fun gradeColor(g: String): Color = when (g) {
    "A" -> Green400
    "B" -> Color(0xFFA3E635)
    "C" -> Amber400
    "D" -> Color(0xFFFB923C)
    "F" -> Red400
    else -> TextMuted
}

/** Which extensions give links, how often, how many and how fast. */
@Composable
fun ReportCardDialog(onDismiss: () -> Unit, onUninstall: (String) -> Unit = {}, onUninstallMany: (List<String>) -> Unit = {}) {
    val plugins by ServerState.globalLoadedPlugins.collectAsState()
    var tick by remember { mutableStateOf(0) }
    var confirmReset by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(3000); tick++ } }
    val rows = remember(plugins, tick) { buildRows(plugins) }
    val avgs = remember(plugins, tick) {
        // call-weighted average of each step over every loaded extension
        var sm = 0L; var sn = 0; var lm = 0L; var ln = 0; var km = 0L; var kn = 0
        for (p in plugins) if (p.apiRegistered) StreamTracker.totalsOf(p.internalName)?.let { st ->
            sm += st.searchMs; sn += st.searchN; lm += st.loadMs; ln += st.loadN; km += st.linksMs; kn += st.linksN
        }
        Triple(if (sn > 0) sm / sn else -1L, if (ln > 0) lm / ln else -1L, if (kn > 0) km / kn else -1L)
    }
    val dead = rows.filter { (it.grade == "F" || it.grade == "D") && it.requests >= 3 && !it.off }
    val removable = rows.filter { it.verdict.removable }
    var onlyRemovable by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<String?>(null) }
    val shownRows = if (onlyRemovable) removable else rows
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(16.dp), color = AmoledCard, modifier = Modifier.border(BorderStroke(1.dp, CardBorder), RoundedCornerShape(16.dp))) {
            Column(Modifier.padding(16.dp).heightIn(max = 560.dp)) {
                Text("Extension report card", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    "Based on every time the extension was asked for links. A = gives links almost always and quickly. F = rarely gives links. ? = asked fewer than 3 times. Titles an extension does not have are not counted against it. Needed = it was the only extension with links for something you played; Duplicate = others always had links too and its link was never first.",
                    color = TextMuted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
                )
                Text(
                    "Average time of a step over all extensions: search ${secs(avgs.first)} · title page ${secs(avgs.second)} · links ${secs(avgs.third)}",
                    color = Violet400, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                    listOf(false to "All (${rows.size})", true to "Can be removed (${removable.size})").forEach { (v, label) ->
                        FilterChip(
                            selected = onlyRemovable == v, onClick = { onlyRemovable = v },
                            label = { Text(label, fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Violet600, selectedLabelColor = TextPrimary,
                                containerColor = AmoledBlack, labelColor = TextSecondary,
                            ),
                        )
                    }
                }
                var confirmAll by remember { mutableStateOf(false) }
                if (onlyRemovable && removable.isNotEmpty()) TextButton(onClick = {
                    if (confirmAll) { confirmAll = false; onUninstallMany(removable.map { it.id }); tick++ } else confirmAll = true
                }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                    Text(if (confirmAll) "Tap again to remove all ${removable.size}" else "Remove all ${removable.size}", color = Red400, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                if (onlyRemovable) Text(
                    "Not needed: never the only extension with links for what you played, rarely or never first, dead, never asked, or every link hidden. Switch one off first if you are unsure - it can be switched back on.",
                    color = TextMuted, fontSize = 10.sp, modifier = Modifier.padding(bottom = 6.dp),
                )
                if (shownRows.isEmpty()) {
                    Text(if (onlyRemovable) "Nothing to remove: every extension has been needed or is still too new to judge." else "No extension is loaded yet.", color = TextMuted, fontSize = 13.sp)
                } else LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f, fill = false)) {
                    items(shownRows, key = { it.id }) { r ->
                        Row(
                            Modifier.fillMaxWidth().background(AmoledBlack, RoundedCornerShape(10.dp)).padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(34.dp).background(gradeColor(r.grade).copy(alpha = 0.18f), RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                                Text(r.grade, color = gradeColor(r.grade), fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(r.name, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                    Spacer(Modifier.width(6.dp))
                                    Text(r.verdict.label, color = verdictColor(r.verdict.level), fontSize = 10.sp, fontWeight = FontWeight.Bold,
                                        modifier = Modifier.background(verdictColor(r.verdict.level).copy(alpha = 0.15f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp))
                                }
                                Text(r.verdict.reason, color = verdictColor(r.verdict.level), fontSize = 11.sp)
                                if (r.answers > 0 || r.linksFound > 0) Text(
                                    "In ${r.answers} answers · only source ${r.sole}x · first link ${r.firstPick}x" +
                                        (if (r.linksFound > 0) " · links: ${r.linksFound} found, ${r.linksShown} sent" +
                                            (if (r.linksDuplicate > 0) ", ${r.linksDuplicate} duplicates" else "") +
                                            (if (r.linksFiltered > 0) ", ${r.linksFiltered} hidden by settings" else "") else ""),
                                    color = TextMuted, fontSize = 10.sp,
                                )
                                val speed = if (r.avgMs < 0) "speed unknown" else if (r.avgMs < 1000) "${r.avgMs} ms" else "${r.avgMs / 100 / 10.0} s"
                                Text(
                                    if (r.requests == 0) (if (r.noMatch > 0) "Never had a title it was asked for (${r.noMatch}x)" else "Not asked yet")
                                    else "${r.okPct}% gave links (${r.requests} asks) · about ${(r.avgLinks * 10).toInt() / 10.0} links · $speed",
                                    color = TextMuted, fontSize = 11.sp,
                                )
                                if (r.msSearch >= 0 || r.msLoad >= 0 || r.msLinks >= 0) Text(
                                    "Average: search ${secs(r.msSearch)} · page ${secs(r.msLoad)} · links ${secs(r.msLinks)}",
                                    color = TextMuted, fontSize = 11.sp,
                                )
                                if (r.lastSearch >= 0 || r.lastLoad >= 0 || r.lastLinks >= 0) Text(
                                    "Last time: search ${secs(r.lastSearch)} · page ${secs(r.lastLoad)} · links ${secs(r.lastLinks)}",
                                    color = TextMuted, fontSize = 10.sp,
                                )
                                Text("Last links: ${ago(r.lastOkMs)}" + (if (r.noMatch > 0 && r.requests > 0) " · title not found ${r.noMatch}x" else "") + (if (r.off) " · switched off" else ""), color = TextMuted, fontSize = 11.sp)
                                if (r.grade == "F" || r.grade == "D") r.lastError?.takeIf { it.isNotBlank() }?.let {
                                    Text(it.take(90), color = Red400, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (r.verdict.removable || r.off) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = {
                                        com.cncverse.stremiobridge.server.StremioServer.setPluginDisabled(r.id, disabled = !r.off)
                                        com.cncverse.stremiobridge.server.StremioServer.saveDisabledPlugins()
                                        tick++
                                    }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                                        Text(if (r.off) "Switch on" else "Switch off", color = Amber400, fontSize = 12.sp)
                                    }
                                    TextButton(onClick = {
                                        if (confirmRemove == r.id) { confirmRemove = null; onUninstall(r.id); tick++ } else confirmRemove = r.id
                                    }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                                        Text(if (confirmRemove == r.id) "Tap again to remove" else "Remove", color = Red400, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.End) {
                    if (dead.isNotEmpty()) TextButton(onClick = {
                        dead.forEach { com.cncverse.stremiobridge.server.StremioServer.setPluginDisabled(it.id, disabled = true) }
                        com.cncverse.stremiobridge.server.StremioServer.saveDisabledPlugins()
                        tick++
                    }) { Text("Switch off ${dead.size} dead", color = Red400) }
                    TextButton(onClick = {
                        if (confirmReset) { StreamTracker.resetCounts(); confirmReset = false; tick++ } else confirmReset = true
                    }) { Text(if (confirmReset) "Tap again to reset" else "Reset", color = Red400) }
                    TextButton(onClick = { tick++ }) { Text("Refresh", color = Violet400) }
                    TextButton(onClick = onDismiss) { Text("Close", color = TextPrimary) }
                }
            }
        }
    }
}
