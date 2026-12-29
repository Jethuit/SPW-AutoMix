@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)
package automix

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Icon
import com.moriafly.salt.ui.icons.Check
import com.moriafly.salt.ui.icons.Close
import com.moriafly.salt.ui.icons.SaltIcons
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
        current != null -> KeyListEditor(plugin, current, close)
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
    initial: List<GeminiKeyEntry>, var revision: Int, startAdding: Boolean = false
) {
    var keys by mutableStateOf(initial)
    val input = TextFieldState()
    var action by mutableStateOf(if (startAdding) KeyAction.Add else null)
    var note by mutableStateOf(TextFieldValue())
    var selected by mutableStateOf(-1)
    var error by mutableStateOf("")
    var saving by mutableStateOf(false)
    var confirmClear by mutableStateOf(false)
    val pending: Boolean get() = input.text.isNotEmpty() || note.text != keys.getOrNull(selected)?.note.orEmpty()
    val canSubmit: Boolean get() = !saving && if (action == KeyAction.Note) pending else input.text.isNotBlank()

    fun edit(next: KeyAction?, index: Int = -1) {
        selected = index
        action = next
        val remark = keys.getOrNull(index)?.note.orEmpty()
        note = TextFieldValue(remark, TextRange(0, remark.length))
        input.clearText()
        error = ""
        confirmClear = false
    }

    fun updatedKeys(): List<GeminiKeyEntry>? {
        val old = keys.getOrNull(selected)
        val typed = input.text.toString().trim()
        val value = if (action == KeyAction.Note) old?.value.orEmpty() else typed
        val remark = note.text.trim().ifEmpty { if (action == KeyAction.Replace) old?.note.orEmpty() else "" }
        error = when {
            !GeminiKeyStore.validKey(value) -> "请输入有效的 Gemini API Key。"
            keys.any { it !== old && it.value == value } -> "这把密钥已经在列表中。"
            !GeminiKeyStore.validNote(remark) || value in remark || keys.any { it.value in remark } ->
                "备注限32个字符，请勿填写密钥或换行。"
            keys.any { it !== old && value in it.note } -> "已有备注包含这把密钥，请先修改备注。"
            else -> ""
        }
        if (error.isNotEmpty()) return null
        val updated = GeminiKeyEntry(value, remark)
        return keys.toMutableList().apply {
            if (old == null) add(updated) else this[selected] = updated
        }
    }
}

