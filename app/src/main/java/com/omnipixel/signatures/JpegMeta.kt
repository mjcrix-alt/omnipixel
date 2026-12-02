package com.omnipixel.signatures

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** JPEG / Ultra HDR (JPEG/R) metadata: what to skip, Google's gainmap metadata, and moving EXIF/XMP over. */
internal object JpegMeta {
    class Seg(val marker: Int, val start: Int, val end: Int) {   // [start,end) incl. FF xx and length
        val payloadStart get() = start + 4
        fun payload(b: ByteArray, n: Int = end - payloadStart) = String(b, payloadStart, minOf(n, end - payloadStart), Charsets.ISO_8859_1)
    }

    private const val XMP_NS = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val XMP_EXT_NS = "http://ns.adobe.com/xmp/extension/\u0000"

    /** Header segments up to (not including) SOS, starting at [off]. */
    fun segments(b: ByteArray, off: Int = 0, limit: Int = b.size): List<Seg> {
        val out = ArrayList<Seg>()
        require(limit - off > 4 && b[off] == 0xFF.toByte() && b[off + 1] == 0xD8.toByte()) { "not a JPEG" }
        var i = off + 2
        while (i + 4 <= limit) {
            if (b[i] != 0xFF.toByte()) break
            val m = b[i + 1].toInt() and 0xFF
            if (m == 0xFF) { i++; continue }
            if (m == 0xDA || m == 0xD9) break
            val len = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
            out += Seg(m, i, i + 2 + len)
            i += 2 + len
        }
        return out
    }

    fun isXmp(b: ByteArray, s: Seg) = s.marker == 0xE1 && s.payload(b, XMP_NS.length) == XMP_NS
    fun isXmpExt(b: ByteArray, s: Seg) = s.marker == 0xE1 && s.payload(b, XMP_EXT_NS.length) == XMP_EXT_NS
    fun isExif(b: ByteArray, s: Seg) = s.marker == 0xE1 && s.payload(b, 6) == "Exif\u0000\u0000"
    fun isMpf(b: ByteArray, s: Seg) = s.marker == 0xE2 && s.payload(b, 4) == "MPF\u0000"

    fun xmpText(b: ByteArray, segs: List<Seg>): String =
        segs.filter { isXmp(b, it) || isXmpExt(b, it) }.joinToString("\n") { it.payload(b) }

    /**
     * Why this photo must stay untouched (v1), or null: Motion Photos and Portrait / depth shots,
     * detected by their XMP and container markers.
     */
    fun skipReason(b: ByteArray): String? {
        val segs = segments(b)
        val x = xmpText(b, segs)
        val markers = listOf("MotionPhoto", "MicroVideo", "GDepth:", "GFocus:", "GImage:", "GPano:", "DepthMap",
            "Item:Semantic=\"Depth\"", "Item:Semantic=\"Portrait\"", "Item:Semantic=\"Original\"", "Item:Semantic=\"MotionPhoto\"",
            "SpecialTypeID")
        markers.firstOrNull { x.contains(it) }?.let { return "XMP marker $it" }
        // Any container item other than the primary image and the gainmap (e.g. depth, video).
        Regex("Item:Semantic=\"([^\"]+)\"").findAll(x).map { it.groupValues[1] }
            .firstOrNull { it != "Primary" && it != "GainMap" }?.let { return "container item $it" }
        if (b.size > 12 && (indexOf(b, "ftypmp4".toByteArray(), b.size / 4) >= 0 || indexOf(b, "ftypisom".toByteArray(), b.size / 4) >= 0)) return "embedded video"
        return null
    }

    private fun indexOf(b: ByteArray, p: ByteArray, from: Int): Int {
        outer@ for (i in from until b.size - p.size) { for (k in p.indices) if (b[i + k] != p[k]) continue@outer; return i }
        return -1
    }

