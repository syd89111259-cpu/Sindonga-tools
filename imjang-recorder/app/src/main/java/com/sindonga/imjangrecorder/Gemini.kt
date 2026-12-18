package com.sindonga.imjangrecorder

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 임장 현장 녹음(.m4a)을 Gemini REST API 로 듣고 임장 핵심 항목 중심으로 분석·정리한다. */
object Gemini {
    class GeminiError(message: String, val notFound: Boolean = false) : Exception(message)

    private val FALLBACK_MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.5-flash",
        "gemini-flash-lite-latest",
        "gemini-flash-latest",
        "gemini-2.5-flash"
    )

    private const val PROMPT =
        "너는 한국 부동산 공인중개사의 아파트 임장 현장 대화 녹음을 정리하는 도우미다. " +
            "녹음된 한국어 대화를 듣고 인사말·군더더기·잡담은 빼고, 임장카드 '현장 메모'에 바로 쓸 수 있게 핵심만 구조화해 정리하라.\n\n" +
            "아래 항목 중 대화에서 실제로 언급된 것만 골라 간결하게 한 줄(또는 짧은 bullet)로 적어라. 언급되지 않은 항목은 아예 쓰지 마라.\n" +
            "· 비번/출입: 공동현관·세대 비번, 출입 방법 등\n" +
            "· 입주/만기: 입주 가능일, 세입자 만기, 공실 여부 등\n" +
            "· 주차: 주차 대수, 지정/기계식/자주식 등\n" +
            "· 상태/수리: 누수, 결로, 도배/장판, 가전 옵션, 수리 필요 사항 등\n" +
            "· 특이사항: 가격 조정, 조건, 집주인/세입자 요청 등\n\n" +
            "위 항목에 딱 맞지 않는 짧은 메모(예: 단순 한 마디 메모)라면 자연스러운 1~2줄 핵심 요약으로 정리하라. " +
            "숫자·금액·날짜·호수·비번은 들린 그대로 정확히 적고, 확실하지 않은 내용은 지어내지 말고 '(불확실)'로 표시하라. " +
            "마크다운 기호(** 또는 ##)는 쓰지 말고 '·' 또는 '-'만 써서 임장카드 현장 메모 창에서 바로 읽기 좋은 깔끔한 일반 텍스트로 출력하라. " +
            "항목 이름 뒤에 내용을 바로 쓰는 형식으로 출력하라. 예: '· 비번/출입: 공동현관 1234#'"

    fun transcribe(apiKey: String, preferredModel: String, audio: ByteArray): String {
        val b64 = Base64.encodeToString(audio, Base64.NO_WRAP)
        val models = LinkedHashSet<String>()
        if (preferredModel.isNotBlank()) models.add(preferredModel.trim())
        models.addAll(FALLBACK_MODELS)
        var lastErr = GeminiError("unknown")
        for (m in models) {
            try {
                val text = callOnce(apiKey, m, b64)
                if (text.isNotBlank()) return text
                lastErr = GeminiError("빈 응답")
            } catch (e: GeminiError) {
                lastErr = e
                if (!e.notFound) throw e
            }
        }
        throw lastErr
    }

    private fun callOnce(apiKey: String, model: String, b64: String): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/" +
            URLEncoder.encode(model, "UTF-8") +
            ":generateContent?key=" + URLEncoder.encode(apiKey, "UTF-8")
        val parts = JSONArray()
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "audio/mp4").put("data", b64)
                )
            )
            .put(JSONObject().put("text", PROMPT))
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0.2))

        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 20000
            conn.readTimeout = 240000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                var msg = "HTTP $code"
                try {
                    val m = JSONObject(text).optJSONObject("error")?.optString("message", "") ?: ""
                    if (m.isNotBlank()) msg = "$msg $m"
                } catch (_: Exception) {
                }
                val lower = msg.lowercase()
                val notFound = code == 404 || lower.contains("not_found") ||
                    lower.contains("no longer available") || lower.contains("not supported")
                throw GeminiError(msg, notFound)
            }
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw GeminiError("응답을 해석하지 못했습니다")
            }
            val sb = StringBuilder()
            val cands = json.optJSONArray("candidates")
            if (cands != null && cands.length() > 0) {
                val c = cands.optJSONObject(0)
                val content = c?.optJSONObject("content")
                val ps = content?.optJSONArray("parts")
                if (ps != null) {
                    for (j in 0 until ps.length()) {
                        val p = ps.optJSONObject(j) ?: continue
                        if (p.optBoolean("thought", false)) continue
                        val t = p.optString("text", "")
                        if (t.isNotEmpty()) sb.append(t)
                    }
                }
            }
            return sb.toString().trim()
        } finally {
            conn.disconnect()
        }
    }
}
