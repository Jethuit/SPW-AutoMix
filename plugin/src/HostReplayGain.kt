package automix

import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** Reads the same setting, track records and calculated gain used by PlaybackService. */
internal class HostReplayGain(symbols: HostSymbols) {
    private val appConfig = symbols.resolve(symbols.named("com.xuncorp.voxzen.util.AppConfig"))
    private val instance = appConfig.getField("INSTANCE")
    private val enabled = appConfig.getMethod("getVolumeBalance")
    val setter = appConfig.getMethod("setVolumeBalance", Boolean::class.javaPrimitiveType)
    private val tracks = runCatching { TrackGainTargets(symbols) }.getOrNull()
    val canReadTrackGains get() = tracks != null
    private val changes = MutableStateFlow(0L)
    val revisions: Flow<Long> get() = changes

    fun install(
        hook: (String, String, List<String>, MethodHook) -> AutoCloseable,
        isActive: () -> Boolean
    ): AutoCloseable = hook(setter.declaringClass.name, setter.name, listOf("boolean"), object : MethodHook(50) {
        override fun after(call: MethodHookParam) {
            if (call.throwable == null && isActive()) changes.update { it + 1 }
        }
    })

    suspend fun read(idA: String, idB: String): AuditionLoudness = withContext(Dispatchers.IO) {
        when (runCatching { enabled.invoke(instance.get(null)) as Boolean }.getOrNull()) {
            false -> AuditionLoudness(balanceEnabled = false)
            true -> AuditionLoudness(balanceEnabled = true, gainA = trackGain(idA), gainB = trackGain(idB))
            null -> AuditionLoudness()
        }
    }

    private suspend fun trackGain(id: String): Float? = try {
        tracks?.gain(id)
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        null
    }

    private class TrackGainTargets(symbols: HostSymbols) {
        private val track = symbols.named("com.xuncorp.voxzen.data.entity.Track")
        private val replayGain = symbols.named("com.xuncorp.voxzen.data.entity.ReplayGain")
        private val repo = symbols.named("com.xuncorp.voxzen.data.repo.TrackRepo")
        private val service = symbols.named("com.xuncorp.voxzen.service.PlaybackService")
        private val trackReplayGain = track.method("曲目 ReplayGain") {
            it.symbol.name == "getReplayGain" && it.symbol.descriptor == "()${replayGain.descriptor}"
        }.symbol
        private val playbackGain = replayGain.method("实播 ReplayGain") {
            it.symbol.name == "getPlaybackGain" && it.symbol.descriptor == "()F"
        }.symbol
        private val apply = service.method("宿主音量平衡") {
            trackReplayGain in it.calls && playbackGain in it.calls &&
                it.calls.any { call -> call.owner == "com/xuncorp/voxzen/util/AppConfig" && call.name == "getVolumeBalance" }
        }
        // The companion may be relocated or have no indexable Kotlin name.
        private val repoAccessor = apply.calls.filter { it.descriptor == "()${repo.descriptor}" }
            .uniqueHost("曲目仓库实例")
        private val repoInstance = symbols.method(repoAccessor)
        private val companionField = if (Modifier.isStatic(repoInstance.modifiers)) null else {
            symbols.field(repo.field("曲目仓库 Companion") { field, _ -> field.descriptor == "L${repoAccessor.owner};" })
        }
        private val findTrack = symbols.method(apply.calls.filter {
            it.owner == repo.owner && it.descriptor == "(Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
        }.uniqueHost("宿主实播曲目查询"))
        private val getReplayGain = symbols.method(trackReplayGain)
        private val getPlaybackGain = symbols.method(playbackGain)

        suspend fun gain(id: String): Float {
            val repository = repoInstance.invoke(companionField?.get(null))
            val found = suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
                try {
                    findTrack.invoke(repository, id, continuation)
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            } ?: return 0f
            val metadata = getReplayGain.invoke(found) ?: return 0f
            return (getPlaybackGain.invoke(metadata) as Float).takeIf(Float::isFinite) ?: 0f
        }
    }
}