@Composable
internal fun KeyListEditor(plugin: MainPlugin, draft: KeyDraft, close: (() -> Unit)? = null) {
    val skin = LocalSkin.current
    val scope = rememberCoroutineScope()
    val keys = draft.keys
    var savedRow by remember(draft) { mutableStateOf<Int?>(null) }
    var previous by remember(draft) { mutableStateOf<List<GeminiKeyEntry>?>(null) }
    LaunchedEffect(draft.revision) {
        if (savedRow == null) return@LaunchedEffect
        delay(if (previous != null) 6000L else 1500L)
        savedRow = null
        previous = null
    }

    fun save(updated: List<GeminiKeyEntry>, row: Int, removing: Boolean = false) {
        if (draft.saving || keys !== draft.keys) return
        if (updated == keys) {
            draft.edit(null)
            return
        }
        draft.saving = true
        draft.error = ""
        scope.launch {
            try {
                draft.revision = plugin.saveGeminiKeys(updated, draft.revision)
                draft.keys = updated
                draft.edit(null)
                savedRow = row
                previous = if (removing) keys else null
                close?.invoke()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                draft.error = "密钥未保存。请检查文件权限，或取消编辑后重新打开密钥管理。"
            } finally {
                draft.saving = false
            }
        }
    }

    fun submit() {
        if (!draft.canSubmit) return
        val updated = draft.updatedKeys() ?: return
        save(updated, if (draft.action == KeyAction.Add) updated.lastIndex else draft.selected)
    }

    fun cancel() {
        if (draft.saving) return
        draft.edit(null)
        if (keys.isEmpty()) close?.invoke()
    }

    fun move(from: Int, to: Int) {
        val updated = keys.toMutableList()
        java.util.Collections.swap(updated, from, to)
        save(updated, to)
    }

    val idle = !draft.confirmClear && draft.action == null
    val editable = idle && !draft.saving
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((index, key) in keys.withIndex()) {
            val suffix = if (key.value.length > 8) key.value.takeLast(4) else ""
            val selected = draft.selected == index
            Row(
                Modifier.fillMaxWidth().heightIn(min = 36.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Label((index + 1).toString(), small = true)
                if (selected && draft.action == KeyAction.Note) {
                    InlineNote(draft, ::submit, ::cancel)
                } else {
                    NoteLabel(key.note, editable, savedRow == index && previous == null) {
                        draft.edit(KeyAction.Note, index)
                    }
                }
                Label("••••••••$suffix", small = true)
                if (editable) KeyActions("管理第${index + 1}把密钥", buildList {
                    add(MenuCommand("编辑备注") { draft.edit(KeyAction.Note, index) })
                    add(MenuCommand("替换密钥") { draft.edit(KeyAction.Replace, index) })
                    if (index > 0) add(MenuCommand("上移") { move(index, index - 1) })
                    if (index < keys.lastIndex) add(MenuCommand("下移") { move(index, index + 1) })
                    add(MenuCommand("移除密钥") {
                        if (keys.size == 1) draft.confirmClear = true
                        else save(keys.toMutableList().apply { removeAt(index) }, index, removing = true)
                    })
                }) else Spacer(Modifier.size(30.dp))
            }
            if (selected && draft.action == KeyAction.Replace) KeyForm(draft, ::submit, ::cancel)
            if (selected && draft.error.isNotBlank()) Label(draft.error, small = true, color = skin.error)
        }
        if (draft.action == KeyAction.Add) KeyForm(draft, ::submit, ::cancel)
        if (idle || draft.action == KeyAction.Note) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DialogButton("＋ 添加密钥", style = DialogButtonStyle.Link, enabled = editable) {
                    draft.edit(KeyAction.Add)
                }
                if (previous != null) {
                    DialogButton("撤销移除", style = DialogButtonStyle.Link, enabled = editable) {
                        val restore = previous ?: return@DialogButton
                        save(restore, savedRow ?: return@DialogButton)
                    }
                } else if (keys.isEmpty() && savedRow != null) {
                    Label("已清空", small = true)
                }
                Spacer(Modifier.weight(1f))
                if (keys.isNotEmpty() && editable) {
                    KeyActions("管理密钥列表", listOf(MenuCommand("清空列表") { draft.confirmClear = true }))
                }
            }
            if (close != null) {
                DialogButton("关闭", style = DialogButtonStyle.Tinted, enabled = editable, onClick = close)
            }
        }
        if (draft.confirmClear) {
            Label("确定清除本机保存的全部 Gemini 密钥吗？", color = skin.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialogButton("取消", enabled = !draft.saving, onClick = ::cancel)
                DialogButton("确认清除", style = DialogButtonStyle.Danger, enabled = !draft.saving) {
                    save(emptyList(), -1)
                }
            }
        }
        if (draft.selected == -1 && draft.error.isNotBlank()) Label(draft.error, small = true, color = skin.error)
    }
    if (close != null && !draft.confirmClear) GetKeyLink()
}

