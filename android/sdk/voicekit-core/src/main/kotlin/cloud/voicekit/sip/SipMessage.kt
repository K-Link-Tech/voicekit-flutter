package cloud.voicekit.sip

import java.security.SecureRandom

/**
 * One SIP request or response, headers kept in order and as written. Mirrors the iOS SDK.
 */
class SipMessage private constructor(
    val isRequest: Boolean,
    private val requestMethod: String,
    val requestUri: String,
    val statusCode: Int,
    val reason: String,
) {
    val headers: MutableList<Pair<String, String>> = mutableListOf()
    var body: String = ""

    companion object {
        fun request(method: String, uri: String) = SipMessage(true, method.uppercase(), uri, 0, "")
        fun response(code: Int, reason: String) = SipMessage(false, "", "", code, reason)

        private val compact = mapOf(
            "v" to "via", "f" to "from", "t" to "to", "i" to "call-id", "m" to "contact", "l" to "content-length",
            "c" to "content-type", "k" to "supported", "r" to "refer-to", "b" to "referred-by", "o" to "event",
            "x" to "session-expires", "e" to "content-encoding", "s" to "subject", "u" to "allow-events",
        )

        fun canonical(name: String): String {
            val lower = name.lowercase()
            return compact[lower] ?: lower
        }

        fun parse(text: String): SipMessage? {
            val headEnd: Int
            val bodyStart: Int
            val crlf = text.indexOf("\r\n\r\n")
            if (crlf >= 0) {
                headEnd = crlf; bodyStart = crlf + 4
            } else {
                val lf = text.indexOf("\n\n")
                if (lf >= 0) { headEnd = lf; bodyStart = lf + 2 } else { headEnd = text.length; bodyStart = text.length }
            }
            val rawLines = text.substring(0, headEnd).replace("\r\n", "\n").split("\n")
            val lines = mutableListOf<String>()
            for (line in rawLines) {
                if ((line.startsWith(" ") || line.startsWith("\t")) && lines.isNotEmpty()) {
                    lines[lines.size - 1] = lines.last() + " " + line.trim()
                } else {
                    lines.add(line)
                }
            }
            val nonEmpty = lines.filter { it.isNotEmpty() }
            val first = nonEmpty.firstOrNull() ?: return null
            val msg: SipMessage
            if (first.startsWith("SIP/2.0 ")) {
                val rest = first.substring(8)
                val sp = rest.indexOf(' ')
                val code = (if (sp >= 0) rest.substring(0, sp) else rest).toIntOrNull() ?: return null
                msg = response(code, if (sp >= 0) rest.substring(sp + 1) else "")
            } else {
                val parts = first.split(" ").filter { it.isNotEmpty() }
                if (parts.size != 3 || parts[2] != "SIP/2.0") return null
                msg = request(parts[0], parts[1])
            }
            for (line in nonEmpty.drop(1)) {
                val colon = line.indexOf(':')
                if (colon < 0) continue
                msg.headers.add(line.substring(0, colon).trim() to line.substring(colon + 1).trim())
            }
            val rest = text.substring(bodyStart)
            val len = msg.header("content-length")?.toIntOrNull()
            msg.body = if (len != null && len >= 0) {
                val bytes = rest.toByteArray(Charsets.UTF_8)
                String(bytes, 0, minOf(len, bytes.size), Charsets.UTF_8)
            } else rest
            return msg
        }

        /** Splits a header value on commas outside quotes and angle brackets. */
        fun splitList(value: String): List<String> {
            val out = mutableListOf<String>()
            val cur = StringBuilder()
            var inQuotes = false
            var inAngle = false
            var escaped = false
            for (ch in value) {
                if (escaped) { cur.append(ch); escaped = false; continue }
                when {
                    ch == '\\' && inQuotes -> { escaped = true; cur.append(ch) }
                    ch == '"' -> { inQuotes = !inQuotes; cur.append(ch) }
                    ch == '<' && !inQuotes -> { inAngle = true; cur.append(ch) }
                    ch == '>' && !inQuotes -> { inAngle = false; cur.append(ch) }
                    ch == ',' && !inQuotes && !inAngle -> {
                        val t = cur.toString().trim()
                        if (t.isNotEmpty()) out.add(t)
                        cur.setLength(0)
                    }
                    else -> cur.append(ch)
                }
            }
            val t = cur.toString().trim()
            if (t.isNotEmpty()) out.add(t)
            return out
        }

        /** A `;name=value` parameter of a header value (after any `<...>`), case-insensitive. */
        fun param(value: String, name: String): String? {
            val close = value.lastIndexOf('>')
            val tail = if (close >= 0) value.substring(close + 1) else value
            val pieces = tail.split(";").filter { it.isNotEmpty() }
            val relevant = if (close >= 0 || tail.startsWith(";")) pieces else pieces.drop(1)
            for (piece in relevant) {
                val eq = piece.indexOf('=')
                val key = (if (eq >= 0) piece.substring(0, eq) else piece).trim()
                if (key.equals(name, ignoreCase = true)) {
                    if (eq < 0) return ""
                    var v = piece.substring(eq + 1).trim()
                    if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length - 1)
                    return v
                }
            }
            return null
        }

        /** A made-up final response, for timeouts and lost connections. */
        fun synthetic(code: Int, reason: String, req: SipMessage): SipMessage {
            val res = response(code, reason)
            req.values("via").firstOrNull()?.let { res.add("Via", it) }
            res.add("From", req.header("from") ?: "")
            res.add("To", req.header("to") ?: "")
            res.add("Call-ID", req.callId)
            res.add("CSeq", req.header("cseq") ?: "")
            return res
        }
    }

    val method: String get() = if (isRequest) requestMethod else (cseq?.second ?: "")

    fun header(name: String): String? {
        val key = canonical(name)
        return headers.firstOrNull { canonical(it.first) == key }?.second
    }

    fun values(name: String): List<String> {
        val key = canonical(name)
        return headers.filter { canonical(it.first) == key }.flatMap { splitList(it.second) }
    }

    fun add(name: String, value: String) { headers.add(name to value) }

    fun set(name: String, value: String) { remove(name); headers.add(name to value) }

    fun remove(name: String) {
        val key = canonical(name)
        headers.removeAll { canonical(it.first) == key }
    }

    fun copy(): SipMessage {
        val m = SipMessage(isRequest, requestMethod, requestUri, statusCode, reason)
        m.headers.addAll(headers)
        m.body = body
        return m
    }

    val callId: String get() = header("call-id") ?: ""
    val from: NameAddr? get() = header("from")?.let { NameAddr.parse(it) }
    val to: NameAddr? get() = header("to")?.let { NameAddr.parse(it) }
    val cseq: Pair<Int, String>?
        get() {
            val parts = (header("cseq") ?: return null).split(" ", "\t").filter { it.isNotEmpty() }
            if (parts.size < 2) return null
            val n = parts[0].toIntOrNull() ?: return null
            return n to parts[1].uppercase()
        }
    val topBranch: String? get() = values("via").firstOrNull()?.let { param(it, "branch") }
    val contentType: String? get() = header("content-type")?.substringBefore(';')?.trim()?.lowercase()
    val hasSdp: Boolean get() = contentType == "application/sdp" && body.isNotEmpty()

    fun serialized(): String {
        val sb = StringBuilder()
        if (isRequest) sb.append("$requestMethod $requestUri SIP/2.0\r\n") else sb.append("SIP/2.0 $statusCode $reason\r\n")
        for ((k, v) in headers) if (canonical(k) != "content-length") sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n\r\n")
        sb.append(body)
        return sb.toString()
    }
}

