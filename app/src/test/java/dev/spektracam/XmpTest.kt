package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

class XmpTest {
    private fun parse(xml: String) = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))

    @Test fun sidecarIsWellFormedAndCarriesTheFields() {
        val r = Recipe(base = "portra400", contrast = 1, mixHue = List(12) { if (it == 0) 2 else 0 })
        val f = XmpFields("0.9.0", "Portra 400", r.encode(), Recipe.shareCode("Portra 400", r), "3:2", "+⅓", "warmth 0, tint 0")
        val d = parse(Xmp.sidecar(f))
        val desc = d.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").item(0)
        fun spk(n: String) = desc.attributes.getNamedItemNS(Xmp.NS, n).nodeValue
        assertEquals("0.9.0", spk("Engine")); assertEquals("Portra 400", spk("LookName"))
        assertEquals(r.encode(), spk("Recipe")); assertEquals(f.shareCode, spk("ShareCode"))
        assertEquals("3:2", spk("Frame")); assertEquals("+⅓", spk("EV")); assertEquals("warmth 0, tint 0", spk("WB"))
        assertEquals("Safelight 0.9.0", desc.attributes.getNamedItemNS("http://ns.adobe.com/xap/1.0/", "CreatorTool").nodeValue)
    }

    @Test fun valuesAreEscaped() {
        val nasty = "A & B <\"quoted\"> 'it' \u0001 line\nbreak"
        val f = XmpFields("0.9.0", nasty, "b=x", "spk1:a%26b:b=x", "4:3", "±0", "w")
        val xml = Xmp.sidecar(f)
        assertFalse(xml.contains("A & B"))
        assertTrue(xml.contains("A &amp; B &lt;&quot;quoted&quot;&gt; &apos;it&apos;"))
        val desc = parse(xml).getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").item(0)
        assertEquals("A & B <\"quoted\"> 'it'  line break", desc.attributes.getNamedItemNS(Xmp.NS, "LookName").nodeValue)
    }
}
