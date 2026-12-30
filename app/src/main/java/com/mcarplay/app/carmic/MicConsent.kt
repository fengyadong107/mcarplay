package com.mcarplay.app.carmic

import java.util.concurrent.atomic.AtomicLong

/** 只记住一台车的本机绑定。用户操作与自动待命的最终检查都在主线程执行。 */
internal class MicConsent(
    private val read: () -> String?,
    private val write: (String?) -> Unit,
) {
    private val revision = AtomicLong()
    private var activeRemembered = false
    val remembered: Boolean get() = !read().isNullOrBlank()

    fun remembers(binding: String?): Boolean = !binding.isNullOrBlank() && binding == read()

    fun userAction() {
        revision.incrementAndGet()
    }

    fun forget() {
        userAction()
        activeRemembered = false
        write(null)
    }

    /** 仅在用户关闭当前授权时调用。不能依赖此时可能已经断开的接收端。 */
    fun disable(): Boolean {
        userAction()
        if (!activeRemembered) return false
        activeRemembered = false
        write(null)
        return true
    }

    fun confirm(
        binding: String?,
        remember: Boolean,
        enable: () -> Boolean,
    ): Boolean {
        userAction()
        if (remember && binding.isNullOrBlank()) return false
        if (!enable()) return false
        activeRemembered = remember
        if (remember) {
            write(binding)
        } else if (binding != null && binding == read()) {
            write(null)
        }
        return true
    }

    /** 在开始投屏时取代次，不在视频线程访问偏好。用户已手动操作时丢弃迟到任务。 */
    fun projection(
        binding: String?,
        post: (() -> Unit) -> Unit,
        current: () -> Boolean,
        enable: () -> Boolean,
    ): Startup? {
        if (binding.isNullOrBlank()) return null
        val expected = revision.get()
        return Startup {
            post {
                if (expected == revision.get() && remembers(binding) && current() && enable()) activeRemembered = true
            }
        }
    }

    /** 首个成功输出的关键帧和初次播放协商可能乱序。重建主屏或启动失败均不重试。 */
    class Startup(
        private val enqueue: () -> Unit,
    ) {
        private var video = false
        private var audio = false

        @Synchronized
        fun videoReady() {
            if (video) return
            video = true
            if (audio) enqueue()
        }

        @Synchronized
        fun audioSettled() {
            if (audio) return
            audio = true
            if (video) enqueue()
        }
    }
}