    /** Google's gainmap: where its JPEG is and its hdrgm metadata. */
    class GainInfo(val offset: Int, val length: Int, val logMin: FloatArray, val logMax: FloatArray, val gamma: FloatArray,
                   val offSdr: FloatArray, val offHdr: FloatArray, val capMin: Float, val capMax: Float)

    fun gainInfo(b: ByteArray): GainInfo? {
        val segs = segments(b)
        val mpf = segs.firstOrNull { isMpf(b, it) } ?: return null
        val tiff = mpf.payloadStart + 4
        val le = b[tiff] == 'I'.code.toByte()
        val bb = ByteBuffer.wrap(b).order(if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        val ifd = tiff + bb.getInt(tiff + 4)
        val n = bb.getShort(ifd).toInt() and 0xFFFF
        var entries = -1; var count = 0
        for (k in 0 until n) {
            val e = ifd + 2 + k * 12
            val tag = bb.getShort(e).toInt() and 0xFFFF
            if (tag == 0xB002) { entries = tiff + bb.getInt(e + 8); count = bb.getInt(e + 4) / 16 }
        }
        if (entries < 0 || count < 2) return null
        val size = bb.getInt(entries + 16 + 4); val off = bb.getInt(entries + 16 + 8)
        val start = tiff + off
        if (start <= 0 || start + size > b.size) return null
        val gsegs = runCatching { segments(b, start, start + size) }.getOrNull() ?: return null
        val x = xmpText(b, gsegs)
        if (!x.contains("hdrgm:")) return null
        fun attr(name: String, def: Float): FloatArray {
            Regex("hdrgm:$name=\"([^\"]+)\"").find(x)?.let { m -> val v = m.groupValues[1].toFloat(); return floatArrayOf(v, v, v) }
            // rdf:Seq form (per channel)
            Regex("<hdrgm:$name>\\s*<rdf:Seq>(.*?)</rdf:Seq>", RegexOption.DOT_MATCHES_ALL).find(x)?.let { m ->
                val vs = Regex("<rdf:li>([^<]+)</rdf:li>").findAll(m.groupValues[1]).map { it.groupValues[1].trim().toFloat() }.toList()
                if (vs.size == 3) return vs.toFloatArray()
            }
            return floatArrayOf(def, def, def)
        }
        return GainInfo(start, size, attr("GainMapMin", 0f), attr("GainMapMax", 0f), attr("Gamma", 1f),
            attr("OffsetSDR", 1f / 64), attr("OffsetHDR", 1f / 64), attr("HDRCapacityMin", 0f)[0], attr("HDRCapacityMax", 0f)[0])
    }

    /**
     * Builds the final file: the encoder's JPEG (new pixels, its own ICC, Ultra HDR XMP/MPF and
     * gainmap) with Google's EXIF (orientation, GPS, time, camera data; graded thumbnail and new
     * dimensions when given) and Google's extended XMP (HDR+ maker data) put back.
     */
    fun merge(orig: ByteArray, enc: ByteArray, newW: Int, newH: Int, thumb: ByteArray?): ByteArray {
        val os = segments(orig); val es = segments(enc)
        val exif = os.firstOrNull { isExif(orig, it) }
        val ext = os.filter { isXmpExt(orig, it) }
        val guid = os.firstOrNull { isXmp(orig, it) }?.payload(orig)?.let { Regex("HasExtendedXMP=\"([0-9A-Fa-f]+)\"").find(it)?.groupValues?.get(1) }
        val out = ByteArrayOutputStream(enc.size + 200_000)
        out.write(0xFF); out.write(0xD8)
        if (exif != null) {
            val tiff = orig.copyOfRange(exif.payloadStart + 6, exif.end)
            val fixed = runCatching { Exif.edit(tiff, newW, newH, thumb) }.onFailure { CamLog.w("exif edit", it) }.getOrNull() ?: tiff
            if (fixed.size + 8 <= 0xFFFF) writeSeg(out, 0xE1, "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + fixed)
            else writeSeg(out, 0xE1, orig.copyOfRange(exif.payloadStart, exif.end))
        }
        val mpfIdx = es.indexOfFirst { isMpf(enc, it) }
        val xmpIdx = es.indexOfFirst { isXmp(enc, it) }
        // Extended XMP (and the pointer to it) can only be added before the MPF segment, whose
        // offsets are relative to itself.
        val canExt = guid != null && ext.isNotEmpty() && (mpfIdx < 0 || xmpIdx < 0 || xmpIdx < mpfIdx)
        var extWritten = false
        fun writeExt() { if (canExt && !extWritten) { ext.forEach { out.write(orig, it.start, it.end - it.start) }; extWritten = true } }
        if (canExt && xmpIdx < 0) {
            writeSeg(out, 0xE1, (XMP_NS + minimalXmp(guid!!)).toByteArray(Charsets.UTF_8))
            writeExt()
        }
        for ((k, s) in es.withIndex()) {
            if (s.marker == 0xE0 || isExif(enc, s)) continue        // no JFIF next to EXIF; EXIF is Google's
            if (k == mpfIdx) writeExt()
            if (k == xmpIdx && canExt) {
                val x = s.payload(enc).substring(XMP_NS.length)
                val patched = if (x.contains("HasExtendedXMP")) x else x.replaceFirst("<rdf:Description",
                    "<rdf:Description xmlns:xmpNote=\"http://ns.adobe.com/xmp/note/\" xmpNote:HasExtendedXMP=\"$guid\"")
                writeSeg(out, 0xE1, (XMP_NS + patched).toByteArray(Charsets.UTF_8))
                writeExt()
                continue
            }
            out.write(enc, s.start, s.end - s.start)
        }
        writeExt()
        val tail = es.lastOrNull()?.end ?: 2
        out.write(enc, tail, enc.size - tail)
        return out.toByteArray().also { fixMpfPrimarySize(it) }
    }

    /**
     * The encoder's MPF entry for the primary image still holds its own size, which no longer
     * covers the EXIF / extended XMP put back in front of it (~130 KB short). Decoders that split
     * the file by that size (ffmpeg's jpeg_mpf demuxer) then cut the primary image's last rows (a
     * green strip). The gainmap's offset is relative to the MPF header, so it stays right; the
     * primary image ends where the gainmap starts.
     */
    private fun fixMpfPrimarySize(b: ByteArray) {
        runCatching {
            val mpf = segments(b).firstOrNull { isMpf(b, it) } ?: return
            val tiff = mpf.payloadStart + 4
            val le = b[tiff] == 'I'.code.toByte()
            val bb = ByteBuffer.wrap(b).order(if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
            val ifd = tiff + bb.getInt(tiff + 4)
            val n = bb.getShort(ifd).toInt() and 0xFFFF
            for (k in 0 until n) {
                val e = ifd + 2 + k * 12
                if ((bb.getShort(e).toInt() and 0xFFFF) != 0xB002 || bb.getInt(e + 4) / 16 < 2) continue
                val entries = tiff + bb.getInt(e + 8)
                val second = tiff + bb.getInt(entries + 16 + 8)
                if (second <= 0 || second >= b.size - 2 || b[second] != 0xFF.toByte() || b[second + 1] != 0xD8.toByte()) return
                bb.putInt(entries + 4, second)
            }
        }.onFailure { CamLog.w("mpf size", it) }
    }

    private fun minimalXmp(guid: String) = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
        "<rdf:Description rdf:about=\"\" xmlns:xmpNote=\"http://ns.adobe.com/xmp/note/\" xmpNote:HasExtendedXMP=\"$guid\"/></rdf:RDF></x:xmpmeta>"

    private fun writeSeg(out: ByteArrayOutputStream, marker: Int, payload: ByteArray) {
        val len = payload.size + 2
        require(len <= 0xFFFF) { "segment too long" }
        out.write(0xFF); out.write(marker); out.write(len shr 8); out.write(len and 0xFF); out.write(payload)
    }

    /** EXIF thumbnail size (w,h) if present, read from the thumbnail JPEG's SOF. */
    fun exifThumbSize(orig: ByteArray): Pair<Int, Int>? = runCatching {
        val exif = segments(orig).firstOrNull { isExif(orig, it) } ?: return null
        val tiff = orig.copyOfRange(exif.payloadStart + 6, exif.end)
        val t = Exif.thumbnail(tiff) ?: return null
        val segs = segments(t)
        val sof = segs.firstOrNull { it.marker in 0xC0..0xC3 } ?: return null
        val h = ((t[sof.start + 5].toInt() and 0xFF) shl 8) or (t[sof.start + 6].toInt() and 0xFF)
        val w = ((t[sof.start + 7].toInt() and 0xFF) shl 8) or (t[sof.start + 8].toInt() and 0xFF)
        w to h
    }.getOrNull()

    /** EXIF values needed to judge zoom: DigitalZoomRatio and FocalLengthIn35mmFilm (null if absent). */
    fun zoomTags(orig: ByteArray): Pair<Float?, Float?> = runCatching {
        val exif = segments(orig).firstOrNull { isExif(orig, it) } ?: return null to null
        Exif.zoomTags(orig.copyOfRange(exif.payloadStart + 6, exif.end))
    }.getOrDefault(null to null)

    private fun tiff(orig: ByteArray): ByteArray? = segments(orig).firstOrNull { isExif(orig, it) }?.let { orig.copyOfRange(it.payloadStart + 6, it.end) }

    /** EXIF DateTimeOriginal (else DateTime), "yyyy:MM:dd HH:mm:ss". */
    fun dateTimeOriginal(orig: ByteArray): String? = runCatching { tiff(orig)?.let { Exif.dateTime(it) } }.getOrNull()

    /** Scene brightness EV100 = log2(N²/t) − log2(ISO/100) from EXIF, or null. */
    fun sceneEv(orig: ByteArray): Float? = runCatching { tiff(orig)?.let { Exif.sceneEv(it) } }.getOrNull()

    /** EXIF orientation (1 if absent). */
    fun orientation(orig: ByteArray): Int = runCatching { tiff(orig)?.let { Exif.orientation(it) } }.getOrNull() ?: 1
}

/** Minimal TIFF/EXIF editor: in-place dimension tags, replace a trailing JPEG thumbnail. */
internal object Exif {
    private class T(val b: ByteBuffer) {
        fun u16(o: Int) = b.getShort(o).toInt() and 0xFFFF
        fun u32(o: Int) = b.getInt(o)
    }

    private fun tiff(t: ByteArray): T {
        val le = t[0] == 'I'.code.toByte()
        return T(ByteBuffer.wrap(t).order(if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN))
    }

    /** Entries of the IFD at [ifd]: tag -> entry offset. */
    private fun entries(t: T, ifd: Int): Map<Int, Int> {
        val n = t.u16(ifd)
        return (0 until n).associate { k -> val e = ifd + 2 + k * 12; t.u16(e) to e }
    }

    private fun setDim(t: T, e: Int, v: Int) {
        when (t.u16(e + 2)) {
            3 -> t.b.putShort(e + 8, v.toShort())
            4 -> t.b.putInt(e + 8, v)
        }
    }

    private fun rational(t: T, e: Int): Float? {
        val type = t.u16(e + 2)
        return when (type) {
            5, 10 -> { val o = t.u32(e + 8); val d = t.u32(o + 4); if (d == 0) null else t.u32(o).toFloat() / d }
            3 -> t.u16(e + 8).toFloat()
            4 -> t.u32(e + 8).toFloat()
            else -> null
        }
    }

    fun zoomTags(bytes: ByteArray): Pair<Float?, Float?> {
        val t = tiff(bytes)
        val ifd0 = entries(t, t.u32(4))
        val exifIfd = ifd0[0x8769]?.let { t.u32(it + 8) } ?: return null to null
        val e = entries(t, exifIfd)
        return e[0xA404]?.let { rational(t, it) } to e[0xA405]?.let { rational(t, it) }
    }

    fun sceneEv(bytes: ByteArray): Float? {
        val t = tiff(bytes)
        val ifd0 = entries(t, t.u32(4))
        val e = ifd0[0x8769]?.let { entries(t, t.u32(it + 8)) } ?: return null
        val time = e[0x829A]?.let { rational(t, it) } ?: return null
        val n = e[0x829D]?.let { rational(t, it) } ?: return null
        val iso = e[0x8827]?.let { t.u16(it + 8) } ?: return null
        if (time <= 0f || n <= 0f || iso <= 0) return null
        val ev = (Math.log((n * n / time).toDouble()) - Math.log(iso / 100.0)) / Math.log(2.0)
        return ev.toFloat().takeIf { it.isFinite() }
    }

    fun orientation(bytes: ByteArray): Int {
        val t = tiff(bytes)
        return entries(t, t.u32(4))[0x0112]?.let { t.u16(it + 8) } ?: 1
    }

    fun dateTime(bytes: ByteArray): String? {
        val t = tiff(bytes)
        val ifd0 = entries(t, t.u32(4))
        fun ascii(e: Int): String? { val n = t.u32(e + 4); if (n < 19) return null; val o = if (n <= 4) e + 8 else t.u32(e + 8); return String(bytes, o, 19, Charsets.US_ASCII) }
        val ex = ifd0[0x8769]?.let { entries(t, t.u32(it + 8)) }
        return ex?.get(0x9003)?.let { ascii(it) } ?: ifd0[0x0132]?.let { ascii(it) }
    }

    fun thumbnail(bytes: ByteArray): ByteArray? {
        val t = tiff(bytes)
        val ifd0 = t.u32(4)
        val next = t.u32(ifd0 + 2 + t.u16(ifd0) * 12)
        if (next == 0) return null
        val e = entries(t, next)
        val off = e[0x0201]?.let { t.u32(it + 8) } ?: return null
        val len = e[0x0202]?.let { t.u32(it + 8) } ?: return null
        if (off <= 0 || off + len > bytes.size) return null
        return bytes.copyOfRange(off, off + len)
    }

    fun edit(src: ByteArray, w: Int, h: Int, thumb: ByteArray?): ByteArray {
        var bytes = src.copyOf()
        var t = tiff(bytes)
        val ifd0Off = t.u32(4)
        val ifd0 = entries(t, ifd0Off)
        ifd0[0x0100]?.let { setDim(t, it, w) }
        ifd0[0x0101]?.let { setDim(t, it, h) }
        ifd0[0x8769]?.let { p ->
            val ex = entries(t, t.u32(p + 8))
            ex[0xA002]?.let { setDim(t, it, w) }
            ex[0xA003]?.let { setDim(t, it, h) }
        }
        if (thumb != null) {
            val next = t.u32(ifd0Off + 2 + t.u16(ifd0Off) * 12)
            if (next != 0) {
                val e = entries(t, next)
                val offE = e[0x0201]; val lenE = e[0x0202]
                if (offE != null && lenE != null) {
                    val off = t.u32(offE + 8); val len = t.u32(lenE + 8)
                    // Only when the thumbnail is the last thing in the EXIF block (Pixel writes it there).
                    if (off > 0 && off + len >= bytes.size - 4 && off + thumb.size + 8 < 0xFFF0) {
                        bytes = bytes.copyOfRange(0, off) + thumb
                        t = tiff(bytes)
                        t.b.putInt(lenE + 8, thumb.size)
                    }
                }
            }
        }
        return bytes
    }
}
