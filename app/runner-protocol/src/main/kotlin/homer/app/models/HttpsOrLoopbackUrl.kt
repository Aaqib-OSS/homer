package homer.app.models

/** The only hosts a secret-carrying URL may reach over plain `http://`, shared so the rules cannot drift. */
val LOOPBACK_HTTP_URL = Regex("^http://(localhost|127\\.0\\.0\\.1|\\[::1])(?::\\d+)?(/|$)", RegexOption.IGNORE_CASE)

// `https://` with a host, or plain `http://` matching [LOOPBACK_HTTP_URL], and no userinfo — refused,
// not stripped, because every caller sends a credential (CWE-522). Gates on authority, not `URI.host`.
fun isHttpsOrLoopbackHttpUrl(url: String): Boolean {
    val uri = runCatching { java.net.URI(url) }.getOrNull()
    val authority = uri?.authority
    if (authority != null && authority.contains('@')) return false
    return (uri?.scheme.equals("https", ignoreCase = true) && !authority.isNullOrBlank()) ||
        LOOPBACK_HTTP_URL.containsMatchIn(url)
}
