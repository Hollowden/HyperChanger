// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.graphics.Color

/** Foreground on porcelain, or the face color for a filled connectivity control. */
internal fun ccTileAccent(spec: String?): Int = when (spec) {
    "mute", "rotation", "screenrecordertile" -> 0xFFFF5B60.toInt()
    "airplane", "autobrightness", "papermode" -> 0xFFFF9F0A.toInt()
    "batterysaver", "superpower" -> 0xFFFFCC00.toInt()
    "cell", "hotspot" -> 0xFF34C759.toInt()
    "quietmode" -> 0xFF6457F5.toInt()
    "wifi", "misharetile", "quickshare", "bt", "milinkcast", "location", "gps", "flashlight" -> 0xFF0A84FF.toInt()
    else -> Color.rgb(54, 56, 62)
}

internal object CcConnectionAppearance {
    const val inset = 39f / 419f
    const val gap = 38f / 419f
    const val miniGap = 15f / 152f
    const val largeGlyph = 0.43f
    const val miniGlyph = 0.52f

    private val filled = mapOf("WIFI" to "wifi", "MISHARE" to "misharetile", "QUICKSHARE" to "quickshare",
        "BLUETOOTH" to "bt", "CELL" to "cell", "HOTSPOT" to "hotspot", "AIRPLANE" to "airplane")

    fun face(slot: String, state: Int): Int = when (state) {
        2 -> filled[slot]?.let(::ccTileAccent) ?: 0xFFF4FAFD.toInt()
        0 -> 0x6A5D687A.toInt()
        else -> 0x805A7899.toInt()
    }

    fun ink(slot: String, state: Int): Int = when {
        state == 0 -> 0x72FFFFFF
        state == 2 && slot !in filled -> Color.rgb(65, 68, 71)
        else -> Color.WHITE
    }

    fun icon(slot: String, active: Boolean): Int? = when (slot) {
        "AIRPLANE" -> R.drawable.hc_cc_connect_airplane
        "MISHARE" -> R.drawable.hc_cc_connect_share
        "QUICKSHARE" -> R.drawable.hc_cc_connect_quickshare
        "WIFI" -> R.drawable.hc_cc_connect_wifi
        "CELL" -> R.drawable.hc_cc_connect_cell
        "BLUETOOTH" -> R.drawable.hc_cc_connect_bt
        "HOTSPOT" -> if (active) R.drawable.hc_cc_connect_link else R.drawable.hc_cc_connect_link_off
        else -> null
    }
}
