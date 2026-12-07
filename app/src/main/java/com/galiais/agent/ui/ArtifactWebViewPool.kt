package com.galiais.agent.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 聊天内联产物 WebView 轻复用池（对标 ChatGPT `CodeBlockPreviewScope`）：
 * - 使用 `MutableContextWrapper(applicationContext)` 承载池化实例，绝不持有已销毁 Activity 引起内存泄漏；
 * - 最多缓存 2 个预热 WebView，滚出屏幕回收清空而非反复销毁重建 Chromium 进程；
 * - 应用内存紧张时可调用 [clear] 立即释放全部池化实例。
 */
internal object ArtifactWebViewPool {
    private const val MAX_POOLED = 2
    private val pool = ArrayDeque<PooledArtifactWebView>(MAX_POOLED)
    private val activeVisibleWebViews = Collections.newSetFromMap(IdentityHashMap<WebView, Boolean>())
    private var globalTimersPaused = false

    /** 统一可见 WebView 计数：仅当全应用可见 WebView 归零时全局暂停 JS 定时器，恢复首个可见实例时成对恢复，杜绝后台 HTML 产物偷跑定时器。 */
    fun onWebViewVisible(view: WebView) {
        val shouldResumeTimers = synchronized(activeVisibleWebViews) {
            activeVisibleWebViews.add(view)
            if (globalTimersPaused) {
                globalTimersPaused = false
                true
            } else {
                false
            }
        }
        runCatching { view.onResume() }
        if (shouldResumeTimers) {
            runCatching { view.resumeTimers() }
        }
    }

    fun onWebViewHidden(view: WebView) {
        val shouldPauseTimers = synchronized(activeVisibleWebViews) {
            val removed = activeVisibleWebViews.remove(view)
            if (removed && activeVisibleWebViews.isEmpty() && !globalTimersPaused) {
                globalTimersPaused = true
                true
            } else {
                false
            }
        }
        runCatching { view.onPause() }
        if (shouldPauseTimers) {
            runCatching { view.pauseTimers() }
        }
    }

    class PooledArtifactWebView(
        private val wrapper: MutableContextWrapper,
    ) : WebView(wrapper) {
        var interactiveScrollLock: Boolean = false

        fun rebindContext(context: Context) {
            wrapper.baseContext = context
        }

        override fun onTouchEvent(event: MotionEvent?): Boolean {
            when (event?.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    if (interactiveScrollLock || canScrollHorizontally(-1) || canScrollHorizontally(1)) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return super.onTouchEvent(event)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun acquire(context: Context, interactiveScrollLock: Boolean): PooledArtifactWebView {
        val reused = synchronized(pool) { if (pool.isNotEmpty()) pool.removeFirst() else null }
        val view = if (reused != null) {
            reused.rebindContext(context)
            runCatching { reused.onResume() }
            reused
        } else {
            val wrapper = MutableContextWrapper(context)
            PooledArtifactWebView(wrapper).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = true
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
            }
        }
        view.interactiveScrollLock = interactiveScrollLock
        view.tag = null
        return view
    }

    fun recycle(view: PooledArtifactWebView) {
        val appCtx = view.context.applicationContext
        onWebViewHidden(view)
        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
        runCatching { view.removeJavascriptInterface("SolbraidInlineBridge") }
        runCatching { view.stopLoading() }
        runCatching { view.webViewClient = WebViewClient() }
        runCatching { view.loadUrl("about:blank") }
        runCatching { view.clearHistory() }
        view.interactiveScrollLock = false
        view.tag = null
        view.rebindContext(appCtx)

        val accepted = synchronized(pool) {
            if (pool.size < MAX_POOLED) {
                pool.addLast(view)
                true
            } else {
                false
            }
        }
        if (!accepted) {
            runCatching { view.destroy() }
        }
    }

    fun clear() {
        val items = synchronized(pool) {
            val copy = pool.toList()
            pool.clear()
            copy
        }
        items.forEach { wv ->
            runCatching { wv.stopLoading() }
            runCatching { wv.destroy() }
        }
    }
}
