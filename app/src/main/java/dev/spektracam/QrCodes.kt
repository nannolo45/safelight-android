package dev.spektracam

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/**
 * 1.5.149 (Tom: "in that mode it should also be able to recognize and read qr codes"): QR codes in the photo viewfinder
 * while the Standard camera look is on. Read on the phone (ZXing); nothing is opened or sent before the user says so.
 */
object QrCodes {
    enum class Kind { LINK, WIFI, PHONE, MAIL, SMS, PLACE, TEXT }

    /** [short]: what it is about, in a few words; [uri]: what "Open" opens (null = nothing to open). */
    data class Code(val raw: String, val kind: Kind, val short: String, val uri: String? = null, val wifi: Wifi? = null) {
        /** 1.5.155: the web addresses in it, also inside other text (a contact, JSON…). */
        val links: List<String> = when (kind) { Kind.LINK -> listOf(uri!!); Kind.TEXT -> linksIn(raw); else -> emptyList() }
        /** The card's first line: the site of its link, the network, the number… */
        val title get() = links.singleOrNull()?.let { site(it) } ?: short
        val label get() = when (kind) {
            Kind.LINK -> "Web link"; Kind.WIFI -> "Wi-Fi network"; Kind.PHONE -> "Phone number"; Kind.MAIL -> "Email"
            Kind.SMS -> "Text message"; Kind.PLACE -> "Place"; Kind.TEXT -> if (links.size == 1) "Web link" else "QR code"
        }
        /** The buttons, the main one last (under the thumb). With several links each has its own ([QrCard]). */
        val acts: List<Act> get() = when (kind) {
            Kind.LINK -> listOf(Act("Copy link", uri!!, false), Act("Open link", uri, true))
            Kind.TEXT -> if (links.size == 1) listOf(Act("Copy all", raw, false), Act("Copy link", links[0], false), Act("Open link", links[0], true))
                else listOf(Act(if (links.isEmpty()) "Copy" else "Copy all", raw, false))
            Kind.WIFI -> listOfNotNull(
                wifi!!.password.takeIf { it.isNotEmpty() }?.let { Act("Copy password", it, false, secret = true) } ?: Act("Copy", wifi.ssid, false),
                Act("Connect", raw, true).takeIf { wifi.security in JOINABLE })
            Kind.PHONE -> listOf(Act("Copy", raw.substringAfter(':'), false), Act("Call", uri!!, true))
            Kind.MAIL -> listOf(Act("Copy", raw.substringAfter(':').substringBefore('?'), false), Act("Write", uri!!, true))
            Kind.SMS -> listOf(Act("Copy", uri!!.substringAfter(':'), false), Act("Write", uri, true))
            Kind.PLACE -> listOf(Act("Copy", raw.substringAfter(':').substringBefore('?'), false), Act("Open map", uri!!, true))
        }
        /** Everything it says, for reading. */
        fun details() = wifi?.let { w -> w.ssid + if (w.password.isNotEmpty()) "\n" + Tr.t("Password") + ": " + w.password else "" } ?: raw
    }
    /** A button: [open] = opens [value] in the app for it, else copies it ([secret]: kept out of the clipboard's preview). */
    data class Act(val label: String, val value: String, val open: Boolean, val secret: Boolean = false)
    /** The Wi-Fi security kinds Android can add a network for ("" = open). */
    val JOINABLE = setOf("", "SAE", "WPA", "WPA2", "WPA/WPA2", "WPA2/WPA3")

    const val MAX_LINKS = 3
    private val URL = Regex("""(?i)(?<![\w@.-])(?:https?://|www\.)[^\s"'<>\\{}|^`\[\]]+""")

    /** Web addresses anywhere in [t], at most [MAX_LINKS]; JSON's "https:\/\/" is read too. */
    fun linksIn(t: String): List<String> = URL.findAll(t.replace("\\/", "/")).map { m ->
        var u = m.value.trimEnd('.', ',', ';', ':', '!', '?')
        // "(see https://example.com/a)": the bracket isn't the link's, unless it opened inside it.
        while (u.endsWith(')') && u.count { it == ')' } > u.count { it == '(' }) u = u.dropLast(1).trimEnd('.', ',', ';', ':', '!', '?')
        if (u.startsWith("www.", true)) "https://$u" else u
    }.filter { host(it) != null }.distinct().take(MAX_LINKS).toList()

