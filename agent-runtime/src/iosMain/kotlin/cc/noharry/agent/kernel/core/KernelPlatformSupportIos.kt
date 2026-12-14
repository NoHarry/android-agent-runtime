package cc.noharry.agent.kernel.core

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.identityHashCode
import kotlin.native.ref.WeakReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val KernelIoDispatcher: CoroutineDispatcher = Dispatchers.Default

internal actual class KernelApprovalPolicyState(
    var policy: cc.noharry.agent.ApprovalPolicy,
)

@OptIn(ExperimentalNativeApi::class)
internal actual fun identityHashCodeOf(ref: Any): Int = ref.identityHashCode()

internal actual fun strictLog(value: Double): Double = kotlin.math.ln(value)

@OptIn(ExperimentalNativeApi::class)
internal actual class PlatformWeakRef<T : Any> actual constructor(value: T) {
    private val delegate = WeakReference(value)

    actual fun get(): T? = delegate.get()
}

internal actual fun Throwable.isFatalPlatformError(): Boolean = false

internal actual fun Throwable.platformClassSimpleName(): String = this::class.simpleName ?: "Throwable"

internal actual fun Any.platformClassName(): String =
    this::class.qualifiedName ?: this::class.simpleName ?: "Any"

internal actual fun Any.platformClassSimpleName(): String = this::class.simpleName ?: "Any"

internal actual fun Throwable.isFatalLogFailure(): Boolean = false

internal actual fun interface KernelTraceRedactor {
    actual fun redact(value: String): String
}

internal actual fun defaultKernelTraceRedactor(): KernelTraceRedactor = KernelTraceRedactor { it }

internal actual enum class KernelLoopNoticeKind {
    BUDGET_LOW,
    COMPACTION,
    WORKSPACE_CHANGED,
    EMPTY_COMPLETION,
    BLOCKED,
    REPEAT_CALL,
}
