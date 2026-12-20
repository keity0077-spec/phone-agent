package com.voiceagent.phone

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.voiceagent.core.ClaudeAgent
import com.voiceagent.core.GeminiAgent

/** 설정 화면: API 키, 모델, 접근성 켜기, 마이크 권한, 글자로 명령 테스트. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var serviceState: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun label(text: String, size: Float = 15f) = TextView(this).apply {
            this.text = text; textSize = size; setPadding(0, pad / 2, 0, pad / 4)
        }

        col.addView(label("폰비서", 26f))
        col.addView(label("화면 오른쪽의 'AI' 버튼을 누르고 말하면, AI가 화면을 보고 대신 탭하고 입력해요. " +
                "전송·결제·삭제 같은 동작은 실행 전에 항상 '예/아니오'로 물어봐요."))

        // 1. AI 선택
        col.addView(label("1. 어떤 AI를 쓸까요?", 18f))
        val radio = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val geminiRadio = RadioButton(this).apply { id = View.generateViewId(); text = "Gemini" }
        val claudeRadio = RadioButton(this).apply { id = View.generateViewId(); text = "Claude" }
        radio.addView(geminiRadio); radio.addView(claudeRadio)
        radio.check(if (prefs.provider == "claude") claudeRadio.id else geminiRadio.id)
        col.addView(radio)

        // 2-a. Gemini 설정
        val geminiBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        geminiBox.addView(label("Gemini API 키 (aistudio.google.com에서 무료 발급)"))
        val geminiKeyInput = EditText(this).apply {
            hint = "AIza..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.geminiKey)
        }
        geminiBox.addView(geminiKeyInput)
        val geminiSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Gemini Helium (기본, 빠르고 저렴)", "Gemini Neon (더 똑똑함)", "Gemini Carbon (가장 똑똑함, 느림)"))
            setSelection(GeminiAgent.MODELS.indexOf(prefs.geminiModel).coerceAtLeast(0))
        }
        geminiBox.addView(geminiSpinner)
        geminiBox.addView(label("무료 등급은 사용 횟수 제한이 있고, 보낸 화면이 구글 서비스 개선에 쓰일 수 있어요.", 13f))
        col.addView(geminiBox)

        // 2-b. Claude 설정
        val claudeBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        claudeBox.addView(label("Claude API 키 (console.anthropic.com에서 발급)"))
        val keyInput = EditText(this).apply {
            hint = "sk-ant-..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.apiKey)
        }
        claudeBox.addView(keyInput)
        val modelSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Claude Opus 5.5 (기본, 가장 정확)", "Claude Sonnet 5.5 (절반 가격)", "Claude Haiku 5.5 (가장 저렴, 단순 작업용)"))
            setSelection(ClaudeAgent.MODELS.indexOf(prefs.model).coerceAtLeast(0))
        }
        claudeBox.addView(modelSpinner)
        val fastBox = CheckBox(this).apply {
            text = "빠르게 (끄면 더 꼼꼼하지만 느려요)"
            isChecked = prefs.fast
        }
        claudeBox.addView(fastBox)
        val turboBox = CheckBox(this).apply {
            text = "초고속 모드 (Opus 5.5만, 응답 최대 2.5배 빠름, 요금 2배)"
            isChecked = prefs.turbo
        }
        claudeBox.addView(turboBox)
        col.addView(claudeBox)

        fun showFor(claude: Boolean) {
            claudeBox.visibility = if (claude) View.VISIBLE else View.GONE
            geminiBox.visibility = if (claude) View.GONE else View.VISIBLE
        }
        showFor(prefs.provider == "claude")
        radio.setOnCheckedChangeListener { _, checked -> showFor(checked == claudeRadio.id) }

        col.addView(Button(this).apply {
            text = "저장"
            setOnClickListener {
                prefs.provider = if (radio.checkedRadioButtonId == claudeRadio.id) "claude" else "gemini"
                prefs.geminiKey = geminiKeyInput.text.toString()
                prefs.geminiModel = GeminiAgent.MODELS[geminiSpinner.selectedItemPosition]
                prefs.apiKey = keyInput.text.toString()
                prefs.model = ClaudeAgent.MODELS[modelSpinner.selectedItemPosition]
                prefs.fast = fastBox.isChecked
                prefs.turbo = turboBox.isChecked
                Toast.makeText(this@MainActivity, "저장했어요", Toast.LENGTH_SHORT).show()
            }
        })

        // 3. 권한
        col.addView(label("3. 권한 켜기", 18f))
        col.addView(Button(this).apply {
            text = "마이크 권한 허용"
            setOnClickListener { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) }
        })
        col.addView(Button(this).apply {
            text = "접근성 설정 열기 → '설치된 앱'에서 폰비서 켜기"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        serviceState = label("")
        col.addView(serviceState)

        // 4. 글자로 테스트
        col.addView(label("4. 글자로 명령해 보기", 18f))
        val cmdInput = EditText(this).apply { hint = "예: 크롬 열어서 오늘 날씨 검색해 줘" }
        col.addView(cmdInput)
        col.addView(Button(this).apply {
            text = "실행"
            setOnClickListener {
                val svc = AgentAccessibilityService.instance
                val cmd = cmdInput.text.toString().trim()
                when {
                    svc == null -> Toast.makeText(this@MainActivity, "먼저 접근성에서 폰비서를 켜 주세요", Toast.LENGTH_LONG).show()
                    cmd.isEmpty() -> Toast.makeText(this@MainActivity, "명령을 입력해 주세요", Toast.LENGTH_SHORT).show()
                    else -> { svc.runCommand(cmd); moveTaskToBack(true) }
                }
            }
        })

        col.addView(label("주의: 명령을 처리하는 동안 화면 캡처와 화면의 글자가 선택한 AI 회사(Google 또는 Anthropic)로 전송돼요. " +
                "은행·인증 앱 화면에서는 쓰지 마세요. 사용한 만큼 API 요금이 나와요.", 13f).apply {
            gravity = Gravity.START
        })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        val on = AgentAccessibilityService.instance != null
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        serviceState.text = "접근성: ${if (on) "켜짐 ✅" else "꺼짐"}   마이크: ${if (mic) "허용 ✅" else "미허용"}"
        serviceState.visibility = View.VISIBLE
    }
}