    /** The host a link really goes to ("https://bank.com@evil.com" is evil.com). */
    private fun host(u: String): String? = try { java.net.URI(u.replace(" ", "%20")).host?.lowercase()?.takeIf { it.isNotEmpty() } } catch (e: Exception) { null }
    fun site(u: String): String = host(u)?.removePrefix("www.") ?: u
    data class Wifi(val ssid: String, val password: String, val security: String, val hidden: Boolean)

    private val HINTS = mapOf(DecodeHintType.TRY_HARDER to true)

    /** The text of the QR code in an ARGB image, or null. */
    fun decode(argb: IntArray, w: Int, h: Int): String? {
        // Half and a third of the size first: averaging takes the noise out, which breaks up the large squares of a near
        // code; the full size is for small, far ones. Light codes on a dark ground are read too.
        val third = RGBLuminanceSource(w / 3, h / 3, shrink(argb, w, h, 3))
        val half = RGBLuminanceSource(w / 2, h / 2, shrink(argb, w, h, 2))
        for (s in listOf(half, third, RGBLuminanceSource(w, h, argb), half.invert())) try {
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(s)), HINTS).text.takeIf { it.isNotBlank() }?.let { return it }
        } catch (e: ReaderException) { /* none in this one */ }
        return null
    }

    /** The picture [n] times smaller, as grey: each pixel the mean of an [n] × [n] square. */
    private fun shrink(px: IntArray, w: Int, h: Int, n: Int): IntArray {
        val sw = w / n; val sh = h / n
        return IntArray(sw * sh) { i ->
            val x0 = i % sw * n; val y0 = i / sw * n
            var sum = 0
            for (y in y0 until y0 + n) for (x in x0 until x0 + n) { val p = px[y * w + x]; sum += ((p shr 16) and 255) + 2 * ((p shr 8) and 255) + (p and 255) }
            val v = sum / (4 * n * n)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
    }

    fun parse(raw: String): Code {
        val t = raw.trim()
        val low = t.lowercase()
        fun after(prefix: String) = t.substring(prefix.length)
        return when {
            low.startsWith("http://") || low.startsWith("https://") -> {
                // A link with more text after it is text with a link in it.
                if (t.any { it.isWhitespace() } && linksIn(t).isNotEmpty()) text(t)
                else Code(t, Kind.LINK, host(t)?.removePrefix("www.") ?: cut(t), t)
            }
            low.startsWith("www.") && ' ' !in t && '\n' !in t -> parse("https://$t")
            low.startsWith("wifi:") -> wifi(t)?.let { Code(t, Kind.WIFI, cut(it.ssid), wifi = it) } ?: text(t)
            low.startsWith("tel:") -> Code(t, Kind.PHONE, cut(after("tel:")), t)
            low.startsWith("mailto:") -> Code(t, Kind.MAIL, cut(after("mailto:").substringBefore('?')), t)
            low.startsWith("smsto:") || low.startsWith("sms:") -> {
                val rest = t.substringAfter(':')
                val number = rest.substringBefore(':').substringBefore('?')
                Code(t, Kind.SMS, cut(number), "smsto:$number")
            }
            low.startsWith("geo:") -> Code(t, Kind.PLACE, cut(after("geo:").substringBefore('?')), t)
            else -> text(t)
        }
    }

    private fun text(t: String) = Code(t, Kind.TEXT, cut(t))
    private fun cut(s: String): String { val one = s.replace(Regex("\\s+"), " ").trim(); return if (one.length <= 28) one else one.take(27) + "…" }

    /** "WIFI:T:WPA;S:name;P:password;H:true;;", with \ before ; , : " and \ inside values. */
    private fun wifi(t: String): Wifi? {
        val f = HashMap<String, String>()
        val cur = StringBuilder(); var key: String? = null; var i = 5
        while (i < t.length) {
            val c = t[i]
            when {
                c == '\\' && i + 1 < t.length -> { cur.append(t[i + 1]); i++ }
                c == ':' && key == null -> { key = cur.toString().uppercase(); cur.clear() }
                c == ';' -> { key?.let { f.putIfAbsent(it, cur.toString()) }; key = null; cur.clear() }
                else -> cur.append(c)
            }
            i++
        }
        key?.let { f.putIfAbsent(it, cur.toString()) }
        val ssid = f["S"]?.takeIf { it.isNotEmpty() } ?: return null
        val sec = f["T"].orEmpty().uppercase().let { if (it == "NOPASS") "" else it }
        return Wifi(ssid, f["P"].orEmpty(), sec, f["H"].equals("true", true))
    }
}
