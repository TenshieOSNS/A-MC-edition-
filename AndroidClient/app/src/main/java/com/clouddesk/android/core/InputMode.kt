package com.clouddesk.android.core

/** How one-finger touches are interpreted in the remote viewer. */
enum class InputMode(val wire: String, val label: String, val hint: String) {
    DIRECT("direct", "Direct touch", "Tap where you want to click. Drag to drag."),
    TRACKPAD("trackpad", "Trackpad", "Drag anywhere to move the pointer. Tap to click."),
    ;

    companion object {
        fun fromWire(s: String?): InputMode = entries.firstOrNull { it.wire == s } ?: DIRECT
    }
}
