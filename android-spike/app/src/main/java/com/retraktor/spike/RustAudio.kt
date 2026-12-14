package com.retraktor.spike

import android.content.Context
import android.os.Handler
import android.os.HandlerThread

internal class RustAudio(context: Context, private val log: (String) -> Unit) {
    enum class Test { MX2, SPEAKER, CLICK }

    private companion object {
        var initialized = false
    }

    private val available = runCatching {
        synchronized(Companion) {
            if (!initialized) {
                System.loadLibrary("retraktor_audio_spike")
                nativeInit(context.applicationContext)
                initialized = true
            }
        }
    }.onFailure { log("Rust audio initialization failed: ${it.message}") }.isSuccess

    private val thread = HandlerThread("rust-audio").apply { start() }
    private val worker = Handler(thread.looper)
    private val poll = object : Runnable {
        override fun run() {
            runCatching { nativePoll() }.onSuccess { entries ->
                if (entries != null) {
                    logEntries(entries)
                    worker.postDelayed(this, 100)
                }
            }.onFailure { log("Rust audio polling failed: ${it.message}") }
        }
    }

    fun devices() = submit { logEntries(nativeDevices()) }

    fun start(test: Test) = submit {
        worker.removeCallbacks(poll)
        logEntries(nativeStart(test.ordinal))
        worker.post(poll)
    }

    fun stop() = submit {
        worker.removeCallbacks(poll)
        logEntries(nativeStop())
    }

    fun close() {
        stop()
        thread.quitSafely()
    }

    fun onMidi(receivedNanos: Long) {
        if (available) trigger(receivedNanos)
    }

    private fun submit(action: () -> Unit) {
        if (available) {
            worker.post { runCatching(action).onFailure { log("Rust audio failed: ${it.message}") } }
        }
    }

    private fun logEntries(entries: String) {
        entries.lineSequence().filter { it.isNotEmpty() }.forEach(log)
    }

    private external fun nativeInit(context: Context)
    private external fun nativeDevices(): String
    private external fun nativeStart(mode: Int): String
    private external fun nativePoll(): String?
    private external fun nativeStop(): String
    private external fun trigger(receivedNanos: Long)
}
