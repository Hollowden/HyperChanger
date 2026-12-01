// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import top.yukonga.miuix.kmp.preference.SwitchPreference

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.libxposed.service.XposedService
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

internal const val KEY_GALLERY_CUSTOM_MODEL = "camera_custom_watermark_model"

internal class GalleryWatermarkSettingsStore(context: Context) {
    val local: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val model: String get() = local.getString(KEY_GALLERY_CUSTOM_MODEL, "").orEmpty()
    val watermark: CameraWatermarkSettings get() = local.readCameraWatermarkSettings()

    fun syncRemote(service: XposedService) {
        val remote = service.getRemotePreferences("settings")
        val editor = local.edit()
        for (key in listOf(KEY_GALLERY_CUSTOM_MODEL, CAMERA_WATERMARK_BRAND, CAMERA_WATERMARK_SUFFIXES,
            CAMERA_XIAOMI_WATERMARK_SUFFIX, CAMERA_ALL_WATERMARKS, CAMERA_FRONT_WATERMARKS)) {
            if (local.contains(key)) continue
            when (val value = remote.all[key]) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
            }
        }
        editor.apply()
        write(remote, model, watermark)
    }

    fun update(service: XposedService?, model: String = this.model, watermark: CameraWatermarkSettings = this.watermark) {
        write(local, model, watermark)
        service?.getRemotePreferences("settings")?.let { write(it, model, watermark) }
    }

    private fun write(preferences: SharedPreferences, model: String, value: CameraWatermarkSettings) {
        preferences.edit().putString(KEY_GALLERY_CUSTOM_MODEL, model.trim().take(64))
            .writeCameraWatermarkSettings(value).apply()
    }
}

internal fun completeGalleryWatermarkPreset(values: JSONObject) {
    if (!values.has(KEY_GALLERY_CUSTOM_MODEL)) {
        values.put(KEY_GALLERY_CUSTOM_MODEL, JSONObject().put("type", "string").put("value", ""))
    }
    completeCameraWatermarkPreset(values)
}

@Composable
internal fun GalleryWatermarkPreferences() {
    val context = LocalContext.current
    val service by HookApplication.service.collectAsStateWithLifecycle()
    val store = remember(context) { GalleryWatermarkSettingsStore(context) }
    var model by remember(store) { mutableStateOf(store.model) }
    var watermark by remember(store) { mutableStateOf(store.watermark) }
    var showModel by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    DisposableEffect(store) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            model = store.model
            watermark = store.watermark
        }
        store.local.registerOnSharedPreferenceChangeListener(listener)
        onDispose { store.local.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    ArrowPreference(
        title = tr("gallery_watermark_model", "相册水印机型文字"),
        summary = model.ifBlank { tr("gallery_watermark_real_model", "跟随真实机型") },
        onClick = { draft = model; showModel = true },
    )
    for ((bit, label) in listOf(
        WATERMARK_SUFFIX_PRO to "Pro", WATERMARK_SUFFIX_PRO_MAX to "Pro Max",
        WATERMARK_SUFFIX_MAX to "Max", WATERMARK_SUFFIX_ULTRA to "Ultra", WATERMARK_SUFFIX_LEICA to "by Leica",
    )) {
        SwitchPreference(
            title = tr("gallery_watermark_suffix", "水印独立后缀：%s").format(label),
            checked = watermark.suffixes and bit != 0,
            onCheckedChange = { selected ->
                val mask = if (selected) watermark.suffixes or bit else watermark.suffixes and bit.inv()
                store.update(service, watermark = watermark.copy(suffixes = mask))
            },
        )
    }
    WindowDialog(show = showModel, onDismissRequest = { showModel = false }) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextField(
                value = draft, onValueChange = { draft = it.take(64) },
                label = tr("gallery_watermark_model", "相册水印机型文字"),
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            Text(tr("gallery_watermark_model_hint", "可包含 Xiaomi、REDMI 或 POCO 品牌前缀；留空恢复真实机型。"))
            GlassDialogButton(onClick = {
                val identity = resolveCameraWatermarkIdentity("", draft, cameraSystemMarketName(), android.os.Build.BRAND)
                store.update(service, draft, watermark.copy(brand = if (draft.isBlank()) "" else identity.brand))
                showModel = false
            }, modifier = Modifier.fillMaxWidth()) { Text(tr("保存", "保存")) }
            GlassDialogButton(onClick = { showModel = false }, modifier = Modifier.fillMaxWidth()) { Text(tr("取消", "取消")) }
        }
    }
}
