package com.minitv.live.data

enum class ThemeColor(val id: String, val label: String, val hex: String) {
    DEFAULT("default", "默认", "#96C5FF"),
    BLUE("blue", "海洋蓝", "#69B7FF"),
    GREEN("green", "翡翠绿", "#6DDDB1"),
    PURPLE("purple", "薰衣草紫", "#C4A7FF"),
    ORANGE("orange", "珊瑚橙", "#FFAD8A");

    companion object {
        fun fromId(id: String?): ThemeColor? = entries.firstOrNull { it.id == id }
    }
}
