@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun MainPlugin.commitMatching(next: MatchingPreferences): Boolean {
    try {
        if (next.analysis != null && next.analysis != matchingPreferences.value.analysis && !geminiKeys.exists()) {
            WorkshopApi.ui.toast("自动分析需要先在插件配置中保存 Gemini 密钥。", WorkshopApi.Ui.ToastType.Error)
            return false
        }
        saveMatching(next)
        return true
    } catch (failure: Exception) {
        AutoMixLog.failure("保存向量曲库设置", failure)
        WorkshopApi.ui.toast("向量曲库设置保存失败，请重试。", WorkshopApi.Ui.ToastType.Error)
        return false
    }
}

@Composable
internal fun rememberGeminiKey(plugin: MainPlugin): Boolean? {
    var hasKey by remember(plugin) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(plugin, plugin.keyRevision()) {
        hasKey = withContext(Dispatchers.IO) { runCatching { plugin.geminiKeys.exists() }.getOrDefault(false) }
    }
    return hasKey
}

@Composable
internal fun ConfigureMatchingKey(plugin: MainPlugin) {
    var editing by remember { mutableStateOf(false) }
    if (editing) {
        GeminiKeyEditor(plugin) { editing = false }
    } else {
        DialogButton("自动分析需要 Gemini 密钥\u2002去配置", style = DialogButtonStyle.Link) { editing = true }
    }
}

@Composable
internal fun MatchingConsentDialog(plugin: MainPlugin, preferences: MatchingPreferences, close: () -> Unit) {
    val skin = LocalSkin.current
    val hasKey = rememberGeminiKey(plugin)
    fun enable(allowUpload: Boolean) {
        val next = MatchingPreferences(state = MatchingState.Enabled, autoAnalyze = allowUpload,
            dailyLimit = preferences.dailyLimit, includeBody = allowUpload)
        if (plugin.commitMatching(next)) close()
    }
    EditorDialog(
        "开启自动匹配时，也开启自动分析吗？", close,
        footerStart = { DialogButton("取消", style = DialogButtonStyle.Outline, onClick = close) },
        actions = {
            DialogButton("仅开启匹配") { enable(false) }
            DialogButton("允许上传并同时开启", style = DialogButtonStyle.Primary, enabled = hasKey == true) { enable(true) }
        }
    ) {
        BasicText("自动匹配会优先使用已保存的过渡，没有可用方案时再从已分析的歌曲中选择下一首。开启自动分析后，播放时还会补齐当前歌曲和接下来10首的分析片段。",
            style = skin.type.paragraphText.copy(color = skin.muted))
        BasicText("每段最多20秒，每首最多4次请求",
            style = skin.type.dialogSection.copy(color = skin.text))
        Label("开头、主体和结尾片段会发给 Google 的 Gemini Embedding 2，每天最多${preferences.dailyLimit}次。请只分析有权上传的音乐。")
        Label("关闭自动匹配后，自动分析仍会运行。可在「向量曲库」中单独关闭。", small = true)
        if (hasKey == false) ConfigureMatchingKey(plugin)
    }
}
