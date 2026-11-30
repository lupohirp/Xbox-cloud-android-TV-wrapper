package com.example.xboxtv.stream

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.max

/**
 * Converts Android gamepad KeyEvents/MotionEvents into a [GamepadFrame].
 * TV remotes that advertise SOURCE_GAMEPAD (e.g. "SONY TV VRC 001") are ignored.
 */
class GamepadInput(
    /** Stadia/Xbox button pressed (the activity decides: Xbox guide or, on double tap, settings). */
    private val onGuideButton: () -> Unit,
    /** Stadia Assistant/Capture buttons: open the app's streaming settings. */
    private val onSettingsButton: () -> Unit,
    private val onChange: (GamepadFrame) -> Unit,
) {

    private var frame = GamepadFrame()
    private var hatUp = false; private var hatDown = false; private var hatLeft = false; private var hatRight = false
    private var keyUp = false; private var keyDown = false; private var keyLeft = false; private var keyRight = false

    fun isGamepad(device: InputDevice?): Boolean {
        if (device == null) return false
        val s = device.sources
        val pad = (s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (!pad) return false
        val name = device.name.lowercase()
        if (REMOTE_RE.containsMatchIn(name)) return false
        // Real controllers expose at least one stick.
        return device.getMotionRange(MotionEvent.AXIS_X) != null || device.getMotionRange(MotionEvent.AXIS_Z) != null
    }

    /** @return true if consumed. */
    fun onKey(event: KeyEvent): Boolean {
        if (!isGamepad(event.device)) return false
        val down = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return true
        }
        val f = frame
        frame = when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> f.copy(a = down)
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> f.copy(b = down)
            KeyEvent.KEYCODE_BUTTON_X -> f.copy(x = down)
            KeyEvent.KEYCODE_BUTTON_Y -> f.copy(y = down)
            KeyEvent.KEYCODE_BUTTON_L1 -> f.copy(leftShoulder = down)
            KeyEvent.KEYCODE_BUTTON_R1 -> f.copy(rightShoulder = down)
            KeyEvent.KEYCODE_BUTTON_L2 -> f.copy(leftTrigger = if (down) 1f else 0f)
            KeyEvent.KEYCODE_BUTTON_R2 -> f.copy(rightTrigger = if (down) 1f else 0f)
            KeyEvent.KEYCODE_BUTTON_THUMBL -> f.copy(leftThumb = down)
            KeyEvent.KEYCODE_BUTTON_THUMBR -> f.copy(rightThumb = down)
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> f.copy(menu = down)
            KeyEvent.KEYCODE_BUTTON_SELECT -> f.copy(view = down)
            KeyEvent.KEYCODE_BUTTON_MODE -> {
                if (down && event.repeatCount == 0) onGuideButton()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> { keyUp = down; dpad(f) }
            KeyEvent.KEYCODE_DPAD_DOWN -> { keyDown = down; dpad(f) }
            KeyEvent.KEYCODE_DPAD_LEFT -> { keyLeft = down; dpad(f) }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { keyRight = down; dpad(f) }
            else -> {
                // Stadia extra keys arrive with BTN_TRIGGER_HAPPY* scancodes:
                //   704/705 = Assistant/Capture -> streaming settings
                //   706/707 = digital L2/R2 (the analog axes already drive the triggers) -> ignore
                if (down && event.repeatCount == 0 && event.scanCode in SETTINGS_SCANCODES) onSettingsButton()
                return true
            }
        }
        if (frame != f) onChange(frame)
        return true
    }

    fun onMotion(event: MotionEvent): Boolean {
        if (!isGamepad(event.device)) return false
        if (event.action != MotionEvent.ACTION_MOVE) return true
        val dev = event.device
        fun axis(a: Int): Float {
            val range = dev.getMotionRange(a, event.source) ?: return 0f
            val v = event.getAxisValue(a)
            val flat = max(range.flat, DEADZONE)
            return if (abs(v) <= flat) 0f else v
        }
        hatLeft = event.getAxisValue(MotionEvent.AXIS_HAT_X) < -0.5f
        hatRight = event.getAxisValue(MotionEvent.AXIS_HAT_X) > 0.5f
        hatUp = event.getAxisValue(MotionEvent.AXIS_HAT_Y) < -0.5f
        hatDown = event.getAxisValue(MotionEvent.AXIS_HAT_Y) > 0.5f
        val lt = max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
        val rt = max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
        val f = frame
        frame = dpad(f).copy(
            leftX = axis(MotionEvent.AXIS_X),
            leftY = axis(MotionEvent.AXIS_Y),
            rightX = axis(MotionEvent.AXIS_Z),
            rightY = axis(MotionEvent.AXIS_RZ),
            leftTrigger = lt.coerceIn(0f, 1f),
            rightTrigger = rt.coerceIn(0f, 1f),
        )
        if (frame != f) onChange(frame)
        return true
    }

    fun reset() {
        frame = GamepadFrame()
        onChange(frame)
    }

    private fun dpad(f: GamepadFrame) = f.copy(
        dpadUp = hatUp || keyUp, dpadDown = hatDown || keyDown,
        dpadLeft = hatLeft || keyLeft, dpadRight = hatRight || keyRight,
    )

    companion object {
        private const val DEADZONE = 0.08f
        private val SETTINGS_SCANCODES = setOf(0x2c0, 0x2c1) // BTN_TRIGGER_HAPPY1/2
        private val REMOTE_RE = Regex("remote|\\bvrc\\b|\\btv\\b|\\bir\\b|consumer control|keyboard")
    }
}
