package com.sindonga.imjangrecorder

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 임장카드(index.html 의 🚗 임장안내)와 같은 Supabase contract_admin RPC 를 사용한다.
 * PIN 과 Gemini API 키는 서버(contract_admin)에서만 다루며 앱 소스에는 넣지 않는다.
 */
object Supabase {
    const val URL = "https://rwpcljwjppygavcinwtc.supabase.co"
    const val KEY = "sb_publishable_ptuVWD-SgGj_fZUrXcRkWA_nbdQl4Vy"
    const val DATA_ID = "__TPL:imjang:v1:data__"
    const val STT_ID = "__TPL:imjang:v1:stt__"

    class RpcError(message: String) : Exception(message)

    private fun postRpc(pin: String, action: String, payload: JSONObject): JSONObject {
        val body = JSONObject()
            .put("p_pin", pin)
            .put("p_action", action)
            .put("p_payload", payload)
        val conn = URL("$URL/rest/v1/rpc/contract_admin").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 40000
            conn.doOutput = true
            conn.setRequestProperty("apikey", KEY)
            conn.setRequestProperty("Authorization", "Bearer $KEY")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val json = try {
                JSONObject(text)
            } catch (e: Exception) {
                JSONObject()
            }
            if (code !in 200..299) {
                val msg = json.optString("message", "HTTP $code")
                throw RpcError(if (msg.isBlank()) "HTTP $code" else msg)
            }
            if (json.has("error") && !json.optBoolean("ok", false)) {
                throw RpcError(json.optString("error", "fail"))
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    /** get 결과 data. 행이 없으면(null=not_found) null 을 돌려주고, PIN 오류 등은 RpcError 로 던진다. */
    fun getRow(pin: String, id: String): JSONObject? {
        try {
            val res = postRpc(pin, "get", JSONObject().put("id", id))
            if (!res.optBoolean("ok", false)) throw RpcError(res.optString("error", "fail"))
            return res.optJSONObject("data")
        } catch (e: RpcError) {
            if (e.message == "not_found") return null
            throw e
        }
    }

    fun saveRow(pin: String, id: String, data: JSONObject) {
        val res = postRpc(pin, "save", JSONObject().put("id", id).put("data", data))
        if (!res.optBoolean("ok", false)) throw RpcError(res.optString("error", "fail"))
    }
}
