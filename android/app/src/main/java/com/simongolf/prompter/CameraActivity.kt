package com.simongolf.prompter

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 가로 촬영용: 같은 화면을 가로로 고정해서 연다 (manifest에서 sensorLandscape)
class CameraLandActivity : CameraActivity() {
    override val land = true
}

open class CameraActivity : ComponentActivity() {

    protected open val land = false
    private val sizeKey get() = if (land) "size_land" else "size"
    private val phKey get() = if (land) "ph_land" else "ph"
    private val dotPx get() = if (land) dp(46f) else dp(56f)
    private var displayListener: DisplayManager.DisplayListener? = null

    private lateinit var frame: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var prompter: FrameLayout
    private lateinit var text: TextView
    private lateinit var marker: View
    private lateinit var recBtn: FrameLayout
    private lateinit var recDot: View
    private lateinit var timeView: TextView
    private lateinit var countView: TextView
    private lateinit var speedView: TextView
    private lateinit var pauseBtn: Button

    private var provider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var front = true

    private var speed = 6
    private var sizeSp = 30
    private var phPct = 34
    private var y = 0f
    private var tx = 0f // 가로 촬영: 글씨를 가운데에서 옆으로 옮긴 거리 (화면 폭 기준 비율)
    private var playing = false
    private var lastNs = 0L
    private var recStart = 0L
    private var counting = false
    private var textH = 0
    private var chars = 0
    private var lastTake: File? = null
    private var review: FrameLayout? = null

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private var soundPool: SoundPool? = null
    private var popId = 0

    // vibrate + "pop" sound on button taps (sound is skipped while recording so it doesn't end up in the video)
    private fun feedback() {
        try {
            val vib: Vibrator? = if (Build.VERSION.SDK_INT >= 31)
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") (getSystemService(VIBRATOR_SERVICE) as Vibrator)
            if (Build.VERSION.SDK_INT >= 29) vib?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            else vib?.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
        if (recording == null && popId != 0) soundPool?.play(popId, 1f, 1f, 1, 0, 1f)
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == true) startCamera()
        else { Toast.makeText(this, "카메라 권한이 필요해요", Toast.LENGTH_LONG).show(); finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        speed = prefs.getInt("speed", SPEED_DEF)
        sizeSp = prefs.getInt(sizeKey, if (land) LAND_SIZE else 30)
        tx = if (land) prefs.getFloat("tx_land", 0f) else 0f
        phPct = prefs.getInt(phKey, if (land) LAND_PH else 34)
        if (land) {
            // 폰을 반대쪽으로 눕혀도 영상이 거꾸로 저장되지 않게 회전을 따라간다
            val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
            displayListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(id: Int) {}
                override fun onDisplayRemoved(id: Int) {}
                override fun onDisplayChanged(id: Int) {
                    if (recording == null) {
                        @Suppress("DEPRECATION") val r = windowManager.defaultDisplay.rotation
                        videoCapture?.targetRotation = r
                    }
                }
            }
            dm.registerDisplayListener(displayListener, null)
        }
        front = prefs.getBoolean("front", true)
        soundPool = SoundPool.Builder().setMaxStreams(2).setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
        popId = soundPool!!.load(this, R.raw.pop, 1)
        buildUi()
        val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (need.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) startCamera()
        else permLauncher.launch(need)
    }

