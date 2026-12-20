package com.voiceagent.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.voiceagent.core.AgentUi
import com.voiceagent.core.PhoneController
import com.voiceagent.core.Screenshot
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 접근성 서비스 = 이 앱의 손과 눈.
 * - 화면 오른쪽에 'AI' 버튼(오버레이)을 띄우고, 누르면 음성을 받아 ClaudeAgent를 돌린다.
 * - PhoneController: 캡처, 화면 요소 읽기, 탭/스와이프/입력/앱 열기.
 * - AgentUi: 진행 상황 패널, 예/아니오 확인, 결과 음성 안내.
 */
class AgentAccessibilityService : AccessibilityService(), PhoneController, AgentUi {

    companion object {
        @Volatile var instance: AgentAccessibilityService? = null
        private const val SHOT_WIDTH = 540   // Claude에 보내는 캡처 폭(px). 작을수록 싸고 빠름
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null

    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    // 오버레이
    private lateinit var bubble: TextView
    private lateinit var panel: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var yesBtn: Button
    private lateinit var noBtn: Button
    private var panelShown = false

    // 캡처 이미지 → 실제 화면 좌표 배율
    @Volatile private var scale = 1f
    // describeScreen()이 매긴 번호 → 요소
    private val elements = mutableMapOf<Int, AccessibilityNodeInfo>()

    @Volatile private var answerLatch: CountDownLatch? = null
    @Volatile private var answer = false

    // ───────────────────────── 서비스 생명주기 ─────────────────────────

    override fun onServiceConnected() {
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        buildOverlay()
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) tts?.language = Locale.KOREAN
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        cancelled.set(true)
        answerLatch?.countDown()
        runCatching { wm.removeView(bubble) }
        runCatching { if (panelShown) wm.removeView(panel) }
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    // ───────────────────────── 오버레이 UI ─────────────────────────

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun overlayParams(w: Int, h: Int, gravity: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply { this.gravity = gravity }

    private fun buildOverlay() {
        bubble = TextView(this).apply {
            text = "AI"
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xDD3D5AFE.toInt()) }
            setOnClickListener { if (running.get()) cancel() else startListening() }
        }
        wm.addView(bubble, overlayParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL))

