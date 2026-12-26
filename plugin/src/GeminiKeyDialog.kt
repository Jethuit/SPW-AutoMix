@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package automix

import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.awt.EventQueue
import java.awt.KeyboardFocusManager
import javax.swing.JOptionPane
import javax.swing.JPasswordField

internal object GeminiKeyDialog {
    fun show(keys: GeminiKeyStore, scope: CoroutineScope, onChanged: () -> Unit) {
        val saved = try {
            keys.exists()
        } catch (_: Exception) {
            WorkshopApi.ui.toast("无法读取密钥保存状态。", WorkshopApi.Ui.ToastType.Error)
            return
        }
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
        val field = JPasswordField(36)
        field.accessibleContext.accessibleName = "Gemini API Key"
        val options = if (saved) arrayOf("保存", "清除", "取消") else arrayOf("保存", "取消")
        val content = arrayOf(
            if (saved) "已保存密钥。输入新密钥并保存可替换原密钥。" else "尚未保存密钥。请输入 Gemini API Key。",
            field,
            "密钥使用当前 Windows 账户加密，仅保存在本机。",
            "手动分析、建库或开启自动补建、Gemini 自动转场后，",
            "插件可能向 Google 上传音频片段并消耗 API 额度。"
        )
        EventQueue.invokeLater { field.requestFocusInWindow() }
        try {
            val choice = JOptionPane.showOptionDialog(
                owner, content, "AutoMix · Gemini API Key", JOptionPane.DEFAULT_OPTION,
                JOptionPane.PLAIN_MESSAGE, null, options, options.first()
            )
            val clear = when (options.getOrNull(choice)) {
                "保存" -> false
                "清除" -> true
                else -> return
            }
            val input = if (clear) null else field.password
            val key = try {
                input?.let { String(it).trim() }
            } finally {
                input?.fill('\u0000')
            }
            if (key != null && (key.isBlank() || key.any { it.code !in 33..126 })) {
                WorkshopApi.ui.toast("密钥为空或格式无效，未修改设置。", WorkshopApi.Ui.ToastType.Error)
                return
            }
            scope.launch(Dispatchers.IO) {
                val success = try {
                    if (key == null) keys.clear() else keys.save(key)
                    true
                } catch (_: Exception) {
                    false
                }
                EventQueue.invokeLater {
                    if (success) onChanged()
                    val action = if (clear) "清除" else "保存"
                    val message = if (success) "Gemini 密钥已$action。" else "Gemini 密钥${action}失败，请检查本机权限。"
                    val type = if (success) WorkshopApi.Ui.ToastType.Success else WorkshopApi.Ui.ToastType.Error
                    WorkshopApi.ui.toast(message, type)
                }
            }
        } finally {
            field.text = ""
        }
    }
}
