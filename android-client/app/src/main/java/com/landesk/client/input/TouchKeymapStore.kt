package com.landesk.client.input

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class TouchKeymapControlType {
    WASD_STICK,
    KEY_BUTTON,
    MOUSE_BUTTON
}

data class TouchKeymapControl(
    val id: String,
    val type: TouchKeymapControlType,
    val label: String,
    val xNorm: Float,        // 0.04 .. 0.96
    val yNorm: Float,        // 0.06 .. 0.94
    val sizeDp: Int = 56,    // 44 .. 140
    val vk: Int = 0,
    val modifiers: Int = 0,
    val mouseButton: Int = 1, // 1=Left, 2=Right, 3=Middle
    val outerSprint: Boolean = true // for WASD_STICK: push outer rim to hold Shift
)

data class TouchKeymapProfile(
    val id: String,
    val name: String,
    val controls: List<TouchKeymapControl>
)

/**
 * Persistent storage & built-in preset catalog for v6.0.0 On-Screen Touch Key Mapping (按键映射).
 * Supports multi-profile CRUD, custom editable button names, drag coordinates, and sizes.
 */
class TouchKeymapStore(context: Context) {
    private val prefs = context.getSharedPreferences("landesk_touch_keymap_v6", Context.MODE_PRIVATE)

    fun loadProfiles(): MutableList<TouchKeymapProfile> {
        val raw = prefs.getString(KEY_PROFILES, null)
        if (raw.isNullOrBlank()) return defaultProfiles().toMutableList()
        val parsed = deserializeProfiles(raw)
        return if (parsed.isEmpty()) defaultProfiles().toMutableList() else parsed.toMutableList()
    }

    fun saveProfiles(profiles: List<TouchKeymapProfile>) {
        val safe = if (profiles.isEmpty()) defaultProfiles() else profiles
        prefs.edit().putString(KEY_PROFILES, serializeProfiles(safe)).commit()
    }

    fun getProfile(profileId: String): TouchKeymapProfile {
        val all = loadProfiles()
        return all.firstOrNull { it.id == profileId } ?: all.first()
    }

    fun upsertProfile(profile: TouchKeymapProfile) {
        val all = loadProfiles()
        val idx = all.indexOfFirst { it.id == profile.id }
        if (idx >= 0) all[idx] = profile else all.add(profile)
        saveProfiles(all)
    }

    fun deleteProfile(profileId: String): List<TouchKeymapProfile> {
        val all = loadProfiles()
        if (all.size <= 1) return all
        all.removeAll { it.id == profileId }
        saveProfiles(all)
        return all
    }

    fun resetProfileToDefault(profileId: String): TouchKeymapProfile {
        val def = defaultProfiles().firstOrNull { it.id == profileId } ?: defaultFpsProfile().copy(id = profileId)
        upsertProfile(def)
        return def
    }

