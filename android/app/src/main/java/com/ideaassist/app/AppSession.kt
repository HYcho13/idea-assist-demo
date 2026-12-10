package com.ideaassist.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Activity-free session: one worker, memory-only key, safe rotation and cancellation. */
class AppSession private constructor(context: Context) {
    internal var store = AppStore(context.applicationContext)
    var library = store.read()
    val preferences = context.applicationContext.getSharedPreferences("native-ui", Context.MODE_PRIVATE)
    val engine = AiEngine(context.applicationContext)
    internal var cloudConsentStore = CloudConsentStore(context.applicationContext.getSharedPreferences("cloud-consent", Context.MODE_PRIVATE))
    /** 팀 서버(daelim.minq.live/team3). 게스트 토큰만 이 앱의 SharedPreferences에 보관한다. */
    internal var server = TeamServerApi(tokens = context.applicationContext.getSharedPreferences("team-server", Context.MODE_PRIVATE).let { prefs ->
        object : TeamServerApi.TokenStore {
            override fun read() = prefs.getString("auth", null)
            override fun write(value: String?) { prefs.edit().apply { if (value == null) remove("auth") else putString("auth", value) }.apply() }
        }
    })
    /** 팀 서버 모드에서 화면의 세 단어에 대응하는 서버 단어 아이디와 서버 카테고리 아이디. */
    var wordIds: List<String> = emptyList()
    var serverCategoryId = ""
    var categoryId = "food"
    var topic = ""
    var words = DemoDomain.draw(categoryId, emptyList(), emptySet(), emptyList(), false)
    val locks = mutableSetOf<Int>()
    var condition = ""
    var useCustom = true
    var current: JSONObject? = null
    var prior: JSONObject? = null
    var dirty = false
    var screen = "home"
    var filter = "all"
    var search = ""
    var busy = false
        private set
    var operationKind = "generate"
        private set
    var status = ""
        private set
    /** 팀 서버가 보내 주는 생성 중인 (제목, 본문). 생성이 끝나면 비운다. */
    var preview: Pair<String, String>? = null
        private set
    private var previewSink: (String, String) -> Unit = { _, _ -> }
    var error = store.loadError ?: ""
    var listener: ((String) -> Unit)? = null
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var future: Future<*>? = null
    private var operation = 0
    init {
        // 기본은 팀 서버: 배포 주소와 같은 서버·단어 풀·AI 설정을 쓴다.
        engine.mode = preferences.getString("mode", "server")?.takeIf { it in listOf("server", "local", "cloud", "demo") } ?: "server"
        engine.cloudProvider = preferences.getString("cloudProvider","openai")?.takeIf { it in listOf("openai","gemini") } ?: "openai"
        engine.cloudModel = if(engine.cloudProvider=="gemini") GeminiApi.MODEL else "gpt-4.1-mini"
        library.optJSONObject("draft")?.let { draft ->
            categoryId = draft.optString("categoryId").takeIf { DemoDomain.validCategory(it) } ?: "food"
            topic = draft.optString("topic").takeIf { it.isBlank() || runCatching { DemoDomain.topic(it) }.isSuccess } ?: ""
            val restoredIds = draft.optJSONArray("wordIds")?.let { ids -> (0 until ids.length()).mapNotNull { ids.opt(it) as? String } }?.takeIf { it.size == 3 && it.all(String::isNotBlank) }
            val restoredWords = validatedDraftWords(draft.optJSONArray("words"), if (restoredIds != null) SERVER_WORD_MAX else LOCAL_WORD_MAX)
            val restoredLocks = draft.optJSONArray("locks")
            val validLocks = restoredLocks != null && restoredLocks.length() <= 2 &&
                (0 until restoredLocks.length()).all { restoredLocks.opt(it) is Int && restoredLocks.getInt(it) in 0..2 } &&
                (0 until restoredLocks.length()).map { restoredLocks.getInt(it) }.distinct().size == restoredLocks.length()
            val validCategory = DemoDomain.validCategory(draft.optString("categoryId")) && (categoryId != "custom" || topic.isNotBlank())
            val validDraft = restoredWords != null && validLocks && validCategory
            words = if (validDraft) restoredWords!! else DemoDomain.draw(categoryId, emptyList(), emptySet(), emptyList(), false)
            if (validDraft) repeat(restoredLocks!!.length()) { locks.add(restoredLocks.getInt(it)) }
            if (validDraft && restoredIds != null) { wordIds = restoredIds; serverCategoryId = draft.optString("serverCategoryId") }
            condition = draft.optString("condition").takeIf { runCatching { UserCondition.validate(it) }.isSuccess } ?: ""
            useCustom = draft.optBoolean("useCustom", true)
            current = if (validDraft) draft.optJSONObject("idea")?.let { AppStore.cleanIdea(it) } else null
            current?.let { idea ->
                if(Regex("^(자동 검증 · 규칙|직접 주제 검증 · 규칙) [0-9a-f]{6}$").matches(idea.optString("name"))) {
                    val ideas=library.getJSONArray("ideas")
                    (0 until ideas.length()).map { ideas.getJSONObject(it) }.firstOrNull { it.optString("id")==idea.optString("id") }?.let { idea.put("name",it.getString("name")) }
                }
            }
            dirty = draft.optBoolean("dirty", false) && current != null
            screen = if (current != null) "result" else "home"
        }
    }
    fun customWords(): List<String> = library.getJSONArray("customWords").let { values -> (0 until values.length()).map { values.getString(it) } }
    fun cloudConsent(provider: String) = cloudConsentStore.accepted(provider)
    fun saveCloudSettings(provider: String, key: String, consent: Boolean) {
        require(provider in listOf("openai","gemini")) { "AI 제공업체를 선택하세요." }
        val clean=if(provider=="gemini") GeminiApi.normalizeKey(key) else key.trim()
        require(clean.isNotEmpty() && (provider=="gemini" || clean.length<=512) && clean.all { it.code in 33..126 }) { "본인의 개인 API 키를 입력하고 형식을 확인해 주세요." }
        cloudConsentStore.save(provider,consent)
        check(preferences.edit().putString("mode","cloud").putString("cloudProvider",provider).commit()) { "클라우드 설정을 저장하지 못했습니다. 다시 시도하세요." }
        engine.cloudProvider=provider; engine.cloudModel=if(provider=="gemini") GeminiApi.MODEL else "gpt-4.1-mini"
        engine.apiKey=clean; engine.mode="cloud"
    }
    fun persist() {
        UserCondition.validate(condition)
        val snapshot = JSONObject(library.toString())
        snapshot.put("draft", JSONObject().put("categoryId", categoryId).put("topic",topic).put("words", JSONArray(words)).put("locks", JSONArray(locks.toList())).put("condition", condition).put("useCustom", useCustom).put("wordIds", if (wordIds.size == 3) JSONArray(wordIds) else JSONObject.NULL).put("serverCategoryId", serverCategoryId).put("idea", current?.let { AppStore.cleanIdea(it) } ?: JSONObject.NULL).put("dirty", dirty))
        store.write(snapshot)
        library = snapshot
    }
    fun notifyChanged() { listener?.invoke("state") }
    fun cancel() {
        operation++
        engine.cancel()
        future?.cancel(true)
        future = null
        busy = false
        status = "작업을 취소했습니다."
        notifyChanged()
    }
    fun prepare() = launch("로컬 AI 모델을 준비하고 있습니다…", "prepare") { progress ->
        engine.prepareLocal(progress)
        null
    }
    fun generate(type: String = "generate", direction: String? = null) {
        if (busy) return
        val conditionFailure=runCatching { UserCondition.validate(if(type=="generate") condition else current?.optString("condition") ?: condition) }.exceptionOrNull()
        if(conditionFailure!=null) { error=conditionFailure.message.orEmpty(); notifyChanged(); return }
        if (engine.mode == "server" && !serverWordsReady()) {
            error = "팀 서버 단어가 아직 없습니다. 다시 뽑기를 눌러 서버에서 단어를 받아 주세요."
            notifyChanged(); return
        }
        if (engine.mode == "local" && !engine.localReady()) {
            error = "로컬 AI 모델이 아직 없습니다. AI 설정에서 모델을 내려받거나 직접 입력한 클라우드 키를 사용해 주세요."
            notifyChanged(); return
        }
        if (engine.mode == "cloud" && engine.apiKey.isBlank()) {
            error = "클라우드 AI는 직접 입력한 API 키가 필요합니다. 키는 현재 앱 프로세스의 메모리에만 보관합니다."
            notifyChanged(); return
        }
        if(engine.mode=="cloud" && !cloudConsent(engine.cloudProvider)) {
            error="개인 API 키 설정에서 전송·API 비용 동의를 확인하고 설정을 저장해 주세요."
            notifyChanged(); return
        }
        val inputWords = words.toList()
        val inputCategory = categoryId
        val inputTopic = if(inputCategory=="custom") DemoDomain.topic(topic) else ""
        val inputCondition = UserCondition.validate(if(type=="generate") condition else current?.optString("condition") ?: condition)
        val before = current?.let { JSONObject(it.toString()) }
        val mode = engine.mode
        val model = engine.cloudModel
        val providerDirection = direction?.let { id -> DemoDomain.directions.firstOrNull { it.first == id }?.second ?: id }
        if (mode == "server") {
            val inputIds = if (type == "generate") wordIds.toList() else before?.optJSONArray("wordIds")?.let { ids -> (0 until ids.length()).map { ids.getString(it) } } ?: wordIds.toList()
            val inputServerCategory = if (type == "generate") serverCategoryId else before?.optString("serverCategoryId")?.ifBlank { serverCategoryId } ?: serverCategoryId
            launch(if (type == "elaborate") "팀 서버가 실행 가이드를 만들고 있습니다…" else "팀 서버가 세 단어를 아이디어로 연결하고 있습니다…", type) {
                serverGenerate(type, before, inputCategory, inputTopic, inputWords, inputIds, inputServerCategory, inputCondition, direction, providerDirection)
            }
            return
        }
        launch(if (type == "elaborate") "아이디어를 구체화하고 있습니다…" else "세 단어를 아이디어로 연결하고 있습니다…", type) { progress ->
            val category = DemoDomain.categoryName(inputCategory,inputTopic)
            val output = if (mode == "demo") DemoDomain.generate(inputCategory, inputWords, inputCondition, before, direction, type, topic = inputTopic)
                else engine.generate(inputCategory, category, inputWords, inputCondition, if (type == "generate") null else before, providerDirection, type, progress)
            val source = when (mode) { "demo" -> "rules"; "cloud" -> if(engine.cloudProvider=="gemini") "gemini" else "cloud"; else -> "native-llama" }
            val modelName = output.optString("model").ifBlank { when (mode) { "demo" -> "explicit-rules-demo"; "cloud" -> model; else -> AiEngine.MODEL_LABEL } }
            if (type == "elaborate") {
                require(before != null) { "먼저 아이디어를 만들어 주세요." }
                listOf("target_user", "problem", "value", "first_prototype").forEach { require(output.optString(it).isNotBlank()) { "AI 구체화 응답이 불완전합니다. 다시 시도해 주세요." } }
                require(output.getJSONArray("core_features").length() == 3 && output.has("risks")) { "AI 핵심 기능 응답이 불완전합니다." }
                JSONObject(before.toString()).put("elaboration", output).put("elaborationSource", source).put("elaborationModel", modelName).put("revision", before.optInt("revision", 1) + 1)
            } else {
                listOf("title", "one_liner", "description").forEach { require(output.optString(it).isNotBlank()) { "AI 응답이 불완전합니다. 다시 시도해 주세요." } }
                require(output.getJSONArray("steps").length() == 3) { "AI 실행 단계 응답이 불완전합니다." }
                val links = output.getJSONObject("word_links")
                listOf("material", "method", "mood").forEach { require(links.optString(it).isNotBlank()) { "AI 단어 연결 응답이 불완전합니다." } }
                AppStore.cleanIdea(output).put("id", if (type == "develop") before?.optString("id") ?: UUID.randomUUID().toString() else UUID.randomUUID().toString())
                    .put("categoryId", inputCategory).put("category", category).put("topic",inputTopic).put("used_words", JSONArray(inputWords)).put("condition", inputCondition)
                    .put("source", source).put("model", modelName).put("revision", if (type == "develop") (before?.optInt("revision", 1) ?: 0) + 1 else 1)
                    .also { if (direction != null) it.put("direction", direction).put("what_changed", "${DemoDomain.directions.firstOrNull { pair -> pair.first == direction }?.second ?: direction} 방향으로 발전시켰습니다.") }
            }
        }
    }
    fun serverWordsReady() = wordIds.size == 3 && serverCategoryId.isNotBlank()