    // ---------------- UI ----------------
    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        frame = FrameLayout(this)
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        frame.addView(previewView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        prompter = FrameLayout(this).apply { setBackgroundColor(0x99000000.toInt()); clipChildren = true }
        text = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = sizeSp.toFloat(); setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, if (land) 1.15f else 1.25f); setShadowLayer(6f, 0f, 2f, 0x99000000.toInt())
            setPadding(dp(20f), 0, dp(18f), 0)
            if (land) gravity = Gravity.CENTER_HORIZONTAL
            text = buildScript(prefs.getString("script", "") ?: "")
        }
        prompter.addView(text, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        marker = View(this).apply { background = GradientDrawable().apply { setColor(ACCENT); cornerRadius = dp(3f).toFloat() } }
        prompter.addView(marker, FrameLayout.LayoutParams(dp(6f), dp(26f)))
        frame.addView(prompter, FrameLayout.LayoutParams(MATCH_PARENT, 0))

        timeView = TextView(this).apply {
            text = "00:00"; setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, Typeface.BOLD)
            background = roundBg(0x80000000.toInt(), dp(16f).toFloat()); setPadding(dp(12f), dp(5f), dp(12f), dp(5f))
        }
        frame.addView(timeView, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END or (if (land) Gravity.BOTTOM else Gravity.TOP)))

        countView = TextView(this).apply {
            setTextColor(ACCENT); textSize = 110f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setShadowLayer(16f, 0f, 4f, Color.BLACK); visibility = View.GONE
        }
        frame.addView(countView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        root.addView(frame, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))

        // controls: 세로는 아래 한 줄, 가로는 오른쪽 세로 한 줄
        val bar = LinearLayout(this).apply {
            orientation = if (land) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            if (land) { setPadding(dp(8f), dp(10f), dp(12f), dp(10f)); setBackgroundColor(Color.BLACK) }
            else setPadding(dp(8f), dp(10f), dp(8f), dp(22f))
        }
        fun small(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label; textSize = 13f; setTextColor(Color.WHITE); isAllCaps = false; minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0; isSingleLine = true
            background = roundBg(0xD91A1C21.toInt(), dp(12f).toFloat()); setPadding(dp(10f), 0, dp(10f), 0)
            setOnClickListener { onClick() }
        }
        // 버튼 사이 간격: 세로 줄이면 위쪽, 가로 줄이면 왼쪽
        fun gap(lp: LinearLayout.LayoutParams, first: Boolean = false) = lp.apply {
            if (!first) { if (land) topMargin = dp(5f) else leftMargin = dp(4f) }
        }
        val btnW = if (land) dp(72f) else WRAP_CONTENT
        val btnH = if (land) dp(36f) else dp(44f)

        val left = LinearLayout(this).apply {
            orientation = if (land) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (land) Gravity.CENTER_HORIZONTAL or Gravity.TOP else Gravity.CENTER_VERTICAL
        }
        left.addView(small("대본") { feedback(); if (recording == null) finish() }, gap(LinearLayout.LayoutParams(btnW, btnH), true))
        pauseBtn = small("재생") { feedback(); if (!counting) { if (playing) pause() else play() } }
        left.addView(pauseBtn, gap(LinearLayout.LayoutParams(btnW, btnH)))
        left.addView(small("전환") { feedback(); if (recording == null) { front = !front; prefs.edit().putBoolean("front", front).apply(); bindCamera() } },
            gap(LinearLayout.LayoutParams(btnW, btnH)))
        bar.addView(left, if (land) LinearLayout.LayoutParams(WRAP_CONTENT, 0, 1f) else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        recBtn = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(5f), Color.WHITE) }
            setOnClickListener { onRecClick() }
        }
        recDot = View(this).apply { background = GradientDrawable().apply { setColor(0xFFFF3B3B.toInt()); cornerRadius = dp(30f).toFloat() } }
        recBtn.addView(recDot, FrameLayout.LayoutParams(dotPx, dotPx, Gravity.CENTER))
        val recPx = if (land) dp(64f) else dp(76f)
        bar.addView(recBtn, LinearLayout.LayoutParams(recPx, recPx).apply {
            if (land) { topMargin = dp(6f); bottomMargin = dp(6f) } else { leftMargin = dp(6f); rightMargin = dp(6f) }
        })

        speedView = TextView(this).apply { setTextColor(ACCENT); textSize = 18f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER }
        val rowH = if (land) dp(34f) else dp(44f)
        fun stepper(value: TextView, onStep: (Int) -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(small("－") { onStep(-1) }, LinearLayout.LayoutParams(dp(36f), rowH))
            addView(value, LinearLayout.LayoutParams(dp(30f), WRAP_CONTENT))
            addView(small("＋") { onStep(1) }, LinearLayout.LayoutParams(dp(36f), rowH))
        }
        val right = LinearLayout(this).apply {
            orientation = if (land) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (land) Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM else Gravity.CENTER_VERTICAL or Gravity.END
        }
        if (land) {
            // 촬영 화면에서 바로 글자 크기를 바꾼다 (작을수록 글이 많이 보임)
            fun label(t: String) = TextView(this).apply {
                text = t; setTextColor(0xFFCFD2D8.toInt()); textSize = 11f; gravity = Gravity.CENTER; includeFontPadding = false
                setPadding(0, dp(5f), 0, dp(3f))
            }
            val sizeView = TextView(this).apply {
                text = sizeSp.toString(); setTextColor(ACCENT); textSize = 18f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            }
            right.addView(label("글자"))
            right.addView(stepper(sizeView) { d -> setTextSp(sizeSp + d); sizeView.text = sizeSp.toString() })
            right.addView(label("속도"))
        }
        right.addView(stepper(speedView) { d -> setSpeed(speed + d) })
        bar.addView(right, if (land) LinearLayout.LayoutParams(WRAP_CONTENT, 0, 1f) else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        if (land) root.addView(bar, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT, Gravity.END))
        else root.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        setContentView(root)
        setSpeed(speed)

        // 세로는 9:16, 가로는 16:9 화면을 맞춰 넣는다
        root.post {
            val W = root.width; val H = root.height
            if (land) {
                val avail = W - bar.width
                var fw = avail; var fh = avail * 9 / 16
                if (fh > H) { fh = H; fw = H * 16 / 9 }
                frame.layoutParams = FrameLayout.LayoutParams(fw, fh, Gravity.START or Gravity.CENTER_VERTICAL)
            } else {
                var fw = W; var fh = W * 16 / 9
                if (fh > H) { fh = H; fw = H * 9 / 16 }
                frame.layoutParams = FrameLayout.LayoutParams(fw, fh, Gravity.CENTER)
            }
            frame.post { layoutPrompter() }
        }

        // drag to reposition the script
        // 가로 촬영은 옆으로 밀면 글씨 위치가 옮겨진다
        var dragY0 = 0f; var dragS0 = 0f; var wasPlaying = false
        var dragX0 = 0f; var dragT0 = 0f; var axis = 0
        prompter.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dragY0 = e.rawY; dragS0 = y; dragX0 = e.rawX; dragT0 = tx; axis = 0; wasPlaying = playing; playing = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - dragX0; val dy = e.rawY - dragY0
                    if (axis == 0 && maxOf(Math.abs(dx), Math.abs(dy)) > dp(10f))
                        axis = if (land && Math.abs(dx) > Math.abs(dy) * 1.5f) 2 else 1
                    if (axis == 1) { y = (dragS0 - dy).coerceIn(0f, maxY()); apply() }
                    if (axis == 2) {
                        val w = maxOf(1, prompter.width)
                        tx = (dragT0 + dx / w).coerceIn(-0.4f, 0.4f)
                        if (Math.abs(tx) < 0.02f) tx = 0f // 가운데 근처면 딱 가운데에 붙는다
                        apply()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (axis == 2) prefs.edit().putFloat("tx_land", tx).apply()
                    if (wasPlaying) play()
                }
            }
            true
        }
    }

    private fun layoutPrompter() {
        val ph = frame.height * phPct / 100
        prompter.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, ph, Gravity.TOP)
        (timeView.layoutParams as FrameLayout.LayoutParams).apply {
            if (land) bottomMargin = dp(6f) else topMargin = ph + dp(8f)
            rightMargin = dp(10f)
        }
        timeView.requestLayout()
        prompter.post {
            // TextView must be as tall as the whole script (taller than the window) so every line can scroll through
            // 가로는 화면 가운데에 좁은 기둥으로 모아 눈이 옆으로 덜 움직이게 한다
            val w = if (land) (prompter.width * 0.72f).toInt() else prompter.width
            if (land) text.setPadding(dp(6f), 0, dp(6f), 0)
            text.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            text.layoutParams = FrameLayout.LayoutParams(w, text.measuredHeight, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            // 글자 크기를 바꿔도 읽던 자리를 지킨다
            if (textH > 0 && textH != text.measuredHeight) y = y * text.measuredHeight / textH
            textH = text.measuredHeight
            val mlp = marker.layoutParams as FrameLayout.LayoutParams
            mlp.topMargin = (lineTop() + text.lineHeight * 0.15f).toInt(); mlp.leftMargin = dp(4f)
            if (land) {
                // 노란 표시는 화면 왼쪽 끝이 아니라 글씨 바로 옆에
                val l = text.layout
                var mw = 0f
                if (l != null) for (i in 0 until l.lineCount) mw = maxOf(mw, l.getLineWidth(i))
                mlp.leftMargin = maxOf(dp(2f), ((prompter.width - mw) / 2).toInt() - dp(16f))
            }
            marker.layoutParams = mlp
            apply()
        }
    }

    private fun buildScript(raw: String): CharSequence {
        val sb = SpannableStringBuilder()
        val pend = mutableListOf<String>()
        chars = 0
        var gap = false
        val dirRe = Regex("[(\\[]([^)\\]]*)[)\\]]")
        raw.replace("\r", "").split("\n").map { it.trim() }.forEach { p ->
            if (p.isEmpty()) { gap = true; return@forEach }
            dirRe.findAll(p).forEach { m -> m.groupValues[1].trim().takeIf { it.isNotEmpty() }?.let { pend.add(it) } }
            val rest = p.replace(dirRe, " ").replace(Regex("\\s+"), " ").trim()
            if (rest.isEmpty()) return@forEach
            chars += rest.count { it.isLetterOrDigit() }
            if (sb.isNotEmpty() && !gap) sb.append("\n")
            else if (sb.isNotEmpty()) {
                // 문단이 바뀔 때만 얇게 띄운다. 같은 문단은 붙여서 글이 많이 보이게
                val g = sb.length
                sb.append("\n​\n")
                sb.setSpan(RelativeSizeSpan(0.25f), g + 1, g + 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            gap = false
            if (pend.isNotEmpty()) {
                val s = sb.length
                sb.append("(").append(pend.joinToString(" / ")).append(")\n")
                sb.setSpan(RelativeSizeSpan(0.5f), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(0xFFE0B84A.toInt()), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                pend.clear()
            }
            sb.append(rest)
        }
        return sb
    }

    // ---------------- scrolling ----------------
    // 가로는 읽는 줄이 화면 세로 가운데에 오게 한다
    private fun lineTop() = if (land) minOf(frame.height * 0.5f, prompter.height * 0.6f) - text.lineHeight * 0.5f else maxOf(dp(12f).toFloat(), prompter.height * 0.14f)
    private fun maxY() = maxOf(0f, (textH - text.lineHeight).toFloat())
    private fun apply() {
        text.translationY = lineTop() - y
        val x = tx * prompter.width
        text.translationX = x; marker.translationX = x
    }
    // 속도는 말하는 글자 수 기준 (10 = 1초에 6글자쯤). 글자 크기나 줄 길이가 바뀌어도 대본이 끝나는 시간은 같다
    private fun pxPerSec() = if (chars > 0) maxY() * speed * 0.6f / chars else 0f

    private val frameCb = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!playing) return
            val dt = if (lastNs == 0L) 0f else (now - lastNs) / 1e9f
            lastNs = now
            y = (y + pxPerSec() * dt).coerceAtMost(maxY())
            apply()
            if (recording != null) {
                val s = (SystemClock.elapsedRealtime() - recStart) / 1000
                timeView.text = String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
            }
            if (y >= maxY()) { pause(); return }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private fun play() { playing = true; lastNs = 0L; pauseBtn.text = "멈춤"; Choreographer.getInstance().postFrameCallback(frameCb) }
    private fun pause() { playing = false; pauseBtn.text = "재생" }
    private fun setTextSp(v: Int) {
        sizeSp = v.coerceIn(SIZE_MIN, SIZE_MAX)
        prefs.edit().putInt(sizeKey, sizeSp).apply()
        text.textSize = sizeSp.toFloat()
        layoutPrompter()
    }
    private fun setSpeed(v: Int) { speed = v.coerceIn(1, 20); prefs.edit().putInt("speed", speed).apply(); speedView.text = speed.toString() }

    // ---------------- camera ----------------
    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({ provider = f.get(); bindCamera() }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val p = provider ?: return
        val rs = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY).build()
        val preview = Preview.Builder().setResolutionSelector(rs).build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)))
            .setAspectRatio(AspectRatio.RATIO_16_9)
            .build()
        val vc = VideoCapture.Builder(recorder).setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY).build()
        @Suppress("DEPRECATION")
        vc.targetRotation = windowManager.defaultDisplay.rotation
        videoCapture = vc
        val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        try {
            p.unbindAll()
            p.bindToLifecycle(this, selector, preview, vc)
        } catch (e: Exception) {
            Toast.makeText(this, "카메라를 열 수 없어요: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun onRecClick() {
        if (counting || review != null) return
        if (recording != null) { stopRecording(); return }
        counting = true
        y = 0f; apply()
        countView.visibility = View.VISIBLE
        var n = 3
        countView.text = n.toString()
        val tick = object : Runnable {
            override fun run() {
                n--
                if (n > 0) { countView.text = n.toString(); countView.postDelayed(this, 1000) }
                else { countView.visibility = View.GONE; counting = false; startRecording() }
            }
        }
        countView.postDelayed(tick, 1000)
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        val vc = videoCapture ?: return
        val tmp = File(cacheDir, "take_${System.currentTimeMillis()}.mp4")
        lastTake = tmp
        val opts = FileOutputOptions.Builder(tmp).build()
        var pending = vc.output.prepareRecording(this, opts)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> {
                    recStart = SystemClock.elapsedRealtime()
                    (recDot.background as GradientDrawable).cornerRadius = dp(8f).toFloat()
                    recDot.layoutParams = FrameLayout.LayoutParams(dp(30f), dp(30f), Gravity.CENTER)
                    y = 0f; apply(); play()
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    (recDot.background as GradientDrawable).cornerRadius = dp(30f).toFloat()
                    recDot.layoutParams = FrameLayout.LayoutParams(dotPx, dotPx, Gravity.CENTER)
                    pause()
                    if (!ev.hasError() || ev.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE) showReview()
                    else { Toast.makeText(this, "녹화 실패: 오류 ${ev.error}", Toast.LENGTH_LONG).show(); lastTake?.delete(); lastTake = null }
                }
                else -> {}
            }
        }
    }

    private fun stopRecording() { recording?.stop() }

    // ---------------- review: nothing is saved until the user taps 저장 ----------------
    private fun showReview() {
        val f = lastTake ?: return
        if (!f.exists() || f.length() == 0L) { Toast.makeText(this, "녹화된 영상이 없어요", Toast.LENGTH_SHORT).show(); return }
        val root = frame.parent as FrameLayout
        val box = FrameLayout(this).apply { setBackgroundColor(0xF20E0F12.toInt()); isClickable = true }
        val vv = VideoView(this).apply {
            setVideoPath(f.absolutePath)
            setOnPreparedListener { mp -> mp.isLooping = true; start() }
        }
        val vw = frame.width; val vh = frame.height
        val k = if (land) 0.55f else 0.78f
        box.addView(vv, FrameLayout.LayoutParams((vw * k).toInt(), (vh * k).toInt(), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(if (land) 12f else 24f) })
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(12f), dp(16f), dp(24f)) }
        panel.addView(TextView(this).apply {
            text = "이 영상을 저장할까요?"; setTextColor(Color.WHITE); textSize = 18f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12f), 0, 0) }
        fun big(label: String, bg: Int, fg: Int, onClick: () -> Unit) = Button(this).apply {
            text = label; textSize = 17f; setTextColor(fg); isAllCaps = false; setTypeface(typeface, Typeface.BOLD)
            background = roundBg(bg, dp(14f).toFloat()); setOnClickListener { feedback(); onClick() }
        }
        row.addView(big("다시 찍기 (삭제)", PANEL, Color.WHITE) { vv.stopPlayback(); f.delete(); lastTake = null; closeReview() },
            LinearLayout.LayoutParams(0, dp(58f), 1f).apply { rightMargin = dp(10f) })
        row.addView(big("저장", ACCENT, 0xFF111111.toInt()) { vv.stopPlayback(); saveToGallery(f); closeReview() },
            LinearLayout.LayoutParams(0, dp(58f), 1f))
        panel.addView(row)
        box.addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(box, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        review = box
    }

    private fun closeReview() {
        review?.let { (it.parent as? FrameLayout)?.removeView(it) }
        review = null
        y = 0f; apply()
        timeView.text = "00:00"
    }

    private fun saveToGallery(f: File) {
        try {
            val name = "simongolf_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SimonGolf")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: throw Exception("insert")
            contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
            if (Build.VERSION.SDK_INT >= 29) {
                cv.clear(); cv.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, cv, null, null)
            }
            f.delete(); lastTake = null
            Toast.makeText(this, "갤러리에 저장했어요 (동영상 > SimonGolf)", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "저장 실패: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy(); soundPool?.release(); soundPool = null
        displayListener?.let { (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it) }
        cacheDir.listFiles()?.filter { it.name.startsWith("take_") }?.forEach { it.delete() }
    }

    override fun onStop() {
        super.onStop()
        recording?.stop(); recording = null
        pause()
    }
}
