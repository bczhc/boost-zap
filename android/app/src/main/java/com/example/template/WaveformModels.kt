package com.example.template

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class WaveStep(
    var durationMs: Int,
    var freqStartHz: Int,
    var freqEndHz: Int,
    var ampStart: Int,
    var ampEnd: Int,
) {
    fun toProtocolToken(): String = "$durationMs,$freqStartHz,$freqEndHz,$ampStart,$ampEnd"

    fun copyStep(): WaveStep = copy()

    fun shapeTag(): String = when {
        ampStart == 0 && ampEnd == 0 -> "停顿"
        ampEnd > ampStart && freqEndHz != freqStartHz -> "渐强变频"
        ampEnd < ampStart && freqEndHz != freqStartHz -> "渐弱变频"
        ampEnd > ampStart -> "渐强"
        ampEnd < ampStart -> "渐弱"
        freqEndHz != freqStartHz -> "变频"
        else -> "恒定"
    }
}

data class WaveformPreset(
    val id: String,
    var name: String,
    val subtitle: String,
    val category: String,
    val builtIn: Boolean,
    val steps: MutableList<WaveStep>,
) {
    fun totalDurationMs(): Int = steps.sumOf { it.durationMs }.coerceAtLeast(1)

    fun toCommand(looping: Boolean): String {
        val prefix = if (looping) "WAVE" else "WAVE_ONCE"
        val body = steps.joinToString(";") { it.toProtocolToken() }
        return "$prefix $body"
    }

    fun deepCopySteps(): MutableList<WaveStep> = steps.map { it.copyStep() }.toMutableList()
}

object FeelHelper {
    fun describeFreq(hz: Int): String = when {
        hz <= 0 -> "已停止"
        hz <= 8 -> "慢速敲击"
        hz <= 20 -> "拍打脉冲"
        hz <= 60 -> "酥麻震动"
        hz <= 140 -> "绵密揉捏"
        else -> "细密紧绷"
    }

    fun strengthToGateUs(effPct: Double, maxPulseUs: Int, energyLinear: Boolean): Int {
        if (effPct <= 0.0 || maxPulseUs <= 0) return 0
        val norm = (effPct / 100.0).coerceIn(0.0, 1.0)
        val mapped = if (energyLinear) kotlin.math.sqrt(norm) else norm
        val cap = maxPulseUs.coerceIn(20, 2000)
        val us = kotlin.math.round(mapped * cap).toInt()
        return if (us == 0) 2 else us
    }
}

object BuiltInWaveforms {
    const val CAT_ALL = "全部"
    const val CAT_GENTLE = "舒缓"
    const val CAT_TAP = "敲击"
    const val CAT_TIDE = "潮汐"
    const val CAT_SURGE = "冲击"
    const val CAT_RHYTHM = "花样"
    const val CAT_CUSTOM = "我的"

    val categories = listOf(CAT_ALL, CAT_GENTLE, CAT_TAP, CAT_TIDE, CAT_SURGE, CAT_RHYTHM, CAT_CUSTOM)