    /**
     * 팀 서버에서 단어 세 개를 받는다. reset=처음 뽑기(분야 시작), custom=내 단어를 서버에 등록해 고정하고 나머지를 뽑기,
     * 둘 다 아니면 고정한 칸은 그대로 두고 나머지만 다시 뽑는다(리롤).
     */
    fun drawFromServer(reset: Boolean = false, custom: List<String> = emptyList()) {
        if (busy) return
        val inputCategory = categoryId
        val inputTopic = topic
        val previous = if (wordIds.size == 3) words.zip(wordIds).map { (text, id) -> TeamServerApi.Word(id, text) } else emptyList()
        val inputLocks = if (reset || custom.isNotEmpty() || previous.isEmpty()) emptySet() else locks.toSet()
        val knownCategory = if (reset) "" else serverCategoryId
        background("팀 서버에서 단어를 뽑고 있습니다…", "draw", {
            val category = knownCategory.ifBlank { server.resolveCategory(inputCategory, if (inputCategory == "custom") DemoDomain.topic(inputTopic) else "").id }
            val mine = custom.map { server.addMyWord(it) }
            val lockedIds = if (mine.isNotEmpty()) mine.map { it.id } else inputLocks.map { previous[it].id }
            val drawn = server.draw(category, lockedIds, previous.map { it.id })
            val ordered = if (mine.isEmpty() && inputLocks.isNotEmpty()) TeamServerApi.keepLockedSlots(previous, inputLocks, drawn) else drawn
            Triple(category, ordered, if (mine.isNotEmpty()) mine.indices.toSet() else inputLocks)
        }) { (category, drawn, nextLocks) ->
            serverCategoryId = category
            words = drawn.map { it.text }; wordIds = drawn.map { it.id }
            locks.clear(); locks.addAll(nextLocks)
            screen = "words"
        }
    }

