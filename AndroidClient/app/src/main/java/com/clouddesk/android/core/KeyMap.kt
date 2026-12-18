package com.clouddesk.android.core

/**
 * Android `KeyEvent` key codes -> W3C UI-Events `code` strings (PROTOCOL.md section 5.2). Pure Kotlin: the Android key
 * codes are written as integer literals (they are stable `public static final int` constants of android.view.KeyEvent) so the
 * map can be unit-tested on the JVM. VERIFY: every literal below was written from memory of android.view.KeyEvent; the debug-build
 * self-check `ui/viewer/KeyMapSelfCheck.kt` compares a sample against the real constants at runtime.
 *
 * The set of codes this map can produce is tested to be a subset of the 117 codes in Shared/test-vectors/keys-windows.json
 * (the host's key table). Keys an Android KeyEvent cannot produce are listed in [UNREACHABLE_FROM_ANDROID].
 */
object KeyMap {
    private val table: Map<Int, String> = buildMap {
        // letters: KEYCODE_A = 29 .. KEYCODE_Z = 54
        for (i in 0 until 26) put(29 + i, "Key" + ('A' + i))
        // digits: KEYCODE_0 = 7 .. KEYCODE_9 = 16
        for (d in 0..9) put(7 + d, "Digit$d")

        put(19, "ArrowUp"); put(20, "ArrowDown"); put(21, "ArrowLeft"); put(22, "ArrowRight") // DPAD_*
        put(55, "Comma"); put(56, "Period")
        put(57, "AltLeft"); put(58, "AltRight")
        put(59, "ShiftLeft"); put(60, "ShiftRight")
        put(61, "Tab"); put(62, "Space"); put(66, "Enter")
        put(67, "Backspace")                       // KEYCODE_DEL is the backspace key
        put(68, "Backquote"); put(69, "Minus"); put(70, "Equal")
        put(71, "BracketLeft"); put(72, "BracketRight"); put(73, "Backslash")
        put(74, "Semicolon"); put(75, "Quote"); put(76, "Slash")
        put(82, "ContextMenu")                     // KEYCODE_MENU
        put(92, "PageUp"); put(93, "PageDown")
        put(111, "Escape")
        put(112, "Delete")                         // KEYCODE_FORWARD_DEL
        put(113, "ControlLeft"); put(114, "ControlRight")
        put(115, "CapsLock"); put(116, "ScrollLock")
        put(117, "MetaLeft"); put(118, "MetaRight")
        put(120, "PrintScreen")                    // KEYCODE_SYSRQ
        put(121, "Pause")                          // KEYCODE_BREAK
        put(122, "Home"); put(123, "End")          // KEYCODE_MOVE_HOME / MOVE_END
        put(124, "Insert")
        for (f in 1..12) put(130 + f, "F$f")       // KEYCODE_F1 = 131 .. F12 = 142
        put(143, "NumLock")
        for (n in 0..9) put(144 + n, "Numpad$n")   // KEYCODE_NUMPAD_0 = 144 .. 9 = 153
        put(154, "NumpadDivide"); put(155, "NumpadMultiply"); put(156, "NumpadSubtract"); put(157, "NumpadAdd")
        put(158, "NumpadDecimal")                  // KEYCODE_NUMPAD_DOT
        put(160, "NumpadEnter")
    }

    /** Codes in the host's table that no Android key code maps to (documented, asserted by a test). */
    val UNREACHABLE_FROM_ANDROID: Set<String> =
        (13..24).map { "F$it" }.toSet() + "IntlBackslash"

    /** The W3C code for an Android key code, or null for keys that must not be forwarded (Back, Home, volume, ...). */
    fun codeFor(androidKeyCode: Int): String? = table[androidKeyCode]

    /** Every code this map can produce. */
    val allCodes: Set<String> = table.values.toSet()

    /** True for every code the host's key table accepts (the codes in [allCodes] plus [UNREACHABLE_FROM_ANDROID]). */
    fun isKnownCode(code: String): Boolean = code in allCodes || code in UNREACHABLE_FROM_ANDROID

    /** Android key codes for the sample used by the debug self-check: (literal here, name of the KeyEvent constant). */
    val SELF_CHECK_SAMPLE: List<Pair<Int, String>> = listOf(
        29 to "KEYCODE_A", 54 to "KEYCODE_Z", 7 to "KEYCODE_0", 16 to "KEYCODE_9", 19 to "KEYCODE_DPAD_UP",
        61 to "KEYCODE_TAB", 62 to "KEYCODE_SPACE", 66 to "KEYCODE_ENTER", 67 to "KEYCODE_DEL", 111 to "KEYCODE_ESCAPE",
        112 to "KEYCODE_FORWARD_DEL", 113 to "KEYCODE_CTRL_LEFT", 117 to "KEYCODE_META_LEFT", 122 to "KEYCODE_MOVE_HOME",
        131 to "KEYCODE_F1", 142 to "KEYCODE_F12", 144 to "KEYCODE_NUMPAD_0", 160 to "KEYCODE_NUMPAD_ENTER",
        92 to "KEYCODE_PAGE_UP", 93 to "KEYCODE_PAGE_DOWN", 124 to "KEYCODE_INSERT", 57 to "KEYCODE_ALT_LEFT", 59 to "KEYCODE_SHIFT_LEFT",
    )

    /** Keys offered by the special-keys bar (UI), all of which exist in the host's table. */
    val SPECIAL_BAR_CODES: List<String> =
        listOf("Escape", "Tab", "ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "Delete", "Home", "End", "PageUp", "PageDown") +
            (1..12).map { "F$it" }

    // ---------------------------------------------------------------- characters (US layout assumption)

    /** A key plus whether Shift is needed to type the character on a US-layout keyboard. */
    data class Chord(val code: String, val shift: Boolean)

    private val unshifted: Map<Char, String> = buildMap {
        for (c in 'a'..'z') put(c, "Key" + c.uppercaseChar())
        for (d in '0'..'9') put(d, "Digit$d")
        put(' ', "Space"); put('-', "Minus"); put('=', "Equal"); put('[', "BracketLeft"); put(']', "BracketRight")
        put('\\', "Backslash"); put(';', "Semicolon"); put('\'', "Quote"); put('`', "Backquote")
        put(',', "Comma"); put('.', "Period"); put('/', "Slash")
        put('\n', "Enter"); put('\t', "Tab")
    }

    private val shifted: Map<Char, String> = mapOf(
        '!' to "Digit1", '@' to "Digit2", '#' to "Digit3", '$' to "Digit4", '%' to "Digit5", '^' to "Digit6",
        '&' to "Digit7", '*' to "Digit8", '(' to "Digit9", ')' to "Digit0",
        '_' to "Minus", '+' to "Equal", '{' to "BracketLeft", '}' to "BracketRight", '|' to "Backslash",
        ':' to "Semicolon", '"' to "Quote", '~' to "Backquote", '<' to "Comma", '>' to "Period", '?' to "Slash",
    )

    /**
     * The physical key that types [c] on a US keyboard, or null for characters outside ASCII (those are sent as `text`).
     * Only used when a modifier (Ctrl/Alt/Win) is latched, where the host needs a real key, not Unicode text. The host's
     * own keyboard layout decides what a key produces, so this is exact only for US-layout hosts.
     */
    fun chordForChar(c: Char): Chord? {
        unshifted[c]?.let { return Chord(it, false) }
        if (c in 'A'..'Z') return Chord("Key$c", true)
        shifted[c]?.let { return Chord(it, true) }
        return null
    }
}