    fun list(): List<WaveformPreset> = listOf(
        // ==================== 温柔舒缓 (6) ====================
        WaveformPreset(
            id = "builtin_breathing",
            name = "呼吸起伏",
            subtitle = "温柔渐强渐弱 · 60Hz",
            category = CAT_GENTLE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1500, 60, 60, 0, 100),
                WaveStep(1500, 60, 60, 100, 0),
                WaveStep(500, 60, 60, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_breeze",
            name = "微风轻拂",
            subtitle = "轻柔高频抚摸 · 100Hz",
            category = CAT_GENTLE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(2000, 100, 100, 10, 55),
                WaveStep(2000, 100, 100, 55, 10),
                WaveStep(600, 100, 100, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_massage",
            name = "揉捏按摩",
            subtitle = "中频绵密推拿舒缓",
            category = CAT_GENTLE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1600, 25, 75, 35, 90),
                WaveStep(700, 75, 75, 90, 90),
                WaveStep(1600, 75, 25, 90, 35),
                WaveStep(350, 25, 25, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_deep_knead",
            name = "深层推拿",
            subtitle = "慢速蓄压保持 · 30Hz",
            category = CAT_GENTLE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(2400, 28, 36, 15, 85),
                WaveStep(1200, 36, 36, 85, 85),
                WaveStep(2000, 36, 28, 85, 15),
                WaveStep(600, 28, 28, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_cat_paws",
            name = "猫爪轻踩",
            subtitle = "软绵轻落交替 · 45Hz",
            category = CAT_GENTLE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(350, 45, 55, 20, 65),
                WaveStep(250, 55, 45, 65, 10),
                WaveStep(300, 45, 45, 0, 0),
                WaveStep(400, 45, 60, 25, 80),
                WaveStep(300, 60, 45, 80, 15),
                WaveStep(450, 45, 45, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_warm_hum",
            name = "暖流绵延",
            subtitle = "持续温和酥麻 · 85Hz",
            category = CAT_GENTLE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1800, 75, 95, 30, 68),
                WaveStep(1800, 95, 75, 68, 30),
            ),
        ),

        // ==================== 拍打敲击 (6) ====================
        WaveformPreset(
            id = "builtin_heartbeat",
            name = "心跳双击",
            subtitle = "咚-咚 轻重双击 · 35Hz",
            category = CAT_TAP,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(110, 35, 35, 75, 75),
                WaveStep(120, 35, 35, 0, 0),
                WaveStep(150, 35, 35, 100, 100),
                WaveStep(620, 35, 35, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_tapping",
            name = "阶梯敲击",
            subtitle = "由慢到快三档拍打",
            category = CAT_TAP,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1000, 4, 4, 85, 85),
                WaveStep(1000, 12, 12, 90, 90),
                WaveStep(1000, 28, 28, 95, 95),
                WaveStep(450, 10, 10, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_drumbeat",
            name = "鼓点三连",
            subtitle = "强-弱-弱 三拍节奏",
            category = CAT_TAP,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(160, 22, 22, 100, 100),
                WaveStep(140, 22, 22, 0, 0),
                WaveStep(130, 28, 28, 55, 55),
                WaveStep(130, 28, 28, 0, 0),
                WaveStep(130, 28, 28, 55, 55),
                WaveStep(360, 22, 22, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_woodpecker",
            name = "啄木鸟",
            subtitle = "五连短促轻啄 + 留白",
            category = CAT_TAP,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(75, 32, 32, 85, 85),
                WaveStep(65, 32, 32, 0, 0),
                WaveStep(75, 32, 32, 85, 85),
                WaveStep(65, 32, 32, 0, 0),
                WaveStep(75, 32, 32, 90, 90),
                WaveStep(65, 32, 32, 0, 0),
                WaveStep(75, 32, 32, 95, 95),
                WaveStep(65, 32, 32, 0, 0),
                WaveStep(90, 32, 32, 100, 100),
                WaveStep(500, 32, 32, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_raindrops",
            name = "雨滴连弹",
            subtitle = "轻快错落短促点射",
            category = CAT_TAP,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(90, 50, 50, 65, 65),
                WaveStep(140, 50, 50, 0, 0),
                WaveStep(70, 80, 80, 85, 85),
                WaveStep(90, 80, 80, 0, 0),
                WaveStep(120, 65, 65, 100, 100),
                WaveStep(280, 50, 50, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_slow_hammer",
            name = "慢锤重击",
            subtitle = "低频沉稳重拍 · 2~5Hz",
            category = CAT_TAP,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(2000, 2, 2, 92, 92),
                WaveStep(1400, 5, 5, 96, 96),
                WaveStep(500, 2, 2, 0, 0),
            ),
        ),

        // ==================== 变频潮汐 (6) ====================
        WaveformPreset(
            id = "builtin_tide",
            name = "潮汐海浪",
            subtitle = "对数变频海浪 · 12~110Hz",
            category = CAT_TIDE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(2200, 12, 110, 15, 100),
                WaveStep(2200, 110, 12, 100, 15),
            ),
        ),
        WaveformPreset(
            id = "builtin_flutter",
            name = "微颤酥麻",
            subtitle = "高频细腻抖动 · 90~150Hz",
            category = CAT_TIDE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(350, 90, 150, 55, 95),
                WaveStep(350, 150, 90, 95, 55),
            ),
        ),
        WaveformPreset(
            id = "builtin_spiral",
            name = "螺旋上升",
            subtitle = "三波逐级盘旋攀高",
            category = CAT_TIDE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(900, 15, 45, 20, 60),
                WaveStep(450, 45, 25, 60, 30),
                WaveStep(900, 25, 90, 35, 80),
                WaveStep(450, 90, 45, 80, 45),
                WaveStep(1100, 45, 180, 50, 100),
                WaveStep(600, 180, 20, 100, 0),
                WaveStep(400, 20, 20, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_pendulum",
            name = "钟摆摇曳",
            subtitle = "慢中频来回摆荡 · 6~65Hz",
            category = CAT_TIDE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1800, 6, 65, 70, 85),
                WaveStep(1800, 65, 6, 85, 70),
            ),
        ),
        WaveformPreset(
            id = "builtin_spring",
            name = "弹簧回弹",
            subtitle = "冲高回落二次弹跳",
            category = CAT_TIDE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(700, 18, 160, 30, 100),
                WaveStep(500, 160, 20, 100, 25),
                WaveStep(500, 20, 110, 25, 80),
                WaveStep(500, 110, 18, 80, 15),
                WaveStep(350, 18, 18, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_aurora",
            name = "极光漫游",
            subtitle = "超长缓变复合波 · 7.6s",
            category = CAT_TIDE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(2000, 15, 85, 20, 75),
                WaveStep(1400, 85, 35, 75, 45),
                WaveStep(2000, 35, 150, 45, 95),
                WaveStep(1600, 150, 20, 95, 15),
                WaveStep(600, 20, 20, 0, 0),
            ),
        ),

        // ==================== 强力冲击 (6) ====================
        WaveformPreset(
            id = "builtin_sawtooth",
            name = "锯齿攀升",
            subtitle = "缓慢蓄力加速骤停",
            category = CAT_SURGE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1800, 15, 180, 10, 100),
                WaveStep(400, 15, 15, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_thunder",
            name = "雷霆爆发",
            subtitle = "低频蓄势瞬间满载",
            category = CAT_SURGE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(900, 12, 20, 25, 35),
                WaveStep(150, 20, 20, 0, 0),
                WaveStep(550, 140, 200, 100, 100),
                WaveStep(750, 20, 20, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_gatling",
            name = "机关连射",
            subtitle = "六连高频密集点射",
            category = CAT_SURGE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(110, 130, 130, 95, 95),
                WaveStep(85, 130, 130, 0, 0),
                WaveStep(110, 130, 130, 95, 95),
                WaveStep(85, 130, 130, 0, 0),
                WaveStep(110, 130, 130, 95, 95),
                WaveStep(85, 130, 130, 0, 0),
                WaveStep(110, 150, 150, 100, 100),
                WaveStep(85, 150, 150, 0, 0),
                WaveStep(110, 150, 150, 100, 100),
                WaveStep(85, 150, 150, 0, 0),
                WaveStep(140, 180, 180, 100, 100),
                WaveStep(500, 130, 130, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_rapid_saw",
            name = "极速拉锯",
            subtitle = "高频急速拉扯 · 40~260Hz",
            category = CAT_SURGE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(450, 40, 260, 40, 100),
                WaveStep(450, 260, 40, 100, 40),
            ),
        ),
        WaveformPreset(
            id = "builtin_tight_grip",
            name = "高压紧绷",
            subtitle = "极细密持续抓握 · 220Hz",
            category = CAT_SURGE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1400, 140, 220, 20, 100),
                WaveStep(1500, 220, 320, 100, 100),
                WaveStep(400, 320, 140, 100, 0),
                WaveStep(650, 140, 140, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_coaster",
            name = "过山车",
            subtitle = "慢爬坡→顶峰俯冲→连击",
            category = CAT_SURGE,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(2200, 8, 60, 20, 85),
                WaveStep(500, 60, 60, 85, 85),
                WaveStep(200, 60, 60, 0, 0),
                WaveStep(900, 80, 240, 90, 100),
                WaveStep(250, 240, 240, 0, 0),
                WaveStep(180, 120, 120, 100, 100),
                WaveStep(150, 120, 120, 0, 0),
                WaveStep(220, 160, 160, 100, 100),
                WaveStep(700, 20, 20, 0, 0),
            ),
        ),

        // ==================== 花样节奏 (4) ====================
        WaveformPreset(
            id = "builtin_sos",
            name = "摩斯 SOS",
            subtitle = "点按播放 · 长按输入电码",
            category = CAT_RHYTHM,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(100, 70, 70, 85, 85),
                WaveStep(100, 70, 70, 0, 0),
                WaveStep(100, 70, 70, 85, 85),
                WaveStep(100, 70, 70, 0, 0),
                WaveStep(100, 70, 70, 85, 85),
                WaveStep(100, 70, 70, 0, 0),
                WaveStep(300, 110, 110, 100, 100),
                WaveStep(100, 110, 110, 0, 0),
                WaveStep(300, 110, 110, 100, 100),
                WaveStep(100, 110, 110, 0, 0),
                WaveStep(300, 110, 110, 100, 100),
                WaveStep(100, 70, 70, 0, 0),
                WaveStep(100, 70, 70, 85, 85),
                WaveStep(100, 70, 70, 0, 0),
                WaveStep(100, 70, 70, 85, 85),
                WaveStep(100, 70, 70, 0, 0),
                WaveStep(100, 70, 70, 85, 85),
                WaveStep(700, 70, 70, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_edm",
            name = "电音律动",
            subtitle = "四拍切分舞曲节奏",
            category = CAT_RHYTHM,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(220, 30, 80, 95, 50),
                WaveStep(100, 30, 30, 0, 0),
                WaveStep(160, 100, 140, 70, 90),
                WaveStep(100, 30, 30, 0, 0),
                WaveStep(220, 30, 90, 100, 60),
                WaveStep(80, 30, 30, 0, 0),
                WaveStep(120, 160, 160, 85, 85),
                WaveStep(80, 30, 30, 0, 0),
                WaveStep(140, 180, 120, 95, 40),
                WaveStep(180, 30, 30, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_surprise",
            name = "变速突袭",
            subtitle = "错落长短捉摸不定",
            category = CAT_RHYTHM,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(400, 15, 15, 45, 45),
                WaveStep(180, 15, 15, 0, 0),
                WaveStep(140, 150, 150, 100, 100),
                WaveStep(320, 15, 15, 0, 0),
                WaveStep(700, 30, 90, 30, 80),
                WaveStep(120, 15, 15, 0, 0),
                WaveStep(90, 200, 200, 95, 95),
                WaveStep(90, 15, 15, 0, 0),
                WaveStep(220, 50, 180, 70, 100),
                WaveStep(480, 15, 15, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_sprint",
            name = "渐快冲刺",
            subtitle = "2Hz 一路狂飙至 250Hz",
            category = CAT_RHYTHM,
            builtIn = true,
            steps = mutableListOf(
                WaveStep(4000, 2, 250, 35, 100),
                WaveStep(800, 2, 2, 0, 0),
            ),
        ),
    )
}

object WaveformStore {
    private const val PREF_NAME = "boost_zap_waveforms"
    private const val KEY_CUSTOM = "custom_presets_json"
    private const val KEY_MAX_PULSE_US = "max_pulse_us"
    private const val KEY_MORSE_WPM = "morse_wpm"

    fun loadMaxPulseUs(context: Context): Int {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_MAX_PULSE_US, 200).coerceIn(20, 2000)
    }

    fun saveMaxPulseUs(context: Context, us: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_MAX_PULSE_US, us.coerceIn(20, 2000))
            .apply()
    }

    fun loadMorseWpm(context: Context): Int {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_MORSE_WPM, 20).coerceIn(5, 60)
    }

    fun saveMorseWpm(context: Context, wpm: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_MORSE_WPM, wpm.coerceIn(5, 60))
            .apply()
    }

