package com.folio.translator

import android.util.Base64
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class GeminiException(msg: String, val retryable: Boolean) : Exception(msg)

class Gemini(private val key: String, private val model: String) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    suspend fun generate(prompt: String, jpeg: ByteArray?, json: Boolean): String {
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (jpeg != null) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject().put("mime_type", "image/jpeg").put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                )
            )
        }
        val gen = JSONObject().put("temperature", 0.3)
        if (json) gen.put("responseMimeType", "application/json")
        val safety = JSONArray()
        listOf(
            "HARM_CATEGORY_HARASSMENT", "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT", "HARM_CATEGORY_DANGEROUS_CONTENT"
        ).forEach { safety.put(JSONObject().put("category", it).put("threshold", "BLOCK_NONE")) }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", gen)
            .put("safetySettings", safety)
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return suspendCancellableCoroutine { cont ->
            val call = http.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(GeminiException("Network: ${e.message}", true))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        try {
                            val txt = r.body?.string().orEmpty()
                            cont.resume(parse(r.code, txt))
                        } catch (e: GeminiException) {
                            cont.resumeWithException(e)
                        } catch (e: Exception) {
                            cont.resumeWithException(GeminiException("Bad response: ${e.message}", true))
                        }
                    }
                }
            })
        }
    }

    private fun parse(code: Int, txt: String): String {
        if (code !in 200..299) {
            val m = try {
                JSONObject(txt).getJSONObject("error").getString("message")
            } catch (e: Exception) {
                txt.take(160)
            }
            throw GeminiException("HTTP $code: $m", code == 429 || code >= 500)
        }
        val parts = JSONObject(txt).optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) sb.append(parts.getJSONObject(i).optString("text"))
        return sb.toString()
    }
}
