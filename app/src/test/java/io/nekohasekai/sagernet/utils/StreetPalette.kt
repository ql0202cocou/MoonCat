package io.nekohasekai.sagernet.utils

/** 晴日街角的设计色。活动和对话框共享同一份颜色，夜间只生成一份墨夜黑。 */
internal object StreetPalette {
    private data class Sky(
        val top: Int, val end: Int, val orb: Int,
        val hills: Int, val ridge: Int, val roof: Int, val house: Int, val train: Int,
        val stroke: Int, val haze: Int, val windows: Int = stroke, val light: Int = 0xFEF6E6,
    )

    private data class Page(
        val paper: Int, val card: Int, val ink: Int, val sub: Int, val dock: Int,
        val accent: Int, val readable: Int, val selected: Int, val outline: Int,
    )

    private data class Panel(
        val background: Int, val power: Int, val onPower: Int = 0xFFFDF7,
        val text: Int? = null, val detail: Int? = null, val lamp: Int = 0x196553,
    )

    private data class Palette(
        val name: String, val id: Int, val sky: Sky, val page: Page, val panel: Panel,
        val topInk: Int = page.ink, val onAccent: Int = 0xFFFDF4, val moon: Boolean = false,
    )

    private val day = listOf(
        Palette("Sea", 101,
            Sky(0xC6E7FA, 0xEAF7FA, 0xFFB64D, 0x7EB4CE, 0x5198BB, 0x5987A8, 0xE6F8FE, 0x338EAB, 0x244C67, 0xEDF8FB),
            Page(0xEFF4F6, 0xFFFEFA, 0x18384F, 0x526B7B, 0xFBFDFC, 0x307FA7, 0x244C67, 0xDBF0FA, 0x8FBFDA),
            Panel(0xDEF0F7, 0x215979)),
        Palette("Sakura", 102,
            Sky(0xFFD3E3, 0xFFF4F7, 0xFFB476, 0xEC9BB8, 0xDA477A, 0xB56B89, 0xFFE5ED, 0xFF6699, 0x633F54, 0xFFF6F9),
            Page(0xF9F5F7, 0xFFFEFF, 0x3C2935, 0x705664, 0xFFFBFD, 0xFF6699, 0xAE2355, 0xFFECF1, 0xFF99BD),
            Panel(0xFFE3EE, 0xFF6699, 0x3B1225), onAccent = 0x3B1225),
        Palette("Tea", 103,
            Sky(0xD7EACB, 0xF7F8DF, 0xF6AD50, 0xB0C985, 0x719765, 0x648675, 0xF4F3CF, 0x749651, 0x335345, 0xF8F9E4),
            Page(0xF0F3E9, 0xFFFEF7, 0x243E33, 0x556953, 0xFCFDF5, 0x477E5B, 0x335345, 0xE2F0D6, 0x97B58A),
            Panel(0xE1EDD5, 0x346147)),
        Palette("Sunset", 104,
            Sky(0xFFC09F, 0xFFF0CB, 0xFF8541, 0xCB8A70, 0xA26356, 0xA86248, 0xFBD0A3, 0xD16A41, 0x664237, 0xFFF0CA, 0xFFF7B5, 0xFFE68F),
            Page(0xF8F2E8, 0xFFFCF6, 0x48332D, 0x755D50, 0xFFF9F0, 0xC25C27, 0x664237, 0xFFE6C8, 0xE7AB79),
            Panel(0xFFE6C8, 0xA24628)),
        Palette("Moon", 105,
            Sky(0x52547D, 0x726994, 0xFFE093, 0x655F89, 0x53527A, 0x524F77, 0x726C96, 0xA08FC1, 0xFFECD5, 0, 0xFFDF85, 0xFFE295),
            Page(0xF5F4FA, 0xFFFCFF, 0x322F51, 0x645E80, 0xFCFAFF, 0x8875B4, 0x51497B, 0xF1EDFB, 0xC3B2DF),
            Panel(0x625F84, 0xFFE49E, 0x3E355C, 0xFFF9EE, 0xEEECFA, 0x90E4BE), 0xFFFAF3, moon = true),
        Palette("Amber", 106,
            Sky(0xFFFDF6, 0xFFFDF6, 0xFFBF46, 0xDFD6B8, 0xCEC39E, 0x92856C, 0xFFF9E7, 0x688C84, 0x324356, 0xFFFDF6),
            Page(0xF4F4EF, 0xFFFEFA, 0x233044, 0x666878, 0xFFFDF6, 0xFFBF46, 0x704B0C, 0xFFF9E7, 0xDFBD73),
            Panel(0xFFFEFA, 0x2E3851, lamp = 0x216C61), onAccent = 0x2D3044),
    )
    private val night = Palette("Ink", 107,
        Sky(0x151619, 0x191B20, 0xFFD178, 0x30323B, 0x383A45, 0x41434E, 0x1C1D22, 0x595C66, 0xC5C6CE, 0, 0xFFD178, 0xFFDA87),
        Page(0x111214, 0x202125, 0xF1F0EB, 0xB9BAC2, 0x17181B, 0xFFC456, 0xFFC456, 0x302A20, 0x93723E),
        Panel(0x26272B, 0xFFC456, 0x17140E, 0xFAF8F2, 0xC6C6CD, 0x81D7AF), 0xF7F4EB, 0x1B1914, true)