@Composable
private fun RowScope.NoteLabel(note: String, editable: Boolean, saved: Boolean, edit: () -> Unit) {
    val skin = LocalSkin.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(Modifier.weight(1f)) {
        Row(
            Modifier.heightIn(min = 34.dp).clickable(
                interactionSource = interaction, indication = LocalIndication.current,
                enabled = editable, role = Role.Button, onClickLabel = "编辑备注", onClick = edit
            ).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            BasicText(note.ifBlank { "未备注" }, Modifier.weight(1f, fill = false),
                style = skin.main.copy(color = if (note.isBlank()) skin.muted else skin.text),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (saved) {
                Label("已保存", small = true, color = if (skin.isDark) skin.success else Color(0xFF098262))
            } else if (hovered && editable) {
                Label("✎", small = true, color = skin.accent)
            }
        }
    }
}

@Composable
private fun Modifier.keyField(label: String, submit: () -> Unit, cancel: () -> Unit): Modifier {
    val skin = LocalSkin.current
    var focused by remember { mutableStateOf(false) }
    return onFocusChanged { focused = it.isFocused }
        .settingsKeys(submit, cancel)
        .semantics { contentDescription = label }
        .background(skin.background, skin.smallShape)
        .border(1.dp, if (focused) skin.accent else Color.Transparent, skin.smallShape)
        .padding(horizontal = 10.dp, vertical = 6.dp)
}

@Composable
private fun RowScope.InlineNote(draft: KeyDraft, submit: () -> Unit, cancel: () -> Unit) {
    val skin = LocalSkin.current
    Row(
        Modifier.weight(1f).heightIn(min = 36.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        val focus = remember { FocusRequester() }
        val field = Modifier.weight(1f, fill = false).widthIn(max = 460.dp).fillMaxWidth().focusRequester(focus)
        NoteField(draft, field, submit, cancel)
        LaunchedEffect(Unit) { focus.requestFocus() }
        for (confirm in listOf(true, false)) {
            val label = if (confirm) "保存备注" else "取消编辑"
            val enabled = if (confirm) draft.canSubmit else !draft.saving
            TooltipArea(tooltip = { Label(label, small = true) }) {
                Box(
                    Modifier.size(30.dp).clickable(enabled, role = Role.Button,
                        onClick = if (confirm) submit else cancel),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(if (confirm) SaltIcons.Check else SaltIcons.Close,
                        contentDescription = label, modifier = Modifier.size(18.dp),
                        tint = if (!enabled) skin.muted else if (confirm) skin.accent else skin.text)
                }
            }
        }
    }
}

@Composable
private fun NoteField(draft: KeyDraft, modifier: Modifier, submit: () -> Unit, cancel: () -> Unit) {
    val skin = LocalSkin.current
    BasicTextField(
        value = draft.note, onValueChange = {
            if (it.text != draft.note.text) draft.error = ""
            draft.note = it
        },
        singleLine = true, enabled = !draft.saving,
        textStyle = skin.type.body.copy(color = skin.text), cursorBrush = SolidColor(skin.accent),
        modifier = modifier.keyField("密钥备注", submit, cancel)
    )
}

@Composable
private fun KeyForm(draft: KeyDraft, submit: () -> Unit, cancel: () -> Unit) {
    val skin = LocalSkin.current
    val adding = draft.action == KeyAction.Add
    val title = if (adding) "新密钥" else "替换密钥"
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(draft) {
        snapshotFlow { draft.input.text }.collect { draft.error = "" }
    }
    Column(Modifier.widthIn(max = 600.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Label(title, small = true)
        BasicSecureTextField(
            state = draft.input, enabled = !draft.saving,
            modifier = Modifier.fillMaxWidth().focusRequester(focus).keyField(title, submit, cancel),
            textStyle = skin.type.body.copy(color = skin.text), cursorBrush = SolidColor(skin.accent),
            textObfuscationMode = TextObfuscationMode.Hidden,
            onKeyboardAction = { submit() }
        )
        Label("备注（选填） 请求失败时会显示，请勿填写敏感信息。", small = true)
        NoteField(draft, Modifier.fillMaxWidth(), submit, cancel)
        Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DialogButton("取消", style = DialogButtonStyle.Outline, enabled = !draft.saving, onClick = cancel)
            DialogButton(
                when {
                    draft.saving -> "正在保存…"
                    adding -> "添加密钥"
                    else -> "替换密钥"
                },
                style = DialogButtonStyle.Primary, enabled = draft.canSubmit, onClick = submit
            )
        }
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