    companion object {
        private const val KEY_PROFILES = "keymap_profiles_json_v1"

        fun defaultFpsProfile(): TouchKeymapProfile = TouchKeymapProfile(
            id = "fps_default",
            name = "FPS 射击预设",
            controls = listOf(
                TouchKeymapControl("wasd", TouchKeymapControlType.WASD_STICK, "移动", 0.14f, 0.72f, sizeDp = 122, outerSprint = true),
                TouchKeymapControl("fire", TouchKeymapControlType.MOUSE_BUTTON, "开火", 0.84f, 0.72f, sizeDp = 68, mouseButton = 1),
                TouchKeymapControl("aim", TouchKeymapControlType.MOUSE_BUTTON, "开镜", 0.90f, 0.50f, sizeDp = 56, mouseButton = 2),
                TouchKeymapControl("jump", TouchKeymapControlType.KEY_BUTTON, "跳跃", 0.76f, 0.83f, sizeDp = 52, vk = HardwareInputMapper.VK_SPACE),
                TouchKeymapControl("crouch", TouchKeymapControlType.KEY_BUTTON, "蹲下", 0.85f, 0.88f, sizeDp = 48, vk = 0x43), // C
                TouchKeymapControl("reload", TouchKeymapControlType.KEY_BUTTON, "换弹", 0.74f, 0.65f, sizeDp = 50, vk = 0x52), // R
                TouchKeymapControl("interact", TouchKeymapControlType.KEY_BUTTON, "交互", 0.66f, 0.76f, sizeDp = 48, vk = 0x46), // F
                TouchKeymapControl("bag", TouchKeymapControlType.KEY_BUTTON, "背包", 0.12f, 0.34f, sizeDp = 48, vk = HardwareInputMapper.VK_TAB),
                TouchKeymapControl("esc", TouchKeymapControlType.KEY_BUTTON, "菜单", 0.92f, 0.24f, sizeDp = 46, vk = HardwareInputMapper.VK_ESCAPE)
            )
        )

        fun defaultActionRpgProfile(): TouchKeymapProfile = TouchKeymapProfile(
            id = "rpg_default",
            name = "动作 RPG 预设",
            controls = listOf(
                TouchKeymapControl("wasd", TouchKeymapControlType.WASD_STICK, "移动", 0.14f, 0.72f, sizeDp = 122, outerSprint = true),
                TouchKeymapControl("atk", TouchKeymapControlType.MOUSE_BUTTON, "普攻", 0.84f, 0.74f, sizeDp = 66, mouseButton = 1),
                TouchKeymapControl("dodge", TouchKeymapControlType.MOUSE_BUTTON, "闪避", 0.91f, 0.55f, sizeDp = 56, mouseButton = 2),
                TouchKeymapControl("skill_e", TouchKeymapControlType.KEY_BUTTON, "战技 E", 0.74f, 0.76f, sizeDp = 52, vk = 0x45),
                TouchKeymapControl("skill_q", TouchKeymapControlType.KEY_BUTTON, "终结 Q", 0.76f, 0.56f, sizeDp = 52, vk = 0x51),
                TouchKeymapControl("jump", TouchKeymapControlType.KEY_BUTTON, "跳跃", 0.86f, 0.89f, sizeDp = 50, vk = HardwareInputMapper.VK_SPACE),
                TouchKeymapControl("interact", TouchKeymapControlType.KEY_BUTTON, "拾取 F", 0.65f, 0.68f, sizeDp = 48, vk = 0x46),
                TouchKeymapControl("map", TouchKeymapControlType.KEY_BUTTON, "地图 M", 0.14f, 0.30f, sizeDp = 48, vk = 0x4D)
            )
        )

        fun defaultMinimalProfile(): TouchKeymapProfile = TouchKeymapProfile(
            id = "custom_minimal",
            name = "极简自定义",
            controls = listOf(
                TouchKeymapControl("wasd", TouchKeymapControlType.WASD_STICK, "移动", 0.14f, 0.72f, sizeDp = 120, outerSprint = false),
                TouchKeymapControl("lmb", TouchKeymapControlType.MOUSE_BUTTON, "左键", 0.84f, 0.72f, sizeDp = 62, mouseButton = 1),
                TouchKeymapControl("rmb", TouchKeymapControlType.MOUSE_BUTTON, "右键", 0.84f, 0.50f, sizeDp = 56, mouseButton = 2),
                TouchKeymapControl("space", TouchKeymapControlType.KEY_BUTTON, "空格", 0.74f, 0.82f, sizeDp = 52, vk = HardwareInputMapper.VK_SPACE)
            )
        )

        fun defaultProfiles(): List<TouchKeymapProfile> = listOf(
            defaultFpsProfile(),
            defaultActionRpgProfile(),
            defaultMinimalProfile()
        )

        fun bindableKeyCatalog(): List<Pair<String, Int>> {
            val out = mutableListOf(
                "空格 Space" to HardwareInputMapper.VK_SPACE,
                "左 Shift (冲刺)" to HardwareInputMapper.VK_LSHIFT,
                "左 Ctrl (下蹲)" to HardwareInputMapper.VK_LCONTROL,
                "左 Alt (自由视角)" to HardwareInputMapper.VK_LMENU,
                "Tab (背包/计分)" to HardwareInputMapper.VK_TAB,
                "Esc (菜单)" to HardwareInputMapper.VK_ESCAPE,
                "Enter (回车)" to HardwareInputMapper.VK_RETURN
            )
            for (c in 'A'..'Z') out.add("按键 $c" to (0x41 + (c - 'A')))
            for (d in '1'..'9') out.add("数字 $d" to (0x30 + (d - '0')))
            out.add("数字 0" to 0x30)
            for (f in 1..12) out.add("F$f" to (HardwareInputMapper.VK_F1 + f - 1))
            return out
        }

        fun serializeProfiles(profiles: List<TouchKeymapProfile>): String {
            val arr = JSONArray()
            for (p in profiles) {
                val cArr = JSONArray()
                for (c in p.controls) {
                    cArr.put(JSONObject().apply {
                        put("id", c.id)
                        put("type", c.type.name)
                        put("label", c.label)
                        put("x", c.xNorm.toDouble())
                        put("y", c.yNorm.toDouble())
                        put("sz", c.sizeDp)
                        put("vk", c.vk)
                        put("mods", c.modifiers)
                        put("mb", c.mouseButton)
                        put("sprint", c.outerSprint)
                    })
                }
                arr.put(JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("controls", cArr)
                })
            }
            return arr.toString()
        }

        fun deserializeProfiles(raw: String): List<TouchKeymapProfile> {
            return try {
                val arr = JSONArray(raw)
                val list = mutableListOf<TouchKeymapProfile>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "profile_$i").ifBlank { "profile_$i" }
                    val name = o.optString("name", "自定义方案").ifBlank { "自定义方案" }
                    val cArr = o.optJSONArray("controls")
                    val controls = mutableListOf<TouchKeymapControl>()
                    if (cArr != null) {
                        for (j in 0 until cArr.length()) {
                            val co = cArr.optJSONObject(j) ?: continue
                            val type = TouchKeymapControlType.entries.firstOrNull { it.name == co.optString("type") }
                                ?: TouchKeymapControlType.KEY_BUTTON
                            controls.add(
                                TouchKeymapControl(
                                    id = co.optString("id", "btn_$j"),
                                    type = type,
                                    label = co.optString("label", "键").take(8),
                                    xNorm = co.optDouble("x", 0.5).toFloat().coerceIn(0.04f, 0.96f),
                                    yNorm = co.optDouble("y", 0.5).toFloat().coerceIn(0.06f, 0.94f),
                                    sizeDp = co.optInt("sz", 54).coerceIn(40, 148),
                                    vk = co.optInt("vk", 0),
                                    modifiers = co.optInt("mods", 0) and 0x0F,
                                    mouseButton = co.optInt("mb", 1).coerceIn(1, 3),
                                    outerSprint = co.optBoolean("sprint", true)
                                )
                            )
                        }
                    }
                    list.add(TouchKeymapProfile(id, name, controls))
                }
                list
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
