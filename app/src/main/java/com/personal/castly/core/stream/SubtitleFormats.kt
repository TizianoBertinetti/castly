package com.personal.castly.core.stream

import com.personal.castly.core.stream.remux.Box
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Subtítulos ASS/SSA: solo el texto y los tiempos; los estilos no tienen equivalente en un .srt. */
internal object AssSubtitles {

    private val OVERRIDES = Regex("""\{[^}]*\}""")
    private val DRAWING = Regex("""\\p[1-9]""")
    private val CLOCK = Regex("""^(\d+):(\d{1,2}):(\d{1,2})[.:](\d{1,3})$""")

    fun looksLike(text: String): Boolean =
        text.contains("[Events]", ignoreCase = true) && text.contains("Dialogue:", ignoreCase = true)

    fun parse(text: String): List<Subtitles.Cue> {
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9
        val cues = ArrayList<Subtitles.Cue>()
        var inEvents = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            if (line.startsWith("Format:", ignoreCase = true)) {
                val fields = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                startIdx = fields.indexOf("start").takeIf { it >= 0 } ?: startIdx
                endIdx = fields.indexOf("end").takeIf { it >= 0 } ?: endIdx
                textIdx = fields.indexOf("text").takeIf { it >= 0 } ?: textIdx
                continue
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            // El texto es el último campo y puede llevar comas
            val parts = line.substringAfter(':').split(',', limit = textIdx + 1)
            if (parts.size <= maxOf(startIdx, endIdx, textIdx)) continue
            val body = parts[textIdx]
            if (DRAWING.containsMatchIn(body)) continue
            val start = clock(parts[startIdx]) ?: continue
            val end = clock(parts[endIdx]) ?: continue
            val clean = body.replace(OVERRIDES, "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
                .lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            if (end > start && clean.isNotEmpty()) cues += Subtitles.Cue(start, end, clean)
        }
        return cues.sortedBy { it.startMs }
    }

    private fun clock(value: String): Long? {
        val m = CLOCK.find(value.trim()) ?: return null
        val (h, min, s, frac) = m.destructured
        return ((h.toLong() * 60 + min.toLong()) * 60 + s.toLong()) * 1000 + frac.padEnd(3, '0').toLong()
    }
}

/** Subtítulos TTML (.ttml, .dfxp, IMSC y EBU-TT-D), sueltos o adentro de un MP4 (`stpp`). */
internal object TtmlSubtitles {

    private val ROOT = Regex("""<(?:[\w.-]+:)?tt[\s>]""")
    private val FORBIDDEN = Regex("""<!(?:DOCTYPE|ENTITY)\b""", RegexOption.IGNORE_CASE)
    private val CLOCK = Regex("""^(\d+):(\d{1,2}):(\d{1,2})(?:([.:])(\d+))?""")
    private val OFFSET = Regex("""^(\d+(?:\.\d+)?)(ms|h|m|s|f|t)$""")
    private const val PARAMETERS_NS = "http://www.w3.org/ns/ttml#parameter"
    private const val MAX_DEPTH = 24

    fun looksLike(text: String): Boolean = ROOT.containsMatchIn(text.take(4_096))

    private class Clock(val frameRate: Double, val tickRate: Double)

    fun parse(text: String): List<Subtitles.Cue> {
        if (FORBIDDEN.containsMatchIn(text)) return emptyList()
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val root = runCatching {
            factory.newDocumentBuilder().parse(InputSource(StringReader(text.trimStart('\uFEFF', ' ', '\n', '\r', '\t')))).documentElement
        }.getOrNull() ?: return emptyList()
        if (tag(root) != "tt") return emptyList()
        val multiplier = parameter(root, "frameRateMultiplier")?.trim()?.split(Regex("""[\s:]+"""))
            ?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 2 && it[1] > 0 }?.let { it[0] / it[1] } ?: 1.0
        val declaredFrames = parameter(root, "frameRate")?.toDoubleOrNull()?.takeIf { it > 0 }
        val frameRate = (declaredFrames ?: 30.0) * multiplier
        val tickRate = parameter(root, "tickRate")?.toDoubleOrNull()?.takeIf { it > 0 } ?: if (declaredFrames != null) frameRate else 1.0
        val body = elements(root).firstOrNull { tag(it) == "body" } ?: return emptyList()
        val cues = ArrayList<Subtitles.Cue>()
        walk(body, 0L, null, Clock(frameRate, tickRate), cues, 0)
        return cues.sortedBy { it.startMs }
    }

