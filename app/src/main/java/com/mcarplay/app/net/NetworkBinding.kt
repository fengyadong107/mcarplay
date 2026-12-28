package com.mcarplay.app.net

/** Owns one request and its process binding; network values may be recreated by callbacks. */
internal class NetworkBinding<N : Any, R : Any>(
    private val bindProcess: (N?) -> Boolean,
    private val isUsable: (N) -> Boolean,
) {
    private var request: R? = null
    private var active: Bound<N>? = null

    /** 等邀请和 mDNS 时只读内存。即使系统重用同一个 Network，失效的绑定也不能复活。 */
    class Bound<N : Any>(
        val network: N,
        private val bindingLock: Any,
    ) {
        @Volatile
        var valid = true
            private set

        internal fun invalidate() {
            valid = false
        }

        /** 与切网和 onLost 互斥。只提交内存状态，不能在此申请其他锁或调用系统 API。 */
        fun publishIfValid(publish: () -> Unit): Boolean =
            synchronized(bindingLock) {
                if (!valid) return false
                publish()
                true
            }
    }

    /** current() 主动清掉、但同一请求的 onLost 尚未到达的网络；onLost 到达时仍需通知一次。 */
    private var invalidated: Bound<N>? = null

    @Synchronized
    fun replaceRequest(next: R?): R? {
        val previous = request
        request = next
        clearNetwork()
        invalidated = null
        return previous
    }

    @Synchronized
    fun isCurrent(owner: R): Boolean = request === owner

    @Synchronized
    fun bind(
        owner: R,
        candidate: N,
    ): Boolean {
        if (request !== owner || !bindProcess(candidate)) return false
        if (active?.network != candidate) {
            active?.invalidate()
            active = Bound(candidate, this)
        }
        invalidated = null
        return true
    }

    fun lost(
        owner: R,
        lost: N,
        notify: (Bound<N>) -> Unit = {},
    ): Boolean {
        val previous =
            synchronized(this) {
                if (request !== owner) return false
                val binding = active ?: invalidated ?: return false
                if (binding.network != lost) return false
                clearNetwork()
                invalidated = null
                binding
            }
        notify(previous)
        return true
    }

    fun current(): N? = currentBinding()?.network

    @Synchronized
    fun currentBinding(): Bound<N>? {
        val current = active ?: return null
        if (!isUsable(current.network)) {
            clearNetwork()
            invalidated = current
            return null
        }
        return current
    }

    private fun clearNetwork() {
        val previous = active ?: return
        previous.invalidate()
        active = null
        bindProcess(null)
    }
}