/** `"Display" <sip:user@host;params>;tag=abc` or `sip:user@host;tag=abc`. */
data class NameAddr(val displayName: String, val uri: String, val params: List<Pair<String, String?>>) {
    val tag: String? get() = param("tag")
    val user: String get() = SipUri.user(uri)

    fun param(name: String): String? {
        val p = params.firstOrNull { it.first == name.lowercase() } ?: return null
        return p.second ?: ""
    }

    fun withTag(tag: String) = copy(params = params.filter { it.first != "tag" } + ("tag" to tag))
    fun withoutTag() = copy(params = params.filter { it.first != "tag" })

    fun serialized(): String {
        val sb = StringBuilder()
        if (displayName.isNotEmpty()) {
            sb.append('"').append(displayName.replace("\\", "\\\\").replace("\"", "\\\"")).append("\" ")
        }
        sb.append('<').append(uri).append('>')
        for ((k, v) in params) {
            sb.append(';').append(k)
            if (v != null) sb.append('=').append(v)
        }
        return sb.toString()
    }

    companion object {
        fun parse(raw: String): NameAddr? {
            val s = raw.trim()
            var display = ""
            val uri: String
            val rest: String
            val lt = firstUnquoted(s, '<')
            val gt = if (lt >= 0) s.indexOf('>', lt) else -1
            if (lt >= 0 && gt >= 0) {
                display = s.substring(0, lt).trim()
                if (display.length >= 2 && display.startsWith("\"") && display.endsWith("\"")) {
                    display = display.substring(1, display.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
                }
                uri = s.substring(lt + 1, gt)
                rest = s.substring(gt + 1)
            } else {
                val semi = s.indexOf(';')
                if (semi >= 0) { uri = s.substring(0, semi); rest = s.substring(semi) } else { uri = s; rest = "" }
            }
            if (uri.isEmpty()) return null
            val params = rest.split(";").filter { it.isNotBlank() }.map { piece ->
                val eq = piece.indexOf('=')
                if (eq >= 0) piece.substring(0, eq).trim().lowercase() to piece.substring(eq + 1).trim()
                else piece.trim().lowercase() to null
            }
            return NameAddr(display, uri, params)
        }

        private fun firstUnquoted(s: String, ch: Char): Int {
            var inQuotes = false
            var escaped = false
            for ((i, c) in s.withIndex()) {
                if (escaped) { escaped = false; continue }
                if (c == '\\' && inQuotes) escaped = true
                else if (c == '"') inQuotes = !inQuotes
                else if (c == ch && !inQuotes) return i
            }
            return -1
        }
    }
}

object SipUri {
    fun user(uri: String): String {
        var s = uri
        s.indexOf(':').let { if (it >= 0) s = s.substring(it + 1) }
        val at = s.indexOf('@')
        if (at < 0) return ""
        val user = s.substring(0, at).substringBefore(';')
        return try { java.net.URLDecoder.decode(user.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { user }
    }
}

object SipRandom {
    private val rnd = SecureRandom()
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"
    fun token(length: Int) = buildString { repeat(length) { append(ALPHABET[rnd.nextInt(ALPHABET.length)]) } }
    fun branch() = "z9hG4bK" + token(16)
    fun tag() = token(10)
    fun callId() = token(22)
}