    fun loadCustom(context: Context): MutableList<WaveformPreset> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CUSTOM, null) ?: return mutableListOf()
        val result = mutableListOf<WaveformPreset>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.getString("id")
                val name = obj.getString("name")
                val stepsArr = obj.getJSONArray("steps")
                val steps = mutableListOf<WaveStep>()
                for (j in 0 until stepsArr.length()) {
                    val s = stepsArr.getJSONObject(j)
                    steps.add(
                        WaveStep(
                            durationMs = s.getInt("dur").coerceIn(25, 60000),
                            freqStartHz = s.getInt("f0").coerceIn(1, 400),
                            freqEndHz = s.getInt("f1").coerceIn(1, 400),
                            ampStart = s.getInt("a0").coerceIn(0, 100),
                            ampEnd = s.getInt("a1").coerceIn(0, 100),
                        )
                    )
                }
                if (steps.isNotEmpty()) {
                    val totalSec = steps.sumOf { it.durationMs } / 1000.0
                    result.add(
                        WaveformPreset(
                            id = id,
                            name = name,
                            subtitle = String.format("自定义 · %d段 · %.1fs", steps.size, totalSec),
                            category = BuiltInWaveforms.CAT_CUSTOM,
                            builtIn = false,
                            steps = steps,
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    fun saveCustom(context: Context, presets: List<WaveformPreset>) {
        val arr = JSONArray()
        for (p in presets) {
            val obj = JSONObject()
            obj.put("id", p.id)
            obj.put("name", p.name)
            val stepsArr = JSONArray()
            for (s in p.steps) {
                val so = JSONObject()
                so.put("dur", s.durationMs)
                so.put("f0", s.freqStartHz)
                so.put("f1", s.freqEndHz)
                so.put("a0", s.ampStart)
                so.put("a1", s.ampEnd)
                stepsArr.put(so)
            }
            obj.put("steps", stepsArr)
            arr.put(obj)
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM, arr.toString())
            .apply()
    }
}