    /** Los tiempos de un elemento cuentan desde el comienzo de su contenedor. */
    private fun walk(el: Element, parentStart: Long, parentEnd: Long?, clock: Clock, out: MutableList<Subtitles.Cue>, depth: Int) {
        if (depth > MAX_DEPTH) return
        val begin = time(el.getAttribute("begin"), clock)
        val start = parentStart + (begin ?: 0L)
        val end = time(el.getAttribute("end"), clock)?.let { parentStart + it }
            ?: time(el.getAttribute("dur"), clock)?.let { start + it }
            ?: parentEnd
        val children = elements(el)
        val timedInside = children.any { it.hasAttribute("begin") }
        if (tag(el) == "p" && !timedInside) {
            val text = StringBuilder().also { collect(el, it, 0) }.lines().map { it.replace(Regex("""[ \t]+"""), " ").trim() }
                .filter { it.isNotEmpty() }.joinToString("\n")
            if (end != null && end > start && text.isNotEmpty()) out += Subtitles.Cue(start, end, text)
            return
        }
        if (tag(el) == "span") {
            val text = StringBuilder().also { collect(el, it, 0) }.trim().toString()
            if (end != null && end > start && text.isNotEmpty()) out += Subtitles.Cue(start, end, text)
            return
        }
        children.forEach { walk(it, start, end, clock, out, depth + 1) }
    }

    private fun collect(node: Node, out: StringBuilder, depth: Int) {
        if (depth > MAX_DEPTH) return
        var child = node.firstChild
        while (child != null) {
            when (child.nodeType) {
                // Los saltos de línea del XML son formato, no texto: el corte de verdad es <br/>
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> out.append(child.nodeValue.replace(Regex("""\s+"""), " "))
                Node.ELEMENT_NODE -> when (tag(child as Element)) {
                    "br" -> out.append('\n')
                    "metadata" -> Unit
                    else -> collect(child, out, depth + 1)
                }
            }
            child = child.nextSibling
        }
    }

    private fun time(value: String?, clock: Clock): Long? {
        val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        CLOCK.find(v)?.let { m ->
            val base = ((m.groupValues[1].toLong() * 60 + m.groupValues[2].toLong()) * 60 + m.groupValues[3].toLong()) * 1000
            val rest = m.groupValues[5]
            return base + when {
                rest.isEmpty() -> 0L
                m.groupValues[4] == ":" -> (rest.toDouble() / clock.frameRate * 1000).toLong()
                else -> ("0.$rest".toDouble() * 1000).toLong()
            }
        }
        val m = OFFSET.find(v) ?: return null
        val n = m.groupValues[1].toDouble()
        val seconds = when (m.groupValues[2]) {
            "h" -> n * 3600
            "m" -> n * 60
            "s" -> n
            "ms" -> n / 1000
            "f" -> n / clock.frameRate
            else -> n / clock.tickRate
        }
        return (seconds * 1000).toLong()
    }

    private fun parameter(root: Element, name: String): String? =
        root.getAttributeNS(PARAMETERS_NS, name).takeIf { it.isNotEmpty() } ?: root.getAttribute("ttp:$name").takeIf { it.isNotEmpty() }

    private fun tag(el: Element): String = (el.localName ?: el.nodeName.substringAfter(':')).lowercase()

    private fun elements(el: Element): List<Element> = buildList {
        var child = el.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) add(child as Element)
            child = child.nextSibling
        }
    }
}

/**
 * Subtítulos adentro de un MP4 fragmentado: `wvtt` (WebVTT) y `stpp` (TTML), como los dan DASH y los
 * HLS con segmentos fMP4. Uno por pista; [cues] recibe cada segmento.
 */
internal class Mp4Subtitles(init: ByteArray) {

    private val timescale: Long
    private val defaultDuration: Long
    private val defaultSize: Int

    init {
        val moov = Box.find(init, 0, init.size, "moov") ?: throw IllegalArgumentException("sin moov")
        val trak = Box.children(init, moov.body, moov.end).first { it.type == "trak" }
        val mdhd = Box.path(init, trak, "mdia", "mdhd") ?: throw IllegalArgumentException("sin mdhd")
        timescale = u32(init, mdhd.body + if (init[mdhd.body].toInt() == 1) 20 else 12).coerceAtLeast(1L)
        val trex = Box.path(init, moov, "mvex", "trex")
        defaultDuration = trex?.let { u32(init, it.body + 12) } ?: 0L
        defaultSize = trex?.let { u32(init, it.body + 16).toInt() } ?: 0
    }

