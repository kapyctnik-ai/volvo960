package com.volvo960.obdctl.ui.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.volvo960.obdctl.data.VehicleState
import com.volvo960.obdctl.prefs.AppPrefs
import com.volvo960.obdctl.ui.dash.DashActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * A small window over every other app with speed, rpm, gear and coolant, for
 * when the dashboard is behind a map. The car's own cluster is dark at night,
 * so without this the driver has no speed at all once they switch away.
 *
 * Shown only while the dashboard is in the background and the link to the car
 * is up; tap it to bring the dashboard back, drag it anywhere. It needs the
 * "display over other apps" permission, which only the system settings screen
 * can grant.
 */
class SpeedOverlay(
    private val context: Context,
    private val prefs: AppPrefs,
    private val vehicle: StateFlow<VehicleState>,
    private val scope: CoroutineScope,
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: View? = null
    private var speedText: TextView? = null
    private var detailText: TextView? = null
    private var job: Job? = null

    val isShown: Boolean get() = root != null

    fun canShow(): Boolean = Settings.canDrawOverlays(context)

    /** Must run on the main thread. */
    fun setShown(show: Boolean) {
        if (show && root == null && canShow()) attach()
        else if (!show && root != null) detach()
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics)

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun attach() {
        val speed = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        val detail = TextView(context).apply {
            setTextColor(Color.rgb(0xCC, 0xCC, 0xCC))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(10f).toInt()
            setPadding(pad, dp(6f).toInt(), pad, dp(6f).toInt())
            background = GradientDrawable().apply {
                setColor(Color.argb(0xD9, 0x10, 0x10, 0x10))
                cornerRadius = dp(14f)
                setStroke(dp(1f).toInt(), Color.argb(0x66, 0xFF, 0xFF, 0xFF))
            }
            addView(speed)
            addView(detail)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.overlayX.takeIf { it >= 0 } ?: dp(12f).toInt()
            y = prefs.overlayY.takeIf { it >= 0 } ?: dp(120f).toInt()
        }

        // Drag moves it; a touch that barely moved is a tap and opens the dashboard.
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        box.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > dp(6f) || abs(dy) > dp(6f)) moved = true
                    if (moved) {
                        lp.x = (startX + dx).toInt().coerceAtLeast(0)
                        lp.y = (startY + dy).toInt().coerceAtLeast(0)
                        runCatching { wm.updateViewLayout(v, lp) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        prefs.overlayX = lp.x; prefs.overlayY = lp.y
                    } else {
                        context.startActivity(
                            Intent(context, DashActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        )
                    }
                }
            }
            true
        }

        runCatching { wm.addView(box, lp) }.onFailure { return }
        root = box; speedText = speed; detailText = detail
        job = scope.launch(Dispatchers.Main) { vehicle.collect { render(it) } }
    }

    @SuppressLint("SetTextI18n")
    private fun render(s: VehicleState) {
        speedText?.text = s.speedKmh?.toString() ?: "—"
        val rpm = s.rpm?.toString() ?: "—"
        val gear = s.gear ?: "—"
        val temp = s.coolantTempC?.let { "$it°" } ?: "—"
        detailText?.text = "$rpm  $gear  $temp"
        // Coolant this hot on a 960 means stop soon: make it impossible to miss.
        detailText?.setTextColor(
            if ((s.coolantTempC ?: 0) >= 105) Color.rgb(0xFF, 0x55, 0x44) else Color.rgb(0xCC, 0xCC, 0xCC),
        )
    }

    private fun detach() {
        job?.cancel(); job = null
        root?.let { runCatching { wm.removeView(it) } }
        root = null; speedText = null; detailText = null
    }
}
