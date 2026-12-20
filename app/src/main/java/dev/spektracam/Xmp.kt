package dev.spektracam

/** What goes into a RAW's XMP sidecar. */
data class XmpFields(
    val engine: String,
    val lookName: String,
    val recipe: String,
    val shareCode: String,
    val frame: String,
    val ev: String,
    val wb: String,
)

/**
 * The `<name>.dng.xmp` sidecar written next to every DNG (darktable's naming). For now it only records
 * how the photo was made.
 * TODO: translate the recipe into a darktable history stack so the RAW opens with the look applied.
 */
object Xmp {
    const val NS = "https://spektracam.dev/ns/1.0/"

    /** Escapes an attribute value and drops characters XML 1.0 can't carry. */
    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when {
                ch == '&' -> sb.append("&amp;")
                ch == '<' -> sb.append("&lt;")
                ch == '>' -> sb.append("&gt;")
                ch == '"' -> sb.append("&quot;")
                ch == '\'' -> sb.append("&apos;")
                ch == '\n' || ch == '\r' || ch == '\t' -> sb.append(' ')
                ch.code < 0x20 || ch.code == 0xFFFE || ch.code == 0xFFFF -> {}
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun sidecar(f: XmpFields): String = buildString {
        append("<?xpacket begin=\"﻿\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n")
        append("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n")
        append(" <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n")
        append("  <rdf:Description rdf:about=\"\"\n")
        append("    xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\"\n")
        append("    xmlns:spk=\"$NS\"\n")
        append("    xmp:CreatorTool=\"${esc("Safelight ${f.engine}")}\"\n")
        append("    spk:Engine=\"${esc(f.engine)}\"\n")
        append("    spk:LookName=\"${esc(f.lookName)}\"\n")
        append("    spk:Recipe=\"${esc(f.recipe)}\"\n")
        append("    spk:ShareCode=\"${esc(f.shareCode)}\"\n")
        append("    spk:Frame=\"${esc(f.frame)}\"\n")
        append("    spk:EV=\"${esc(f.ev)}\"\n")
        append("    spk:WB=\"${esc(f.wb)}\"/>\n")
        append(" </rdf:RDF>\n")
        append("</x:xmpmeta>\n")
        append("<?xpacket end=\"w\"?>\n")
    }
}
