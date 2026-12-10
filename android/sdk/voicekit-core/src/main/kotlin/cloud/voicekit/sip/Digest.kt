package cloud.voicekit.sip

import java.security.MessageDigest

/** A Digest challenge from `WWW-Authenticate` / `Proxy-Authenticate` (MD5 only). */
data class DigestChallenge(
    val realm: String,
    val nonce: String,
    val opaque: String?,
    val algorithm: String?,
    val qop: List<String>,
    val stale: Boolean,
) {
    companion object {
        fun parse(header: String): DigestChallenge? {
            val t = header.trim()
            if (!t.lowercase().startsWith("digest")) return null
            val fields = mutableMapOf<String, String>()
            for (part in SipMessage.splitList(t.substring(6))) {
                val eq = part.indexOf('=')
                if (eq < 0) continue
                var v = part.substring(eq + 1).trim()
                if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length - 1)
                fields[part.substring(0, eq).trim().lowercase()] = v
            }
            val realm = fields["realm"] ?: return null
            val nonce = fields["nonce"] ?: return null
            val algorithm = fields["algorithm"]
            if (algorithm != null && !algorithm.equals("MD5", ignoreCase = true)) return null
            val qop = (fields["qop"] ?: "").split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            return DigestChallenge(realm, nonce, fields["opaque"], algorithm, qop, fields["stale"].equals("true", true))
        }
    }
}

object Digest {
    fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun authorization(
        c: DigestChallenge, method: String, uri: String, username: String, password: String,
        nonceCount: Int = 1, cnonce: String = SipRandom.token(16),
    ): String {
        val ha1 = md5("$username:${c.realm}:$password")
        val ha2 = md5("$method:$uri")
        val sb = StringBuilder("Digest username=\"$username\", realm=\"${c.realm}\", nonce=\"${c.nonce}\", uri=\"$uri\"")
        if ("auth" in c.qop) {
            val nc = "%08x".format(nonceCount)
            sb.append(", response=\"${md5("$ha1:${c.nonce}:$nc:$cnonce:auth:$ha2")}\", qop=auth, nc=$nc, cnonce=\"$cnonce\"")
        } else {
            sb.append(", response=\"${md5("$ha1:${c.nonce}:$ha2")}\"")
        }
        sb.append(", algorithm=MD5")
        c.opaque?.let { sb.append(", opaque=\"$it\"") }
        return sb.toString()
    }
}
