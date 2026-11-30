package com.omnipixel.signatures

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import java.io.File

/**
 * Debug only (global setting omnipixel_photo_signatures_debug = 1, set with root): grades JPEGs from
 * the camera's own files dir (OmniPixel/test/in) through exactly the still pipeline, to
 * OmniPixel/test/out/<look>__<name>. Used to test real Ultra HDR / 50 MP files on the bench.
 *   am broadcast -a com.omnipixel.SIGNATURES_TEST -p com.google.android.GoogleCamera --es look leica [--es file X.jpg]
 */
internal object TestHarness {
    const val ACTION = "com.omnipixel.SIGNATURES_TEST"

    fun register(c: Context) {
        if (!CamConfig.debug(c)) return
        runCatching {
            c.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, i: Intent) {
                    if (!CamConfig.debug(ctx)) return
                    val look = i.getStringExtra("look") ?: "leica"
                    val only = i.getStringExtra("file")
                    val stamp = Stamp.Mode.of(i.getStringExtra("stamp"))
                    val pending = goAsync()
                    Thread { runCatching { run(ctx, look, only, stamp) }.onFailure { CamLog.w("test", it) }; pending.finish() }.start()
                }
            }, IntentFilter(ACTION), Context.RECEIVER_EXPORTED)
            CamLog.i("test harness ready")
        }.onFailure { CamLog.w("test harness", it) }
    }

    private fun run(c: Context, lookId: String, only: String?, stampMode: Stamp.Mode) {
        val base = File(c.getExternalFilesDir(null), "OmniPixel/test")
        val out = File(base, "out").apply { mkdirs() }
        val files = File(base, "in").listFiles { f -> f.name.endsWith(".jpg", true) && (only == null || f.name == only) }.orEmpty().sortedBy { it.name }
        val look = if (lookId == SignatureStore.OFF) null else SignatureStore.get(c, lookId) ?: return CamLog.w("test: no signature $lookId")
        for (f in files) {
            val orig = f.readBytes()
            val skip = JpegMeta.skipReason(orig)
            if (skip != null) { CamLog.i("test ${f.name}: skipped ($skip)"); continue }
            val why = if (look != null) StillHook.gate(orig, null) else null
            if (why != null) CamLog.i("test ${f.name}: signature not applied ($why)")
            val stamp = Stamp.spec(c, stampMode, JpegMeta.dateTimeOriginal(orig))
            val l = if (why == null) look else null
            if (l == null && stamp == null) continue
            val r = Grader.onGl { Grader.grade(orig, l, f.name.hashCode(), stamp) { false } }.get()
            File(out, "${lookId}${if (stamp != null) "+" + stampMode.id else ""}__${f.name}").writeBytes(r.bytes)
            CamLog.i("test ${f.name} signature=${l?.id} stamp=${stampMode.id} ${r.w}x${r.h} hdr=${r.hdr} gpu=${r.gpuMs}ms total=${r.totalMs}ms ${orig.size / 1024}->${r.bytes.size / 1024} KB")
        }
        CamLog.i("test done ($lookId, ${files.size} files)")
    }
}
