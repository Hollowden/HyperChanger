// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.os4.systemuihook

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Color as AndroidColor
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

internal object VocabShortcutHelper {
    const val SHORTCUT_ID = "quick_search_vocab_book"

    fun openVocabBook(context: Context) {
        val intent = Intent(context, VocabBookActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun requestPinToLauncher(context: Context): Boolean {
        val sm = context.getSystemService(ShortcutManager::class.java) ?: return false
        if (!sm.isRequestPinShortcutSupported) {
            Toast.makeText(context, "当前桌面暂不支持自动添加快捷方式，可长按 HyperChanger 图标拖出「生词本」", Toast.LENGTH_LONG).show()
            return false
        }
        val launchIntent = Intent(context, VocabBookActivity::class.java).apply {
            action = Intent.ACTION_VIEW
        }
        val info = ShortcutInfo.Builder(context, SHORTCUT_ID)
            .setShortLabel("生词本")
            .setLongLabel("下拉搜索生词本")
            .setIcon(Icon.createWithResource(context, R.drawable.ic_vocab_book))
            .setIntent(launchIntent)
            .build()
        val cbIntent = sm.createShortcutResultIntent(info)
        val pending = PendingIntent.getBroadcast(
            context,
            0,
            cbIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val ok = runCatching { sm.requestPinShortcut(info, pending.intentSender) }.getOrDefault(false)
        if (ok) {
            Toast.makeText(context, "已请求添加「生词本」到桌面，如弹出确认请点允许", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "请在系统设置中为 HyperChanger 开启「桌面快捷方式」权限后重试", Toast.LENGTH_LONG).show()
        }
        return ok
    }
}

/**
 * 独立生词本与 SM-2 艾宾浩斯闪卡翻转背诵页面，支持桌面独立快捷方式直达。
 */
class VocabBookActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )
        setContent {
            val dark = isSystemInDarkTheme()
            MiuixTheme(colors = if (dark) darkColorScheme() else lightColorScheme()) {
                VocabBookScreen(onClose = { finish() })
            }
        }
    }
}

private enum class VocabFilter(val label: String) {
    ALL("全部"),
    DUE("待复习"),
    MASTERED("已掌握"),
    FREQUENT("高频查词"),
}

