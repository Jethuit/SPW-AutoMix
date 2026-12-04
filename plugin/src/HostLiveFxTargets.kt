package automix

import net.bytebuddy.jar.asm.ClassReader
import net.bytebuddy.jar.asm.ClassVisitor
import net.bytebuddy.jar.asm.MethodVisitor
import net.bytebuddy.jar.asm.Opcodes
import java.lang.reflect.Field
import java.lang.reflect.Method

internal class HostLiveSessionTargets(symbols: HostSymbols) {
    val installEffects: Method
    val updateEffects: Method
    val updateSessionIndex: Int
    val cleanup: Method
    val bassBridgeField: Field
    val bassSetFx: Method
    val bassSetFxParameters: Method
    val bassRemoveFx: Method
    val sessionPlan: Method
    val sessionProcessingState: Method
    val sessionOutgoingStream: Method
    val sessionIncomingStream: Method
    val channelHandle: Method

    init {
        val engine = symbols.named("com.xuncorp.pisces.automix.AutomixExecutionEngine")
        val planType = symbols.named("com.xuncorp.spc.morvanium.automix.MorvaniumTransitionPlan")

        val install = engine.method("实播效果挂载") {
            !it.isStatic && it.symbol.returns == "Z" && it.symbol.arguments.size == 1 &&
                "Failed to create Morvanium processing effect" in it.strings
        }
        val sessionOwner = install.symbol.arguments[0].removePrefix("L").removeSuffix(";")
        val sessionType = symbols.actual(sessionOwner)

        val cleanupMethod = engine.method("实播效果清理") {
            it.isPublic && !it.isStatic && it.symbol.returns == "V" && it.symbol.arguments.size == 4 &&
                "outgoing low-shelf" in it.strings && "incoming echo" in it.strings
        }
        val processingStateDescriptor = cleanupMethod.symbol.arguments[0]
        val streamDescriptor = cleanupMethod.symbol.arguments[1]
        check(cleanupMethod.symbol.arguments[2] == streamDescriptor) { "宿主清理流参数类型不一致" }

        val updateMethod = engine.method("实播效果逐帧更新") {
            it.isStatic && it.symbol.returns == "Lkotlin/Unit;" &&
                it.symbol.arguments.take(2).toSet() == setOf("Ljava/util/List;", sessionType.descriptor) &&
                it.symbol.arguments.drop(2) == listOf(engine.descriptor, "D", "D", "D")
        }

        val setFxSymbol = install.calls.filter { it.descriptor == "(III)Ljava/lang/Object;" }
            .distinct().uniqueHost("BASS 设置 FX")
        val bassBridgeOwner = setFxSymbol.owner
        val bassBridgeDesc = "L$bassBridgeOwner;"

        val bridgeFieldSymbol = install.reads.filter { it.owner == engine.owner && it.descriptor == bassBridgeDesc }
            .distinct().uniqueHost("BASS 桥接字段")
        val setFxParamSymbol = engine.methods.flatMap { it.calls }
            .filter { it.owner == bassBridgeOwner && it.descriptor == "(ILjava/lang/Object;)Ljava/lang/Object;" }
            .distinct().uniqueHost("BASS 更新 FX 参数")
        val removeFxSymbol = engine.methods.flatMap { it.calls }
            .filter { it.owner == bassBridgeOwner && it.descriptor == "(II)Ljava/lang/Object;" }
            .distinct().uniqueHost("BASS 移除 FX")
        val handleSymbol = install.calls
            .filter { it.descriptor == "()I" && !it.owner.startsWith("java/") && it.name != "ordinal" && it.name != "hashCode" }
            .distinct().uniqueHost("BASS 通道句柄")

        val planGetter = sessionType.method("会话过渡计划") {
            it.isPublic && !it.isStatic && it.symbol.descriptor == "()${planType.descriptor}"
        }.symbol
        val stateGetter = sessionType.method("会话处理状态") {
            it.isPublic && !it.isStatic && it.symbol.descriptor == "()$processingStateDescriptor"
        }.symbol
        // In installEffects, tableswitch case 1 fetches outgoingStream and case 2 fetches incomingStream.
        val streamGetters = install.calls
            .filter { it.owner == sessionType.owner && it.descriptor == "()$streamDescriptor" }
            .distinct()
        check(streamGetters.size == 2) { "会话双轨流访问器数量异常 · ${streamGetters.size}" }

        installEffects = symbols.method(install.symbol)
        updateEffects = symbols.method(updateMethod.symbol)
        cleanup = symbols.method(cleanupMethod.symbol)
        bassBridgeField = symbols.field(bridgeFieldSymbol)
        bassSetFx = symbols.method(setFxSymbol)
        bassSetFxParameters = symbols.method(setFxParamSymbol)
        bassRemoveFx = symbols.method(removeFxSymbol)
        sessionPlan = symbols.method(planGetter)
        sessionProcessingState = symbols.method(stateGetter)
        sessionOutgoingStream = symbols.method(streamGetters[0])
        sessionIncomingStream = symbols.method(streamGetters[1])
        channelHandle = symbols.method(handleSymbol)
        updateSessionIndex = updateMethod.symbol.arguments.indexOf(sessionType.descriptor)
    }
}

internal class HostLiveFxTargets(symbols: HostSymbols) {
    val lowPassParameters: Method
    val session: Result<HostLiveSessionTargets> = runCatching { HostLiveSessionTargets(symbols) }

    init {
        val engine = symbols.named("com.xuncorp.pisces.automix.AutomixExecutionEngine")
        val candidates = mutableListOf<HostSymbol>()
        val bytecode = checkNotNull(symbols.resolve(engine).getResourceAsStream("/${engine.owner}.class")) {
            "无法读取宿主滤波参数实现"
        }
        bytecode.use {
            ClassReader(it).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?
                ): MethodVisitor? {
                    val privateStatic = Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC
                    if (access and privateStatic != privateStatic || descriptor != "(D)Ljava/lang/Object;") return null
                    return object : MethodVisitor(Opcodes.ASM9) {
                        private val constants = mutableSetOf<Float>()
                        private var returnsPointer = false

                        override fun visitLdcInsn(value: Any) {
                            if (value is Float) constants += value
                        }

                        override fun visitMethodInsn(opcode: Int, owner: String, name: String,
                                                     descriptor: String, isInterface: Boolean) {
                            if (owner.startsWith("com/xuncorp/pisces/data/") &&
                                descriptor.endsWith(")Lcom/sun/jna/Pointer;")) returnsPointer = true
                        }

                        override fun visitEnd() {
                            // Newer hosts set the resonance in the parameter builder.
                            if (400f in constants && 18_000f in constants && returnsPointer) {
                                candidates += HostSymbol(engine.owner, name, descriptor)
                            }
                        }
                    }
                }
            }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        }
        lowPassParameters = symbols.method(candidates.uniqueHost("宿主低通滤波参数"))
    }
}
