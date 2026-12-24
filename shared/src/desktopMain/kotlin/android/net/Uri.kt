package android.net

/**
 * Functional android.net.Uri. Plugins parse, inspect and build stream URLs through it at runtime. Like the real one it takes any
 * text: it used to go through java.net.URI, which refuses a space, a "|" or a "{" - such a link came out empty.
 */
class Uri private constructor(
    private val text: String,
    private val schemePart: String?,
    private val authorityPart: String?,
    private val pathPart: String,
    private val queryPart: String?,
    private val fragmentPart: String?,
) : Comparable<Uri> {

    override fun toString(): String = text
    override fun equals(other: Any?): Boolean = other is Uri && other.text == text
    override fun hashCode(): Int = text.hashCode()
    override fun compareTo(other: Uri): Int = text.compareTo(other.text)

    private val hostPort: String? get() = authorityPart?.substringAfterLast('@')

    fun getScheme(): String? = schemePart
    fun getSchemeSpecificPart(): String? = decode(getEncodedSchemeSpecificPart())
    fun getEncodedSchemeSpecificPart(): String = text.substringBefore('#').let { if (schemePart != null) it.substringAfter(':') else it }
    fun getAuthority(): String? = authorityPart?.let { decode(it) }
    fun getEncodedAuthority(): String? = authorityPart
    fun getHost(): String? = hostPort?.let { hp -> if (hp.startsWith("[")) hp.substringBefore(']') + "]" else hp.substringBefore(':') }?.let { decode(it) }
    fun getPort(): Int = hostPort?.substringAfterLast(']')?.substringAfter(':', "")?.toIntOrNull() ?: -1
    fun getUserInfo(): String? = authorityPart?.takeIf { '@' in it }?.substringBeforeLast('@')?.let { decode(it) }
    fun getPath(): String? = if (isOpaque()) null else decode(pathPart)
    fun getEncodedPath(): String? = if (isOpaque()) null else pathPart
    fun getQuery(): String? = queryPart?.let { decode(it) }
    fun getEncodedQuery(): String? = queryPart
    fun getFragment(): String? = fragmentPart?.let { decode(it) }
    fun getEncodedFragment(): String? = fragmentPart
    fun getPathSegments(): List<String> = if (isOpaque()) emptyList() else pathPart.split('/').filter { it.isNotEmpty() }.map { decode(it).orEmpty() }
    fun getLastPathSegment(): String? = getPathSegments().lastOrNull()
    fun isAbsolute(): Boolean = schemePart != null
    fun isRelative(): Boolean = schemePart == null
    fun isOpaque(): Boolean = schemePart != null && authorityPart == null && !pathPart.startsWith("/")
    fun isHierarchical(): Boolean = !isOpaque()

    private fun pairs(): List<Pair<String, String>> = queryPart?.split('&')?.filter { it.isNotEmpty() }
        ?.map { formDecode(it.substringBefore('=')) to formDecode(it.substringAfter('=', "")) } ?: emptyList()

    fun getQueryParameter(key: String): String? = pairs().firstOrNull { it.first == key }?.second
    fun getQueryParameters(key: String): List<String> = pairs().filter { it.first == key }.map { it.second }
    fun getQueryParameterNames(): Set<String> = pairs().map { it.first }.toSet()
    fun getBooleanQueryParameter(key: String, defaultValue: Boolean): Boolean =
        getQueryParameter(key)?.lowercase()?.let { it != "false" && it != "0" } ?: defaultValue

    fun normalizeScheme(): Uri = if (schemePart == null || schemePart == schemePart.lowercase()) this else buildUpon().scheme(schemePart.lowercase()).build()

    fun buildUpon(): Builder = Builder().also {
        it.scheme = schemePart; it.authority = authorityPart; it.path = pathPart; it.query = queryPart; it.fragment = fragmentPart
    }

    /** All parts are kept encoded, as they stand in the address. */
    class Builder {
        internal var scheme: String? = null
        internal var authority: String? = null
        internal var path: String? = null
        internal var query: String? = null
        internal var fragment: String? = null

        fun scheme(scheme: String?): Builder = this.also { it.scheme = scheme }
        fun authority(authority: String?): Builder = this.also { it.authority = encode(authority, ":@[]") }
        fun encodedAuthority(authority: String?): Builder = this.also { it.authority = authority }
        fun path(path: String?): Builder = this.also { it.path = encode(path, "/") }
        fun encodedPath(path: String?): Builder = this.also { it.path = path }
        fun appendPath(segment: String?): Builder = appendEncodedPath(encode(segment))
        fun appendEncodedPath(segment: String?): Builder = this.also { it.path = (it.path?.trimEnd('/') ?: "") + "/" + (segment?.trimStart('/') ?: "") }
        fun query(query: String?): Builder = this.also { it.query = encode(query, "=&") }
        fun encodedQuery(query: String?): Builder = this.also { it.query = query }
        fun clearQuery(): Builder = this.also { it.query = null }
        fun appendQueryParameter(key: String, value: String?): Builder = this.also {
            val p = encode(key) + "=" + encode(value ?: "null")
            it.query = if (it.query.isNullOrEmpty()) p else it.query + "&" + p
        }
        fun fragment(fragment: String?): Builder = this.also { it.fragment = encode(fragment) }
        fun encodedFragment(fragment: String?): Builder = this.also { it.fragment = fragment }

        fun build(): Uri {
            val sb = StringBuilder()
            scheme?.let { sb.append(it).append(':') }
            authority?.let { sb.append("//").append(it) }
            path?.takeIf { it.isNotEmpty() }?.let { if (authority != null && !it.startsWith("/")) sb.append('/'); sb.append(it) }
            query?.let { sb.append('?').append(it) }
            fragment?.let { sb.append('#').append(it) }
            return parse(sb.toString())
        }

        override fun toString(): String = build().toString()
    }

    companion object {
        private val SHAPE = Regex("^(?:([A-Za-z][A-Za-z0-9+.\\-]*):)?(?://([^/?#]*))?([^?#]*)(?:\\?([^#]*))?(?:#([\\s\\S]*))?$")

        @JvmField
        val EMPTY: Uri = Uri("", null, null, "", null, null)

        @JvmStatic
        fun parse(uriString: String?): Uri {
            val s = uriString.orEmpty()
            val g = SHAPE.matchEntire(s)?.groups ?: return Uri(s, null, null, s, null, null)
            return Uri(s, g[1]?.value, g[2]?.value, g[3]?.value.orEmpty(), g[4]?.value, g[5]?.value)
        }

        @JvmStatic
        fun fromFile(file: java.io.File): Uri = parse("file://" + encode(file.absolutePath.replace('\\', '/').let { if (it.startsWith("/")) it else "/$it" }, "/"))

        @JvmStatic
        fun fromParts(scheme: String, ssp: String, fragment: String?): Uri =
            parse(scheme + ":" + encode(ssp) + (fragment?.let { "#" + encode(it) } ?: ""))

        @JvmStatic
        fun withAppendedPath(baseUri: Uri, pathSegment: String?): Uri = baseUri.buildUpon().appendEncodedPath(pathSegment).build()

        @JvmStatic
        fun encode(s: String?): String? = encode(s, null)

        @JvmStatic
        fun encode(s: String?, allow: String?): String? {
            if (s == null) return null
            val sb = StringBuilder(s.length + 16)
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val c = (b.toInt() and 0xff).toChar()
                if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "_-!.~'()*" || (allow != null && c.code < 128 && c in allow)) sb.append(c)
                else sb.append('%').append("0123456789ABCDEF"[c.code shr 4]).append("0123456789ABCDEF"[c.code and 15])
            }
            return sb.toString()
        }

        /** %XX only ("+" stays a plus); a "%" that starts no valid pair stays as it is. */
        @JvmStatic
        fun decode(s: String?): String? {
            if (s == null || '%' !in s) return s
            val out = java.io.ByteArrayOutputStream(s.length)
            var i = 0
            while (i < s.length) {
                val v = if (s[i] == '%' && i + 2 < s.length) s.substring(i + 1, i + 3).toIntOrNull(16) else null
                if (v != null) { out.write(v); i += 3 }
                else { val n = if (Character.isHighSurrogate(s[i]) && i + 1 < s.length) 2 else 1; out.write(s.substring(i, i + n).toByteArray(Charsets.UTF_8)); i += n }
            }
            return out.toString("UTF-8")
        }

        private fun formDecode(s: String): String = decode(s.replace('+', ' ')).orEmpty()
    }
}
