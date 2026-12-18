package com.clouddesk.android.core

enum class Modifier(val code: String, val label: String) {
    CTRL("ControlLeft", "Ctrl"),
    ALT("AltLeft", "Alt"),
    SHIFT("ShiftLeft", "Shift"),
    WIN("MetaLeft", "Win"),
}

enum class LatchState { OFF, ONCE, LOCKED }

data class KeyAction(val code: String, val down: Boolean)

/**
 * Sticky modifiers for the on-screen special-keys bar. Tapping a modifier cycles OFF -> ONCE -> LOCKED -> OFF.
 * ONCE is consumed by the next key or click; LOCKED stays until tapped again.
 *
 * Safety design: the modifier key-DOWN events are only generated at the moment of the next action ([begin]) and the matching
 * key-UP events right after it ([end]). A latched modifier is therefore never physically held down on the PC while the user
 * hesitates, so a dropped connection cannot leave Ctrl/Alt/Win stuck. (The host also releases all held keys on session end.)
 */
class ModifierLatch {
    private val states = HashMap<Modifier, LatchState>()

    fun state(m: Modifier): LatchState = states[m] ?: LatchState.OFF

    fun tap(m: Modifier): LatchState {
        val next = when (state(m)) {
            LatchState.OFF -> LatchState.ONCE
            LatchState.ONCE -> LatchState.LOCKED
            LatchState.LOCKED -> LatchState.OFF
        }
        if (next == LatchState.OFF) states.remove(m) else states[m] = next
        return next
    }

    fun active(): List<Modifier> = Modifier.entries.filter { state(it) != LatchState.OFF }

    /** Key-down events for the active modifiers (call right before the action they modify). */
    fun begin(): List<KeyAction> = active().map { KeyAction(it.code, true) }

    /** Key-up events (reverse order) right after the action; consumes every ONCE latch. */
    fun end(): List<KeyAction> {
        val ups = active().reversed().map { KeyAction(it.code, false) }
        for (m in Modifier.entries) if (state(m) == LatchState.ONCE) states.remove(m)
        return ups
    }

    /**
     * Full key chord: modifiers down, key down, key up, modifiers up. [extraShift] adds Shift for a character that needs it
     * (see KeyMap.chordForChar) unless Shift is already one of the active modifiers.
     */
    fun chord(code: String, extraShift: Boolean = false): List<KeyAction> {
        val out = ArrayList<KeyAction>()
        val needShift = extraShift && state(Modifier.SHIFT) == LatchState.OFF
        out.addAll(begin())
        if (needShift) out.add(KeyAction(Modifier.SHIFT.code, true))
        out.add(KeyAction(code, true))
        out.add(KeyAction(code, false))
        if (needShift) out.add(KeyAction(Modifier.SHIFT.code, false))
        out.addAll(end())
        return out
    }

    fun clear() {
        states.clear()
    }
}