    private fun serverGenerate(type: String, before: JSONObject?, inputCategory: String, inputTopic: String, inputWords: List<String>, inputIds: List<String>,
        inputServerCategory: String, inputCondition: String, direction: String?, directionLabel: String?): JSONObject {
        val category = DemoDomain.categoryName(inputCategory, inputTopic)
        if (type == "elaborate") {
            require(before != null && before.optString("serverIdeaId").isNotBlank()) { "먼저 팀 서버에서 아이디어를 만들어 주세요." }
            val guide = server.guide(before.getString("serverIdeaId"))
            val detail = JSONObject().put("kind", "guide").put("label", guide.label).put("requirementsLabel", guide.requirementsLabel)
                .put("summary", guide.summary.ifBlank { guide.label }).put("requirements", JSONArray(guide.requirements.filter(String::isNotBlank))).put("steps", JSONArray(guide.steps.filter(String::isNotBlank)))
            return JSONObject(before.toString()).put("elaboration", detail).put("elaborationSource", serverSource(guide.source))
                .put("elaborationModel", "idea-support-server").put("revision", before.optInt("revision", 1) + 1)
        }
        // 같은 단어로 다시 만들기는 서버의 recombine(새 변형)을, 나머지는 새 생성을 부른다. 같은 입력은 서버가 캐시로 돌려준다.
        val again = type == "generate" && before?.optString("serverIdeaId")?.isNotBlank() == true &&
            before.optJSONArray("wordIds")?.let { ids -> (0 until ids.length()).map { ids.getString(it) } } == inputIds
        // 생성 중인 글은 받는 대로 대기 화면에 보여 준다.
        val onPartial = previewSink
        val idea = if (again) server.recombine(before!!.getString("serverIdeaId"), onPartial)
            else server.createIdea(inputServerCategory, inputIds, TeamServerApi.direction(inputCondition, if (type == "develop") directionLabel else null), onPartial)
        return serverIdeaJson(idea, inputCategory, category, inputTopic, inputCondition, type, before, direction)
    }

