package com.example.template

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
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
    }

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()
    private val scanning = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)

    @Volatile
    private var deviceIp: String? = null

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

        setupPresets()
        setupListeners()
        startBeaconListener()
        discoverDevice()
    }

    private fun setupPresets() {
        val presets = listOf(1, 5, 10, 25, 50, 100, 200, 400)
        val marginPx = (4 * resources.displayMetrics.density).roundToInt()
        for (hz in presets) {
            val btn = Button(this).apply {
                text = "${hz}Hz"
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, marginPx, 0)
                layoutParams = lp
                setOnClickListener { setFrequency(hz.toDouble()) }
            }
            binding.presetContainer.addView(btn)
        }
    }

    private fun setupListeners() {
        binding.scanButton.setOnClickListener { discoverDevice() }
        binding.pingButton.setOnClickListener {
            val manualIp = binding.ipInput.text.toString().trim()
            if (manualIp.isNotEmpty()) {
                deviceIp = manualIp
            }
            sendCommand("PING")
        }

        binding.applyButton.setOnClickListener { applyInputFrequency() }
        binding.stopButton.setOnClickListener { setFrequency(0.0) }
        binding.clearLogButton.setOnClickListener { binding.logText.text = "" }

        binding.freqInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                applyInputFrequency()
                true
            } else {
                false
            }
        }

        binding.freqSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val hz = maxOf(1, progress)
                    binding.freqInput.setText(hz.toString())
                    updatePeriodLabel(hz.toDouble())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val hz = maxOf(1, binding.freqSeekBar.progress)
                setFrequency(hz.toDouble())
            }
        })
    }

    private fun applyInputFrequency() {
        val text = binding.freqInput.text.toString().trim()
        val freq = text.toDoubleOrNull()
        if (freq == null || freq < 0.0 || freq > 400.0) {
            Toast.makeText(this, "请输入 0 ~ 400 之间的数字 (固定 2ms 高电平)", Toast.LENGTH_SHORT).show()
            return
        }
        setFrequency(freq)
    }

    private fun setFrequency(freq: Double) {
        val freqText = if (freq == freq.toLong().toDouble()) {
            freq.toLong().toString()
        } else {
            freq.toString()
        }
        binding.freqInput.setText(freqText)
        if (freq >= 1.0 && freq <= 400.0) {
            binding.freqSeekBar.progress = freq.roundToInt()
        }
        updatePeriodLabel(freq)
        sendCommand(freqText)
    }

    private fun updatePeriodLabel(freq: Double) {
        if (freq <= 0.0) {
            binding.periodText.text = "输出已停止 (GPIO1 = 低电平)"
            return
        }
        val periodMs = 1000.0 / freq
        val lowMs = maxOf(0.0, periodMs - 2.0)
        binding.periodText.text =
            String.format("周期: %.3f ms (高 2.000 ms / 低 %.3f ms)", periodMs, lowMs)
    }

    private fun appendLog(line: String) {
        mainHandler.post {
            if (destroyed.get()) return@post
            val current = binding.logText.text.toString()
            val lines = if (current.isEmpty()) mutableListOf() else current.lines().toMutableList()
            lines.add(line)
            if (lines.size > 100) {
                lines.subList(0, lines.size - 100).clear()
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
                                    setStatus("已连接 ($ip) [$msg]")
                                    appendLog("[发现] $ip ($msg)")
                                } else {
                                    setStatus("已连接 ($ip) [$msg]")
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
        setStatus("正在扫描热点子网...")
        appendLog("[系统] 开始扫描 ESP32-C6...")

        executor.execute {
            try {
                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    sock.soTimeout = 700
                    val pingBytes = "PING\n".toByteArray(Charsets.US_ASCII)

                    // 1. 广播包
                    try {
                        val bcast = InetAddress.getByName("255.255.255.255")
                        sock.send(DatagramPacket(pingBytes, pingBytes.size, bcast, UDP_PORT))
                    } catch (_: Exception) {
                    }

                    // 2. 遍历本机所有 IPv4 网卡的广播地址和 /24 网段（解决热点重启后 IP 变化）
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

                    // 等待响应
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
                        setStatus("未找到设备 (请确认 ESP32 已连上热点)")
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

    private fun sendCommand(cmd: String) {
        val ip = deviceIp ?: binding.ipInput.text.toString().trim().takeIf { it.isNotEmpty() }
        if (ip == null) {
            appendLog("[未连接] 未发送: $cmd")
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
                    appendLog("> $cmd")

                    val buf = ByteArray(128)
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val resp = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                    appendLog("< $resp")
                    setStatus("已连接 ($ip) [$resp]")
                }
            } catch (e: Exception) {
                appendLog("[错误] 发送失败 ($ip): ${e.message}")
                setStatus("连接超时 ($ip)")
            }
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        executor.shutdownNow()
        super.onDestroy()
    }
}
