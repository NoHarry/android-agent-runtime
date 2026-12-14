package cc.noharry.agent.kernel.core

import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val KernelIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual typealias KernelApprovalPolicyState = cc.noharry.agent.spi.ApprovalPolicyState

internal actual fun identityHashCodeOf(ref: Any): Int = System.identityHashCode(ref)

internal actual fun strictLog(value: Double): Double = StrictMath.log(value)

internal actual class PlatformWeakRef<T : Any> actual constructor(value: T) {
    private val delegate = WeakReference(value)

    actual fun get(): T? = delegate.get()
}

internal actual fun Throwable.isFatalPlatformError(): Boolean = this is OutOfMemoryError

internal actual fun Throwable.platformClassSimpleName(): String = javaClass.simpleName

internal actual fun Any.platformClassName(): String = this::class.java.name

internal actual fun Any.platformClassSimpleName(): String = this::class.java.simpleName

internal actual fun Throwable.isFatalLogFailure(): Boolean =
    this is cc.noharry.agent.runtime.log.LogFailedException

internal actual typealias KernelTraceRedactor = cc.noharry.agent.runtime.TraceRedactor

internal actual fun defaultKernelTraceRedactor(): KernelTraceRedactor =
    cc.noharry.agent.runtime.DefaultTraceRedactor

internal actual typealias KernelLoopNoticeKind = cc.noharry.agent.runtime.log.records.LoopNoticeKind