    private fun serverSource(value: String) = if (value == "gemini") "server-gemini" else "server-mock"

    private fun serverIdeaJson(idea: TeamServerApi.Idea, inputCategory: String, category: String, inputTopic: String, inputCondition: String,
        type: String, before: JSONObject?, direction: String?): JSONObject {
        val result = JSONObject()
            .put("id", if (type == "develop") before?.optString("id") ?: UUID.randomUUID().toString() else UUID.randomUUID().toString())
            .put("serverIdeaId", idea.id).put("serverCategoryId", idea.categoryId).put("wordIds", JSONArray(idea.words.map { it.id }))
            .put("title", idea.title).put("one_liner", TeamServerApi.firstSentence(idea.content)).put("description", idea.content)
            .put("steps", JSONArray()).put("used_words", JSONArray(idea.words.map { it.text }))
            .put("categoryId", inputCategory).put("category", category).put("topic", inputTopic).put("condition", inputCondition)
            .put("source", serverSource(idea.source)).put("model", "idea-support-server").put("guideLabel", idea.guideLabel)
            .put("revision", if (type == "develop") (before?.optInt("revision", 1) ?: 0) + 1 else 1)
        if (direction != null) {
            val label = DemoDomain.directions.firstOrNull { it.first == direction }?.second ?: direction
            result.put("direction", direction).put("what_changed", "'$label' 방향을 팀 서버에 전달해 다시 생성한 버전입니다.")
        }
        return result
    }

