// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import java.io.File
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun appearanceAssetDisplayName(context: Context, uri: Uri): String = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0).orEmpty() else ""
    }.orEmpty().ifBlank { uri.lastPathSegment.orEmpty().substringAfterLast('/') }
}.getOrDefault("")

@Composable
internal fun AssetPreview(bitmap: Bitmap?) {
    if (bitmap == null) Text(tr("未导入", "未导入"), style = MiuixTheme.textStyles.body2)
    else {
        val scale = minOf(180f / bitmap.width, 180f / bitmap.height)
        Image(
            bitmap.asImageBitmap(),
            null,
            Modifier.size((bitmap.width * scale).dp, (bitmap.height * scale).dp).clip(RoundedCornerShape(16.dp)),
            contentScale = ContentScale.Fit,
        )
    }
}

internal fun previewBitmap(context: Context, uri: Uri): Bitmap? = runCatching {
    val drawable = if (uri.scheme == "file") LogoDrawableLoader.loadFile(context, File(requireNotNull(uri.path)))
    else context.contentResolver.openInputStream(uri)?.use { LogoDrawableLoader.loadBytes(context, it.readBytes()) }
    drawable ?: return@runCatching null
    val width = drawable.intrinsicWidth.coerceAtLeast(1)
    val height = drawable.intrinsicHeight.coerceAtLeast(1)
    val scale = minOf(1f, 720f / maxOf(width, height))
    Bitmap.createBitmap((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).also {
        drawable.setBounds(0, 0, it.width, it.height)
        drawable.draw(Canvas(it))
    }
}.getOrNull()
