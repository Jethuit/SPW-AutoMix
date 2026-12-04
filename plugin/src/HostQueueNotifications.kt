@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package automix

import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import net.bytebuddy.jar.asm.Type
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** Follows the native queue notification across suspension, scoped to AutoMix's submitted item identity. */
internal class HostQueueNotifications(symbols: HostSymbols, add: Method) {
    private val itemsType = add.parameterTypes[1]
    private val addSymbol = HostSymbol(Type.getInternalName(add.declaringClass), add.name, Type.getMethodDescriptor(add))
    private val serviceAdd = checkNotNull(symbols.body(addSymbol)).calls.filter {
        it.name == addSymbol.name && it.descriptor == addSymbol.descriptor && it.owner != addSymbol.owner
    }.uniqueHost("宿主插播接口")
    private val coroutineType = checkNotNull(symbols.body(serviceAdd)).calls.filter {
        it.name == "<init>" && itemsType.descriptorString() in it.arguments &&
            it.arguments.lastOrNull() == "Lkotlin/coroutines/Continuation;"
    }.map { symbols.resolve(symbols.actual(it.owner)) }.filter {
        it.superclass?.name == "kotlin.coroutines.jvm.internal.SuspendLambda"
    }.uniqueHost("宿主插播协程")
    private val coroutine = coroutineType.getDeclaredMethod("invokeSuspend", Any::class.java)
    private val coroutineItems = coroutineType.declaredFields.filter {
        !Modifier.isStatic(it.modifiers) && it.type == itemsType
    }.uniqueHost("宿主插播曲目").also { check(it.trySetAccessible()) }
    private val success = checkNotNull(symbols.body(HostSymbol(Type.getInternalName(coroutineType), coroutine.name,
        Type.getMethodDescriptor(coroutine)))).calls.filter {
        it.name != "<init>" && it.descriptor == "(Ljava/lang/String;)V"
    }.distinct().map(symbols::method).filter {
        Modifier.isStatic(it.modifiers)
    }.uniqueHost("宿主插播成功提示")

    private data class Scope(val previous: Boolean, val item: Any?)
    private val pending = mutableListOf<WeakReference<Any>>()
    private val executing = ThreadLocal<Boolean>()
    @Volatile private var enabled = false

    fun track(item: Any): AutoCloseable? = synchronized(pending) {
        if (!enabled) return@synchronized null
        pending.removeAll { it.get() == null }
        val reference = WeakReference(item)
        pending += reference
        AutoCloseable { synchronized(pending) { pending.remove(reference) } }
    }

    fun install(hook: (String, String, List<String>, MethodHook) -> AutoCloseable): AutoCloseable {
        val entered = Collections.synchronizedMap(IdentityHashMap<MethodHookParam, Scope>())
        fun register(method: Method, callback: MethodHook) =
            hook(method.declaringClass.name, method.name, method.parameterTypes.map { it.name }, callback)
        val coroutineHook = register(coroutine, object : MethodHook(100) {
            override fun before(call: MethodHookParam) {
                val item = runCatching { (coroutineItems.get(call.thisObject) as? Array<*>)?.firstOrNull() }.getOrNull()
                val owned = synchronized(pending) { enabled && item != null && pending.any { it.get() === item } }
                entered[call] = Scope(executing.get() == true, item.takeIf { owned })
                if (owned) executing.set(true) else executing.remove()
            }

            override fun after(call: MethodHookParam) {
                val scope = entered.remove(call) ?: return
                if (scope.item != null && (call.throwable != null || call.result !== COROUTINE_SUSPENDED)) {
                    synchronized(pending) { pending.removeAll { it.get() === scope.item } }
                }
                if (scope.previous) executing.set(true) else executing.remove()
            }
        })
        val successHook = try {
            register(success, object : MethodHook(100) {
                override fun before(call: MethodHookParam) {
                    if (enabled && executing.get() == true) call.setResult(null)
                }
            })
        } catch (failure: Throwable) {
            runCatching { coroutineHook.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        enabled = true
        return AutoCloseable {
            synchronized(pending) {
                enabled = false
                pending.clear()
            }
            try {
                successHook.close()
            } finally {
                coroutineHook.close()
            }
        }
    }
}