    /** 결과가 아이디어가 아닌 작업(단어 뽑기)용. 작업 스레드에서 work를 돌리고, 끝나면 메인 스레드에서 done으로 상태를 바꾼다. */
    private fun <T> background(initialStatus: String, kind: String, work: () -> T, done: (T) -> Unit) {
        if (busy) return
        val ticket = ++operation
        operationKind = kind
        busy = true; status = initialStatus; error = ""
        notifyChanged()
        future = executor.submit {
            try {
                val value = work()
                handler.post {
                    if (ticket == operation) {
                        busy = false; status = ""
                        done(value)
                        try { persist() } catch (failure: Exception) { error = failure.message ?: "임시 상태를 저장하지 못했습니다." }
                        notifyChanged()
                    }
                }
            } catch (failure: Throwable) {
                handler.post {
                    if (ticket == operation) {
                        busy = false
                        error = (failure.message ?: "팀 서버 작업을 완료하지 못했습니다. 잠시 뒤 다시 시도해 주세요.").take(350)
                        notifyChanged()
                    }
                }
            }
        }
    }

    private fun launch(initialStatus: String, kind: String = "generate", task: ((String) -> Unit) -> JSONObject?) {
        if (busy) return
        val ticket = ++operation
        operationKind = kind
        busy = true; status = initialStatus; error = ""; preview = null
        previewSink = { title, content -> handler.post { if (ticket == operation) { preview = title to content; listener?.invoke("preview") } } }
        notifyChanged()
        future = executor.submit {
            try {
                val value = task { update -> handler.post { if (ticket == operation) { status = update; listener?.invoke("progress") } } }
                handler.post {
                    if (ticket == operation) {
                        busy = false; preview = null; status = if (value == null) "로컬 AI 모델이 준비되었습니다." else ""
                        if (value != null) { prior = current; current = value; dirty = true; screen = "result" }
                        try { persist() } catch (failure: Exception) { error = failure.message ?: "임시 결과를 저장하지 못했습니다." }
                        notifyChanged()
                    }
                }
            } catch (failure: Throwable) {
                handler.post {
                    if (ticket == operation) {
                        busy = false
                        val raw = failure.message ?: "AI 작업을 완료하지 못했습니다. 설정을 확인하고 다시 시도해 주세요."
                        error = if (engine.apiKey.isBlank()) raw.take(350) else raw.replace(engine.apiKey, "[키 숨김]").take(350)
                        notifyChanged()
                    }
                }
            }
        }
    }
    companion object {
        const val LOCAL_WORD_MAX = 12
        /** 팀 서버 단어는 최대 20자(내 단어), 시드 단어는 그보다 짧다. 웹과 같이 50자까지 받아 준다. */
        const val SERVER_WORD_MAX = 50
        internal fun validatedDraftWords(values: JSONArray?, max: Int = LOCAL_WORD_MAX): List<String>? {
            if (values == null || values.length() != 3) return null
            val result = (0..2).map { index ->
                val value = values.opt(index)
                if (value !is String) return null
                val normalized = DemoDomain.normalize(value)
                if (value.length > max || normalized.isBlank() || normalized.length > max) return null
                normalized
            }
            return result.takeIf { it.distinct().size == 3 }
        }
        @Volatile private var instance: AppSession? = null
        fun get(context: Context): AppSession = instance ?: synchronized(this) { instance ?: AppSession(context).also { instance = it } }
    }
}