@Composable
private fun VocabBookScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf(QuickSearchVocabStore.loadAll(context)) }
    var activeTab by remember { mutableIntStateOf(0) } // 0=闪卡背诵, 1=全部生词
    var freeBrowseAll by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(VocabFilter.ALL) }
    var showAddDialog by remember { mutableStateOf(false) }
    var addWordDraft by remember { mutableStateOf("") }
    var addingWord by remember { mutableStateOf(false) }

    // 离线英语 TTS 发音引擎（仅在页面活跃时持有，退出即刻释放，零后台功耗）
    var ttsReady by remember { mutableStateOf(false) }
    val tts = remember {
        var instance: TextToSpeech? = null
        instance = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = instance?.setLanguage(Locale.US)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    instance?.setLanguage(Locale.UK)
                }
                ttsReady = true
            }
        }
        instance
    }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { tts.stop() }
            runCatching { tts.shutdown() }
        }
    }
    fun speak(word: String) {
        if (!ttsReady) {
            Toast.makeText(context, "语音引擎初始化中，请稍后再试", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching { tts.speak(word, TextToSpeech.QUEUE_FLUSH, null, "vocab_${word.hashCode()}") }
    }

    LaunchedEffect(Unit) {
        entries = QuickSearchVocabStore.loadAll(context)
    }

    val now = System.currentTimeMillis()
    val dueEntries = remember(entries, now) {
        entries.filter { it.isDue(now) }.sortedBy { it.nextReviewAt }
    }
    val masteredCount = remember(entries) { entries.count { it.isMastered } }
    val reviewQueue = if (freeBrowseAll) entries else dueEntries

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(MiuixTheme.colorScheme.background),
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp),
        ) {
            // 顶部标题与快捷动作栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "生词本",
                        style = MiuixTheme.textStyles.title2,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "待复习 ${dueEntries.size} · 已掌握 $masteredCount · 共 ${entries.size} 词",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionPill("＋加词", accent = true) {
                        addWordDraft = ""
                        showAddDialog = true
                    }
                    ActionPill("桌面图标") {
                        VocabShortcutHelper.requestPinToLauncher(context)
                    }
                    ActionPill("返回") { onClose() }
                }
            }

            // 顶部双模式切换栏：闪卡背诵 / 全部生词
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SegmentTab(
                    label = "卡片背诵 (${dueEntries.size})",
                    selected = activeTab == 0,
                    modifier = Modifier.weight(1f),
                    onClick = { activeTab = 0 },
                )
                SegmentTab(
                    label = "全部生词 (${entries.size})",
                    selected = activeTab == 1,
                    modifier = Modifier.weight(1f),
                    onClick = { activeTab = 1 },
                )
            }

            Spacer(Modifier.height(12.dp))

            if (activeTab == 0) {
                FlashcardReviewSection(
                    queue = reviewQueue,
                    totalCount = entries.size,
                    freeBrowseAll = freeBrowseAll,
                    onToggleFreeBrowse = { freeBrowseAll = !freeBrowseAll },
                    onSpeak = ::speak,
                    onReview = { word, quality ->
                        entries = QuickSearchVocabStore.review(context, word, quality)
                    },
                    onOpenEudic = { openEudicFromActivity(context, it) },
                    onOpenDeepL = { openDeepLFromActivity(context, it) },
                    onAddWordClick = { showAddDialog = true },
                )
            } else {
                VocabListSection(
                    entries = entries,
                    searchQuery = searchQuery,
                    onSearchChange = { searchQuery = it },
                    filter = filter,
                    onFilterChange = { filter = it },
                    onSpeak = ::speak,
                    onOpenEudic = { openEudicFromActivity(context, it) },
                    onDelete = { word ->
                        entries = QuickSearchVocabStore.remove(context, word)
                        Toast.makeText(context, "已移除 $word", Toast.LENGTH_SHORT).show()
                    },
                    onExport = {
                        if (entries.isEmpty()) {
                            Toast.makeText(context, "生词本为空", Toast.LENGTH_SHORT).show()
                        } else {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("vocab_list", QuickSearchVocabStore.exportWordList(entries)))
                            Toast.makeText(context, "已复制 ${entries.size} 条生词（制表符格式，可导入欧路/Anki）", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }
        }
    }

    if (showAddDialog) {
        WindowDialog(
            show = true,
            onDismissRequest = { if (!addingWord) showAddDialog = false },
        ) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("添加生词", style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.Bold)
                Text(
                    "输入英文单词或短语，自动获取英/美音标、学术释义与例句并加入生词本。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                TextField(
                    value = addWordDraft,
                    onValueChange = { addWordDraft = it },
                    label = "例如：manifold / rehearse",
                    useLabelAsPlaceholder = true,
                    singleLine = true,
                    cornerRadius = 16.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GlassDialogButton(
                        onClick = { if (!addingWord) showAddDialog = false },
                        modifier = Modifier.weight(1f),
                    ) { Text("取消") }
                    GlassDialogButton(
                        onClick = {
                            val w = addWordDraft.trim()
                            if (w.isEmpty() || addingWord) return@GlassDialogButton
                            addingWord = true
                            scope.launch {
                                val fetched = withContext(Dispatchers.IO) { fetchVocabEntryOnline(w) }
                                entries = QuickSearchVocabStore.upsert(context, fetched)
                                addingWord = false
                                showAddDialog = false
                                Toast.makeText(context, "已加入生词本：${fetched.word}", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) { Text(if (addingWord) "查询中..." else "查询并添加", fontWeight = FontWeight.Medium) }
                }
            }
        }
    }
}

@Composable
private fun FlashcardReviewSection(
    queue: List<VocabEntry>,
    totalCount: Int,
    freeBrowseAll: Boolean,
    onToggleFreeBrowse: () -> Unit,
    onSpeak: (String) -> Unit,
    onReview: (String, VocabReviewQuality) -> Unit,
    onOpenEudic: (String) -> Unit,
    onOpenDeepL: (String) -> Unit,
    onAddWordClick: () -> Unit,
) {
    var cursor by remember(queue.size, freeBrowseAll) { mutableIntStateOf(0) }
    var flipped by remember { mutableStateOf(false) }

    if (totalCount == 0) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Card(Modifier.fillMaxWidth(), cornerRadius = 24.dp, insideMargin = PaddingValues(24.dp)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("生词本还没有单词", style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.Bold)
                    Text(
                        "在桌面下拉「搜索」查英文单词时会自动加入生词本，也可以点卡片底部的「存生词」或右上角「＋加词」手动收藏。",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    ActionPill("立即手动添加一个生词", accent = true, onClick = onAddWordClick)
                }
            }
        }
        return
    }

    if (queue.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Card(Modifier.fillMaxWidth(), cornerRadius = 24.dp, insideMargin = PaddingValues(24.dp)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("今日到期生词已全部复习完！", style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.Bold)
                    Text(
                        "当前共收藏 $totalCount 个生词。系统会根据艾宾浩斯遗忘曲线在合适时间提醒再次巩固。",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    ActionPill("切换为自由刷全部生词", accent = true, onClick = onToggleFreeBrowse)
                }
            }
        }
        return
    }

    val safeIndex = cursor.coerceIn(0, queue.lastIndex)
    val current = queue[safeIndex]
    val rotation by animateFloatAsState(
        targetValue = if (flipped) 180f else 0f,
        animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing),
        label = "flashcard_flip",
    )

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 进度条与模式切换行
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = if (freeBrowseAll) "自由刷卡 ${safeIndex + 1} / ${queue.size}" else "今日待复习 ${safeIndex + 1} / ${queue.size}",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            ActionPill(if (freeBrowseAll) "仅背到期词" else "自由刷全部") {
                flipped = false
                cursor = 0
                onToggleFreeBrowse()
            }
        }

        // 中央 3D 翻转闪卡
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .graphicsLayer {
                    rotationY = rotation
                    cameraDistance = 14f * density
                }
                .clip(RoundedCornerShape(26.dp))
                .clickable { flipped = !flipped },
        ) {
            if (rotation <= 90f) {
                // 正面：单词 + 音标 + 标签 + 发音
                Card(
                    modifier = Modifier.fillMaxSize(),
                    cornerRadius = 26.dp,
                    insideMargin = PaddingValues(24.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = current.examTags.take(4).joinToString(" · ").ifBlank { "生词记忆" },
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "查过 ${current.lookupCount} 次",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }

                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = current.word,
                                fontSize = 34.sp,
                                fontWeight = FontWeight.Bold,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                            val phones = buildList {
                                if (current.ukPhone.isNotBlank()) add("英 /${current.ukPhone}/")
                                if (current.usPhone.isNotBlank() && current.usPhone != current.ukPhone) add("美 /${current.usPhone}/")
                            }.joinToString("   ")
                            if (phones.isNotBlank()) {
                                Text(
                                    text = phones,
                                    style = MiuixTheme.textStyles.body1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            ActionPill("🔊 朗读发音", accent = true) { onSpeak(current.word) }
                        }

                        Text(
                            text = "轻点卡片翻转查看释义与例句",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else {
                // 背面：完整学术释义 + 专业学科 + 搭配 + 双语例句
                Card(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { rotationY = 180f },
                    cornerRadius = 26.dp,
                    insideMargin = PaddingValues(20.dp),
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = current.word,
                                style = MiuixTheme.textStyles.title2,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                ActionPill("🔊 朗读", accent = true) { onSpeak(current.word) }
                                ActionPill("欧路") { onOpenEudic(current.word) }
                                ActionPill("DeepL") { onOpenDeepL(current.word) }
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (current.meanings.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    current.meanings.forEach { m ->
                                        Text(text = m, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium)
                                    }
                                }
                            } else if (current.primaryTranslation.isNotBlank()) {
                                Text(
                                    text = current.primaryTranslation,
                                    style = MiuixTheme.textStyles.title3,
                                    fontWeight = FontWeight.Medium,
                                )
                            }

                            if (current.specialFields.isNotEmpty()) {
                                SectionBlock("专业学科释义", current.specialFields.joinToString("；"))
                            }
                            if (current.phrases.isNotEmpty()) {
                                SectionBlock("常见搭配", current.phrases.joinToString("\n") { "• $it" })
                            }
                            if (current.examples.isNotEmpty()) {
                                SectionBlock("双语例句", current.examples.joinToString("\n\n"))
                            }
                        }
                    }
                }
            }
        }

        // 底部记忆反馈操作区
        if (!flipped) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ReviewButton(
                    title = "显示答案",
                    subtitle = "翻转卡片",
                    bg = MiuixTheme.colorScheme.primary,
                    fg = Color.White,
                    modifier = Modifier.weight(1f),
                    onClick = { flipped = true },
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val actions = listOf(
                    Triple(VocabReviewQuality.FORGOT, "忘记", Color(0xFFE5484D)),
                    Triple(VocabReviewQuality.HARD, "模糊", Color(0xFFEF8B24)),
                    Triple(VocabReviewQuality.GOOD, "认识", Color(0xFF2E7DFF)),
                    Triple(VocabReviewQuality.EASY, "已掌握", Color(0xFF28A76B)),
                )
                actions.forEach { (q, title, color) ->
                    ReviewButton(
                        title = title,
                        subtitle = QuickSearchVocabStore.formatIntervalHint(current, q),
                        bg = color.copy(alpha = 0.16f),
                        fg = color,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            flipped = false
                            onReview(current.word, q)
                            if (freeBrowseAll && queue.isNotEmpty()) {
                                cursor = (safeIndex + 1) % queue.size
                            } else {
                                cursor = 0
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun VocabListSection(
    entries: List<VocabEntry>,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    filter: VocabFilter,
    onFilterChange: (VocabFilter) -> Unit,
    onSpeak: (String) -> Unit,
    onOpenEudic: (String) -> Unit,
    onDelete: (String) -> Unit,
    onExport: () -> Unit,
) {
    val now = System.currentTimeMillis()
    val filtered = remember(entries, searchQuery, filter, now) {
        val kw = searchQuery.trim().lowercase(Locale.ROOT)
        val base = when (filter) {
            VocabFilter.ALL -> entries
            VocabFilter.DUE -> entries.filter { it.isDue(now) }
            VocabFilter.MASTERED -> entries.filter { it.isMastered }
            VocabFilter.FREQUENT -> entries.sortedByDescending { it.lookupCount }
        }
        if (kw.isEmpty()) base
        else base.filter { e ->
            e.word.lowercase(Locale.ROOT).contains(kw) ||
                e.primaryTranslation.lowercase(Locale.ROOT).contains(kw) ||
                e.meanings.any { it.lowercase(Locale.ROOT).contains(kw) }
        }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            label = "搜索生词或中文释义...",
            useLabelAsPlaceholder = true,
            singleLine = true,
            cornerRadius = 16.dp,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VocabFilter.entries.forEach { f ->
                    ActionPill(f.label, accent = filter == f) { onFilterChange(f) }
                }
            }
            ActionPill("导出") { onExport() }
        }

        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("暂无匹配的生词", color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filtered, key = { it.normalizedKey }) { item ->
                    var expanded by remember(item.normalizedKey) { mutableStateOf(false) }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expanded = !expanded },
                        cornerRadius = 20.dp,
                        insideMargin = PaddingValues(14.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(item.word, style = MiuixTheme.textStyles.title4, fontWeight = FontWeight.Bold)
                                        if (item.usPhone.isNotBlank() || item.ukPhone.isNotBlank()) {
                                            Text(
                                                "/${item.usPhone.ifBlank { item.ukPhone }}/",
                                                style = MiuixTheme.textStyles.body2,
                                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            )
                                        }
                                    }
                                    Text(
                                        text = item.meanings.firstOrNull() ?: item.primaryTranslation,
                                        style = MiuixTheme.textStyles.body2,
                                        maxLines = if (expanded) 10 else 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = if (item.isMastered) "已掌握" else "查 ${item.lookupCount}次",
                                    style = MiuixTheme.textStyles.body2,
                                    color = if (item.isMastered) Color(0xFF28A76B) else MiuixTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Medium,
                                )
                            }

                            if (expanded) {
                                if (item.meanings.size > 1) {
                                    Text(
                                        item.meanings.drop(1).joinToString("\n"),
                                        style = MiuixTheme.textStyles.body2,
                                        color = MiuixTheme.colorScheme.onSurface,
                                    )
                                }
                                if (item.specialFields.isNotEmpty()) {
                                    Text(
                                        "专业释义：${item.specialFields.joinToString("；")}",
                                        style = MiuixTheme.textStyles.body2,
                                        color = Color(0xFF28A76B),
                                    )
                                }
                                if (item.examples.isNotEmpty()) {
                                    Text(
                                        item.examples.first(),
                                        style = MiuixTheme.textStyles.body2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                Row(
                                    modifier = Modifier.padding(top = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    ActionPill("🔊 朗读", accent = true) { onSpeak(item.word) }
                                    ActionPill("欧路词典") { onOpenEudic(item.word) }
                                    ActionPill("删除") { onDelete(item.word) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionBlock(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = body,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun SegmentTab(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) MiuixTheme.colorScheme.primary else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) Color.White else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun ActionPill(
    label: String,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = if (accent) MiuixTheme.colorScheme.primary.copy(alpha = 0.16f) else MiuixTheme.colorScheme.surfaceContainer
    val fg = if (accent) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium, color = fg)
    }
}

@Composable
private fun ReviewButton(
    title: String,
    subtitle: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(text = title, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Bold, color = fg)
        Text(text = subtitle, fontSize = 11.sp, color = fg.copy(alpha = 0.85f))
    }
}

private fun openEudicFromActivity(context: Context, word: String) {
    val pkg = listOf("com.qianyan.eudic", "com.eusoft.eudic").firstOrNull { p ->
        runCatching { context.packageManager.getPackageInfo(p, 0); true }.getOrDefault(false)
    } ?: run {
        Toast.makeText(context, "未安装欧路词典", Toast.LENGTH_SHORT).show()
        return
    }
    val peek = Intent(Intent.ACTION_VIEW, Uri.parse("eudic://peek/${Uri.encode(word)}")).apply {
        setPackage(pkg)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(peek) }.onFailure {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("eudic://dict/${Uri.encode(word)}")).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }
}

private fun openDeepLFromActivity(context: Context, word: String) {
    val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_PROCESS_TEXT, word)
        putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        setPackage("com.deepl.mobiletranslator")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(context, "未安装 DeepL", Toast.LENGTH_SHORT).show()
    }
}

private fun fetchVocabEntryOnline(word: String): VocabEntry {
    return runCatching {
        val encoded = URLEncoder.encode(word, "UTF-8")
        val conn = (URL("https://dict.youdao.com/jsonapi_s?doctype=json&jsonversion=4&q=$encoded").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15)")
        }
        val raw = try {
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val root = JSONObject(raw)
        var primary = root.optJSONObject("fanyi")?.optString("tran").orEmpty().trim()
        var uk = ""
        var us = ""
        val tags = mutableListOf<String>()
        val meanings = mutableListOf<String>()
        val specials = mutableListOf<String>()
        val phrases = mutableListOf<String>()
        val examples = mutableListOf<String>()

        root.optJSONObject("ec")?.let { ec ->
            ec.optJSONArray("exam_type")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(tags::add)
            }
            ec.optJSONArray("special")?.let { arr ->
                for (i in 0 until minOf(6, arr.length())) {
                    val o = arr.optJSONObject(i) ?: continue
                    val m = o.optString("major").trim()
                    val n = o.optString("nat").trim()
                    if (m.isNotBlank() && n.isNotBlank()) specials.add("[$m] $n")
                }
            }
            val wObj = ec.optJSONObject("word") ?: ec.optJSONArray("word")?.optJSONObject(0)
            if (wObj != null) {
                uk = wObj.optString("ukphone").trim()
                us = wObj.optString("usphone").trim()
                wObj.optJSONArray("trs")?.let { trs ->
                    for (i in 0 until trs.length()) {
                        val tr = trs.optJSONObject(i) ?: continue
                        val pos = tr.optString("pos").trim()
                        val tran = tr.optString("tran").trim()
                        if (tran.isNotBlank()) meanings.add(if (pos.isNotBlank()) "$pos $tran" else tran)
                    }
                }
            }
        }
        root.optJSONObject("phrs")?.optJSONArray("phrs")?.let { arr ->
            for (i in 0 until minOf(4, arr.length())) {
                val p = arr.optJSONObject(i) ?: continue
                val hw = p.optString("headword").trim()
                val tr = p.optString("translation").trim()
                if (hw.isNotBlank() && tr.isNotBlank()) phrases.add("$hw — $tr")
            }
        }
        root.optJSONObject("blng_sents_part")?.optJSONArray("sentence-pair")?.let { arr ->
            for (i in 0 until minOf(2, arr.length())) {
                val p = arr.optJSONObject(i) ?: continue
                val src = p.optString("sentence").replace(Regex("<[^>]+>"), "").trim()
                val dst = p.optString("sentence-translation").replace(Regex("<[^>]+>"), "").trim()
                if (src.isNotBlank() && dst.isNotBlank()) examples.add("$src\n$dst")
            }
        }
        if (primary.isBlank() && meanings.isNotEmpty()) primary = meanings.first()
        VocabEntry(
            word = word,
            ukPhone = uk,
            usPhone = us,
            examTags = tags.distinct().take(6),
            primaryTranslation = primary.ifBlank { "（已收录，可点欧路词典查看详释）" },
            meanings = meanings,
            specialFields = specials,
            phrases = phrases,
            examples = examples,
        )
    }.getOrElse {
        VocabEntry(word = word, primaryTranslation = "（离线收录，可点欧路词典查看详释）")
    }
}
