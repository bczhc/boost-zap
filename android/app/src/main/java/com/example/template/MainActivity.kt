package com.example.template

import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.template.databinding.ActivityMainBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.slider.Slider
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

    private var masterPower: Int = 1
    private var maxPulseUs: Int = 200
    private var energyLinear: Boolean = true
    private var lastPowerSendMs: Long = 0L
    private var lastFreqSendMs: Long = 0L
    private var manualFreqHz: Int = 60
    private var syncedConfigIp: String? = null

    private val builtInPresets = BuiltInWaveforms.list()
    private val customPresets = mutableListOf<WaveformPreset>()
    private var selectedCategory: String = BuiltInWaveforms.CAT_ALL
    private var activePresetId: String = "builtin_breathing"
    private var currentWaveName: String = "呼吸起伏"
    private val editingSteps = mutableListOf<WaveStep>()

    private val logLines = mutableListOf<String>()
    private var logExpanded = false

    // Playhead animation state (anchored to SystemClock.elapsedRealtime() + closed-loop sync)
    @Volatile
    private var isPlayingWave = false
    private var isPlayingLoop = true
    private var playStartMs = 0L
    private var playTotalMs = 1000L
    @Volatile
    private var lastWaveCmdSentAtMs = 0L
    @Volatile
    private var lastPhaseSyncMs = 0L
    private var lastStatusPollMs = 0L

    private val playheadRunnable = object : Runnable {
        override fun run() {
            if (!isPlayingWave || destroyed.get()) {
                binding.waveformView.setPlayhead(-1f)
                return
            }
            val now = SystemClock.elapsedRealtime()
            val elapsed = (now - playStartMs).coerceAtLeast(0L)
            if (isPlayingLoop) {
                val frac = ((elapsed % playTotalMs).toFloat() / playTotalMs.toFloat()).coerceIn(0f, 1f)
                binding.waveformView.setPlayhead(frac)
                // Fallback unicast STATUS sync if broadcast UDP 4211 beacons aren't arriving
                if (deviceIp != null && now - lastPhaseSyncMs > 1500 && now - lastStatusPollMs > 1000) {
                    lastStatusPollMs = now
                    sendCommand("STATUS", logCommand = false)
                }
                mainHandler.postDelayed(this, 33)
            } else {
                if (elapsed >= playTotalMs) {
                    isPlayingWave = false
                    binding.waveformView.setPlayhead(-1f)
                    binding.liveOutputBadge.text = "单次结束 OFF"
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

        maxPulseUs = WaveformStore.loadMaxPulseUs(this)
        customPresets.addAll(WaveformStore.loadCustom(this))
        loadPresetIntoEditor(builtInPresets.first(), autoPlay = false)

        setupManualFreqPresets()
        setupListeners()
        selectTab(0)
        refreshWaveLibraryUi()
        updateCurveUi()
        updatePowerUi(masterPower)
        updateManualFreqUi(manualFreqHz)
        updateLogHeader()

        startBeaconListener()
        discoverDevice()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun setupManualFreqPresets() {
        val presets = listOf(1, 5, 10, 25, 50, 100, 200, 400)
        for (hz in presets) {
            val btn = MaterialButton(this).apply {
                text = "${hz}Hz"
                cornerRadius = dp(10)
                backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1F2937"))
                setTextColor(Color.parseColor("#F3F4F6"))
                minWidth = 0
                minimumWidth = dp(56)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(38),
                )
                lp.setMargins(0, 0, dp(6), 0)
                layoutParams = lp
                setOnClickListener {
                    manualFreqHz = hz
                    binding.manualFreqSlider.value = hz.toFloat()
                    updateManualFreqUi(hz)
                    sendConstFreq(hz)
                }
            }
            binding.freqPresetContainer.addView(btn)
        }
    }

    private fun setupListeners() {
        binding.emergencyStopButton.setOnClickListener { stopAll() }
        binding.stopWaveButton.setOnClickListener { stopAll() }

        binding.connectionPill.setOnClickListener { showConnectionDialog() }
        binding.helpButton.setOnClickListener { showBeginnerGuideDialog() }

        binding.curveToggleButton.setOnClickListener {
            energyLinear = !energyLinear
            updateCurveUi()
            updatePowerUi(masterPower)
            sendCommand(if (energyLinear) "CURVE ENERGY" else "CURVE LINEAR")
        }

        binding.maxPulseButton.setOnClickListener { showMaxPulseDialog() }

        // Master Power Slider
        binding.powerSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                masterPower = value.roundToInt()
                updateCurveUi()
        updatePowerUi(masterPower)
                val now = System.currentTimeMillis()
                if (now - lastPowerSendMs >= 80) {
                    lastPowerSendMs = now
                    sendCommand("POWER $masterPower", logCommand = false)
                }
            }
        }
        binding.powerSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                masterPower = slider.value.roundToInt()
                updateCurveUi()
        updatePowerUi(masterPower)
                sendCommand("POWER $masterPower")
            }
        })

        binding.powerMinus5.setOnClickListener { adjustPower(-5) }
        binding.powerMinus1.setOnClickListener { adjustPower(-1) }
        binding.powerPlus1.setOnClickListener { adjustPower(+1) }
        binding.powerPlus5.setOnClickListener { adjustPower(+5) }

        // Playback buttons
        binding.playLoopButton.setOnClickListener { playCurrentWave(looping = true) }
        binding.playOnceButton.setOnClickListener { playCurrentWave(looping = false) }

        // Tabs
        binding.tabLibrary.setOnClickListener { selectTab(0) }
        binding.tabEditor.setOnClickListener { selectTab(1) }
        binding.tabManual.setOnClickListener { selectTab(2) }

        // Quick-add waveform blocks
        binding.quickRampUp.setOnClickListener {
            addQuickStep(WaveStep(1500, 60, 60, 0, 100))
        }
        binding.quickRampDown.setOnClickListener {
            addQuickStep(WaveStep(1500, 60, 60, 100, 0))
        }
        binding.quickHold.setOnClickListener {
            addQuickStep(WaveStep(1000, 50, 50, 80, 80))
        }
        binding.quickPause.setOnClickListener {
            addQuickStep(WaveStep(500, 50, 50, 0, 0))
        }
        binding.quickSweep.setOnClickListener {
            addQuickStep(WaveStep(1500, 20, 120, 20, 100))
        }

        binding.newBlankWaveButton.setOnClickListener {
            editingSteps.clear()
            activePresetId = ""
            currentWaveName = "新自定义波形"
            refreshEditorUi()
            refreshWaveLibraryUi()
        }
        binding.saveCustomWaveButton.setOnClickListener { showSavePresetDialog() }

        // Manual frequency tab (live throttled updates while dragging, just like power slider)
        binding.manualFreqSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                manualFreqHz = value.roundToInt()
                updateManualFreqUi(manualFreqHz)
                val now = SystemClock.elapsedRealtime()
                if (now - lastFreqSendMs >= 60L) {
                    lastFreqSendMs = now
                    sendConstFreq(manualFreqHz, logCommand = false)
                }
            }
        }
        binding.manualFreqSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                manualFreqHz = slider.value.roundToInt()
                updateManualFreqUi(manualFreqHz)
                sendConstFreq(manualFreqHz, logCommand = true)
            }
        })
        binding.applyManualFreqButton.setOnClickListener { sendConstFreq(manualFreqHz) }

        // Collapsible fixed-height log panel
        binding.logHeaderRow.setOnClickListener {
            logExpanded = !logExpanded
            binding.logScrollContainer.visibility = if (logExpanded) View.VISIBLE else View.GONE
            updateLogHeader()
            if (logExpanded) {
                binding.logScrollContainer.post {
                    binding.logScrollContainer.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
        binding.clearLogButton.setOnClickListener {
            logLines.clear()
            binding.logText.text = ""
            updateLogHeader()
        }
    }

    private fun selectTab(idx: Int) {
        binding.panelLibrary.visibility = if (idx == 0) View.VISIBLE else View.GONE
        binding.panelEditor.visibility = if (idx == 1) View.VISIBLE else View.GONE
        binding.panelManual.visibility = if (idx == 2) View.VISIBLE else View.GONE

        val tabs = listOf(binding.tabLibrary, binding.tabEditor, binding.tabManual)
        for ((i, btn) in tabs.withIndex()) {
            if (i == idx) {
                btn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#164E63"))
                btn.setTextColor(Color.parseColor("#22D3EE"))
            } else {
                btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                btn.setTextColor(Color.parseColor("#9CA3AF"))
            }
        }
    }

    private fun addQuickStep(step: WaveStep) {
        if (editingSteps.size >= MAX_WAVE_STEPS) {
            Toast.makeText(this, "最多支持 $MAX_WAVE_STEPS 段", Toast.LENGTH_SHORT).show()
            return
        }
        editingSteps.add(step)
        activePresetId = ""
        if (!currentWaveName.endsWith(" (已修改)") && currentWaveName != "新自定义波形") {
            currentWaveName = "$currentWaveName (已修改)"
        }
        refreshEditorUi()
        refreshWaveLibraryUi()
    }

    private fun adjustPower(delta: Int) {
        masterPower = (masterPower + delta).coerceIn(0, 100)
        binding.powerSlider.value = masterPower.toFloat()
        updateCurveUi()
        updatePowerUi(masterPower)
        sendCommand("POWER $masterPower")
    }

    private fun updateCurveUi() {
        if (energyLinear) {
            binding.curveToggleButton.text = "能量线性 √E"
            binding.curveToggleButton.setTextColor(Color.parseColor("#22D3EE"))
            binding.curveToggleButton.strokeColor = ColorStateList.valueOf(Color.parseColor("#22D3EE"))
        } else {
            binding.curveToggleButton.text = "脉宽线性"
            binding.curveToggleButton.setTextColor(Color.parseColor("#F59E0B"))
            binding.curveToggleButton.strokeColor = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
        }
    }

    private fun updatePowerUi(power: Int) {
        val curUs = FeelHelper.strengthToGateUs(power.toDouble(), maxPulseUs, energyLinear)
        val relEnergyPct = if (energyLinear) power else ((power * power) / 100.0).roundToInt()
        binding.powerBigText.text = "$power%"
        binding.maxPulseButton.text = "满档脉宽 ${maxPulseUs}μs ⚙"
        binding.powerDetailText.text = "能量约 $relEnergyPct% · Gate 充能 $curUs / $maxPulseUs μs"
        binding.waveformView.setMasterPower(power, energyLinear, maxPulseUs)
        updateManualFreqUi(manualFreqHz)
    }

    private fun updateManualFreqUi(hz: Int) {
        binding.manualFreqBigText.text = "$hz Hz"
        val periodMs = 1000.0 / hz.coerceAtLeast(1)
        val chargeUs = FeelHelper.strengthToGateUs(masterPower.toDouble(), maxPulseUs, energyLinear)
            .coerceAtMost((periodMs * 800.0).roundToInt())
        val feel = FeelHelper.describeFreq(hz)
        binding.manualFeelText.text =
            String.format("%s · 周期 %.1fms · 充能 %dμs", feel, periodMs, chargeUs)
    }

    private fun showMaxPulseDialog() {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        scroll.addView(box)

        var selectedUs = maxPulseUs

        val descTv = TextView(this).apply {
            text = "设置 100% 总强度对应的最大 Gate 充能脉宽（硬件安全上限 2000 μs）。\n若 200 μs 已足够强，设为 200 μs 可让 0~100% 滑条全程细腻调节（8~400Hz 精度 2 μs）。"
            setTextColor(Color.parseColor("#9CA3AF"))
            textSize = 12.5f
            setPadding(0, 0, 0, dp(10))
        }
        val valTv = TextView(this).apply {
            text = "当前满档上限: $selectedUs μs"
            setTextColor(Color.parseColor("#F59E0B"))
            textSize = 17f
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, dp(6))
        }
        val slider = Slider(this).apply {
            valueFrom = 20f
            valueTo = 2000f
            stepSize = 10f
            value = ((selectedUs / 10) * 10).coerceIn(20, 2000).toFloat()
        }
        val customEt = EditText(this).apply {
            hint = "或精确输入 20 ~ 2000 (μs)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(selectedUs.toString())
        }

        slider.addOnChangeListener { _, v, fromUser ->
            if (fromUser) {
                selectedUs = v.roundToInt()
                valTv.text = "当前满档上限: $selectedUs μs"
                customEt.setText(selectedUs.toString())
            }
        }

        val quickRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val quickRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val quickVals = listOf(100, 150, 200, 300, 500, 1000, 2000)
        for ((idx, qv) in quickVals.withIndex()) {
            val qBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "${qv}μs"
                textSize = 11.5f
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(32)
                minimumHeight = dp(32)
                insetTop = 0
                insetBottom = 0
                setPadding(dp(8), dp(2), dp(8), dp(2))
                cornerRadius = dp(10)
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                lp.setMargins(dp(2), 0, dp(2), 0)
                layoutParams = lp
                setOnClickListener {
                    selectedUs = qv
                    valTv.text = "当前满档上限: $selectedUs μs"
                    slider.value = qv.toFloat()
                    customEt.setText(qv.toString())
                }
            }
            if (idx < 4) quickRow1.addView(qBtn) else quickRow2.addView(qBtn)
        }

        box.addView(descTv)
        box.addView(valTv)
        box.addView(slider)
        box.addView(quickRow1)
        box.addView(quickRow2)
        box.addView(customEt)

        AlertDialog.Builder(this)
            .setTitle("满档 Gate 脉宽上限设置")
            .setView(scroll)
            .setPositiveButton("应用并保存") { _, _ ->
                val finalUs = (customEt.text.toString().trim().toIntOrNull() ?: selectedUs).coerceIn(20, 2000)
                maxPulseUs = finalUs
                WaveformStore.saveMaxPulseUs(this, finalUs)
                updatePowerUi(masterPower)
                sendCommand("MAXPULSE $finalUs")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun stopAll() {
        isPlayingWave = false
        mainHandler.removeCallbacks(playheadRunnable)
        binding.waveformView.setPlayhead(-1f)
        binding.liveOutputBadge.text = "待机 OFF"
        binding.liveOutputBadge.setTextColor(Color.parseColor("#9CA3AF"))
        sendCommand("OFF")
    }

    private fun loadPresetIntoEditor(preset: WaveformPreset, autoPlay: Boolean) {
        activePresetId = preset.id
        currentWaveName = preset.name
        editingSteps.clear()
        editingSteps.addAll(preset.deepCopySteps())
        refreshEditorUi()
        refreshWaveLibraryUi()
        if (autoPlay) {
            playCurrentWave(looping = true)
        }
    }

    private fun playCurrentWave(looping: Boolean) {
        if (editingSteps.isEmpty()) {
            Toast.makeText(this, "当前波形为空，请先添加段落", Toast.LENGTH_SHORT).show()
            return
        }
        val tmp = WaveformPreset("tmp", currentWaveName, "", BuiltInWaveforms.CAT_CUSTOM, false, editingSteps)
        val now = SystemClock.elapsedRealtime()
        lastWaveCmdSentAtMs = now
        lastPhaseSyncMs = now
        sendCommand(tmp.toCommand(looping))

        isPlayingWave = true
        isPlayingLoop = looping
        playStartMs = now
        playTotalMs = tmp.totalDurationMs().toLong().coerceAtLeast(1L)
        binding.liveOutputBadge.text = if (looping) "● 循环输出中" else "● 单次输出中"
        binding.liveOutputBadge.setTextColor(Color.parseColor("#22D3EE"))
        mainHandler.removeCallbacks(playheadRunnable)
        mainHandler.post(playheadRunnable)
    }

    private fun syncPlayheadFromDevice(posMs: Long, totalMs: Long, rttHalfMs: Long = 0L) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastWaveCmdSentAtMs < 200L) return
        mainHandler.post {
            if (!isPlayingWave || destroyed.get()) return@post
            if (totalMs <= 0L || kotlin.math.abs(totalMs - playTotalMs) > 20L) return@post

            val curNow = SystemClock.elapsedRealtime()
            val cycle = playTotalMs.coerceAtLeast(1L)
            val devicePos = ((posMs + rttHalfMs) % cycle + cycle) % cycle
            val localPos = ((curNow - playStartMs) % cycle + cycle) % cycle
            var err = localPos - devicePos
            if (err > cycle / 2) err -= cycle
            if (err < -cycle / 2) err += cycle

            if (kotlin.math.abs(err) > 80L) {
                playStartMs += err
            } else if (kotlin.math.abs(err) > 8L) {
                playStartMs += err / 2
            }
            lastPhaseSyncMs = curNow
        }
    }

    private fun parseAndSyncPosToken(msg: String, rttHalfMs: Long = 0L) {
        // Matches POS=1234/3500 (from beacon) or pos=1234/3500ms (from STATUS)
        val idx = msg.indexOf("POS=", ignoreCase = true)
        if (idx < 0) return
        val after = msg.substring(idx + 4)
        val token = after.substringBefore(' ').removeSuffix("ms")
        val slash = token.indexOf('/')
        if (slash <= 0) return
        val pos = token.substring(0, slash).toLongOrNull() ?: return
        val total = token.substring(slash + 1).toLongOrNull() ?: return
        syncPlayheadFromDevice(pos, total, rttHalfMs)
    }

    private fun sendConstFreq(hz: Int, logCommand: Boolean = true) {
        isPlayingWave = false
        mainHandler.removeCallbacks(playheadRunnable)
        binding.waveformView.setPlayhead(-1f)
        binding.liveOutputBadge.text = "● 恒频 ${hz}Hz"
        binding.liveOutputBadge.setTextColor(Color.parseColor("#F59E0B"))
        sendCommand(hz.toString(), logCommand = logCommand)
    }

    private fun refreshCategoryFilterUi() {
        binding.categoryFilterContainer.removeAllViews()
        val allPresets = builtInPresets + customPresets
        for (cat in BuiltInWaveforms.categories) {
            val count = when (cat) {
                BuiltInWaveforms.CAT_ALL -> allPresets.size
                BuiltInWaveforms.CAT_CUSTOM -> customPresets.size
                else -> builtInPresets.count { it.category == cat }
            }
            val selected = cat == selectedCategory
            val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "$cat ($count)"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(32)
                minimumHeight = dp(32)
                insetTop = 0
                insetBottom = 0
                setPadding(dp(12), dp(4), dp(12), dp(4))
                cornerRadius = dp(16)
                if (selected) {
                    backgroundTintList = ColorStateList.valueOf(Color.parseColor("#164E63"))
                    setTextColor(Color.parseColor("#22D3EE"))
                    strokeColor = ColorStateList.valueOf(Color.parseColor("#22D3EE"))
                } else {
                    backgroundTintList = ColorStateList.valueOf(Color.parseColor("#161B22"))
                    setTextColor(Color.parseColor("#9CA3AF"))
                    strokeColor = ColorStateList.valueOf(Color.parseColor("#2D3748"))
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.setMargins(0, 0, dp(6), 0)
                layoutParams = lp
                setOnClickListener {
                    selectedCategory = cat
                    refreshWaveLibraryUi()
                }
            }
            binding.categoryFilterContainer.addView(btn)
        }
    }

    private fun refreshWaveLibraryUi() {
        refreshCategoryFilterUi()
        binding.waveLibraryGrid.removeAllViews()
        val allPresets = builtInPresets + customPresets
        val filtered = when (selectedCategory) {
            BuiltInWaveforms.CAT_ALL -> allPresets
            BuiltInWaveforms.CAT_CUSTOM -> customPresets
            else -> builtInPresets.filter { it.category == selectedCategory }
        }

        if (filtered.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "还没有自定义波形，去「波形编排」保存一个吧"
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 13f
                setPadding(dp(8), dp(24), dp(8), dp(24))
                gravity = Gravity.CENTER
            }
            binding.waveLibraryGrid.addView(emptyTv)
            return
        }

        var row: LinearLayout? = null
        for ((i, preset) in filtered.withIndex()) {
            if (i % 2 == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(76),
                    )
                    lp.setMargins(0, 0, 0, dp(8))
                    layoutParams = lp
                }
                binding.waveLibraryGrid.addView(row)
            }

            val isSelected = preset.id == activePresetId
            val card = MaterialCardView(this).apply {
                radius = dp(14).toFloat()
                setCardBackgroundColor(
                    if (isSelected) Color.parseColor("#132A35") else Color.parseColor("#161B22")
                )
                strokeColor = if (isSelected) Color.parseColor("#22D3EE") else Color.parseColor("#2D3748")
                strokeWidth = dp(if (isSelected) 2 else 1)
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                if (i % 2 == 0) lp.setMargins(0, 0, dp(4), 0) else lp.setMargins(dp(4), 0, 0, 0)
                layoutParams = lp
                isClickable = true
                isFocusable = true
                setOnClickListener { loadPresetIntoEditor(preset, autoPlay = true) }
                if (preset.id == "builtin_sos") {
                    setOnLongClickListener {
                        val ip = deviceIp
                        if (ip == null) {
                            Toast.makeText(
                                this@MainActivity,
                                "正在扫描设备，请稍后再长按",
                                Toast.LENGTH_SHORT,
                            ).show()
                            discoverDevice()
                        } else {
                            startActivity(
                                Intent(this@MainActivity, MorseActivity::class.java)
                                    .putExtra(MorseActivity.EXTRA_DEVICE_IP, ip)
                            )
                        }
                        true
                    }
                }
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

            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT,
                )
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }

            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(this).apply {
                text = if (preset.builtIn) preset.name else "★ ${preset.name}"
                setTextColor(Color.parseColor("#F3F4F6"))
                textSize = 15f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                paint.isFakeBoldText = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val durTv = TextView(this).apply {
                text = String.format("%.1fs", preset.totalDurationMs() / 1000.0)
                setTextColor(Color.parseColor("#22D3EE"))
                textSize = 11f
                maxLines = 1
                setPadding(dp(4), 0, 0, 0)
            }
            titleRow.addView(titleTv)
            titleRow.addView(durTv)

            val subTv = TextView(this).apply {
                text = preset.subtitle
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, 0)
            }

            inner.addView(titleRow)
            inner.addView(subTv)
            card.addView(inner)
            row?.addView(card)
        }

        // Fill trailing spacer if odd count
        if (filtered.size % 2 == 1) {
            val spacer = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(dp(4), 0, 0, 0)
                }
            }
            row?.addView(spacer)
        }
    }

    private fun refreshEditorUi() {
        binding.currentWaveTitle.text = "$currentWaveName (${editingSteps.size} 段)"
        binding.waveformView.setWaveform(editingSteps, masterPower)

        binding.stepsContainer.removeAllViews()
        if (editingSteps.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "还没有段落，点上方「+ 渐强 / + 停顿」快速拼接波形"
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 13f
                setPadding(dp(8), dp(16), dp(8), dp(16))
                gravity = Gravity.CENTER
            }
            binding.stepsContainer.addView(emptyTv)
            return
        }

        for ((index, step) in editingSteps.withIndex()) {
            val card = MaterialCardView(this).apply {
                radius = dp(12).toFloat()
                setCardBackgroundColor(Color.parseColor("#0F172A"))
                strokeColor = Color.parseColor("#253041")
                strokeWidth = dp(1)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.setMargins(0, 0, 0, dp(8))
                layoutParams = lp
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(8), dp(8))
            }

            val isPause = step.ampStart == 0 && step.ampEnd == 0
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    showStepEditDialog(step.copyStep()) { updated ->
                        editingSteps[index] = updated
                        refreshEditorUi()
                    }
                }
            }

            val line1 = TextView(this).apply {
                val durStr = if (step.durationMs >= 1000) {
                    String.format("%.2fs", step.durationMs / 1000.0)
                } else {
                    "${step.durationMs}ms"
                }
                text = "#${index + 1}  [${step.shapeTag()}]  时长 $durStr"
                setTextColor(if (isPause) Color.parseColor("#94A3B8") else Color.parseColor("#F3F4F6"))
                textSize = 13.5f
                paint.isFakeBoldText = true
            }

            val line2 = TextView(this).apply {
                text = if (isPause) {
                    "静默停顿 (电感释放休息)"
                } else {
                    val freqStr = if (step.freqStartHz == step.freqEndHz) {
                        "${step.freqStartHz}Hz (${FeelHelper.describeFreq(step.freqStartHz)})"
                    } else {
                        "${step.freqStartHz}→${step.freqEndHz}Hz"
                    }
                    "强度 ${step.ampStart}→${step.ampEnd}%  ·  $freqStr"
                }
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            }

            info.addView(line1)
            info.addView(line2)

            fun smallActionBtn(label: String, enabled: Boolean = true, onClick: () -> Unit): MaterialButton {
                return MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = label
                    minWidth = 0
                    minimumWidth = dp(34)
                    minHeight = 0
                    minimumHeight = dp(34)
                    setPadding(dp(6), 0, dp(6), 0)
                    cornerRadius = dp(8)
                    isEnabled = enabled
                    strokeColor = ColorStateList.valueOf(Color.parseColor("#334155"))
                    val lp = LinearLayout.LayoutParams(dp(34), dp(34))
                    lp.setMargins(dp(4), 0, 0, 0)
                    layoutParams = lp
                    setOnClickListener { onClick() }
                }
            }

            row.addView(info)
            row.addView(smallActionBtn("↑", index > 0) {
                val tmp = editingSteps[index - 1]
                editingSteps[index - 1] = editingSteps[index]
                editingSteps[index] = tmp
                refreshEditorUi()
            })
            row.addView(smallActionBtn("↓", index < editingSteps.lastIndex) {
                val tmp = editingSteps[index + 1]
                editingSteps[index + 1] = editingSteps[index]
                editingSteps[index] = tmp
                refreshEditorUi()
            })
            row.addView(smallActionBtn("×") {
                editingSteps.removeAt(index)
                refreshEditorUi()
            })

            card.addView(row)
            binding.stepsContainer.addView(card)
        }
    }

    private fun showStepEditDialog(initial: WaveStep, onSave: (WaveStep) -> Unit) {
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        scroll.addView(box)

        var durMs = initial.durationMs.coerceIn(50, 5000)
        var f0 = initial.freqStartHz.coerceIn(1, 400)
        var f1 = initial.freqEndHz.coerceIn(1, 400)
        var a0 = initial.ampStart.coerceIn(0, 100)
        var a1 = initial.ampEnd.coerceIn(0, 100)

        fun addSliderRow(
            titlePrefix: String,
            from: Float,
            to: Float,
            step: Float,
            initVal: Float,
            formatter: (Int) -> String,
            onChange: (Int) -> Unit,
        ) {
            val tv = TextView(this).apply {
                text = "$titlePrefix: ${formatter(initVal.roundToInt())}"
                setTextColor(Color.parseColor("#F3F4F6"))
                textSize = 13.5f
                setPadding(0, dp(6), 0, 0)
            }
            val slider = Slider(this).apply {
                valueFrom = from
                valueTo = to
                stepSize = step
                value = initVal.coerceIn(from, to)
                addOnChangeListener { _, v, _ ->
                    val iv = v.roundToInt()
                    tv.text = "$titlePrefix: ${formatter(iv)}"
                    onChange(iv)
                }
            }
            box.addView(tv)
            box.addView(slider)
        }

        addSliderRow("持续时长", 50f, 5000f, 50f, durMs.toFloat(), { "${it} ms (${String.format("%.2f", it / 1000.0)}s)" }) {
            durMs = it
        }
        addSliderRow("起始强度", 0f, 100f, 1f, a0.toFloat(), {
            val us = FeelHelper.strengthToGateUs((it * masterPower) / 100.0, maxPulseUs, energyLinear)
            "$it% (Gate $us μs)"
        }) {
            a0 = it
        }
        addSliderRow("结束强度", 0f, 100f, 1f, a1.toFloat(), {
            val us = FeelHelper.strengthToGateUs((it * masterPower) / 100.0, maxPulseUs, energyLinear)
            "$it% (Gate $us μs)"
        }) {
            a1 = it
        }
        addSliderRow("起始频率", 1f, 400f, 1f, f0.toFloat(), { "$it Hz · ${FeelHelper.describeFreq(it)}" }) {
            f0 = it
        }
        addSliderRow("结束频率", 1f, 400f, 1f, f1.toFloat(), { "$it Hz · ${FeelHelper.describeFreq(it)}" }) {
            f1 = it
        }

        AlertDialog.Builder(this)
            .setTitle("调整波形段参数")
            .setView(scroll)
            .setPositiveButton("确定") { _, _ ->
                onSave(WaveStep(durMs, f0, f1, a0, a1))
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
            hint = "输入波形名称，例如: 温柔脉冲"
            setText(if (currentWaveName.contains("自定义")) "" else currentWaveName.replace(" (已修改)", ""))
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(et, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle("保存到波形库")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val name = et.text.toString().trim().ifEmpty { "自定义${customPresets.size + 1}" }
                val copied = editingSteps.map { it.copyStep() }.toMutableList()
                val totalSec = copied.sumOf { it.durationMs } / 1000.0
                val existing = customPresets.find { it.name == name }
                val targetId: String
                if (existing != null) {
                    existing.steps.clear()
                    existing.steps.addAll(copied)
                    targetId = existing.id
                } else {
                    targetId = "custom_${System.currentTimeMillis()}"
                    customPresets.add(
                        WaveformPreset(
                            id = targetId,
                            name = name,
                            subtitle = String.format("自定义 · %d段 · %.1fs", copied.size, totalSec),
                            category = BuiltInWaveforms.CAT_CUSTOM,
                            builtIn = false,
                            steps = copied,
                        )
                    )
                }
                WaveformStore.saveCustom(this, customPresets)
                activePresetId = targetId
                currentWaveName = name
                refreshEditorUi()
                refreshWaveLibraryUi()
                Toast.makeText(this, "已保存「$name」", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showConnectionDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val tip = TextView(this).apply {
            text = "手机热点每次重启 IP 会变，点「自动扫描」即可重新找到 ESP32-C6；也可以手动填 IP："
            textSize = 13f
            setPadding(0, 0, 0, dp(8))
        }
        val ipEt = EditText(this).apply {
            hint = "例如 192.168.106.50"
            setText(deviceIp ?: "")
            isSingleLine = true
        }
        box.addView(tip)
        box.addView(ipEt)

        AlertDialog.Builder(this)
            .setTitle("设备连接管理")
            .setView(box)
            .setPositiveButton("自动扫描") { _, _ -> discoverDevice() }
            .setNeutralButton("使用此IP并查询") { _, _ ->
                val ip = ipEt.text.toString().trim()
                if (ip.isNotEmpty()) {
                    deviceIp = ip
                    sendCommand("STATUS")
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showBeginnerGuideDialog() {
        val msg = """
1. 强度 / 充能脉宽 (μs) 是什么？
   指的是单片机 IO 拉高 MOS 管栅极（给初级电感充能）的时间，范围 0 ~ 2000 μs（2ms 为安全上限）。
   充能结束后关断瞬间产生反激高压尖峰，单次能量与充能时间的平方成正比（E ∝ t²）：例如 50% (1000μs) 的能量约是 100% (2000μs) 的 1/4。

2. 频率 (Hz) 决定体感节奏：
   • 1 ~ 15 Hz：慢速敲击 / 拍打感
   • 16 ~ 80 Hz：酥麻 / 震动 / 揉捏感
   • 81 ~ 400 Hz：细密 / 连续紧绷感

3. 可编程波形怎么玩？
   就像搭积木，在「波形编排」里把「渐强」「渐弱」「停顿」「变频」几段拼起来，波形决定形状，顶部的「总强度上限」随时安全缩放整体输出。

4. 摩斯电码怎么发？
   在波形库长按「摩斯 SOS」进入输入页，输入英文/数字/符号、拖动滑块选择 5~60 WPM，点「发送电码」；点「停止输出」立即中断，离开页面也会自动停止。
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle("新手原理与操作说明")
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun updateLogHeader() {
        val arrow = if (logExpanded) "▾" else "▸"
        binding.logToggleTitle.text = "通讯日志 (${logLines.size} 条)  $arrow"
    }

    private fun appendLog(line: String) {
        mainHandler.post {
            if (destroyed.get()) return@post
            logLines.add(line)
            if (logLines.size > 100) {
                logLines.removeAt(0)
            }
            binding.logText.text = logLines.joinToString("\n")
            updateLogHeader()
            if (logExpanded) {
                binding.logScrollContainer.post {
                    binding.logScrollContainer.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    private fun setConnectionPill(text: String, colorHex: String) {
        mainHandler.post {
            if (!destroyed.get()) {
                binding.connectionPill.text = text
                binding.connectionPill.setTextColor(Color.parseColor(colorHex))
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
                                    appendLog("[发现] $ip ($msg)")
                                    syncConfigToDeviceIfNeeded(ip)
                                }
                                setConnectionPill("● 已连接 $ip (点此管理)", "#10B981")
                                if (msg.startsWith("BOOSTZAP WAVE")) {
                                    parseAndSyncPosToken(msg)
                                } else if (msg.startsWith("BOOSTZAP OFF") && isPlayingWave) {
                                    val now = SystemClock.elapsedRealtime()
                                    if (now - lastWaveCmdSentAtMs > 1200L) {
                                        mainHandler.post {
                                            if (isPlayingWave && !destroyed.get()) {
                                                isPlayingWave = false
                                                mainHandler.removeCallbacks(playheadRunnable)
                                                binding.waveformView.setPlayhead(-1f)
                                                binding.liveOutputBadge.text = "待机 OFF"
                                                binding.liveOutputBadge.setTextColor(Color.parseColor("#9CA3AF"))
                                            }
                                        }
                                    }
                                }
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
        setConnectionPill("● 正在扫描热点子网...", "#F59E0B")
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
                                setConnectionPill("● 已连接 $ip (点此管理)", "#10B981")
                                appendLog("[发现] $ip -> $msg")
                                syncConfigToDeviceIfNeeded(ip)
                                break
                            }
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                    }
                    if (!found && deviceIp == null) {
                        setConnectionPill("○ 未找到设备 · 点此扫描", "#EF4444")
                        appendLog("[系统] 扫描结束，暂未收到响应")
                    }
                }
            } catch (e: Exception) {
                setConnectionPill("○ 扫描出错 · 点此重试", "#EF4444")
                appendLog("[错误] 扫描失败: ${e.message}")
            } finally {
                scanning.set(false)
            }
        }
    }

    private fun syncConfigToDeviceIfNeeded(ip: String) {
        if (syncedConfigIp == ip) return
        syncedConfigIp = ip
        sendCommand("MAXPULSE $maxPulseUs")
        sendCommand("POWER $masterPower", logCommand = false)
        sendCommand(if (energyLinear) "CURVE ENERGY" else "CURVE LINEAR", logCommand = false)
    }

    private fun sendCommand(cmd: String, logCommand: Boolean = true) {
        val ip = deviceIp
        if (ip == null) {
            if (logCommand) appendLog("[未连接] 未发送: $cmd")
            discoverDevice()
            return
        }

        val maxAttempts = if (logCommand) 3 else 1
        executor.execute {
            var lastErr: Exception? = null
            for (attempt in 1..maxAttempts) {
                try {
                    DatagramSocket().use { sock ->
                        sock.soTimeout = if (maxAttempts > 1) 400 else 600
                        val addr = InetAddress.getByName(ip)
                        val data = "$cmd\n".toByteArray(Charsets.US_ASCII)
                        val sendAt = SystemClock.elapsedRealtime()
                        sock.send(DatagramPacket(data, data.size, addr, UDP_PORT))
                        if (logCommand && attempt == 1) appendLog("> $cmd")

                        val buf = ByteArray(256)
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val recvAt = SystemClock.elapsedRealtime()
                        val rttHalf = ((recvAt - sendAt) / 2L).coerceIn(0L, 200L)
                        val resp = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                        if (logCommand) appendLog("< $resp")
                        setConnectionPill("● 已连接 $ip (点此管理)", "#10B981")
                        if (resp.startsWith("OK WAVE")) {
                            mainHandler.post {
                                if (isPlayingWave && !destroyed.get()) {
                                    playStartMs = recvAt - rttHalf
                                }
                            }
                        } else if (resp.startsWith("STATUS mode=WAVE")) {
                            parseAndSyncPosToken(resp, rttHalf)
                        }
                        return@execute
                    }
                } catch (e: Exception) {
                    lastErr = e
                }
            }
            if (logCommand) appendLog("[错误] 发送失败 ($ip): ${lastErr?.message}")
            setConnectionPill("○ 连接超时 $ip · 点此重试", "#F59E0B")
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        mainHandler.removeCallbacks(playheadRunnable)
        executor.shutdownNow()
        super.onDestroy()
    }
}