        statusText = TextView(this).apply { textSize = 15f; setTextColor(Color.WHITE) }
        yesBtn = Button(this).apply { text = "예"; setOnClickListener { reply(true) } }
        noBtn = Button(this).apply { text = "아니오"; setOnClickListener { reply(false) } }
        val stopBtn = Button(this).apply { text = "중지"; setOnClickListener { cancel() } }
        val closeBtn = Button(this).apply { text = "닫기"; setOnClickListener { hidePanel() } }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(yesBtn); addView(noBtn); addView(stopBtn); addView(closeBtn)
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(6))
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xEE222222.toInt()) }
            addView(statusText); addView(row)
        }
        setAskButtons(false)
    }

    private fun showPanel() = main.post {
        if (!panelShown) {
            val p = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                Gravity.TOP).apply { y = dp(40) }
            wm.addView(panel, p); panelShown = true
        }
    }

    private fun hidePanel() = main.post {
        if (panelShown) { runCatching { wm.removeView(panel) }; panelShown = false }
    }

    private fun setAskButtons(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        yesBtn.visibility = v; noBtn.visibility = v
    }

    private fun reply(ok: Boolean) {
        answer = ok
        setAskButtons(false)
        answerLatch?.countDown()
    }

    private fun cancel() {
        cancelled.set(true)
        answer = false
        answerLatch?.countDown()
        status("중지하는 중…")
    }

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "agent")
    }

    // ───────────────────────── 음성 입력 → 실행 ─────────────────────────

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showPanel(); status("이 휴대폰에서는 음성 인식을 쓸 수 없어요. 앱에서 글자로 명령해 주세요."); return
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = status("듣고 있어요… 말씀하세요")
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (text.isNullOrBlank()) status("못 알아들었어요. 다시 눌러 주세요.") else runCommand(text)
                }
                override fun onError(error: Int) {
                    status(if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                        "마이크 권한이 없어요. 폰비서 앱에서 허용해 주세요." else "못 알아들었어요. 다시 눌러 주세요.")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() = status("알아듣는 중…")
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        showPanel()
        recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
        })
    }

    /** 명령 하나 실행 (음성 결과 또는 앱의 글자 명령). */
    fun runCommand(command: String) {
        if (!running.compareAndSet(false, true)) return
        cancelled.set(false)
        showPanel()
        status("명령: $command")
        main.post { bubble.text = "■" }
        val prefs = Prefs(this)
        Thread {
            try {
                val (agent, problem) = prefs.createAgent(this, this) { cancelled.get() }
                if (agent == null) finished(problem) else agent.run(command)
            } catch (e: Exception) {
                finished("오류가 났어요: ${e.message}")
            } finally {
                running.set(false)
                main.post { bubble.text = "AI" }
            }
        }.start()
    }

    // ───────────────────────── AgentUi ─────────────────────────

    override fun status(text: String) { main.post { statusText.text = text } }

    override fun askUser(question: String): Boolean {
        if (cancelled.get()) return false
        val latch = CountDownLatch(1)
        answer = false
        answerLatch = latch
        showPanel()
        main.post { statusText.text = "확인: $question"; setAskButtons(true) }
        speak(question)
        latch.await(3, TimeUnit.MINUTES)   // 3분 안에 답이 없으면 '아니오'
        answerLatch = null
        main.post { setAskButtons(false) }
        return answer && !cancelled.get()
    }

    override fun stats(text: String) {
        main.post { statusText.text = "${statusText.text}\n⏱ $text" }
    }

    override fun finished(summary: String) {
        status(summary)
        speak(summary)
        main.postDelayed({ if (!running.get()) hidePanel() }, 8000)
    }

    // ───────────────────────── PhoneController ─────────────────────────

    /** 캡처 순간에는 오버레이를 숨겨서 AI가 자기 버튼·패널을 보지 않게 한다. */
    private fun setOverlayVisible(visible: Boolean) {
        val latch = CountDownLatch(1)
        main.post {
            val v = if (visible) View.VISIBLE else View.INVISIBLE
            bubble.visibility = v
            if (panelShown) panel.visibility = v
            latch.countDown()
        }
        latch.await(1, TimeUnit.SECONDS)
    }

    override fun screenshot(): Screenshot? {
        setOverlayVisible(false)
        Thread.sleep(60)
        var bitmap: Bitmap? = null
        val latch = CountDownLatch(1)
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                bitmap = hw?.copy(Bitmap.Config.ARGB_8888, false)
                hw?.recycle()
                result.hardwareBuffer.close()
                latch.countDown()
            }
            override fun onFailure(errorCode: Int) { latch.countDown() }
        })
        latch.await(3, TimeUnit.SECONDS)
        setOverlayVisible(true)

        val full = bitmap ?: return null
        val w = SHOT_WIDTH.coerceAtMost(full.width)
        val h = (full.height * w.toFloat() / full.width).roundToInt()
        scale = full.width.toFloat() / w
        val small = Bitmap.createScaledBitmap(full, w, h, true)
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 70, out)
        if (small !== full) small.recycle()
        full.recycle()
        return Screenshot(out.toByteArray(), w, h)
    }

    override fun describeScreen(): String {
        elements.clear()
        val lines = mutableListOf<String>()
        val roots = windows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD || it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
            .mapNotNull { it.root }
            .filter { it.packageName?.toString() != packageName }
            .ifEmpty { listOfNotNull(rootInActiveWindow) }

        fun visit(n: AccessibilityNodeInfo, depth: Int) {
            if (lines.size >= 120 || depth > 40) return
            if (!n.isVisibleToUser) return
            val text = (n.text ?: n.contentDescription ?: n.hintText)?.toString()?.replace("\n", " ")?.trim().orEmpty()
            val interesting = n.isClickable || n.isEditable || n.isCheckable || n.isScrollable || n.isLongClickable || text.isNotEmpty()
            if (interesting) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    val id = elements.size + 1
                    elements[id] = n
                    val kind = when {
                        n.isEditable -> "입력칸"
                        n.isCheckable -> if (n.isChecked) "체크됨" else "체크안됨"
                        n.isClickable -> "버튼"
                        n.isScrollable -> "스크롤영역"
                        else -> "글자"
                    }
                    val cx = (r.centerX() / scale).roundToInt()
                    val cy = (r.centerY() / scale).roundToInt()
                    val focus = if (n.isFocused) " (선택됨)" else ""
                    lines += "[$id] $kind '${text.take(60)}'$focus @($cx,$cy)"
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { visit(it, depth + 1) }
        }
        roots.forEach { visit(it, 0) }
        return if (lines.isEmpty()) "(읽을 수 있는 요소 없음 — 이미지를 보고 좌표로 조작하세요)" else lines.joinToString("\n")
    }

    override fun tapElement(id: Int): String {
        val n = elements[id] ?: return "실패: $id 번 요소가 없어요. 화면이 바뀌었을 수 있어요."
        var c: AccessibilityNodeInfo? = n
        while (c != null && !c.isClickable) c = c.parent
        if (c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "$id 번을 눌렀어요."
        val r = Rect(); n.getBoundsInScreen(r)
        return if (gesture(r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), 60))
            "$id 번을 탭했어요." else "실패: $id 번을 누르지 못했어요."
    }

    override fun tap(x: Int, y: Int): String =
        if (gesture(x * scale, y * scale, x * scale, y * scale, 60)) "($x,$y)를 탭했어요." else "실패: 탭하지 못했어요."

    override fun longPress(x: Int, y: Int): String =
        if (gesture(x * scale, y * scale, x * scale, y * scale, 800)) "($x,$y)를 길게 눌렀어요." else "실패: 길게 누르지 못했어요."

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String =
        if (gesture(x1 * scale, y1 * scale, x2 * scale, y2 * scale, durationMs)) "밀었어요." else "실패: 밀지 못했어요."

    private fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(1)))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { latch.countDown() }
        }, main)
        if (!sent) return false
        latch.await(durationMs + 2000, TimeUnit.MILLISECONDS)
        return ok
    }

    override fun typeText(text: String, submit: Boolean): String {
        val target = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: elements.values.firstOrNull { it.isEditable && it.isFocused }
            ?: return "실패: 선택된 입력칸이 없어요. 입력칸을 먼저 탭하세요."
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "실패: 글자를 넣지 못했어요."
        if (submit) {
            Thread.sleep(200)
            target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return "'$text'를 입력했어요." + if (submit) " 완료 키도 눌렀어요." else ""
    }

    override fun pressKey(key: String): String {
        val action = when (key) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return "실패: 모르는 키 $key"
        }
        return if (performGlobalAction(action)) "$key 키를 눌렀어요." else "실패: $key 키를 누르지 못했어요."
    }

    private fun launchableApps(): List<Pair<String, String>> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(intent, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first }
    }

    override fun openApp(name: String): String {
        val norm = { s: String -> s.lowercase().replace(" ", "") }
        val apps = launchableApps()
        val hit = apps.firstOrNull { norm(it.first) == norm(name) }
            ?: apps.firstOrNull { norm(it.first).contains(norm(name)) || norm(name).contains(norm(it.first)) }
            ?: return "실패: '$name' 앱을 찾지 못했어요. list_apps로 이름을 확인하세요."
        val launch = packageManager.getLaunchIntentForPackage(hit.second)
            ?: return "실패: '${hit.first}'을 열 수 없어요."
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(launch)
        Thread.sleep(700)
        return "'${hit.first}' 앱을 열었어요."
    }

    override fun listApps(): String = launchableApps().joinToString(", ") { it.first }

    override fun waitForSettle(ms: Long) = Thread.sleep(ms)
}
