package com.landesk.client.input

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Customizable one-tap shortcut button rendered in the Left-Bottom Half-Height Liquid Glass Capsule
 * during remote control.
 *
 * Modifier bitmask strictly matches PC Host `Win32InputInjector.SendModifiers`:
 * - CTRL  = 0x01
 * - ALT   = 0x02
 * - SHIFT = 0x04
 * - WIN   = 0x08
 */
data class CustomShortcutItem(
    val id: String,
    val label: String,
    val modifiers: Int = 0,
    val vk: Int = 0,
    val shortcutName: String = "",
    val iconKey: String = "bolt" // "win" | "copy" | "paste" | "bolt"
) {
    fun describeCombo(): String {
        if (shortcutName.isNotBlank() && vk == 0) return shortcutName
        val parts = mutableListOf<String>()
        if ((modifiers and MOD_CTRL) != 0) parts.add("Ctrl")
        if ((modifiers and MOD_ALT) != 0) parts.add("Alt")
        if ((modifiers and MOD_SHIFT) != 0) parts.add("Shift")
        if ((modifiers and MOD_WIN) != 0) parts.add("Win")
        val keyLabel = vkToDisplayName(vk)
        if (keyLabel.isNotEmpty()) parts.add(keyLabel)
        return parts.joinToString("+").ifEmpty { label }
    }

    companion object {
        const val MOD_CTRL = 0x01
        const val MOD_ALT = 0x02
        const val MOD_SHIFT = 0x04
        const val MOD_WIN = 0x08

        fun vkToDisplayName(vk: Int): String = when {
            vk in 0x41..0x5A -> ('A' + (vk - 0x41)).toString()
            vk in 0x30..0x39 -> ('0' + (vk - 0x30)).toString()
            vk in 0x70..0x7B -> "F${vk - 0x70 + 1}"
            vk == HardwareInputMapper.VK_LWIN -> "Win"
            vk == HardwareInputMapper.VK_TAB -> "Tab"
            vk == HardwareInputMapper.VK_ESCAPE -> "Esc"
            vk == HardwareInputMapper.VK_RETURN -> "Enter"
            vk == HardwareInputMapper.VK_BACK -> "Back"
            vk == HardwareInputMapper.VK_DELETE -> "Del"
            vk == HardwareInputMapper.VK_SPACE -> "Space"
            vk == HardwareInputMapper.VK_SNAPSHOT -> "PrtSc"
            else -> if (vk != 0) "0x${vk.toString(16).uppercase()}" else ""
        }
    }
}

class CustomShortcutStore(context: Context) {
    private val prefs = context.getSharedPreferences("landesk_custom_shortcuts_v53", Context.MODE_PRIVATE)

    fun load(): List<CustomShortcutItem> {
        val raw = prefs.getString(KEY_ITEMS, null) ?: return defaultItems()
        val parsed = deserializeItems(raw)
        return if (parsed.isEmpty()) defaultItems() else parsed
    }

    fun save(items: List<CustomShortcutItem>) {
        val trimmed = items.take(MAX_PINNED_ITEMS)
        prefs.edit().putString(KEY_ITEMS, serializeItems(trimmed)).apply()
    }

    fun resetToDefault(): List<CustomShortcutItem> {
        val defs = defaultItems()
        save(defs)
        return defs
    }

