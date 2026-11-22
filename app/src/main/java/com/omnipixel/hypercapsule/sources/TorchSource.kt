package com.omnipixel.hypercapsule.sources

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import com.omnipixel.hypercapsule.Glyph
import com.omnipixel.hypercapsule.IslandAction
import com.omnipixel.hypercapsule.IslandController
import com.omnipixel.hypercapsule.LiveActivity
import com.omnipixel.hypercapsule.Tone
import com.omnipixel.hypercapsule.Trailing
import com.omnipixel.shared.ActivityKind

/** Flashlight on → island with off button and strength control (where supported). */
class TorchSource(private val c: IslandController) {
    private val cm = c.ctx.getSystemService(CameraManager::class.java)
    private val on = mutableSetOf<String>()

    fun start() {
        runCatching {
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    val was = cameraId in on
                    if (enabled) on += cameraId else on -= cameraId
                    if (enabled && !was) restoreLevel(cameraId)
                    update()
                }

                override fun onTorchStrengthLevelChanged(cameraId: String, newStrengthLevel: Int) = update()
            }, c.main)
        }.onFailure { c.log("torch: $it") }
    }

    private val prefs by lazy { c.ctx.getSharedPreferences("omnipixel_torch", android.content.Context.MODE_PRIVATE) }

    /** The torch comes on at the level you last chose on the card. */
    private fun restoreLevel(id: String) {
        runCatching {
            val saved = prefs.getInt("level", 0)
            if (saved > 0 && cm.getTorchStrengthLevel(id) != saved) cm.turnOnTorchWithStrengthLevel(id, saved)
        }.onFailure { c.log("torch level: $it") }
    }

    private fun update() {
        val id = on.firstOrNull()
        if (id == null) { c.remove(ID); return }
        val max = runCatching {
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
        }.getOrDefault(1)
        val level = runCatching { cm.getTorchStrengthLevel(id) }.getOrDefault(max)
        c.upsert(
            LiveActivity(
                id = ID,
                kind = ActivityKind.FLASHLIGHT,
                leading = Glyph.Glow(Icons.Rounded.FlashlightOn, Tone.Tertiary),
                trailing = Trailing.Text(if (max > 1) "${(level * 100f / max).toInt()}%" else "On"),
                title = "Flashlight",
                subtitle = if (max > 1) "Brightness ${(level * 100f / max).toInt()}%" else null,
                actions = listOf(
                    IslandAction("Turn off", Icons.Rounded.FlashlightOff, Tone.Primary) {
                        runCatching { cm.setTorchMode(id, false) }
                    }
                ),
                strength = if (max > 1) Triple(level, max) { lv: Int ->
                    runCatching { cm.turnOnTorchWithStrengthLevel(id, lv); prefs.edit().putInt("level", lv).apply() }
                    Unit
                } else null,
            )
        )
    }

    companion object { const val ID = "torch" }
}