    /** Dónde empieza el segmento en el tiempo del propio MP4. */
    fun startMs(data: ByteArray): Long {
        val moof = Box.find(data, 0, data.size, "moof") ?: return 0L
        val tfdt = Box.path(data, moof, "traf", "tfdt") ?: return 0L
        return decodeTime(data, tfdt) * 1000 / timescale
    }

    private fun decodeTime(d: ByteArray, tfdt: Box): Long =
        if (d[tfdt.body].toInt() == 1) (u32(d, tfdt.body + 4) shl 32) or u32(d, tfdt.body + 8) else u32(d, tfdt.body + 4)

    /** Las líneas del segmento, en el tiempo del propio MP4. */
    fun cues(data: ByteArray): List<Subtitles.Cue> {
        val out = ArrayList<Subtitles.Cue>()
        val top = Box.children(data, 0, data.size)
        for (moof in top.filter { it.type == "moof" }) {
            val mdat = top.firstOrNull { it.type == "mdat" && it.start >= moof.end }
            val traf = Box.find(data, moof.body, moof.end, "traf") ?: continue
            var duration = defaultDuration
            var size = defaultSize
            Box.find(data, traf.body, traf.end, "tfhd")?.let { tfhd ->
                val flags = u32(data, tfhd.body).toInt() and 0xFFFFFF
                var p = tfhd.body + 8
                if (flags and 0x1 != 0) p += 8
                if (flags and 0x2 != 0) p += 4
                if (flags and 0x8 != 0) { duration = u32(data, p); p += 4 }
                if (flags and 0x10 != 0) size = u32(data, p).toInt()
            }
            var time = Box.find(data, traf.body, traf.end, "tfdt")?.let { decodeTime(data, it) } ?: 0L
            var offset = mdat?.body ?: moof.end
            for (trun in Box.children(data, traf.body, traf.end).filter { it.type == "trun" }) {
                val flags = u32(data, trun.body).toInt() and 0xFFFFFF
                val count = u32(data, trun.body + 4).coerceAtMost(MAX_SAMPLES).toInt()
                var q = trun.body + 8
                if (flags and 0x1 != 0) { offset = moof.start + u32(data, q).toInt(); q += 4 }
                if (flags and 0x4 != 0) q += 4
                for (n in 0 until count) {
                    val sampleDuration = if (flags and 0x100 != 0) u32(data, q).also { q += 4 } else duration
                    val sampleSize = if (flags and 0x200 != 0) u32(data, q).toInt().also { q += 4 } else size
                    if (flags and 0x400 != 0) q += 4
                    if (flags and 0x800 != 0) q += 4
                    if (sampleSize < 0 || offset < 0 || sampleSize > data.size - offset) return out
                    readSample(data, offset, sampleSize, time * 1000 / timescale, (time + sampleDuration) * 1000 / timescale, out)
                    offset += sampleSize
                    time += sampleDuration
                }
            }
        }
        return out
    }

    private fun readSample(d: ByteArray, offset: Int, size: Int, startMs: Long, endMs: Long, out: MutableList<Subtitles.Cue>) {
        if (size < 8) return
        val boxes = Box.children(d, offset, offset + size)
        if (boxes.firstOrNull()?.type in WVTT_BOXES) {
            for (cue in boxes.filter { it.type == "vttc" }) {
                val payload = Box.find(d, cue.body, cue.end, "payl") ?: continue
                val text = Subtitles.cleanText(String(d, payload.body, payload.end - payload.body, Charsets.UTF_8))
                if (text.isNotEmpty() && endMs > startMs) out += Subtitles.Cue(startMs, endMs, text)
            }
            return
        }
        out += TtmlSubtitles.parse(Subtitles.decodeBytes(d.copyOfRange(offset, offset + size)))
    }

    private fun u32(d: ByteArray, o: Int): Long {
        if (o < 0 || o + 4 > d.size) return 0L
        return ((d[o].toLong() and 0xFF) shl 24) or ((d[o + 1].toLong() and 0xFF) shl 16) or
            ((d[o + 2].toLong() and 0xFF) shl 8) or (d[o + 3].toLong() and 0xFF)
    }

    companion object {
        private const val MAX_SAMPLES = 20_000L
        private val WVTT_BOXES = setOf("vttc", "vtte", "vtta")
    }
}
