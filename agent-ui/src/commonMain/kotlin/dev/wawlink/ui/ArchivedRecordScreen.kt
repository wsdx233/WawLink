package dev.wawlink.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.wawlink.protocol.ArchivedRecordItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Bound to one chat session; neither the viewer nor its host callbacks receive a raw path. */
class ArchivedRecordAccess(
    val isCurrent: () -> Boolean,
    /** Reads up to the requested byte count from an offset relative to the supplied record. */
    val read: suspend (ArchivedRecordItem, Long, Int) -> ByteArray,
    /** Streams the entire unmodified record; returns false if the user cancels the save picker. */
    val save: suspend (ArchivedRecordItem) -> Boolean,
)

internal val LocalOpenArchivedRecord = compositionLocalOf<((ArchivedRecordItem) -> Unit)?> { null }

private const val UTF8_LOOKBEHIND = 3
// Reserve one byte to inspect the nominal end, and three to recover a split code point.
private const val PAGE_STRIDE = 16 * 1024 - UTF8_LOOKBEHIND - 1

/** Snap each nominal boundary back to its code-point start, unless it is EOF. */
private fun decodeArchivedRecordPage(bytes: ByteArray, startIndex: Int, endIndex: Int): String {
    fun boundary(index: Int): Int {
        var start = index
        while (start in 1 until bytes.size && index - start < UTF8_LOOKBEHIND && (bytes[start].toInt() and 0xc0) == 0x80) start--
        return start
    }
    return bytes.decodeToString(boundary(startIndex), boundary(endIndex), throwOnInvalidSequence = true)
}

@Composable
internal fun ArchivedRecordNode(item: ArchivedRecordItem) {
    val open = LocalOpenArchivedRecord.current
    ListItem(
        leadingContent = { Symbol("description") },
        headlineContent = { Text(item.title) },
        trailingContent = { if (open != null) AgentIconButton("open_in_full", "查看原始记录", { open(item) }) },
    )
}

@Composable
internal fun ArchivedRecordScreen(record: ArchivedRecordItem, access: ArchivedRecordAccess, onBack: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val totalPages = if (record.byteLength <= 0) 0L else (record.byteLength - 1) / PAGE_STRIDE + 1
    var page by remember { mutableLongStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    var text by remember(page, attempt) { mutableStateOf<String?>(null) }
    var readError by remember(page, attempt) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var copied by remember(page) { mutableStateOf(false) }
    var copyFailed by remember(page) { mutableStateOf(false) }

    LaunchedEffect(page, attempt) {
        if (totalPages == 0L) return@LaunchedEffect
        try {
            val offset = page * PAGE_STRIDE
            val end = offset + minOf(PAGE_STRIDE.toLong(), record.byteLength - offset)
            val readStart = if (offset == 0L) 0L else offset - UTF8_LOOKBEHIND
            val readEnd = if (end < record.byteLength) end + 1 else end
            val requested = (readEnd - readStart).toInt()
            val bytes = access.read(record, readStart, requested)
            currentCoroutineContext().ensureActive()
            if (access.isCurrent()) {
                check(bytes.size == requested)
                text = decodeArchivedRecordPage(bytes, (offset - readStart).toInt(), (end - readStart).toInt())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (access.isCurrent()) readError = true
        }
    }
    LaunchedEffect(copied) { if (copied) { delay(1800); copied = false } }
    LaunchedEffect(saved) { if (saved) { delay(1800); saved = false } }
    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = LocalAgentColors.current.surface) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                AgentTopBar(record.title, onBack, actions = {
                    AgentIconButton(if (copied) "check" else "content_copy", if (copied) "已复制本页" else "复制本页", {
                        val current = text
                        if (current != null && access.isCurrent()) {
                            try {
                                clipboard.setText(AnnotatedString(current))
                                copyFailed = false
                                copied = true
                            } catch (_: Exception) {
                                copyFailed = true
                            }
                        }
                    }, enabled = text != null)
                })
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        totalPages == 0L -> Text("没有可显示的原文", Modifier.align(Alignment.Center))
                        readError -> Column(Modifier.align(Alignment.Center).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("无法读取本页或本页不是有效的 UTF-8 文本。仍可尝试保存完整原文。")
                            TextButton({ attempt++ }) { Text("重试") }
                        }
                        text == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                        else -> key(page, attempt) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                                SelectionContainer { Text(text.orEmpty(), fontFamily = LocalAgentMono.current) }
                            }
                        }
                    }
                }
                if (totalPages > 0L) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    AgentIconButton("chevron_left", "上一页", { page-- }, enabled = page > 0)
                    Text("第 ${page + 1} / $totalPages 页")
                    AgentIconButton("chevron_right", "下一页", { page++ }, enabled = page < totalPages - 1)
                }
                if (copyFailed || saveFailed) Text(
                    if (saveFailed) "无法保存完整原文，请重试" else "无法复制本页，请重试",
                    Modifier.align(Alignment.CenterHorizontally).padding(horizontal = 16.dp), color = LocalAgentColors.current.error,
                )
                TextButton(
                    onClick = {
                        if (!saving && access.isCurrent()) {
                            saving = true
                            saveFailed = false
                            saved = false
                            scope.launch {
                                try {
                                    val result = access.save(record)
                                    currentCoroutineContext().ensureActive()
                                    if (access.isCurrent()) saved = result
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    if (access.isCurrent()) saveFailed = true
                                } finally {
                                    if (access.isCurrent()) saving = false
                                }
                            }
                        }
                    },
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                    enabled = !saving,
                ) {
                    if (saving) {
                        AgentProgressIndicator()
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(when {
                        saving -> "正在保存完整原文"
                        saved -> "已保存完整原文"
                        else -> "保存完整原文"
                    })
                }
            }
        }
    }
}
