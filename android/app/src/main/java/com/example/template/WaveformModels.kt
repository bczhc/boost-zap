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
}

object BuiltInWaveforms {
    fun list(): List<WaveformPreset> = listOf(
        WaveformPreset(
            id = "builtin_breathing",
            name = "呼吸起伏",
            subtitle = "温柔渐强渐弱 · 60Hz",
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1500, 60, 60, 0, 100),
                WaveStep(1500, 60, 60, 100, 0),
                WaveStep(500, 60, 60, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_tide",
            name = "潮汐海浪",
            subtitle = "频率强度同步涌动",
            builtIn = true,
            steps = mutableListOf(
                WaveStep(2000, 20, 120, 20, 100),
                WaveStep(2000, 120, 20, 100, 20),
            ),
        ),
        WaveformPreset(
            id = "builtin_heartbeat",
            name = "心跳双击",
            subtitle = "咚-咚 节奏停顿 · 40Hz",
            builtIn = true,
            steps = mutableListOf(
                WaveStep(120, 40, 40, 85, 85),
                WaveStep(120, 40, 40, 0, 0),
                WaveStep(160, 40, 40, 100, 100),
                WaveStep(600, 40, 40, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_tapping",
            name = "阶梯敲击",
            subtitle = "由慢到快三档拍打",
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1000, 4, 4, 90, 90),
                WaveStep(1000, 12, 12, 90, 90),
                WaveStep(1000, 30, 30, 95, 95),
                WaveStep(400, 10, 10, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_sawtooth",
            name = "锯齿冲击",
            subtitle = "持续加速攀升骤停",
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1200, 30, 200, 15, 100),
                WaveStep(300, 30, 30, 0, 0),
            ),
        ),
        WaveformPreset(
            id = "builtin_massage",
            name = "渐进按摩",
            subtitle = "舒缓推拿揉捏循环",
            builtIn = true,
            steps = mutableListOf(
                WaveStep(1500, 15, 80, 30, 85),
                WaveStep(800, 80, 80, 85, 85),
                WaveStep(1500, 80, 15, 85, 30),
                WaveStep(400, 15, 15, 0, 0),
            ),
        ),
    )
}

object WaveformStore {
    private const val PREF_NAME = "boost_zap_waveforms"
    private const val KEY_CUSTOM = "custom_presets_json"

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
