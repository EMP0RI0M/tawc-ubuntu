package me.phie.tawc.install

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import me.phie.tawc.R
import me.phie.tawc.ops.OperationStage
import me.phie.tawc.ops.OperationsRegistry
import me.phie.tawc.ui.tawcCard
import me.phie.tawc.ui.tonalButton
import me.phie.tawc.ui.verticalLp

/**
 * Circular-ring Ubuntu 24.04 LTS installation progress view with a collapsible
 * "Show running process" live log card and Cancel button.
 */
internal class UbuntuInstallProgressView(
    private val activity: AppCompatActivity,
    private val opId: String,
    private val onCancel: () -> Unit,
) {
    private val pad = (16 * activity.resources.displayMetrics.density).toInt()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val ringView = CircularProgressRingView(activity)
    private val pctText = TextView(activity).apply {
        text = "0%"
        textSize = 36f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
    }
    private val stageTitle = TextView(activity).apply {
        text = "Preparing Ubuntu 24.04 LTS…"
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
    }
    private val stageSubtitle = TextView(activity).apply {
        text = "Resolving & downloading rootfs"
        textSize = 13f
        alpha = 0.7f
        gravity = Gravity.CENTER
    }
    private val logText = TextView(activity).apply {
        typeface = Typeface.MONOSPACE
        textSize = 11f
        setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
    }
    private val logScroll = ScrollView(activity).apply {
        addView(logText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val logBuffer = StringBuilder()

    val view: LinearLayout

    init {
        view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        // Circular progress ring + centered percentage
        val ringBox = android.widget.FrameLayout(activity).apply {
            val ringSize = (220 * activity.resources.displayMetrics.density).toInt()
            addView(ringView, android.widget.FrameLayout.LayoutParams(ringSize, ringSize, Gravity.CENTER))
            val centerCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addView(pctText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                addView(TextView(activity).apply {
                    text = "Installing Ubuntu\n24.04 LTS"
                    textSize = 13f
                    alpha = 0.75f
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            addView(centerCol, android.widget.FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        }
        view.addView(ringBox, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))
        view.addView(stageTitle, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 4))
        view.addView(stageSubtitle, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad))

        // Collapsible "Show running process" card
        var expanded = true
        val logCard = activity.tawcCard().apply {
            val inner = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
            }
            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(activity).apply {
                    text = "▼  Show running process"
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(TextView(activity).apply {
                    text = "● Running"
                    textSize = 12f
                    setTextColor(activity.getColor(R.color.tawc_accent))
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                setOnClickListener {
                    expanded = !expanded
                    logScroll.visibility = if (expanded) View.VISIBLE else View.GONE
                }
            }
            inner.addView(header, verticalLp(MATCH_PARENT, WRAP_CONTENT, pad / 2))
            val logHeight = (150 * activity.resources.displayMetrics.density).toInt()
            inner.addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, logHeight))
            addView(inner)
        }
        view.addView(logCard, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { bottomMargin = pad })

        view.addView(activity.tonalButton(activity.getString(android.R.string.cancel)) {
            onCancel()
        }, verticalLp(MATCH_PARENT, WRAP_CONTENT))

        observeOperation()
    }

    private fun observeOperation() {
        scope.launch {
            OperationsRegistry.ops.collectLatest { ops ->
                val op = ops[opId] ?: return@collectLatest
                launch {
                    op.progress.collectLatest { p ->
                        val pct = when (p.stage) {
                            OperationStage.IDLE -> 5
                            OperationStage.RUNNING -> 64
                            OperationStage.DONE -> 100
                            OperationStage.FAILED -> 0
                        }
                        ringView.progress = pct / 100f
                        pctText.text = "$pct%"
                        if (p.message.isNotBlank()) stageTitle.text = p.message
                    }
                }
                launch {
                    op.log.collect { line ->
                        logBuffer.append(line).append('\n')
                        if (logBuffer.length > 8000) logBuffer.delete(0, logBuffer.length - 8000)
                        logText.text = logBuffer.toString()
                        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
                    }
                }
            }
        }
    }

    fun destroy() {
        scope.cancel()
    }

    private class CircularProgressRingView(context: Context) : View(context) {
        var progress: Float = 0.05f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidate()
            }

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 14f
            color = 0x33FFFFFF
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 14f
            strokeCap = Paint.Cap.ROUND
            color = context.getColor(R.color.tawc_accent)
        }
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val inset = 20f
            rect.set(inset, inset, width - inset, height - inset)
            canvas.drawArc(rect, 0f, 360f, false, trackPaint)
            canvas.drawArc(rect, -90f, 360f * progress, false, arcPaint)
        }
    }
}