    private fun Palette.items(dark: Boolean): Map<String, Int> {
        // 对话框、编辑器等沿用 Material 角色；品牌色和可读文字色分开。
        val seed = page.accent or 0xFF000000.toInt()
        val spec = M3Palette.Spec(name, name, seed, seed, seed, seed, seed)
        val base = M3Palette.colors(spec, dark).toMap()
        return M3Palette.styleItems().associate { (attr, role) -> attr to base.getValue(role) } + mapOf(
            "appBarColor" to sky.top, "colorPrimaryContainer" to sky.top, "colorOnPrimaryContainer" to topInk,
            "android:colorBackground" to page.paper, "colorOnBackground" to page.ink,
            "colorSurface" to if (dark) page.paper else page.card, "colorOnSurface" to page.ink,
            "colorOnSurfaceVariant" to page.sub, "colorSurfaceContainerLowest" to if (dark) page.paper else page.card,
            "colorSurfaceContainerLow" to if (dark) page.card else page.paper,
            "colorSurfaceContainer" to if (dark) panel.background else page.selected,
            "colorSurfaceContainerHigh" to if (dark) page.selected else page.paper,
            "colorSecondaryContainer" to page.selected, "colorOnSecondaryContainer" to page.readable,
            "fabColorBackground" to panel.power, "fabColorForeground" to panel.onPower,
            "streetSkyEnd" to sky.end, "streetAccent" to page.accent, "streetOnAccent" to onAccent,
            "streetAccentText" to page.readable, "streetTabLine" to if (moon) sky.orb else page.accent,
            "streetSelectionOutline" to page.outline, "streetPanel" to panel.background,
            "streetOnPanel" to (panel.text ?: page.ink), "streetPanelDetail" to (panel.detail ?: page.sub),
            "streetOnline" to panel.lamp, "streetDock" to page.dock, "streetScenery" to sky.stroke,
            "streetGood" to if (dark) 0x85D6AE else 0x196553,
            "streetSlow" to if (dark) 0xE6B675 else 0x895314,
            "streetError" to if (dark) 0xFF998B else 0xAD4338,
            "streetSun" to if (moon) 0 else sky.orb, "streetOrb" to sky.orb, "streetHills" to sky.hills,
            "streetRidge" to sky.ridge, "streetRoof" to sky.roof, "streetHouse" to sky.house,
            "streetWindows" to sky.windows, "streetTrain" to sky.train, "streetHaze" to sky.haze,
            "streetLight" to sky.light,
        )
    }

    fun xml(dark: Boolean): String = buildString {
        appendLine("""<?xml version="1.0" encoding="utf-8"?>""")
        appendLine("<!-- 由 M3Palette.kt 和 StreetPalette.kt 生成，勿手改 -->")
        appendLine("<resources>")
        val parents = listOf("Theme.SagerNet", "Theme.SagerNet.Dialog")
        if (dark) for (parent in parents) for (light in day) {
            appendLine("""    <style name="$parent.Street${light.name}" parent="$parent.StreetInk" />""")
        }
        if (!dark) for (p in day + night) {
            val colors = p.items(p === night)
            val names = colors.entries.filter { it.value != 0 }.distinctBy { it.value and 0xFFFFFF }
                .associate { (key, color) -> (color and 0xFFFFFF) to key.substringAfter(':').lowercase() }
            fun resource(color: Int) = "street_${p.name.lowercase()}_${names.getValue(color and 0xFFFFFF)}"
            for (color in names.keys) {
                appendLine("""    <color name="${resource(color)}">${M3Palette.hex(color)}</color>""")
            }
            if (p !== night) appendLine("""    <color name="swatch_${p.name.lowercase()}">${M3Palette.hex(p.page.accent)}</color>""")
            for (parent in parents) {
                appendLine("""    <style name="$parent.Street${p.name}" parent="$parent">""")
                appendLine("""        <item name="streetPaletteId">${p.id}</item>""")
                for ((attr, color) in colors) {
                    val value = if (color == 0) "@android:color/transparent" else "@color/${resource(color)}"
                    appendLine("""        <item name="$attr">$value</item>""")
                }
                appendLine("    </style>")
            }
        }
        appendLine("</resources>")
    }
}
