package automix

import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.lang.reflect.Method

internal class HostAppearanceSettings(symbols: HostSymbols) {
    val config = symbols.resolve(symbols.named("com.xuncorp.voxzen.util.AppConfig"))
    private val instance = config.getField("INSTANCE")
    private val backdropChanges = MutableStateFlow(0L)
    private val fontChanges = MutableStateFlow(0L)
    val backdropRevision: Flow<Long> get() = backdropChanges
    val fontRevision: Flow<Long> get() = fontChanges
    private val windowStyle = getter("getSpwWindowStyle")?.takeIf { it.returnType.isEnum }
    private val wallpaper = getter("getWallpaperFilePath")
    private val strategy = getter("getFontStrategy")
    private val customPath = getter("getCustomFontFilePath")

    private fun getter(name: String) = runCatching { config.getMethod(name) }.getOrNull()

    private val hooks = listOfNotNull(windowStyle, wallpaper).mapNotNull { setter(it)?.let { method -> method to backdropChanges } } +
        listOfNotNull(strategy, customPath).mapNotNull { setter(it)?.let { method -> method to fontChanges } }

    private fun setter(getter: Method): Method? = runCatching {
        config.getMethod("set" + getter.name.removePrefix("get"), getter.returnType)
    }.getOrNull()

    val setters: List<Method> get() = hooks.map { it.first }

    fun backdrop(): WindowBackdrop {
        val current = instance.get(null)
        val style = (windowStyle?.invoke(current) as? Enum<*>)?.name
        val hasWallpaper = (wallpaper?.invoke(current) as? String)?.isNotBlank() == true
        return hostBackdrop(style, hasWallpaper)
    }

    fun font(): Pair<String, String?>? {
        val current = instance.get(null)
        val selection = (strategy?.invoke(current) as? Enum<*>)?.name ?: return null
        return selection to if (selection == "Custom") customPath?.invoke(current) as? String else null
    }

    fun register(
        hook: (String, String, List<String>, MethodHook) -> AutoCloseable,
        isActive: () -> Boolean
    ): List<AutoCloseable> = hooks.mapNotNull { (method, revision) ->
        runCatching {
            hook(method.declaringClass.name, method.name, method.parameterTypes.map { it.name }, object : MethodHook(50) {
                override fun after(call: MethodHookParam) {
                    if (call.throwable == null && isActive()) revision.update { it + 1 }
                }
            })
        }.onFailure { System.err.println("AutoMix 外观配置监听失败 · ${method.name} · ${it.message}") }.getOrNull()
    }
}