    companion object {
        private const val KEY_ITEMS = "pinned_items_json"
        const val MAX_PINNED_ITEMS = 4

        /**
         * Compact 3-button default so the left Liquid Glass capsule stays cleanly half the height
         * of the right Liquid Glass rail right beneath the telemetry HUD.
         */
        fun defaultItems(): List<CustomShortcutItem> = listOf(
            CustomShortcutItem("win", "Win", 0, HardwareInputMapper.VK_LWIN, "WIN_KEY", "win"),
            CustomShortcutItem("copy", "复制", CustomShortcutItem.MOD_CTRL, 0x43, "CTRL_C", "copy"),
            CustomShortcutItem("paste", "粘贴", CustomShortcutItem.MOD_CTRL, 0x56, "CTRL_V", "paste")
        )

        fun presetCatalog(): List<CustomShortcutItem> = listOf(
            CustomShortcutItem("win", "Win", 0, HardwareInputMapper.VK_LWIN, "WIN_KEY", "win"),
            CustomShortcutItem("copy", "复制", CustomShortcutItem.MOD_CTRL, 0x43, "CTRL_C", "copy"),
            CustomShortcutItem("paste", "粘贴", CustomShortcutItem.MOD_CTRL, 0x56, "CTRL_V", "paste"),
            CustomShortcutItem("undo", "撤销", CustomShortcutItem.MOD_CTRL, 0x5A, "CTRL_Z", "bolt"),
            CustomShortcutItem("select_all", "全选", CustomShortcutItem.MOD_CTRL, 0x41, "CTRL_A", "bolt"),
            CustomShortcutItem("save", "保存", CustomShortcutItem.MOD_CTRL, 0x53, "CTRL_S", "bolt"),
            CustomShortcutItem("alt_tab", "切窗", CustomShortcutItem.MOD_ALT, HardwareInputMapper.VK_TAB, "ALT_TAB", "bolt"),
            CustomShortcutItem("alt_f4", "关窗", CustomShortcutItem.MOD_ALT, HardwareInputMapper.VK_F4, "ALT_F4", "bolt"),
            CustomShortcutItem("screenshot", "截图", CustomShortcutItem.MOD_WIN or CustomShortcutItem.MOD_SHIFT, 0x53, "WIN_SHIFT_S", "bolt"),
            CustomShortcutItem("task_mgr", "任务", CustomShortcutItem.MOD_CTRL or CustomShortcutItem.MOD_SHIFT, HardwareInputMapper.VK_ESCAPE, "TASK_MGR", "bolt"),
            CustomShortcutItem("refresh", "刷新", 0, HardwareInputMapper.VK_F5, "", "bolt"),
            CustomShortcutItem("esc", "Esc", 0, HardwareInputMapper.VK_ESCAPE, "ESC", "bolt"),
            CustomShortcutItem("enter", "回车", 0, HardwareInputMapper.VK_RETURN, "ENTER", "bolt"),
            CustomShortcutItem("back", "退格", 0, HardwareInputMapper.VK_BACK, "BACKSPACE", "bolt"),
            CustomShortcutItem("del", "删除", 0, HardwareInputMapper.VK_DELETE, "DELETE", "bolt"),
            CustomShortcutItem("lock", "锁屏", 0, 0, "LOCK_PC", "bolt")
        )

        fun selectableKeys(): List<Pair<String, Int>> {
            val keys = mutableListOf<Pair<String, Int>>(
                "Win 键" to HardwareInputMapper.VK_LWIN,
                "Tab" to HardwareInputMapper.VK_TAB,
                "Esc" to HardwareInputMapper.VK_ESCAPE,
                "Enter (回车)" to HardwareInputMapper.VK_RETURN,
                "Space (空格)" to HardwareInputMapper.VK_SPACE,
                "Backspace (退格)" to HardwareInputMapper.VK_BACK,
                "Delete (删除)" to HardwareInputMapper.VK_DELETE,
                "PrtSc (截屏)" to HardwareInputMapper.VK_SNAPSHOT
            )
            for (c in 'A'..'Z') keys.add(c.toString() to (0x41 + (c - 'A')))
            for (f in 1..12) keys.add("F$f" to (HardwareInputMapper.VK_F1 + f - 1))
            return keys
        }

        fun serializeItems(items: List<CustomShortcutItem>): String {
            val arr = JSONArray()
            for (it in items) {
                arr.put(JSONObject().apply {
                    put("id", it.id)
                    put("label", it.label)
                    put("mods", it.modifiers)
                    put("vk", it.vk)
                    put("sc", it.shortcutName)
                    put("icon", it.iconKey)
                })
            }
            return arr.toString()
        }

        fun deserializeItems(raw: String): List<CustomShortcutItem> {
            return try {
                val arr = JSONArray(raw)
                val out = mutableListOf<CustomShortcutItem>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val label = o.optString("label", "").trim()
                    if (label.isEmpty()) continue
                    out.add(
                        CustomShortcutItem(
                            id = o.optString("id", "custom_$i"),
                            label = label.take(6),
                            modifiers = o.optInt("mods", 0) and 0x0F,
                            vk = o.optInt("vk", 0),
                            shortcutName = o.optString("sc", ""),
                            iconKey = o.optString("icon", "bolt")
                        )
                    )
                }
                out.take(MAX_PINNED_ITEMS)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
