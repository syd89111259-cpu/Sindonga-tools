package com.sindonga.imjangrecorder

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val C_BG = 0xFFF4F6F9.toInt()
        private const val C_TEXT = 0xFF1A1A1A.toInt()
        private const val C_MUTED = 0xFF6B7280.toInt()
        private const val C_PRIMARY = 0xFF0B57D0.toInt()
        private const val C_PRIMARY_SOFT = 0xFFE8F0FE.toInt()
        private const val C_DANGER = 0xFFD93025.toInt()
        private const val C_LINE = 0xFFE0E0E0.toInt()
        private const val C_CARD = 0xFFFFFFFF.toInt()
        private const val C_OK = 0xFF137333.toInt()
        private const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        private const val MAX_AUDIO_BYTES = 15 * 1024 * 1024
    }

    private lateinit var prefs: SharedPreferences
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var pin = ""
    private var sttKey = ""
    private var sttModel = DEFAULT_MODEL
    private var tours: List<Tour> = emptyList()
    private var selectedTourId = ""
    private var selectedCardId = ""
    private var unlocked = false
    private var spinnerUpdating = false
    private var uiRecording = false
    private var processing = false

    private var lastAudioPath: String? = null
    private var lastStartMs: Long = 0L
    private var lastTranscript: String? = null
    private var lastSaved = false
    private var lastTargetTourId = ""
    private var lastTargetCardId = ""
    private var lastTargetLabel = ""

    // 화면
    private lateinit var rootView: LinearLayout
    private lateinit var gateView: LinearLayout
    private lateinit var mainView: LinearLayout
    private lateinit var pinEdit: EditText
    private lateinit var gateBtn: TextView
    private lateinit var gateMsg: TextView
    private lateinit var tourSpinner: Spinner
    private lateinit var tourInfo: TextView
    private lateinit var cardsBox: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var resultBox: LinearLayout
    private lateinit var resultStatus: TextView
    private lateinit var resultText: TextView
    private lateinit var resultHint: TextView
    private lateinit var copyBtn: TextView
    private lateinit var retryBtn: TextView
    private lateinit var selectedLabel: TextView
    private lateinit var timerText: TextView
    private lateinit var recordBtn: TextView
    private lateinit var statusText: TextView

    private val ticker = object : Runnable {
        override fun run() {
            if (!uiRecording) return
            val st = if (RecordingService.isRecording && RecordingService.startedAtMs > 0) {
                RecordingService.startedAtMs
            } else lastStartMs
            val es = ((System.currentTimeMillis() - st) / 1000).coerceAtLeast(0)
            timerText.text = String.format(Locale.US, "%02d:%02d", es / 60, es % 60)
            main.postDelayed(this, 500)
        }
    }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != RecordingService.ACTION_STOPPED) return
            val path = intent.getStringExtra(RecordingService.EXTRA_PATH) ?: ""
            val startMs = intent.getLongExtra(RecordingService.EXTRA_START_MS, 0L)
            val err = intent.getStringExtra(RecordingService.EXTRA_ERROR)
            onRecordingStopped(path, startMs, err)
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasMic()) {
            beginRecordingFlow()
        } else {
            statusText.text = "마이크 권한이 없어 녹음할 수 없습니다. 설정에서 마이크 권한을 허용해 주세요."
            Toast.makeText(this, "마이크 권한이 필요합니다", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = getSharedPreferences("imjang_recorder", MODE_PRIVATE)
        pin = prefs.getString("pin", "") ?: ""
        sttKey = prefs.getString("stt_key", "") ?: ""
        sttModel = prefs.getString("stt_model", DEFAULT_MODEL)?.ifBlank { DEFAULT_MODEL } ?: DEFAULT_MODEL
        selectedTourId = prefs.getString("sel_tour", "") ?: ""
        selectedCardId = prefs.getString("sel_card", "") ?: ""

        buildUi()
        setContentView(rootView)

        ContextCompat.registerReceiver(
            this,
            stopReceiver,
            IntentFilter(RecordingService.ACTION_STOPPED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        if (RecordingService.isRecording) restoreRecordingState()

        if (pin.isNotEmpty()) {
            attemptUnlock(pin, silent = true)
        } else {
            showGate("")
        }
    }

    override fun onResume() {
        super.onResume()
        if (RecordingService.isRecording && !uiRecording) {
            restoreRecordingState()
            if (unlocked) statusText.text = "녹음 중 · 화면을 꺼도 계속됩니다"
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        try {
            unregisterReceiver(stopReceiver)
        } catch (_: Exception) {
        }
        io.shutdown()
        super.onDestroy()
    }

    private fun restoreRecordingState() {
        uiRecording = true
        processing = false
        if (lastAudioPath.isNullOrBlank()) lastAudioPath = RecordingService.currentPath
        lastStartMs = if (RecordingService.startedAtMs > 0) RecordingService.startedAtMs else System.currentTimeMillis()
        if (lastTargetTourId.isEmpty()) lastTargetTourId = prefs.getString("rec_tour", "") ?: ""
        if (lastTargetCardId.isEmpty()) lastTargetCardId = prefs.getString("rec_card", "") ?: ""
        if (lastTargetLabel.isEmpty()) lastTargetLabel = prefs.getString("rec_label", "") ?: ""
        refreshRecordingUi()
    }

    // ------------------------------------------------------------------ UI 구성

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeDp: Int = 0, strokeColor: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }
    }

    private fun makeText(t: String, size: Float, color: Int, bold: Boolean = false): TextView {
        return TextView(this).apply {
            text = t
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }
    }

    private fun makeButton(label: String, bg: Int, fg: Int, size: Float = 18f, heightDp: Int = 56): TextView {
        return TextView(this).apply {
            text = label
            textSize = size
            setTextColor(fg)
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            background = rounded(bg, 16)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(heightDp)
            )
        }
    }

    private fun buildUi() {
        rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_BG)
        }
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        buildGate()
        buildMain()
        rootView.addView(gateView)
        rootView.addView(mainView)
    }

    private fun buildGate() {
        gateView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(26), dp(24), dp(26), dp(24))
        }
        val title = makeText("🎙️ 임장 녹음", 28f, C_TEXT, true).apply {
            gravity = Gravity.CENTER
        }
        val sub = makeText(
            "임장카드 관리자 PIN을 한 번만 입력하면\n이 기기에 저장되어 이후 자동으로 열립니다.",
            14f, C_MUTED
        ).apply {
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        pinEdit = EditText(this).apply {
            hint = "관리자 PIN"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 18f
            setSingleLine(true)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(Color.WHITE, 12, 1, C_LINE)
            setTextColor(C_TEXT)
            setHintTextColor(C_MUTED)
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submitPin()
                    true
                } else false
            }
        }
        gateBtn = makeButton("열기", C_PRIMARY, Color.WHITE, 18f, 56).apply {
            setOnClickListener { submitPin() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { topMargin = dp(12) }
        }
        gateMsg = makeText("", 14f, C_DANGER).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }

        gateView.addView(title, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        gateView.addView(sub, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10); bottomMargin = dp(28) })
        gateView.addView(pinEdit, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        gateView.addView(gateBtn)
        gateView.addView(gateMsg, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun buildMain() {
        mainView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        // 상단 바: 제목 · 새로고침 · 잠금
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(8), dp(4))
        }
        val title = makeText("🎙️ 임장 녹음", 20f, C_TEXT, true)
        topBar.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val refreshBtn = makeText("🔄 새로고침", 14f, C_PRIMARY).apply {
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isClickable = true
            setOnClickListener { loadData(showToast = true) }
        }
        topBar.addView(refreshBtn)
        val lockBtn = makeText("🔒 잠금", 14f, C_PRIMARY).apply {
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isClickable = true
            setOnClickListener {
                if (uiRecording || RecordingService.isRecording) {
                    Toast.makeText(this@MainActivity, "녹음 중에는 잠글 수 없습니다. 먼저 정지해 주세요.", Toast.LENGTH_SHORT).show()
                } else {
                    lockWithMessage("")
                }
            }
        }
        topBar.addView(lockBtn)
        mainView.addView(topBar)

        // 스크롤 본문
        scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(16))
        }
        scroll.addView(content)

        val tourLabel = makeText("📅 임장 일정", 13f, C_MUTED, true)
        content.addView(tourLabel)

        tourSpinner = Spinner(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            background = rounded(Color.WHITE, 12, 1, C_LINE)
            setPadding(dp(6), 0, dp(6), 0)
        }
        content.addView(tourSpinner)

        tourInfo = makeText("", 13f, C_MUTED).apply {
            setPadding(dp(2), dp(6), dp(2), 0)
        }
        content.addView(tourInfo)

        val cardsLabel = makeText("🏠 매물 카드 · 탭해서 녹음 대상을 선택하세요", 13f, C_MUTED, true).apply {
            setPadding(0, dp(16), 0, dp(8))
        }
        content.addView(cardsLabel)

        cardsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(cardsBox)

        // 결과 카드
        resultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = rounded(Color.WHITE, 14, 1, C_LINE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val resultTitle = makeText("📝 변환 결과", 14f, C_TEXT, true)
        resultBox.addView(resultTitle)

        resultStatus = makeText("", 13f, C_PRIMARY, true).apply {
            setPadding(0, dp(6), 0, 0)
        }
        resultBox.addView(resultStatus)

        resultText = makeText("", 15f, C_TEXT).apply {
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(8), 0, dp(4))
            visibility = View.GONE
        }
        resultBox.addView(resultText)

        resultHint = makeText("", 12.5f, C_MUTED).apply {
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        resultBox.addView(resultHint)

        val resultBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        copyBtn = makeButton("📋 복사", C_PRIMARY_SOFT, C_PRIMARY, 15f, 46).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) }
            setOnClickListener { copyResult() }
        }
        retryBtn = makeButton("🔁 다시 시도", 0xFFFDECEA.toInt(), C_DANGER, 15f, 46).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(8) }
            setOnClickListener { transcribeAndSave() }
        }
        resultBtnRow.addView(copyBtn)
        resultBtnRow.addView(retryBtn)
        resultBox.addView(resultBtnRow)
        content.addView(resultBox)

        mainView.addView(scroll)

        // 하단 고정 녹음 패널
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
            setBackgroundColor(Color.WHITE)
        }
        selectedLabel = makeText("녹음할 매물을 탭해 선택하세요", 13f, C_TEXT, true).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        bottom.addView(selectedLabel)

        timerText = makeText("00:00", 30f, C_TEXT, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(6))
        }
        bottom.addView(timerText)

        recordBtn = makeButton("🎙️ 녹음 시작", C_PRIMARY, Color.WHITE, 19f, 62).apply {
            setOnClickListener { onRecordButton() }
        }
        bottom.addView(recordBtn)

        statusText = makeText("", 12.5f, C_MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        bottom.addView(statusText)

        mainView.addView(bottom)

        // 일정 선택 리스너
        tourSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (spinnerUpdating) return
                val t = tours.getOrNull(position) ?: return
                if (t.id == selectedTourId) return
                selectedTourId = t.id
                if (t.cards.none { it.id == selectedCardId }) selectedCardId = ""
                saveSelection()
                updateTourInfo()
                renderCards()
                renderSelectedLabel()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    // ------------------------------------------------------------------ 잠금 / PIN

    private fun showGate(msg: String) {
        unlocked = false
        mainView.visibility = View.GONE
        gateView.visibility = View.VISIBLE
        gateMsg.text = msg
        gateBtn.isEnabled = true
        gateBtn.text = "열기"
        pinEdit.setText("")
    }

    private fun submitPin() {
        val v = pinEdit.text.toString().trim()
        if (v.isEmpty()) {
            gateMsg.text = "PIN을 넣어 주세요."
            return
        }
        attemptUnlock(v, silent = false)
    }

    private fun attemptUnlock(v: String, silent: Boolean) {
        if (!silent) {
            gateBtn.isEnabled = false
            gateBtn.text = "확인 중…"
            gateMsg.text = ""
        }
        io.execute {
            try {
                val data = Supabase.getRow(v, Supabase.DATA_ID)
                val stt = try {
                    Supabase.getRow(v, Supabase.STT_ID)
                } catch (e: Exception) {
                    if (isAuthError(e)) throw e
                    null
                }
                val key = stt?.optString("geminiKey", "") ?: ""
                val model = stt?.optString("model", "")?.ifBlank { null } ?: DEFAULT_MODEL
                val parsed = data?.let { parseImjang(it) } ?: ImjangData("", emptyList())
                pin = v
                sttKey = key
                sttModel = model
                val ed = prefs.edit()
                    .putString("pin", v)
                    .putString("stt_key", key)
                    .putString("stt_model", model)
                if (data != null) ed.putString("cache_data", data.toString())
                ed.apply()
                main.post { enterMainWith(parsed, offline = false) }
            } catch (e: Exception) {
                if (isAuthError(e)) {
                    pin = ""
                    prefs.edit().remove("pin").apply()
                    main.post { showGate("PIN이 바뀌었거나 만료되었습니다. 다시 넣어 주세요.") }
                    return@execute
                }
                // 서버 연결 실패: 이미 PIN이 저장된 기기라면 캐시 일정으로 열어 준다
                val cached = if (silent) prefs.getString("cache_data", null) else null
                if (!cached.isNullOrBlank()) {
                    try {
                        val parsed = parseImjang(JSONObject(cached))
                        pin = v
                        main.post { enterMainWith(parsed, offline = true) }
                        return@execute
                    } catch (_: Exception) {
                    }
                }
                main.post {
                    if (silent) {
                        showGate("연결하지 못했습니다: " + friendlyError(e))
                    } else {
                        gateBtn.isEnabled = true
                        gateBtn.text = "열기"
                        gateMsg.text = "연결하지 못했습니다: " + friendlyError(e)
                    }
                }
            }
        }
    }

    private fun enterMainWith(parsed: ImjangData, offline: Boolean) {
        unlocked = true
        gateView.visibility = View.GONE
        mainView.visibility = View.VISIBLE
        tours = parsed.tours
        normalizeSelection(parsed.activeId)
        renderAll()
        refreshRecordingUi()
        if (uiRecording) {
            statusText.text = "녹음 중 · 화면을 꺼도 계속됩니다"
        } else {
            statusText.text = when {
                offline -> "⚠️ 서버 연결 실패 · 기기에 저장된 일정으로 엽니다"
                tours.isEmpty() -> "임장 일정이 비어 있습니다. 웹 임장카드에서 일정을 추가해 주세요."
                sttKey.isBlank() -> "⚠️ 서버에 STT 키가 없습니다. 임장카드 웹 설정을 확인해 주세요."
                else -> "준비됨 · 매물을 선택하고 녹음하세요"
            }
        }
    }

    private fun lockWithMessage(msg: String) {
        pin = ""
        sttKey = ""
        unlocked = false
        tours = emptyList()
        selectedTourId = ""
        selectedCardId = ""
        prefs.edit()
            .remove("pin")
            .remove("stt_key")
            .remove("stt_model")
            .remove("sel_tour")
            .remove("sel_card")
            .remove("cache_data")
            .apply()
        hideResult()
        showGate(msg)
    }

    // ------------------------------------------------------------------ 일정 · 매물

    private fun normalizeSelection(activeId: String) {
        if (tours.none { it.id == selectedTourId }) {
            selectedTourId = tours.firstOrNull { it.id == activeId }?.id
                ?: tours.firstOrNull()?.id ?: ""
        }
        val t = selectedTour()
        if (t == null || t.cards.none { it.id == selectedCardId }) selectedCardId = ""
        saveSelection()
    }

    private fun saveSelection() {
        prefs.edit()
            .putString("sel_tour", selectedTourId)
            .putString("sel_card", selectedCardId)
            .apply()
    }

    private fun selectedTour(): Tour? = tours.firstOrNull { it.id == selectedTourId }

    private fun selectedCard(): Card? = selectedTour()?.cards?.firstOrNull { it.id == selectedCardId }

    private fun dateLabel(s: String): String {
        val m = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$").find(s) ?: return ""
        val wd = arrayOf("일", "월", "화", "수", "목", "금", "토")
        return try {
            val cal = java.util.Calendar.getInstance()
            cal.set(m.groupValues[1].toInt(), m.groupValues[2].toInt() - 1, m.groupValues[3].toInt())
            "${m.groupValues[2]}/${m.groupValues[3]}(${wd[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1]})"
        } catch (e: Exception) {
            ""
        }
    }

    private fun renderAll() {
        spinnerUpdating = true
        val names = tours.map { t ->
            val d = if (t.date.isNotBlank()) dateLabel(t.date) + " " else ""
            d + t.title.ifBlank { "임장" } + " · " + t.cards.size + "곳"
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        tourSpinner.adapter = adapter
        val idx = tours.indexOfFirst { it.id == selectedTourId }
        if (idx >= 0) tourSpinner.setSelection(idx, false)
        spinnerUpdating = false
        updateTourInfo()
        renderCards()
        renderSelectedLabel()
    }

    private fun updateTourInfo() {
        val t = selectedTour()
        tourInfo.text = if (t == null) {
            "저장된 임장 일정이 없습니다. 임장카드 웹에서 일정을 만들어 주세요."
        } else {
            val parts = ArrayList<String>()
            if (t.date.isNotBlank()) parts.add(t.date)
            if (t.time.isNotBlank()) parts.add(t.time)
            if (t.meet.isNotBlank()) parts.add("집결 " + t.meet)
            parts.joinToString(" · ")
        }
    }

    private fun renderCards() {
        cardsBox.removeAllViews()
        val list = selectedTour()?.cards ?: emptyList()
        if (list.isEmpty()) {
            cardsBox.addView(
                makeText("이 일정에 매물 카드가 없습니다.", 14f, C_MUTED).apply {
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                }
            )
            return
        }
        list.forEachIndexed { i, c ->
            val selected = c.id == selectedCardId
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(
                    if (selected) C_PRIMARY_SOFT else C_CARD,
                    14,
                    if (selected) 2 else 1,
                    if (selected) C_PRIMARY else C_LINE
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { selectCard(c.id) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            card.layoutParams = lp

            val headText = (if (selected) "✓ " else "") + (i + 1) + ". " +
                c.apt.ifBlank { "(단지명 없음)" } + (if (c.dong.isNotBlank()) " " + c.dong else "")
            val head = makeText(headText, 16f, C_TEXT, true)
            card.addView(head)

            val subParts = ArrayList<String>()
            if (c.deal.isNotBlank()) subParts.add(c.deal)
            if (c.price.isNotBlank()) subParts.add(c.price)
            if (c.time.isNotBlank()) subParts.add(c.time)
            if (subParts.isNotEmpty()) {
                card.addView(makeText(subParts.joinToString(" · "), 14f, C_PRIMARY, true).apply {
                    setPadding(0, dp(3), 0, 0)
                })
            }
            if (c.memo.isNotBlank()) {
                card.addView(makeText(c.memo, 12.5f, C_MUTED).apply {
                    setPadding(0, dp(5), 0, 0)
                    maxLines = 4
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            cardsBox.addView(card)
        }
    }

    private fun selectCard(id: String) {
        selectedCardId = id
        saveSelection()
        renderCards()
        renderSelectedLabel()
    }

    private fun renderSelectedLabel() {
        val c = selectedCard()
        selectedLabel.text = if (c == null) {
            "녹음할 매물을 탭해 선택하세요"
        } else {
            val extra = listOf(c.deal, c.price).filter { it.isNotBlank() }.joinToString(" ")
            "선택: " + c.apt + (if (c.dong.isNotBlank()) " " + c.dong else "") +
                (if (extra.isNotBlank()) " ($extra)" else "")
        }
    }

    private fun loadData(showToast: Boolean) {
        if (pin.isEmpty()) return
        val p = pin
        io.execute {
            try {
                val data = Supabase.getRow(p, Supabase.DATA_ID)
                val parsed = data?.let { parseImjang(it) } ?: ImjangData("", emptyList())
                if (data != null) prefs.edit().putString("cache_data", data.toString()).apply()
                main.post {
                    tours = parsed.tours
                    normalizeSelection(parsed.activeId)
                    renderAll()
                    if (showToast) {
                        Toast.makeText(
                            this@MainActivity,
                            if (parsed.tours.isEmpty()) "임장 일정이 비어 있습니다" else "임장카드를 불러왔습니다",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (e: Exception) {
                main.post {
                    if (isAuthError(e)) {
                        lockWithMessage("PIN이 바뀌었거나 만료되었습니다. 다시 넣어 주세요.")
                    } else if (showToast) {
                        Toast.makeText(this@MainActivity, "새로고침 실패: " + friendlyError(e), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 녹음

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun onRecordButton() {
        if (uiRecording || RecordingService.isRecording) {
            val i = Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP)
            startService(i)
            recordBtn.isEnabled = false
            recordBtn.text = "⏳ 녹음 마무리 중…"
            statusText.text = "녹음을 마무리하는 중…"
            return
        }
        if (processing) {
            Toast.makeText(this, "변환/저장이 끝난 뒤에 다시 시도해 주세요", Toast.LENGTH_SHORT).show()
            return
        }
        if (selectedTourId.isEmpty() || selectedCardId.isEmpty()) {
            statusText.text = "먼저 매물 카드를 탭해 녹음할 대상을 선택해 주세요."
            Toast.makeText(this, "매물 카드를 먼저 선택해 주세요", Toast.LENGTH_SHORT).show()
            return
        }
        val need = ArrayList<String>()
        if (!hasMic()) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) {
            permLauncher.launch(need.toTypedArray())
            return
        }
        beginRecordingFlow()
    }

    private fun beginRecordingFlow() {
        if (uiRecording || RecordingService.isRecording || processing) return
        if (!hasMic()) {
            statusText.text = "마이크 권한이 없어 녹음할 수 없습니다."
            return
        }
        val c = selectedCard()
        if (selectedTourId.isEmpty() || c == null) {
            statusText.text = "먼저 매물 카드를 탭해 녹음할 대상을 선택해 주세요."
            Toast.makeText(this, "매물 카드를 먼저 선택해 주세요", Toast.LENGTH_SHORT).show()
            return
        }
        val file = RecordingService.newOutputFile(this)
        lastTargetTourId = selectedTourId
        lastTargetCardId = selectedCardId
        lastTargetLabel = (c.apt + " " + c.dong).trim()
        lastAudioPath = file.absolutePath
        lastStartMs = System.currentTimeMillis()
        lastTranscript = null
        lastSaved = false
        prefs.edit()
            .putString("rec_tour", lastTargetTourId)
            .putString("rec_card", lastTargetCardId)
            .putString("rec_label", lastTargetLabel)
            .apply()
        hideResult()
        uiRecording = true
        timerText.text = "00:00"
        val i = Intent(this, RecordingService::class.java)
            .setAction(RecordingService.ACTION_START)
            .putExtra(RecordingService.EXTRA_PATH, file.absolutePath)
        ContextCompat.startForegroundService(this, i)
        refreshRecordingUi()
        statusText.text = "녹음 중 · 화면을 꺼도 계속됩니다"
    }

    private fun styleRecordButton(recording: Boolean) {
        recordBtn.background = rounded(if (recording) C_DANGER else C_PRIMARY, 16)
        recordBtn.setTextColor(Color.WHITE)
    }

    private fun refreshRecordingUi() {
        if (uiRecording) {
            recordBtn.text = "⏹️ 정지 및 메모 저장"
            styleRecordButton(true)
            main.removeCallbacks(ticker)
            main.post(ticker)
        } else {
            recordBtn.text = "🎙️ 녹음 시작"
            styleRecordButton(false)
            main.removeCallbacks(ticker)
        }
        recordBtn.isEnabled = !processing
    }

    private fun onRecordingStopped(path: String, startMs: Long, err: String?) {
        uiRecording = false
        processing = false
        main.removeCallbacks(ticker)
        timerText.text = "00:00"
        refreshRecordingUi()
        val f = if (path.isBlank()) null else File(path)
        if (f == null || !f.exists() || f.length() < 2000L) {
            recordBtn.isEnabled = true
            statusText.text = "녹음 파일이 만들어지지 않았습니다"
            showResult(
                "",
                "⚠️ 녹음 실패",
                if (err.isNullOrBlank()) "녹음이 너무 짧았거나 마이크를 사용할 수 없었습니다. 다시 녹음해 주세요." else err,
                showCopy = false, showRetry = false
            )
            return
        }
        lastAudioPath = path
        lastStartMs = if (startMs > 0) startMs else System.currentTimeMillis()
        lastTranscript = null
        lastSaved = false
        if (lastTargetTourId.isEmpty()) lastTargetTourId = prefs.getString("rec_tour", "") ?: ""
        if (lastTargetCardId.isEmpty()) lastTargetCardId = prefs.getString("rec_card", "") ?: ""
        if (lastTargetLabel.isEmpty()) lastTargetLabel = prefs.getString("rec_label", "") ?: ""
        transcribeAndSave()
    }

    // ------------------------------------------------------------------ STT + 메모 저장

    private fun transcribeAndSave() {
        if (processing) return
        val path = lastAudioPath
        if (path.isNullOrBlank() || !File(path).exists()) {
            Toast.makeText(this, "녹음 파일이 없습니다. 다시 녹음해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        if (pin.isEmpty()) {
            showResult("", "⚠️ 잠금 상태", "잠금을 풀고 다시 시도해 주세요.", showCopy = false, showRetry = false)
            return
        }
        processing = true
        recordBtn.isEnabled = false
        showResult("", "🎧 음성을 텍스트로 변환하는 중…", "녹음 길이에 따라 10초~1분 정도 걸립니다.", false, false)
        statusText.text = "🎧 텍스트로 변환 중…"

        val tourId = lastTargetTourId.ifEmpty { selectedTourId }
        val cardId = lastTargetCardId.ifEmpty { selectedCardId }
        val startMs = lastStartMs
        val p = pin

        io.execute {
            try {
                var transcript = lastTranscript
                if (transcript.isNullOrBlank()) {
                    val stt = try {
                        Supabase.getRow(p, Supabase.STT_ID)
                    } catch (e: Exception) {
                        if (isAuthError(e)) throw e
                        null
                    }
                    val key = stt?.optString("geminiKey", "")?.ifBlank { null } ?: sttKey
                    val model = stt?.optString("model", "")?.ifBlank { null } ?: sttModel
                    if (key.isBlank()) {
                        throw IllegalStateException("STT API 키가 서버에 없습니다. 임장카드 웹 설정을 확인해 주세요.")
                    }
                    val bytes = File(path).readBytes()
                    if (bytes.size > MAX_AUDIO_BYTES) {
                        val mb = bytes.size / 1024 / 1024
                        throw IllegalStateException("녹음 파일이 너무 큽니다(${mb}MB). 25분 이내로 나눠 녹음해 주세요.")
                    }
                    transcript = Gemini.transcribe(key, model, bytes)
                    if (transcript.isBlank()) throw IllegalStateException("변환된 텍스트가 비어 있습니다.")
                    sttKey = key
                    sttModel = model
                    prefs.edit().putString("stt_key", key).putString("stt_model", model).apply()
                    lastTranscript = transcript
                }

                val transcriptNow = transcript
                main.post {
                    showResult(transcriptNow, "💾 임장카드에 저장하는 중…", "", showCopy = true, showRetry = false)
                    statusText.text = "💾 임장카드 저장 중…"
                }

                // 반드시 최신 데이터를 다시 받아와 선택한 카드의 memo 뒤에만 이어 붙인다
                val data = Supabase.getRow(p, Supabase.DATA_ID)
                    ?: throw IllegalStateException("서버에서 임장카드 데이터를 찾을 수 없습니다.")
                val arr: JSONArray = data.optJSONArray("tours")
                    ?: throw IllegalStateException("임장카드 데이터 형식이 올바르지 않습니다.")
                var tourJson: JSONObject? = null
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i)
                    if (t != null && t.optString("id") == tourId) {
                        tourJson = t
                        break
                    }
                }
                if (tourJson == null) {
                    throw IllegalStateException("선택한 일정을 임장카드에서 찾을 수 없습니다. (웹에서 삭제되었을 수 있어요)")
                }
                val cardsArr = tourJson.optJSONArray("cards") ?: JSONArray()
                var cardJson: JSONObject? = null
                for (i in 0 until cardsArr.length()) {
                    val c = cardsArr.optJSONObject(i)
                    if (c != null && c.optString("id") == cardId) {
                        cardJson = c
                        break
                    }
                }
                if (cardJson == null) {
                    throw IllegalStateException("선택한 매물 카드를 임장카드에서 찾을 수 없습니다. (웹에서 삭제되었을 수 있어요)")
                }

                val hm = SimpleDateFormat("HH:mm", Locale.KOREA).format(Date(startMs))
                val oldMemo = cardJson.optString("memo", "")
                // 임장카드 메모에는 녹음 시각([HH:MM])을 넣지 않고 정리된 텍스트만 이어 붙인다
                val addition = transcriptNow.trim()
                val newMemo = if (oldMemo.trim().isEmpty()) addition else oldMemo.trimEnd() + "\n" + addition
                cardJson.put("memo", newMemo)
                data.put("updatedAt", isoNowUtc())
                Supabase.saveRow(p, Supabase.DATA_ID, data)

                val merged = parseImjang(data)
                val cardLabel = lastTargetLabel.ifBlank {
                    (cardJson.optString("apt") + " " + cardJson.optString("dong")).trim()
                }
                lastSaved = true
                processing = false
                main.post {
                    tours = merged.tours
                    normalizeSelection(data.optString("activeId", selectedTourId))
                    renderAll()
                    refreshRecordingUi()
                    showResult(transcriptNow, "✅ 임장카드 현장 메모에 저장됨 · $cardLabel", "", showCopy = true, showRetry = false)
                    statusText.text = "저장 완료 · $hm"
                    Toast.makeText(this@MainActivity, "임장카드 현장 메모에 저장했습니다", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                processing = false
                val msg = friendlyError(e)
                val savedTranscript = lastTranscript
                main.post {
                    recordBtn.isEnabled = true
                    if (savedTranscript.isNullOrBlank()) {
                        showResult("", "⚠️ " + msg, "녹음 파일은 기기에 남아 있습니다. 다시 시도해 주세요.", false, true)
                    } else {
                        showResult(savedTranscript, "⚠️ " + msg, "변환된 텍스트는 위에 있습니다. 다시 시도하면 저장만 다시 합니다.", true, true)
                    }
                    statusText.text = "변환/저장 실패 · 다시 시도할 수 있습니다"
                }
            }
        }
    }

    private fun isoNowUtc(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun isAuthError(e: Exception): Boolean {
        val m = e.message ?: return false
        return m == "bad_pin" || m == "locked" || m == "no_pin"
    }

    private fun friendlyError(e: Exception): String {
        val msg = e.message ?: e.javaClass.simpleName
        return when {
            msg == "bad_pin" -> "PIN이 바뀌었거나 만료되었습니다. 잠금 후 다시 로그인해 주세요."
            msg == "locked" -> "시도가 너무 많아 잠시 잠겼습니다. 10분 뒤에 다시 시도해 주세요."
            msg == "no_pin" -> "아직 관리자 PIN이 설정되지 않았습니다."
            e is java.io.IOException -> "네트워크 연결을 확인해 주세요. ($msg)"
            else -> msg
        }
    }

    // ------------------------------------------------------------------ 결과 UI

    private fun showResult(
        transcript: String,
        status: String,
        hint: String,
        showCopy: Boolean,
        showRetry: Boolean
    ) {
        resultBox.visibility = View.VISIBLE
        resultStatus.text = status
        resultStatus.setTextColor(if (status.startsWith("⚠️")) C_DANGER else C_PRIMARY)
        resultText.text = transcript
        resultText.visibility = if (transcript.isBlank()) View.GONE else View.VISIBLE
        resultHint.text = hint
        resultHint.visibility = if (hint.isBlank()) View.GONE else View.VISIBLE
        copyBtn.visibility = if (showCopy) View.VISIBLE else View.GONE
        retryBtn.visibility = if (showRetry) View.VISIBLE else View.GONE
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun hideResult() {
        if (::resultBox.isInitialized) resultBox.visibility = View.GONE
    }

    private fun copyResult() {
        val t = resultText.text.toString()
        if (t.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("임장 녹음", t))
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, "클립보드에 복사했습니다", Toast.LENGTH_SHORT).show()
        }
    }
}
