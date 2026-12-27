@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.background
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.*
import java.net.URI

private val keyPage = URI("https://aistudio.google.com/apikey")

@Composable
internal fun GetKeyLink() {
    SettingsLink("在 Google AI Studio 获取密钥", keyPage)
}

@Composable
internal fun GeminiKeyEditor(plugin: MainPlugin, close: () -> Unit) {
    val revision = plugin.keyRevision()
    var editor by remember(plugin) { mutableStateOf<KeyDraft?>(null) }
    var unreadable by remember(plugin) { mutableStateOf(false) }
    LaunchedEffect(plugin) {
        val keys = withContext(Dispatchers.IO) { runCatching { plugin.geminiKeys.readKeys() }.getOrNull() }
        if (keys == null) unreadable = true else editor = KeyDraft(keys, revision, startAdding = keys.isEmpty())
    }
    val current = editor
    when {
        current != null -> KeyListEditor(plugin, current, standalone = true, close = close)
        unreadable -> UnreadableKeys(close) { editor = KeyDraft(emptyList(), revision, startAdding = true) }
        else -> Label("正在读取密钥…", small = true)
    }
}

@Composable
internal fun UnreadableKeys(close: () -> Unit, reset: () -> Unit) {
    Label("原密钥文件无法读取。重新配置并保存后会覆盖原文件。", color = LocalSkin.current.error)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DialogButton("取消", onClick = close)
        DialogButton("重新配置", style = DialogButtonStyle.Danger, onClick = reset)
    }
}

internal enum class KeyAction { Add, Note, Replace }

// Page-local only. Keep an unfinished edit across collapse without using saveable or host preferences.
internal class KeyDraft(
    val initial: List<GeminiKeyEntry>, val revision: Int, startAdding: Boolean = false
) {
    val keys = initial.toMutableStateList()
    val input = TextFieldState()
    var action by mutableStateOf(if (startAdding) KeyAction.Add else null)
    var note by mutableStateOf("")
    var selected by mutableStateOf(-1)
    var error by mutableStateOf("")
    var saving by mutableStateOf(false)
    var confirmClear by mutableStateOf(false)
    val pending: Boolean get() = input.text.isNotEmpty() || note != keys.getOrNull(selected)?.note.orEmpty()
    val hasChanges: Boolean get() = pending || keys.toList() != initial || confirmClear
    val showKeyLink: Boolean get() = !confirmClear && action != KeyAction.Note

    fun edit(next: KeyAction?, index: Int = -1) {
        selected = index
        action = next
        note = keys.getOrNull(index)?.note.orEmpty()
        input.clearText()
        error = ""
        confirmClear = false
    }

    fun commitEntry(): Boolean {
        val old = keys.getOrNull(selected)
        val typed = input.text.toString().trim()
        val value = if (action == KeyAction.Note) old?.value.orEmpty() else typed
        val remark = note.trim().ifEmpty { if (action == KeyAction.Replace) old?.note.orEmpty() else "" }
        error = when {
            !GeminiKeyStore.validKey(value) -> "请输入有效的 Gemini API Key。"
            keys.any { it !== old && it.value == value } -> "这把密钥已经在列表中。"
            !GeminiKeyStore.validNote(remark) || value in remark || keys.any { it.value in remark } ->
                "备注限32个字符，请勿填写密钥或换行。"
            keys.any { it !== old && value in it.note } -> "已有备注包含这把密钥，请先修改备注。"
            else -> ""
        }
        if (error.isNotEmpty()) return false
        val updated = GeminiKeyEntry(value, remark)
        if (old == null) keys.add(updated) else keys[selected] = updated
        edit(null)
        return true
    }
}

