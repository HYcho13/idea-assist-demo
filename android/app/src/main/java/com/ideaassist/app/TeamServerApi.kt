package com.ideaassist.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * 팀 서버(idea-support-server) 클라이언트. 웹의 src/demo/server-api.js와 같은 흐름이다.
 * 앱에는 AI 키를 두지 않는다: 단어 추출과 AI 생성은 모두 서버가 하고, 앱은 게스트 토큰만 보관한다.
 */
class TeamServerApi(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val tokens: TokenStore,
    private val transport: Transport = HttpTransport(),
) {
    /** 요청 하나를 보내고 (상태 코드, 본문, Retry-After)를 돌려준다. 테스트에서는 가짜로 바꿔 끼운다. */
    fun interface Transport {
        fun send(method: String, url: String, body: String?, token: String?): Response

        /**
         * 스트리밍(NDJSON) 요청: 성공(2xx)이면 받은 줄마다 onLine을 부르고 빈 본문을 돌려준다. 실패면 send와 같다.
         * 기본 구현은 한 번에 받은 본문을 줄로 나눈다(테스트용 가짜 전송).
         */
        fun sendStreaming(method: String, url: String, body: String?, token: String?, onLine: (String) -> Unit): Response {
            val response = send(method, url, body, token)
            if (response.status !in 200..299) return response
            response.body.lineSequence().forEach(onLine)
            return Response(response.status, "", response.retryAfter)
        }
    }
    data class Response(val status: Int, val body: String, val retryAfter: String? = null)

    /** 발급받은 토큰만 저장한다. 게스트 비밀번호는 저장하지 않는다. */
    interface TokenStore {
        fun read(): String?
        fun write(value: String?)
    }

    class ServerException(message: String, val status: Int, val code: String? = null) : IOException(message)

    data class Word(val id: String, val text: String)
    data class Category(val id: String, val name: String, val kind: String, val guideType: String)
    data class Idea(val id: String, val categoryId: String, val words: List<Word>, val title: String, val content: String, val source: String, val guideLabel: String)
    data class Guide(val label: String, val requirementsLabel: String, val summary: String, val requirements: List<String>, val steps: List<String>, val source: String)

    private var auth: JSONObject? = tokens.read()?.let { runCatching { JSONObject(it) }.getOrNull() }?.takeIf { it.optString("accessToken").isNotBlank() }
    private var categoryCache: List<Category>? = null

    val account: String get() = auth?.optString("id").orEmpty()

    private fun url(path: String) = baseUrl.trimEnd('/') + "/" + path.trimStart('/')

    private fun raw(method: String, path: String, body: JSONObject? = null, token: String? = null): JSONObject {
        val response = try {
            transport.send(method, url(path), body?.toString(), token)
        } catch (failure: IOException) {
            throw ServerException("팀 서버에 연결하지 못했어요. 인터넷 연결이나 서버 상태를 확인해 주세요.", 0)
        }
        val data = parse(response.body)
        if (response.status !in 200..299) fail(response, data)
        return data ?: throw ServerException("팀 서버 응답을 읽지 못했어요.", response.status)
    }

    private fun parse(body: String) = runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()

    private fun fail(response: Response, data: JSONObject?): Nothing {
        val message = data?.optString("message")?.takeIf { it.isNotBlank() } ?: "팀 서버 요청이 실패했어요. (HTTP ${response.status})"
        val withRetry = if (response.status == 429 && !response.retryAfter.isNullOrBlank()) "$message ${response.retryAfter}초 뒤에 다시 시도해 주세요." else message
        throw ServerException(withRetry, response.status, data?.optString("code")?.takeIf { it.isNotBlank() })
    }

    /** NDJSON 스트림: delta 줄은 onPartial(제목, 본문)로 넘기고 done 줄의 결과를 돌려준다. */
    private fun rawStream(path: String, body: JSONObject, token: String, onPartial: (String, String) -> Unit): JSONObject {
        var done: JSONObject? = null
        val response = try {
            transport.sendStreaming("POST", url(path), body.toString(), token) { line ->
                if (line.isBlank()) return@sendStreaming
                val event = parse(line) ?: throw ServerException("팀 서버 응답을 읽지 못했어요.", 200)
                when (event.optString("type")) {
                    "delta" -> onPartial(event.optString("title"), event.optString("content"))
                    "done" -> done = event
                    "error" -> {
                        val message = event.optString("message").ifBlank { "팀 서버에서 생성하지 못했어요." }
                        val retry = event.optString("retryAfter").takeIf { it.isNotBlank() && it != "null" }
                        throw ServerException(if (retry != null) "$message ${retry}초 뒤에 다시 시도해 주세요." else message, if (event.optInt("code") == 1107) 429 else 502, event.optString("code"))
                    }
                }
            }
        } catch (failure: ServerException) {
            throw failure
        } catch (failure: IOException) {
            throw ServerException("팀 서버 연결이 중간에 끊겼어요. 다시 시도해 주세요.", 0)
        }
        if (response.status !in 200..299) fail(response, parse(response.body))
        return done ?: throw ServerException("팀 서버 응답이 중간에 끊겼어요. 다시 시도해 주세요.", 0)
    }

    // 브라우저(앱 설치)마다 일회용 게스트 계정을 만들어 로그인 화면 없이 쓴다 (웹과 같은 ADR-008).
    private fun signInAsGuest(): JSONObject {
        val id = "guest_" + randomPart()
        val pw = randomPart() + randomPart()
        raw("POST", "app/user/sign-up", JSONObject().put("id", id).put("pw", pw).put("email", "$id@guest.idea-assist.app").put("name", "게스트").put("birth", "2000-01-01"))
        val issued = raw("POST", "app/user/login", JSONObject().put("id", id).put("pw", pw))
        val value = JSONObject().put("accessToken", issued.getString("accessToken")).put("refreshToken", issued.optString("refreshToken")).put("id", id)
        auth = value
        tokens.write(value.toString())
        return value
    }

    private fun call(method: String, path: String, body: JSONObject? = null): JSONObject = authed { token -> raw(method, path, body, token) }

    @Synchronized
    private fun authed(request: (String) -> JSONObject): JSONObject {
        val current = auth ?: signInAsGuest()
        try {
            return request(current.getString("accessToken"))
        } catch (failure: ServerException) {
            if (failure.status != 401) throw failure
        }
        // 토큰이 만료됐으면 한 번 갱신하고, 그래도 안 되면 새 게스트로 바꾼다.
        val renewed = try {
            val refreshed = raw("POST", "app/user/refresh-token", JSONObject().put("refreshToken", current.optString("refreshToken")))
            JSONObject(current.toString()).put("accessToken", refreshed.getString("accessToken")).also { auth = it; tokens.write(it.toString()) }
        } catch (_: ServerException) {
            auth = null; tokens.write(null); signInAsGuest()
        }
        return request(renewed.getString("accessToken"))
    }

    /** onPartial이 있으면 스트리밍 API를 쓰고, 서버에 아직 없으면(404·405) 일반 생성으로 다시 요청한다. */
    private fun generate(path: String, body: JSONObject, onPartial: ((String, String) -> Unit)?): JSONObject {
        if (onPartial == null) return call("POST", path, body)
        return try {
            authed { token -> rawStream("$path/stream", body, token, onPartial) }
        } catch (failure: ServerException) {
            if (failure.status != 404 && failure.status != 405) throw failure
            call("POST", path, body)
        }
    }

    fun categories(): List<Category> = categoryCache ?: call("GET", "app/categories").optJSONArray("items").orEmpty().map { item ->
        Category(item.getString("id"), item.getString("name"), item.optString("kind"), item.optString("guideType", "general"))
    }.also { categoryCache = it }

    /** 앱의 분야(food/program/contest/custom)를 서버 카테고리로 바꾼다. 직접 주제는 서버가 맞는 단어로 새로 만든다. */
    fun resolveCategory(appCategoryId: String, topic: String = ""): Category {
        if (appCategoryId == "custom") {
            val created = call("POST", "app/categories", JSONObject().put("name", topic).put("guideType", "general")).getJSONObject("category")
            categoryCache = null
            return Category(created.getString("id"), created.getString("name"), created.optString("kind"), created.optString("guideType", "general"))
        }
        val guideType = GUIDE_TYPES[appCategoryId] ?: throw ServerException("사용할 수 없는 분야입니다.", 400)
        return categories().firstOrNull { it.kind == "default" && it.guideType == guideType }
            ?: throw ServerException("팀 서버에서 이 분야를 찾지 못했어요.", 404)
    }

    fun draw(serverCategoryId: String, lockedWordIds: List<String> = emptyList(), previousWordIds: List<String> = emptyList()): List<Word> =
        call("POST", "app/words/draw", JSONObject().put("categoryId", serverCategoryId).put("lockedWordIds", JSONArray(lockedWordIds)).put("previousWordIds", JSONArray(previousWordIds)))
            .getJSONArray("words").let { words -> (0 until words.length()).map { words.getJSONObject(it).toWord() } }

    /** 내 단어는 서버에 등록해 아이디를 받아야 고정·생성에 쓸 수 있다 (같은 글자는 같은 아이디). */
    fun addMyWord(text: String): Word = call("POST", "app/words/mine", JSONObject().put("text", text)).getJSONObject("word").toWord()

    /** onPartial(제목, 본문)을 주면 생성 중인 글을 받는 대로 알려 준다(작업 스레드에서 불린다). */
    fun createIdea(serverCategoryId: String, wordIds: List<String>, direction: String = "", onPartial: ((String, String) -> Unit)? = null): Idea =
        generate("app/ideas", JSONObject().put("categoryId", serverCategoryId).put("wordIds", JSONArray(wordIds)).apply { if (direction.isNotBlank()) put("direction", direction) }, onPartial)
            .getJSONObject("idea").toIdea()

    fun recombine(serverIdeaId: String, onPartial: ((String, String) -> Unit)? = null): Idea =
        generate("app/ideas/$serverIdeaId/recombine", JSONObject(), onPartial).getJSONObject("idea").toIdea()

    fun guide(serverIdeaId: String): Guide = call("POST", "app/ideas/$serverIdeaId/guide", JSONObject()).getJSONObject("guide").let { guide ->
        Guide(
            label = guide.optString("label", "실행 계획"),
            requirementsLabel = guide.optString("requirementsLabel", "준비할 것"),
            summary = guide.optString("summary"),
            requirements = guide.optJSONArray("requirements").orEmpty().map { listOf(it.optString("name"), it.optString("detail")).filter(String::isNotBlank).joinToString(": ") },
            steps = guide.optJSONArray("steps").orEmpty().map { step -> listOf(step.optString("title"), step.optString("description")).filter(String::isNotBlank).joinToString(" · ") },
            source = guide.optString("source"),
        )
    }

    private fun JSONObject.toWord() = Word(getString("id"), getString("text"))
    private fun JSONObject.toIdea() = Idea(
        id = getString("id"),
        categoryId = getString("categoryId"),
        words = getJSONArray("words").let { words -> (0 until words.length()).map { words.getJSONObject(it).toWord() } },
        title = getString("title"),
        content = getString("content"),
        source = optString("source"),
        guideLabel = optString("guideLabel", "실행 계획"),
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://daelim.minq.live/team3/"
        private val GUIDE_TYPES = mapOf("food" to "food", "program" to "software", "contest" to "contest")
        private fun randomPart() = UUID.randomUUID().toString().replace("-", "").take(16)
        private fun JSONArray?.orEmpty(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

        /** 서버로 보내는 방향 = 사용자가 쓴 조건 + 고른 발전 방향 (최대 200자). 웹의 serverDirection과 같다. */
        fun direction(condition: String, directionLabel: String?): String =
            listOf(condition.trim(), directionLabel.orEmpty().trim()).filter { it.isNotEmpty() }.joinToString(" · ").take(200)

        /** 서버의 잠금 단어 순서가 바뀌어 와도 사용자가 고정한 칸은 그대로 둔다. */
        fun keepLockedSlots(previous: List<Word>, locks: Set<Int>, drawn: List<Word>): List<Word> {
            val lockedIds = locks.mapNotNull { previous.getOrNull(it)?.id }.toSet()
            val free = drawn.filter { it.id !in lockedIds }.toMutableList()
            return (0..2).map { index ->
                if (index in locks) drawn.firstOrNull { it.id == previous.getOrNull(index)?.id } ?: free.removeAt(0)
                else free.removeAt(0)
            }
        }

        fun firstSentence(text: String): String {
            val value = text.trim()
            return (Regex("^(.+?[.!?。])(\\s|$)", RegexOption.DOT_MATCHES_ALL).find(value)?.groupValues?.get(1) ?: value).take(300)
        }
    }
}

/** 실제 HTTPS 요청. 메인 스레드에서 부르면 안 되므로 AppSession의 작업 스레드에서만 쓴다. */
class HttpTransport(private val timeoutMs: Int = 15_000) : TeamServerApi.Transport {
    override fun send(method: String, url: String, body: String?, token: String?): TeamServerApi.Response {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Accept", "application/json")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
            return TeamServerApi.Response(status, text, connection.getHeaderField("Retry-After"))
        } finally {
            connection.disconnect()
        }
    }

    override fun sendStreaming(method: String, url: String, body: String?, token: String?, onLine: (String) -> Unit): TeamServerApi.Response {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = timeoutMs
            // 줄 사이 최대 대기 시간. 서버 전체 제한(20초)보다 조금 길게 둔다.
            connection.readTimeout = timeoutMs + 10_000
            connection.setRequestProperty("Accept", "application/x-ndjson")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                val text = connection.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
                return TeamServerApi.Response(status, text, connection.getHeaderField("Retry-After"))
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines -> lines.forEach(onLine) }
            return TeamServerApi.Response(status, "")
        } finally {
            connection.disconnect()
        }
    }
}
