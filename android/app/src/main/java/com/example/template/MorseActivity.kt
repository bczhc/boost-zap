package com.example.template

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.template.databinding.ActivityMorseBinding
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Full-screen Morse composer opened by long-pressing the "摩斯 SOS" preset.
 * Sends `WPM <n>` then plain text to the ESP32 (`MORSE <text>`), which keys it
 * through `keyer-lib`'s Morse player; `OFF` stops immediately.
 */
class MorseActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_DEVICE_IP = "device_ip"
        private const val UDP_PORT = 4210
        private const val MAX_TEXT_LEN = 120
    }

    private lateinit var binding: ActivityMorseBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var deviceIp: String? = null
    @Volatile
    private var sending = false
    private var wpm: Int = 20

    private val statusPoll = object : Runnable {
        override fun run() {
            if (!sending) return
            val ip = deviceIp ?: return
            executor.execute {
                val resp = udpCommand(ip, "STATUS")
                mainHandler.post {
                    if (!sending) return@post
                    when {
                        resp == null -> mainHandler.postDelayed(this, 2000)
                        resp.contains("mode=MORSE") -> mainHandler.postDelayed(this, 1500)
                        else -> {
                            sending = false
                            updateSendingUi(false)
                            binding.statusText.text = "电码发送完成"
                        }
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMorseBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }

        deviceIp = intent.getStringExtra(EXTRA_DEVICE_IP)
        binding.deviceText.text = deviceIp?.let { "目标设备 $it" }
            ?: "未连接设备 · 请返回主界面等待连接"

        binding.morseInput.filters = arrayOf(InputFilter.LengthFilter(MAX_TEXT_LEN))
        binding.morseInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updatePreview()
            }
        })
        updatePreview()

        wpm = WaveformStore.loadMorseWpm(this)
        binding.wpmSlider.value = wpm.toFloat()
        binding.wpmSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                wpm = value.roundToInt()
                updateWpmUi()
                WaveformStore.saveMorseWpm(this, wpm)
            }
        }
        updateWpmUi()

        binding.backButton.setOnClickListener { finish() }
        binding.sendButton.setOnClickListener { sendMorse() }
        binding.stopButton.setOnClickListener { stopMorse() }

        updateSendingUi(false)
        if (deviceIp == null) {
            binding.statusText.text = "未连接设备，无法发送"
        }
    }

    private fun updatePreview() {
        val code = MorseCodec.encode(MorseCodec.sanitize(binding.morseInput.text.toString()))
        binding.morsePreview.text = when {
            code.isEmpty() -> "电码预览：（空）"
            code.length > 180 -> "电码预览：${code.take(180)}…"
            else -> "电码预览：$code"
        }
    }

    private fun updateWpmUi() {
        binding.wpmText.text = "$wpm WPM"
    }

    private fun sendMorse() {
        val ip = deviceIp
        if (ip == null) {
            toast("未连接设备，请返回主界面等待连接")
            return
        }
        val text = MorseCodec.sanitize(binding.morseInput.text.toString()).trim()
        if (text.isEmpty()) {
            toast("请输入可编码的英文、数字或符号")
            return
        }

        val wpmToSend = wpm
        sending = true
        updateSendingUi(true)
        binding.statusText.text = "正在发送电码… 按「停止输出」可立即中断"
        executor.execute {
            val wpmResp = udpCommand(ip, "WPM $wpmToSend")
            if (wpmResp == null || !wpmResp.startsWith("OK", ignoreCase = true)) {
                mainHandler.post {
                    if (!sending) return@post
                    sending = false
                    updateSendingUi(false)
                    binding.statusText.text = if (wpmResp == null) {
                        "发送失败：设备无响应"
                    } else {
                        "设备返回：$wpmResp"
                    }
                }
                return@execute
            }
            if (!sending) return@execute
            val resp = udpCommand(ip, "MORSE $text")
            mainHandler.post {
                if (!sending) {
                    // STOP raced with the send: make sure any message that slipped
                    // through is cut off as well.
                    Thread { sendOff(ip) }.start()
                    return@post
                }
                when {
                    resp == null -> {
                        sending = false
                        updateSendingUi(false)
                        binding.statusText.text = "发送失败：设备无响应"
                    }
                    resp.startsWith("OK", ignoreCase = true) -> {
                        binding.statusText.text = "电码发送中（${wpmToSend} WPM）… 按「停止输出」可立即中断"
                        mainHandler.removeCallbacks(statusPoll)
                        mainHandler.postDelayed(statusPoll, 1200)
                    }
                    else -> {
                        sending = false
                        updateSendingUi(false)
                        binding.statusText.text = "设备返回：$resp"
                    }
                }
            }
        }
    }

    private fun stopMorse() {
        mainHandler.removeCallbacks(statusPoll)
        sending = false
        updateSendingUi(false)
        binding.statusText.text = "已停止"
        // Send OFF on a fresh thread so it never queues behind an in-flight send.
        deviceIp?.let { ip -> Thread { sendOff(ip) }.start() }
    }

    private fun updateSendingUi(isSending: Boolean) {
        binding.sendButton.isEnabled = !isSending
        binding.sendButton.alpha = if (isSending) 0.55f else 1f
        binding.morseInput.isEnabled = !isSending
        binding.wpmSlider.isEnabled = !isSending
        binding.wpmSlider.alpha = if (isSending) 0.55f else 1f
    }

    private fun udpCommand(ip: String, command: String, timeoutMs: Int = 700): String? {
        return try {
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                val addr = InetAddress.getByName(ip)
                val data = "$command\n".toByteArray(Charsets.US_ASCII)
                sock.send(DatagramPacket(data, data.size, addr, UDP_PORT))
                val buf = ByteArray(256)
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
            }
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun sendOff(ip: String) {
        // OFF is idempotent; repeat to ride out UDP packet loss.
        try {
            DatagramSocket().use { sock ->
                val addr = InetAddress.getByName(ip)
                val data = "OFF\n".toByteArray(Charsets.US_ASCII)
                repeat(3) {
                    sock.send(DatagramPacket(data, data.size, addr, UDP_PORT))
                }
            }
        } catch (_: Exception) {
        }
    }

    override fun onStop() {
        // Safety: never keep keying when this screen is no longer visible.
        mainHandler.removeCallbacks(statusPoll)
        sending = false
        updateSendingUi(false)
        binding.statusText.text = "已离开页面，输出已停止"
        deviceIp?.let { ip -> Thread { sendOff(ip) }.start() }
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