@Composable
internal fun KeyListEditor(plugin: MainPlugin, draft: KeyDraft, standalone: Boolean = false, close: () -> Unit) {
    val skin = LocalSkin.current
    val scope = rememberCoroutineScope()

    fun save() {
        if (draft.saving || (draft.pending && !draft.commitEntry())) return
        if (draft.keys.isEmpty() && !draft.confirmClear) {
            draft.confirmClear = true
            return
        }
        val keys = if (draft.confirmClear) emptyList() else draft.keys.toList()
        if (keys == draft.initial) {
            close()
            return
        }
        draft.saving = true
        scope.launch {
            try {
                plugin.saveGeminiKeys(keys, draft.revision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                draft.error = "密钥未保存。请检查文件权限，或取消并重新打开密钥管理。"
                return@launch
            } finally {
                draft.saving = false
            }
            close()
            val message = if (keys.isEmpty()) "已清除 Gemini 密钥" else "已保存${keys.size}把 Gemini 密钥"
            WorkshopApi.ui.toast(message, WorkshopApi.Ui.ToastType.Success)
        }
    }

    val editable = !draft.saving && !draft.confirmClear && draft.action == null
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((index, key) in draft.keys.withIndex()) {
            val suffix = if (key.value.length > 8) key.value.takeLast(4) else ""
            Row(
                Modifier.fillMaxWidth().heightIn(min = 36.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Label((index + 1).toString(), small = true)
                BasicText(
                    key.note.ifBlank { "未备注" }, Modifier.weight(1f), style = skin.main.copy(color = skin.text),
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Label("••••••••$suffix", small = true)
                if (editable) KeyActions("管理第${index + 1}把密钥", buildList {
                    add(MenuCommand("编辑备注") { draft.edit(KeyAction.Note, index) })
                    add(MenuCommand("替换密钥") { draft.edit(KeyAction.Replace, index) })
                    if (index > 0) add(MenuCommand("上移") { java.util.Collections.swap(draft.keys, index, index - 1) })
                    if (index < draft.keys.lastIndex) {
                        add(MenuCommand("下移") { java.util.Collections.swap(draft.keys, index, index + 1) })
                    }
                    add(MenuCommand("移除密钥") { draft.keys.removeAt(index) })
                })
            }
            if (draft.selected == index) KeyForm(draft)
        }
        if (draft.action == KeyAction.Add) KeyForm(draft)
        if (editable) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DialogButton("＋ 添加密钥", style = DialogButtonStyle.Link) { draft.edit(KeyAction.Add) }
                Spacer(Modifier.weight(1f))
                if (draft.keys.isNotEmpty()) {
                    KeyActions("管理密钥列表", listOf(MenuCommand("清空列表") { draft.confirmClear = true }))
                }
            }
        }
        if (draft.confirmClear) Label("确定清除本机保存的全部 Gemini 密钥吗？", color = skin.error)
        if (draft.error.isNotBlank()) Label(draft.error, small = true, color = skin.error)
        if (draft.hasChanges || draft.action != null || standalone) {
            FlowRow(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val editing = draft.action != null
                DialogButton(if (editing) "取消编辑" else "取消", style = DialogButtonStyle.Link, enabled = !draft.saving) {
                    when {
                        draft.confirmClear -> draft.edit(null)
                        editing && (!standalone || draft.keys.isNotEmpty()) -> draft.edit(null)
                        else -> close()
                    }
                }
                if (editing) {
                    DialogButton(if (draft.action == KeyAction.Add) "添加" else "更新",
                        enabled = !draft.saving && draft.pending) { draft.commitEntry() }
                }
                if (draft.hasChanges) DialogButton(
                    when {
                        draft.saving -> "正在保存…"
                        draft.confirmClear -> "确认清除"
                        else -> "保存密钥"
                    },
                    style = if (draft.confirmClear) DialogButtonStyle.Danger else DialogButtonStyle.Primary,
                    enabled = !draft.saving, onClick = ::save
                )
            }
        }
    }
    if (standalone && draft.showKeyLink) GetKeyLink()
}

@Composable
private fun KeyForm(draft: KeyDraft) {
    val skin = LocalSkin.current
    val title = when (draft.action) {
        KeyAction.Note -> "编辑备注"
        KeyAction.Replace -> "替换密钥"
        KeyAction.Add -> "新密钥"
        null -> return
    }
    val field = Modifier.fillMaxWidth().background(skin.background, skin.smallShape).padding(10.dp)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (draft.action != KeyAction.Note) {
            Label(title, small = true)
            BasicSecureTextField(
                state = draft.input, enabled = !draft.saving, modifier = field.semantics { contentDescription = title },
                textStyle = skin.type.body.copy(color = skin.text), cursorBrush = SolidColor(skin.accent),
                textObfuscationMode = TextObfuscationMode.Hidden,
                onKeyboardAction = { if (draft.pending && !draft.saving) draft.commitEntry() }
            )
        }
        Label("备注（选填） 请求失败时会显示，请勿填写敏感信息。", small = true)
        BasicTextField(
            value = draft.note, onValueChange = { draft.note = it }, singleLine = true, enabled = !draft.saving,
            textStyle = skin.type.body.copy(color = skin.text), cursorBrush = SolidColor(skin.accent),
            modifier = field.semantics { contentDescription = "密钥备注" }
        )
    }
}

@Composable
private fun KeyActions(description: String, commands: List<MenuCommand>) {
    val skin = LocalSkin.current
    val anchor = AutoMixMenuAnchor.rememberAnchor()
    var open by remember { mutableStateOf(false) }
    TooltipArea(tooltip = {
        BasicText(description, Modifier.background(skin.popupBackground(), skin.smallShape)
            .border(1.dp, skin.line, skin.smallShape).padding(8.dp), style = skin.sub.copy(color = skin.text))
    }) {
        Box(anchor.attach(Modifier)) {
            MaterialSymbolButton(MaterialSymbol.More, enabled = true, contentDesc = description, active = open) {
                anchor.open { open = true }
            }
            AutoMixActionMenu(open, { open = false }, anchor, commands)
        }
    }
}
