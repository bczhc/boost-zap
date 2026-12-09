package com.example.template

import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.template.databinding.ActivityMainBinding
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val UDP_PORT = 4210
        private const val BEACON_PORT = 4211
        private const val MAX_WAVE_STEPS = 32
    }

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()
    private val scanning = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)

    @Volatile
    private var deviceIp: String? = null

    private var masterPower: Int = 50
    private var lastPowerSendMs: Long = 0L

    private val builtInPresets = BuiltInWaveforms.list()
    private val customPresets = mutableListOf<WaveformPreset>()
    private var currentWaveName: String = "呼吸"
    private val editingSteps = mutableListOf<WaveStep>()

    // Playhead animation state
    private var isPlayingWave = false
    private var isPlayingLoop = true
    private var playStartMs = 0L
    private var playTotalMs = 1000L

    private val playheadRunnable = object : Runnable {
        override fun run() {
            if (!isPlayingWave || destroyed.get()) {
                binding.waveformView.setPlayhead(-1f)
                return
            }
            val elapsed = System.currentTimeMillis() - playStartMs
            if (isPlayingLoop) {
                val frac = ((elapsed % playTotalMs).toFloat() / playTotalMs.toFloat()).coerceIn(0f, 1f)
                binding.waveformView.setPlayhead(frac)
                mainHandler.postDelayed(this, 33)
            } else {
                if (elapsed >= playTotalMs) {
                    isPlayingWave = false
                    binding.waveformView.setPlayhead(-1f)
                } else {
                    val frac = (elapsed.toFloat() / playTotalMs.toFloat()).coerceIn(0f, 1f)
                    binding.waveformView.setPlayhead(frac)
                    mainHandler.postDelayed(this, 33)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }

        customPresets.addAll(WaveformStore.loadCustom(this))
        loadPresetIntoEditor(builtInPresets.first(), autoPlay = false)

        setupFreqPresets()
        setupListeners()
        refreshWaveLibraryUi()
        updatePowerUi(masterPower)

        startBeaconListener()
        discoverDevice()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun setupFreqPresets() {
        val presets = listOf(1, 5, 10, 25, 50, 100, 200, 400)
        for (hz in presets) {
            val btn = Button(this).apply {
                text = "${hz}Hz"
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.setMargins(0, 0, dp(4), 0)
                layoutParams = lp
                setOnClickListener { sendConstFreq(hz.toDouble()) }
            }
            binding.freqPresetContainer.addView(btn)
        }
    }

    private fun setupListeners() {
        binding.emergencyStopButton.setOnClickListener { stopAll() }
        binding.stopWaveButton.setOnClickListener { stopAll() }

        binding.scanButton.setOnClickListener { discoverDevice() }
        binding.statusButton.setOnClickListener {
            val manualIp = binding.ipInput.text.toString().trim()
            if (manualIp.isNotEmpty()) deviceIp = manualIp
            sendCommand("STATUS")
        }

        binding.powerSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    masterPower = progress
                    updatePowerUi(progress)
                    val now = System.currentTimeMillis()
                    if (now - lastPowerSendMs >= 80) {
                        lastPowerSendMs = now
                        sendCommand("POWER $masterPower", logCommand = false)
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                masterPower = binding.powerSeekBar.progress
                updatePowerUi(masterPower)
                sendCommand("POWER $masterPower")
            }
        })

        binding.powerMinus5.setOnClickListener { adjustPower(-5) }
        binding.powerMinus1.setOnClickListener { adjustPower(-1) }
        binding.powerPlus1.setOnClickListener { adjustPower(+1) }
        binding.powerPlus5.setOnClickListener { adjustPower(+5) }

        binding.playLoopButton.setOnClickListener { playCurrentWave(looping = true) }
        binding.playOnceButton.setOnClickListener { playCurrentWave(looping = false) }

        binding.addStepButton.setOnClickListener {
            if (editingSteps.size >= MAX_WAVE_STEPS) {
                Toast.makeText(this, "最多支持 $MAX_WAVE_STEPS 段", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val newStep = WaveStep(1000, 60, 60, 0, 100)
            showStepEditDialog(newStep, isNew = true) { saved ->
                editingSteps.add(saved)
                currentWaveName = "自定义 (未保存)"
                refreshEditorUi()
            }
        }

        binding.newBlankWaveButton.setOnClickListener {
            editingSteps.clear()
            editingSteps.add(WaveStep(1000, 50, 50, 20, 80))
            currentWaveName = "新自定义波形"
            refreshEditorUi()
        }

        binding.saveCustomWaveButton.setOnClickListener { showSavePresetDialog() }

        binding.applyFreqButton.setOnClickListener { applyFreqInput() }
        binding.freqInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                applyFreqInput()
                true
            } else {
                false
            }
        }

        binding.freqSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.freqInput.setText(maxOf(1, progress).toString())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                sendConstFreq(maxOf(1, binding.freqSeekBar.progress).toDouble())
            }
        })

        binding.clearLogButton.setOnClickListener { binding.logText.text = "" }
    }

    private fun adjustPower(delta: Int) {
        masterPower = (masterPower + delta).coerceIn(0, 100)
        binding.powerSeekBar.progress = masterPower
        updatePowerUi(masterPower)
        sendCommand("POWER $masterPower")
    }

    private fun updatePowerUi(power: Int) {
        val maxUs = power * 20
        binding.powerValueText.text = "$power% (最高 $maxUs μs)"
        binding.waveformView.setMasterPower(power)
    }

    private fun stopAll() {
        isPlayingWave = false
        mainHandler.removeCallbacks(playheadRunnable)
        binding.waveformView.setPlayhead(-1f)
        sendCommand("OFF")
    }

    private fun loadPresetIntoEditor(preset: WaveformPreset, autoPlay: Boolean) {
        currentWaveName = preset.name
        editingSteps.clear()
        editingSteps.addAll(preset.deepCopySteps())
        refreshEditorUi()
        if (autoPlay) {
            playCurrentWave(looping = true)
        }
    }

    private fun playCurrentWave(looping: Boolean) {
        if (editingSteps.isEmpty()) {
            Toast.makeText(this, "请先至少添加一个波形段", Toast.LENGTH_SHORT).show()
            return
        }
        val tmp = WaveformPreset("tmp", currentWaveName, false, editingSteps)
        val cmd = tmp.toCommand(looping)
        sendCommand(cmd)

        isPlayingWave = true
        isPlayingLoop = looping
        playStartMs = System.currentTimeMillis()
        playTotalMs = tmp.totalDurationMs().toLong()
        mainHandler.removeCallbacks(playheadRunnable)
        mainHandler.post(playheadRunnable)
    }

    private fun refreshWaveLibraryUi() {
        binding.waveLibraryContainer.removeAllViews()
        val allPresets = builtInPresets + customPresets
        for (preset in allPresets) {
            val btn = Button(this).apply {
                text = if (preset.builtIn) preset.name else "★ ${preset.name}"
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.setMargins(0, 0, dp(6), 0)
                layoutParams = lp
                setOnClickListener { loadPresetIntoEditor(preset, autoPlay = true) }
                if (!preset.builtIn) {
                    setOnLongClickListener {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("删除自定义波形")
                            .setMessage("确定删除「${preset.name}」吗？")
                            .setPositiveButton("删除") { _, _ ->
                                customPresets.removeAll { it.id == preset.id }
                                WaveformStore.saveCustom(this@MainActivity, customPresets)
                                refreshWaveLibraryUi()
                            }
                            .setNegativeButton("取消", null)
                            .show()
                        true
                    }
                }
            }
            binding.waveLibraryContainer.addView(btn)
        }
    }

    private fun refreshEditorUi() {
        binding.currentWaveTitle.text = "当前波形: $currentWaveName (${editingSteps.size} 段)"
        binding.waveformView.setWaveform(editingSteps, masterPower)

        binding.stepsContainer.removeAllViews()
        for ((index, step) in editingSteps.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setBackgroundColor(0x16000000)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.setMargins(0, 0, 0, dp(6))
                layoutParams = lp
            }

            val info = TextView(this).apply {
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                layoutParams = lp
                text = "#${index + 1}  ${step.durationMs}ms\n" +
                    "频率: ${step.freqStartHz}→${step.freqEndHz}Hz  强度: ${step.ampStart}→${step.ampEnd}%"
                textSize = 13f
                setOnClickListener {
                    showStepEditDialog(step.copyStep(), isNew = false) { updated ->
                        editingSteps[index] = updated
                        refreshEditorUi()
                    }
                }
            }

            val upBtn = Button(this).apply {
                text = "↑"
                minWidth = 0
                minimumWidth = dp(38)
                setPadding(dp(6), 0, dp(6), 0)
                isEnabled = index > 0
                setOnClickListener {
                    if (index > 0) {
                        val tmp = editingSteps[index - 1]
                        editingSteps[index - 1] = editingSteps[index]
                        editingSteps[index] = tmp
                        refreshEditorUi()
                    }
                }
            }

            val downBtn = Button(this).apply {
                text = "↓"
                minWidth = 0
                minimumWidth = dp(38)
                setPadding(dp(6), 0, dp(6), 0)
                isEnabled = index < editingSteps.lastIndex
                setOnClickListener {
                    if (index < editingSteps.lastIndex) {
                        val tmp = editingSteps[index + 1]
                        editingSteps[index + 1] = editingSteps[index]
                        editingSteps[index] = tmp
                        refreshEditorUi()
                    }
                }
            }

            val delBtn = Button(this).apply {
                text = "×"
                minWidth = 0
                minimumWidth = dp(38)
                setPadding(dp(6), 0, dp(6), 0)
                setOnClickListener {
                    editingSteps.removeAt(index)
                    refreshEditorUi()
                }
            }

            row.addView(info)
            row.addView(upBtn)
            row.addView(downBtn)
            row.addView(delBtn)
            binding.stepsContainer.addView(row)
        }
    }

    private fun showStepEditDialog(initial: WaveStep, isNew: Boolean, onSave: (WaveStep) -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }

        fun addField(label: String, defaultVal: Int): EditText {
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
            }
            val et = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(defaultVal.toString())
            }
            container.addView(tv)
            container.addView(et)
            return et
        }

        val durEt = addField("持续时长 (ms, 25 ~ 60000):", initial.durationMs)
        val f0Et = addField("起始频率 (Hz, 1 ~ 400):", initial.freqStartHz)
        val f1Et = addField("结束频率 (Hz, 1 ~ 400):", initial.freqEndHz)
        val a0Et = addField("起始强度 (%, 0 ~ 100, 0=停顿):", initial.ampStart)
        val a1Et = addField("结束强度 (%, 0 ~ 100):", initial.ampEnd)

        AlertDialog.Builder(this)
            .setTitle(if (isNew) "添加波形段" else "编辑波形段")
            .setView(container)
            .setPositiveButton("确定") { _, _ ->
                val dur = (durEt.text.toString().toIntOrNull() ?: initial.durationMs).coerceIn(25, 60000)
                val f0 = (f0Et.text.toString().toIntOrNull() ?: initial.freqStartHz).coerceIn(1, 400)
                val f1 = (f1Et.text.toString().toIntOrNull() ?: initial.freqEndHz).coerceIn(1, 400)
                val a0 = (a0Et.text.toString().toIntOrNull() ?: initial.ampStart).coerceIn(0, 100)
                val a1 = (a1Et.text.toString().toIntOrNull() ?: initial.ampEnd).coerceIn(0, 100)
                onSave(WaveStep(dur, f0, f1, a0, a1))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSavePresetDialog() {
        if (editingSteps.isEmpty()) {
            Toast.makeText(this, "波形为空，无法保存", Toast.LENGTH_SHORT).show()
            return
        }
        val et = EditText(this).apply {
            hint = "输入波形名称，例如: 我的脉冲"
            setText(if (currentWaveName.startsWith("自定义") || currentWaveName == "新自定义波形") "" else currentWaveName)
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(et, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle("保存自定义波形")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val name = et.text.toString().trim().ifEmpty { "自定义${customPresets.size + 1}" }
                val existing = customPresets.find { it.name == name }
                val copied = editingSteps.map { it.copyStep() }.toMutableList()
                if (existing != null) {
                    existing.steps.clear()
                    existing.steps.addAll(copied)
                } else {
                    customPresets.add(
                        WaveformPreset(
                            id = "custom_${System.currentTimeMillis()}",
                            name = name,
                            builtIn = false,
                            steps = copied,
                        )
                    )
                }
                WaveformStore.saveCustom(this, customPresets)
                currentWaveName = name
                refreshEditorUi()
                refreshWaveLibraryUi()
                Toast.makeText(this, "已保存「$name」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyFreqInput() {
        val freq = binding.freqInput.text.toString().trim().toDoubleOrNull()
        if (freq == null || freq < 0.0 || freq > 400.0) {
            Toast.makeText(this, "请输入 0 ~ 400 Hz", Toast.LENGTH_SHORT).show()
            return
        }
        sendConstFreq(freq)
    }

    private fun sendConstFreq(freq: Double) {
        isPlayingWave = false
        mainHandler.removeCallbacks(playheadRunnable)
        binding.waveformView.setPlayhead(-1f)

        val freqText = if (freq == freq.toLong().toDouble()) freq.toLong().toString() else freq.toString()
        binding.freqInput.setText(freqText)
        if (freq in 1.0..400.0) {
            binding.freqSeekBar.progress = freq.roundToInt()
        }
        sendCommand(freqText)
    }

    private fun appendLog(line: String) {
        mainHandler.post {
            if (destroyed.get()) return@post
            val current = binding.logText.text.toString()
            val lines = if (current.isEmpty()) mutableListOf() else current.lines().toMutableList()
            lines.add(line)
            if (lines.size > 80) {
                lines.subList(0, lines.size - 80).clear()
            }
            binding.logText.text = lines.joinToString("\n")
        }
    }

    private fun setStatus(text: String) {
        mainHandler.post {
            if (!destroyed.get()) {
                binding.statusText.text = "状态: $text"
            }
        }
    }

    private fun startBeaconListener() {
        executor.execute {
            try {
                DatagramSocket(BEACON_PORT).use { sock ->
                    sock.soTimeout = 1000
                    sock.broadcast = true
                    val buf = ByteArray(128)
                    while (!destroyed.get()) {
                        try {
                            val pkt = DatagramPacket(buf, buf.size)
                            sock.receive(pkt)
                            val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                            if (msg.startsWith("BOOSTZAP")) {
                                val ip = pkt.address.hostAddress ?: continue
                                if (deviceIp != ip) {
                                    deviceIp = ip
                                    mainHandler.post { binding.ipInput.setText(ip) }
                                    appendLog("[发现] $ip ($msg)")
                                }
                                setStatus("已连接 ($ip) [$msg]")
                            }
                        } catch (_: SocketTimeoutException) {
                        }
                    }
                }
            } catch (e: Exception) {
                appendLog("[提示] Beacon 监听未启动: ${e.message}")
            }
        }
    }

    private fun discoverDevice() {
        if (!scanning.compareAndSet(false, true)) return
        setStatus("正在扫描热点子网...")
        appendLog("[系统] 开始扫描 ESP32-C6...")

        executor.execute {
            try {
                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    sock.soTimeout = 700
                    val pingBytes = "PING\n".toByteArray(Charsets.US_ASCII)

                    try {
                        val bcast = InetAddress.getByName("255.255.255.255")
                        sock.send(DatagramPacket(pingBytes, pingBytes.size, bcast, UDP_PORT))
                    } catch (_: Exception) {
                    }

                    val interfaces = NetworkInterface.getNetworkInterfaces()
                    val prefixes = mutableSetOf<String>()
                    while (interfaces.hasMoreElements()) {
                        val ni = interfaces.nextElement()
                        if (!ni.isUp || ni.isLoopback) continue
                        for (ia in ni.interfaceAddresses) {
                            val addr = ia.address
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                ia.broadcast?.let { b ->
                                    try {
                                        sock.send(DatagramPacket(pingBytes, pingBytes.size, b, UDP_PORT))
                                    } catch (_: Exception) {
                                    }
                                }
                                val parts = (addr.hostAddress ?: "").split(".")
                                if (parts.size == 4) {
                                    prefixes.add("${parts[0]}.${parts[1]}.${parts[2]}")
                                }
                            }
                        }
                    }

                    for (prefix in prefixes) {
                        for (host in 1..254) {
                            try {
                                val target = InetAddress.getByName("$prefix.$host")
                                sock.send(DatagramPacket(pingBytes, pingBytes.size, target, UDP_PORT))
                            } catch (_: Exception) {
                            }
                        }
                    }

                    val buf = ByteArray(128)
                    val deadline = System.currentTimeMillis() + 1200
                    var found = false
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            val pkt = DatagramPacket(buf, buf.size)
                            sock.receive(pkt)
                            val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                            if (msg == "PONG") {
                                val ip = pkt.address.hostAddress ?: continue
                                deviceIp = ip
                                found = true
                                mainHandler.post { binding.ipInput.setText(ip) }
                                setStatus("已连接 ($ip)")
                                appendLog("[发现] $ip -> $msg")
                                break
                            }
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                    }
                    if (!found && deviceIp == null) {
                        setStatus("未找到设备 (确认 ESP32 已连上 2.4GHz 热点)")
                        appendLog("[系统] 扫描结束，暂未收到响应")
                    }
                }
            } catch (e: Exception) {
                setStatus("扫描出错: ${e.message}")
                appendLog("[错误] 扫描失败: ${e.message}")
            } finally {
                scanning.set(false)
            }
        }
    }

    private fun sendCommand(cmd: String, logCommand: Boolean = true) {
        val ip = deviceIp ?: binding.ipInput.text.toString().trim().takeIf { it.isNotEmpty() }
        if (ip == null) {
            if (logCommand) appendLog("[未连接] 未发送: $cmd")
            discoverDevice()
            return
        }

        executor.execute {
            try {
                DatagramSocket().use { sock ->
                    sock.soTimeout = 1000
                    val addr = InetAddress.getByName(ip)
                    val data = "$cmd\n".toByteArray(Charsets.US_ASCII)
                    sock.send(DatagramPacket(data, data.size, addr, UDP_PORT))
                    if (logCommand) appendLog("> $cmd")

                    val buf = ByteArray(256)
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val resp = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                    if (logCommand) appendLog("< $resp")
                    setStatus("已连接 ($ip) [$resp]")
                }
            } catch (e: Exception) {
                if (logCommand) appendLog("[错误] 发送失败 ($ip): ${e.message}")
                setStatus("连接超时 ($ip)")
            }
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        mainHandler.removeCallbacks(playheadRunnable)
        executor.shutdownNow()
        super.onDestroy()
    }
}
