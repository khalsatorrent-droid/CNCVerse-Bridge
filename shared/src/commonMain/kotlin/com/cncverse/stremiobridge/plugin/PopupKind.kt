package com.cncverse.stremiobridge.plugin

/**
 * Tells the windows extensions open apart. A donation, Telegram or "premium" advert is closed by "Block extension popups"; the page
 * an extension needs to get past a site's check (Cloudflare, a login, "verify you are human") is not: closing that one left the
 * extension without a single link, and it looked as if the site had nothing.
 */
internal object PopupKind {
    private val CF_WORD = Regex("(?:^|[.$]|[a-z])(?:CF|Cf)(?=[A-Z]|$)")
    private val ADVERT = Regex("donat|telegram|promo|advert|announc|support(?:us|me|popup)|premium|sponsor|popup|upi", RegexOption.IGNORE_CASE)

    /** [names]: the classes behind the window (dialog, its listeners, the fragment); [views]: the classes of the views in it. */
    fun isNeeded(names: Collection<String>, views: Collection<String>): Boolean {
        val own = names.map { it.substringAfterLast('.') }
        if (own.any { ADVERT.containsMatchIn(it) } && own.none { CF_WORD.containsMatchIn(it) }) return false
        // a web page inside it: adverts are plain pictures, texts and buttons
        if (views.any { it.contains("WebView", true) || it.endsWith("GeckoView") }) return true
        return own.any { NEEDED_WORDS.containsMatchIn(it) || CF_WORD.containsMatchIn(it) }
    }
    private val NEEDED_WORDS = Regex("cloudflare|turnstile|captcha|challenge|webview|verif|solver|resolver|bypass|login|signin|cookie|gatedialog", RegexOption.IGNORE_CASE)
}
