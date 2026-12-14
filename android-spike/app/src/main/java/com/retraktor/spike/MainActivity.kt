package com.retraktor.spike

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var scrollView: ScrollView

    private lateinit var audioManager: AudioManager
    private lateinit var rustAudio: RustAudio
    private var midiManager: MidiManager? = null

    private data class OpenMidiHandle(
        val info: MidiDeviceInfo,
        val device: MidiDevice,
        val label: String,
        val outputPorts: MutableList<MidiOutputPort> = mutableListOf(),
        val inputPorts: MutableList<Pair<Int, MidiInputPort>> = mutableListOf(),
    )

    private val openMidi = ConcurrentHashMap<Int, OpenMidiHandle>()
    private val openingMidiIds = ConcurrentHashMap.newKeySet<Int>()
    private var ledToggleOn = false

    // MIDI rate tracking (rolling 1 s window)
    private val rateLock = Any()
    private val midiMsgTimes = ArrayDeque<Long>()
    private var peakMidiRate = 0

    // Batched log state so 500+ msg/s jog wheels do not stall the UI thread
    private val logLock = Any()
    private val fullLog = ArrayDeque<String>()
    private val visibleLog = ArrayDeque<String>()
    private var logDirty = false

    // Audio playback cancellation generation
    private val audioGen = AtomicInteger(0)

    private val uiTick = object : Runnable {
        override fun run() {
            flushLogIfDirty()
            updateStatusBar()
            mainHandler.postDelayed(this, 100L)
        }
    }

    private val midiCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) {
            log("MIDI+ added: ${describeMidiDevice(device)}")
            openMidiDevice(device)
        }

        override fun onDeviceRemoved(device: MidiDeviceInfo) {
            log("MIDI- removed: ${describeMidiDevice(device)}")
            closeMidiDevice(device.id)
        }
    }

    private val audioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            addedDevices.filter { it.isSink }.forEach {
                log("AUDIO+ output added: ${shortAudioDevice(it)}")
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            removedDevices.filter { it.isSink }.forEach {
                log("AUDIO- output removed: ${shortAudioDevice(it)}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        midiManager = getSystemService(Context.MIDI_SERVICE) as? MidiManager

        buildUi()
        rustAudio = RustAudio(applicationContext, ::log)

        log("ReTraktor Android Spike | ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")

        registerMidi()
        audioManager.registerAudioDeviceCallback(audioCallback, mainHandler)

        scanMidiDevices()
        listAudioOutputs()

        mainHandler.post(uiTick)
    }

    override fun onDestroy() {
        audioGen.incrementAndGet()
        rustAudio.close()
        mainHandler.removeCallbacks(uiTick)
        runCatching { audioManager.unregisterAudioDeviceCallback(audioCallback) }
        runCatching { midiManager?.unregisterDeviceCallback(midiCallback) }
        openMidi.keys.toList().forEach { closeMidiDevice(it) }
        super.onDestroy()
    }

    private fun buildUi() {
        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(10.dp(), 10.dp(), 10.dp(), 10.dp())
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(bars.left + 10.dp(), bars.top + 8.dp(), bars.right + 10.dp(), bars.bottom + 8.dp())
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    insets.systemWindowInsetLeft + 10.dp(),
                    insets.systemWindowInsetTop + 8.dp(),
                    insets.systemWindowInsetRight + 10.dp(),
                    insets.systemWindowInsetBottom + 8.dp()
                )
            }
            insets
        }

        statusView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(Color.parseColor("#80CBC4"))
            text = "MIDI: 0 msg/s (peak 0) | open: 0"
            setPadding(4.dp(), 2.dp(), 4.dp(), 6.dp())
        }
        root.addView(statusView)

        fun makeButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            setPadding(6.dp(), 6.dp(), 6.dp(), 6.dp())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(3.dp(), 2.dp(), 3.dp(), 2.dp())
            }
            setOnClickListener { onClick() }
        }

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(makeButton("MIDI Scan") { scanMidiDevices() })
            addView(makeButton("MIDI LED") { sendMidiLedTest() })
            addView(makeButton("List Audio") { listAudioOutputs() })
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(makeButton("USB 4ch") { runUsb4chTest() })
            addView(makeButton("Split Cue") { runSplitCueTest() })
            addView(makeButton("Copy Log") { copyLogToClipboard() })
            addView(makeButton("Jog reset") {
                log("Jog steps before reset: ${jogText()}")
                synchronized(jogSteps) { jogSteps.fill(0) }
            })
        }
        root.addView(row1)
        root.addView(row2)
        root.addView(LinearLayout(this).apply {
            addView(makeButton("Rust devices") { rustAudio.devices() })
            addView(makeButton("Rust latency MX2") { runRustTest(RustAudio.Test.MX2) })
        })
        root.addView(LinearLayout(this).apply {
            addView(makeButton("Rust latency speaker") { runRustTest(RustAudio.Test.SPEAKER) })
            addView(makeButton("Press-to-click") { runRustTest(RustAudio.Test.CLICK) })
        })

        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Color.parseColor("#E0E0E0"))
            setTextIsSelectable(true)
            setPadding(6.dp(), 6.dp(), 6.dp(), 6.dp())
        }
        scrollView = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#1C1C1C"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = 6.dp()
            }
            addView(logView)
        }
        root.addView(scrollView)

        setContentView(root)
    }

    // --- Logging & status ---

    private fun log(msg: String) {
        synchronized(logLock) {
            val line = "[${timeFmt.format(Date())}] $msg"
            fullLog.addLast(line)
            if (fullLog.size > MAX_FULL_LOG_LINES) fullLog.removeFirst()
            visibleLog.addLast(line)
            if (visibleLog.size > MAX_VISIBLE_LOG_LINES) visibleLog.removeFirst()
            logDirty = true
        }
    }

    private fun flushLogIfDirty() {
        val textSnapshot = synchronized(logLock) {
            if (!logDirty) return
            logDirty = false
            visibleLog.joinToString("\n")
        }
        logView.text = textSnapshot
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun recordMidiMessages(count: Int) {
        val now = SystemClock.elapsedRealtime()
        synchronized(rateLock) {
            repeat(count) { midiMsgTimes.addLast(now) }
            pruneMidiRatesLocked(now)
            if (midiMsgTimes.size > peakMidiRate) peakMidiRate = midiMsgTimes.size
        }
    }

    private fun pruneMidiRatesLocked(now: Long) {
        val cutoff = now - 1000L
        while (midiMsgTimes.isNotEmpty() && midiMsgTimes.first() < cutoff) {
            midiMsgTimes.removeFirst()
        }
    }

    private fun updateStatusBar() {
        val now = SystemClock.elapsedRealtime()
        val (rate, peak) = synchronized(rateLock) {
            pruneMidiRatesLocked(now)
            midiMsgTimes.size to peakMidiRate
        }
        val inPorts = openMidi.values.sumOf { it.inputPorts.size }
        val outPorts = openMidi.values.sumOf { it.outputPorts.size }
        statusView.text = "MIDI: $rate msg/s (peak $peak) | jog steps: ${jogText()} | dev=${openMidi.size} rx=$outPorts tx=$inPorts"
    }

    /** Per-channel jog steps (CC 19, 64 = still) and each CC's last value, so a repeated CC is logged once. */
    private val jogSteps = IntArray(16)
    private val lastCc = HashMap<Int, Int>()

    /** True when a CC needn't be logged: jog steps are counted instead, and an unchanged value is skipped. */
    private fun quietCc(b: ByteArray): Boolean {
        if (b.size < 3 || (b[0].toInt() and 0xF0) != 0xB0) return false
        val ch = b[0].toInt() and 0x0F
        val cc = b[1].toInt()
        val v = b[2].toInt()
        synchronized(jogSteps) {
            if (cc == 19) {
                jogSteps[ch] += v - 64
                return true
            }
            return lastCc.put(ch * 128 + cc, v) == v
        }
    }

    private fun jogText(): String = synchronized(jogSteps) {
        jogSteps.withIndex().filter { it.value != 0 }.joinToString(" ") { "ch${it.index + 1}=${it.value}" }.ifEmpty { "0" }
    }

    private fun copyLogToClipboard() {
        val text = synchronized(logLock) { fullLog.joinToString("\n") }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ReTraktor Spike Log", text))
        Toast.makeText(this, "Copied ${text.length} chars", Toast.LENGTH_SHORT).show()
    }

    // --- 1. MIDI ---

    private fun registerMidi() {
        val mm = midiManager
        if (mm == null) {
            log("MIDI: MidiManager unavailable on this device")
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            mm.registerDeviceCallback(MidiManager.TRANSPORT_MIDI_BYTE_STREAM, mainExecutor, midiCallback)
        } else {
            @Suppress("DEPRECATION")
            mm.registerDeviceCallback(midiCallback, mainHandler)
        }
    }

    private fun scanMidiDevices() {
        val mm = midiManager
        if (mm == null) {
            log("MIDI: MidiManager unavailable")
            return
        }
        val byteStreamDevices: List<MidiDeviceInfo> = if (Build.VERSION.SDK_INT >= 33) {
            mm.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM).toList()
        } else {
            @Suppress("DEPRECATION")
            mm.devices.toList()
        }
        log("=== MIDI Scan: ${byteStreamDevices.size} byte-stream device(s) ===")
        for (info in byteStreamDevices) {
            log("  ${describeMidiDevice(info)}")
            openMidiDevice(info)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val umpDevices = mm.getDevicesForTransport(MidiManager.TRANSPORT_UNIVERSAL_MIDI_PACKETS)
            if (umpDevices.isNotEmpty()) {
                log("  (Also ${umpDevices.size} UMP/MIDI-2.0 device(s): ${umpDevices.joinToString { describeMidiDevice(it) }})")
            }
        }
    }

    private fun openMidiDevice(info: MidiDeviceInfo) {
        val mm = midiManager ?: return
        if (openMidi.containsKey(info.id) || !openingMidiIds.add(info.id)) return
        val label = midiShortLabel(info)
        log("MIDI opening [$label] (id=${info.id})...")
        mm.openDevice(info, { device ->
            openingMidiIds.remove(info.id)
            if (device == null) {
                log("MIDI ERROR: openDevice returned null for $label")
                return@openDevice
            }
            val handle = OpenMidiHandle(info, device, label)
            for (port in info.ports) {
                if (port.type == MidiDeviceInfo.PortInfo.TYPE_OUTPUT) {
                    val outPort = device.openOutputPort(port.portNumber)
                    if (outPort != null) {
                        val parser = MidiStreamParser()
                        val portNum = port.portNumber
                        outPort.connect(object : MidiReceiver() {
                            override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                                val receivedNanos = System.nanoTime()
                                val parsed = synchronized(parser) { parser.parse(msg, offset, count) }
                                for (m in parsed) {
                                    val status = m.bytes[0].toInt() and 0xF0
                                    // Pads and buttons click; a jog's stream of CCs would click hundreds of times a second.
                                    if (status == 0x90 && m.bytes[2].toInt() != 0) {
                                        rustAudio.onMidi(receivedNanos)
                                    }
                                }
                                if (parsed.isNotEmpty()) {
                                    recordMidiMessages(parsed.size)
                                    for (m in parsed) {
                                        if (quietCc(m.bytes)) continue
                                        log("MIDI[$label:p$portNum] ${m.hex} | ${m.decoded}")
                                    }
                                } else if (count > 0) {
                                    val rawHex = (offset until (offset + count).coerceAtMost(msg.size))
                                        .joinToString(" ") { "%02X".format(msg[it].toInt() and 0xFF) }
                                    log("MIDI[$label:p$portNum] raw: $rawHex")
                                }
                            }
                        })
                        handle.outputPorts += outPort
                    } else {
                        log("MIDI WARN: failed to open output port ${port.portNumber} on $label")
                    }
                } else if (port.type == MidiDeviceInfo.PortInfo.TYPE_INPUT) {
                    val inPort = device.openInputPort(port.portNumber)
                    if (inPort != null) {
                        handle.inputPorts += (port.portNumber to inPort)
                    } else {
                        log("MIDI WARN: failed to open input port ${port.portNumber} on $label")
                    }
                }
            }
            openMidi[info.id] = handle
            log("MIDI OPENED [$label]: rxPorts=${handle.outputPorts.size}, txPorts=${handle.inputPorts.size}")
        }, mainHandler)
    }

    private fun closeMidiDevice(deviceId: Int) {
        openingMidiIds.remove(deviceId)
        val handle = openMidi.remove(deviceId) ?: return
        handle.outputPorts.forEach { runCatching { it.close() } }
        handle.inputPorts.forEach { (_, p) -> runCatching { p.close() } }
        runCatching { handle.device.close() }
    }

    private fun sendMidiLedTest() {
        val handles = openMidi.values.filter { it.inputPorts.isNotEmpty() }
        if (handles.isEmpty()) {
            log("MIDI LED: no open MIDI input ports (plug in MX2 in MIDI mode, tap MIDI Scan)")
            return
        }
        ledToggleOn = !ledToggleOn
        val v = if (ledToggleOn) 0x7F else 0x00
        // Send Note On (ch1 note 36 & 60) and CC (ch1 cc 1) to exercise typical pad/LED mappings.
        val payload = byteArrayOf(
            0x90.toByte(), 36, v.toByte(),
            0x90.toByte(), 60, v.toByte(),
            0xB0.toByte(), 1, v.toByte()
        )
        val hex = payload.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        for (h in handles) {
            for ((portNum, port) in h.inputPorts) {
                try {
                    port.send(payload, 0, payload.size)
                    log("MIDI TX[${h.label}:p$portNum] ${if (ledToggleOn) "ON" else "OFF"} -> $hex")
                } catch (t: Throwable) {
                    log("MIDI TX ERROR[${h.label}:p$portNum]: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
    }

    private fun describeMidiDevice(info: MidiDeviceInfo): String {
        val props = info.properties
        val mfr = props.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER).orEmpty()
        val prod = props.getString(MidiDeviceInfo.PROPERTY_PRODUCT).orEmpty()
        val name = props.getString(MidiDeviceInfo.PROPERTY_NAME).orEmpty()
        val type = when (info.type) {
            MidiDeviceInfo.TYPE_USB -> "USB"
            MidiDeviceInfo.TYPE_VIRTUAL -> "VIRTUAL"
            MidiDeviceInfo.TYPE_BLUETOOTH -> "BLE"
            else -> "TYPE(${info.type})"
        }
        return "id=${info.id} type=$type mfr='$mfr' prod='$prod' name='$name' in=${info.inputPortCount} out=${info.outputPortCount}"
    }

    private fun midiShortLabel(info: MidiDeviceInfo): String {
        val props = info.properties
        return props.getString(MidiDeviceInfo.PROPERTY_PRODUCT)?.takeIf { it.isNotBlank() }
            ?: props.getString(MidiDeviceInfo.PROPERTY_NAME)?.takeIf { it.isNotBlank() }
            ?: "dev#${info.id}"
    }

    // --- 2. Audio outputs ---

    private fun listAudioOutputs() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val sysRate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE) ?: "?"
        val sysBurst = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER) ?: "?"
        log("=== Audio Outputs (${outputs.size}) | sysRate=${sysRate}Hz framesPerBurst=$sysBurst ===")
        for (d in outputs) {
            val chCounts = d.channelCounts.contentToString()
            val idxMasks = d.channelIndexMasks.joinToString(", ", "[", "]") { "0x%x".format(it) }
            val rates = d.sampleRates.contentToString()
            val encs = d.encodings.joinToString(", ", "[", "]") { encodingName(it) }
            log("  id=${d.id} ${audioTypeName(d.type)}(${d.type}) '${d.productName}' ch=$chCounts idxMasks=$idxMasks rates=$rates enc=$encs")
        }
    }

    // --- 3. Audio tests ---

    private fun runRustTest(test: RustAudio.Test) {
        audioGen.incrementAndGet()
        rustAudio.start(test)
    }

    private fun runUsb4chTest() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val usbDevices = outputs.filter { isUsbAudio(it.type) }
        val target = usbDevices.firstOrNull { d ->
            d.channelCounts.any { it >= 4 } || d.channelIndexMasks.any { Integer.bitCount(it) >= 4 }
        } ?: usbDevices.firstOrNull()

        if (target == null) {
            log("USB 4ch: no USB audio output found (plug in MX2 and tap List Audio)")
            return
        }

        rustAudio.stop()
        val gen = audioGen.incrementAndGet()
        Thread({
            val sampleRate = chooseSampleRate(target)
            log("=== USB 4ch Test -> ${shortAudioDevice(target)} @ ${sampleRate}Hz ===")
            var track: AudioTrack? = null
            try {
                val chIndexMask = 0x0F // channels 1..4 (bits 0..3)
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelIndexMask(chIndexMask)
                    .build()
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_QUAD,
                    AudioFormat.ENCODING_PCM_FLOAT
                )
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(mediaAttributes())
                    .setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                if (minBuf > 0) builder.setBufferSizeInBytes(minBuf)
                track = builder.build()

                val initOk = track.state == AudioTrack.STATE_INITIALIZED
                val grantedCh = track.channelCount
                val opened4ch = initOk && grantedCh == 4
                log("USB 4ch opened4ch=$opened4ch (state=${track.state}) | granted: ch=$grantedCh idxMask=0x${track.format.channelIndexMask.toString(16)} posMask=0x${track.format.channelMask.toString(16)} rate=${track.sampleRate}Hz enc=${encodingName(track.format.encoding)} perf=${perfModeName(track.performanceMode)}")

                val prefOk = track.setPreferredDevice(target)
                log("USB 4ch setPreferredDevice(${target.productName})=$prefOk")

                track.play()

                val sr = track.sampleRate
                val ch = track.channelCount
                val chunkFrames = 256
                val buf = FloatArray(chunkFrames * ch)
                var totalFramesWritten = 0L
                var latencyLogged = false
                val twoSecFrames = sr * 2

                fun playSegment(label: String, freqHz: Double, chA: Int, chB: Int) {
                    log("USB 4ch playing $label...")
                    var phase = 0.0
                    val phaseInc = 2.0 * PI * freqHz / sr
                    var written = 0
                    while (written < twoSecFrames && audioGen.get() == gen) {
                        val n = minOf(chunkFrames, twoSecFrames - written)
                        buf.fill(0f, 0, n * ch)
                        for (i in 0 until n) {
                            val s = (sin(phase) * 0.25).toFloat()
                            phase += phaseInc
                            val base = i * ch
                            if (chA < ch) buf[base + chA] = s
                            if (chB < ch) buf[base + chB] = s
                        }
                        val ret = track.write(buf, 0, n * ch, AudioTrack.WRITE_BLOCKING)
                        if (ret < 0) {
                            log("USB 4ch write error: $ret")
                            return
                        }
                        written += n
                        totalFramesWritten += n
                        if (!latencyLogged && totalFramesWritten >= sr / 3) {
                            latencyLogged = true
                            logTrackMetrics("USB 4ch", track, totalFramesWritten)
                        }
                    }
                }

                playSegment("440Hz on ch 1-2 (2s)", 440.0, 0, 1)
                if (audioGen.get() == gen) {
                    playSegment("880Hz on ch 3-4 (2s)", 880.0, 2, 3)
                }
                if (!latencyLogged) logTrackMetrics("USB 4ch", track, totalFramesWritten)
                log("USB 4ch done.")
            } catch (t: Throwable) {
                log("USB 4ch FAILED: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
            }
        }, "audio-usb-4ch").start()
    }

    private fun runSplitCueTest() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val target = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
        } ?: outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET && (it.channelCounts.isEmpty() || it.channelCounts.max() <= 2)
        } ?: outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } ?: outputs.firstOrNull()

        if (target == null) {
            log("Split Cue: no audio output available")
            return
        }

        rustAudio.stop()
        val gen = audioGen.incrementAndGet()
        Thread({
            val sampleRate = chooseSampleRate(target)
            log("=== Split Cue Test -> ${shortAudioDevice(target)} @ ${sampleRate}Hz (L=440Hz, R=880Hz, 3s) ===")
            var track: AudioTrack? = null
            try {
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_FLOAT
                )
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(mediaAttributes())
                    .setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                if (minBuf > 0) builder.setBufferSizeInBytes(minBuf)
                track = builder.build()

                log("Split Cue granted: ch=${track.channelCount} rate=${track.sampleRate}Hz enc=${encodingName(track.format.encoding)} perf=${perfModeName(track.performanceMode)}")
                val prefOk = track.setPreferredDevice(target)
                log("Split Cue setPreferredDevice(${target.productName})=$prefOk")

                track.play()

                val sr = track.sampleRate
                val chunkFrames = 256
                val buf = FloatArray(chunkFrames * 2)
                val totalTargetFrames = sr * 3
                var phaseL = 0.0
                var phaseR = 0.0
                val incL = 2.0 * PI * 440.0 / sr
                val incR = 2.0 * PI * 880.0 / sr
                var written = 0L
                var latencyLogged = false

                while (written < totalTargetFrames && audioGen.get() == gen) {
                    val n = minOf(chunkFrames.toLong(), totalTargetFrames - written).toInt()
                    for (i in 0 until n) {
                        buf[i * 2] = (sin(phaseL) * 0.25).toFloat()
                        buf[i * 2 + 1] = (sin(phaseR) * 0.25).toFloat()
                        phaseL += incL
                        phaseR += incR
                    }
                    val ret = track.write(buf, 0, n * 2, AudioTrack.WRITE_BLOCKING)
                    if (ret < 0) {
                        log("Split Cue write error: $ret")
                        break
                    }
                    written += n
                    if (!latencyLogged && written >= sr / 3) {
                        latencyLogged = true
                        logTrackMetrics("Split Cue", track, written)
                    }
                }
                if (!latencyLogged) logTrackMetrics("Split Cue", track, written)
                log("Split Cue done.")
            } catch (t: Throwable) {
                log("Split Cue FAILED: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
            }
        }, "audio-split-cue").start()
    }

    private fun logTrackMetrics(tag: String, track: AudioTrack, framesWritten: Long) {
        val routed = track.routedDevice?.let { shortAudioDevice(it) } ?: "null"
        val bufFrames = track.bufferSizeInFrames
        val capFrames = track.bufferCapacityInFrames
        val burst = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER) ?: "n/a"
        val bufMs = bufFrames * 1000.0 / track.sampleRate
        val ts = AudioTimestamp()
        val tsLatencyStr = if (track.getTimestamp(ts) && ts.framePosition > 0) {
            val ageMs = (System.nanoTime() - ts.nanoTime) / 1_000_000.0
            val estMs = ((framesWritten - ts.framePosition) * 1000.0 / track.sampleRate) - ageMs
            "%.1fms (ts)".format(Locale.US, estMs)
        } else {
            "n/a"
        }
        log("$tag metrics: routed=$routed | buf=${bufFrames}f (cap=${capFrames}f) | framesPerBurst=$burst | bufLatency=${"%.1f".format(Locale.US, bufMs)}ms | estOutLatency=$tsLatencyStr")
    }

    private fun mediaAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private fun chooseSampleRate(device: AudioDeviceInfo): Int {
        val nativeRate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        val rates = device.sampleRates
        if (rates.isEmpty()) return nativeRate
        return when {
            48000 in rates -> 48000
            nativeRate in rates -> nativeRate
            44100 in rates -> 44100
            else -> rates.first()
        }
    }

    private fun isUsbAudio(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY

    private fun shortAudioDevice(d: AudioDeviceInfo): String =
        "${audioTypeName(d.type)}(id=${d.id}, '${d.productName}')"

    private fun perfModeName(mode: Int): String = when (mode) {
        AudioTrack.PERFORMANCE_MODE_LOW_LATENCY -> "LOW_LATENCY"
        AudioTrack.PERFORMANCE_MODE_POWER_SAVING -> "POWER_SAVING"
        AudioTrack.PERFORMANCE_MODE_NONE -> "NONE"
        else -> "MODE($mode)"
    }

    private fun audioTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "BUILTIN_EARPIECE"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "LINE_ANALOG"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "LINE_DIGITAL"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT_A2DP"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI_ARC"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB_ACCESSORY"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_HEARING_AID -> "HEARING_AID"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE_SPEAKER"
        AudioDeviceInfo.TYPE_BLE_BROADCAST -> "BLE_BROADCAST"
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI_EARC"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        AudioDeviceInfo.TYPE_AUX_LINE -> "AUX_LINE"
        else -> "TYPE_$type"
    }

    private fun encodingName(enc: Int): String = when (enc) {
        AudioFormat.ENCODING_PCM_8BIT -> "PCM_8"
        AudioFormat.ENCODING_PCM_16BIT -> "PCM_16"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM_24"
        AudioFormat.ENCODING_PCM_32BIT -> "PCM_32"
        AudioFormat.ENCODING_PCM_FLOAT -> "PCM_FLOAT"
        AudioFormat.ENCODING_AC3 -> "AC3"
        AudioFormat.ENCODING_E_AC3 -> "E_AC3"
        AudioFormat.ENCODING_DTS -> "DTS"
        AudioFormat.ENCODING_IEC61937 -> "IEC61937"
        AudioFormat.ENCODING_OPUS -> "OPUS"
        else -> "ENC($enc)"
    }

    companion object {
        private const val MAX_VISIBLE_LOG_LINES = 400
        private const val MAX_FULL_LOG_LINES = 3000
    }
}
