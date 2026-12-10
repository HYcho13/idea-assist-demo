package com.ideaassist.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TeamServerApiTest {
    private class MemoryTokens(var value: String? = null) : TeamServerApi.TokenStore {
        override fun read() = value
        override fun write(value: String?) { this.value = value }
    }

    /** 경로별로 미리 정한 응답을 돌려주고, 받은 요청을 기록하는 가짜 서버. */
    private class FakeServer : TeamServerApi.Transport {
        val calls = mutableListOf<Triple<String, String, String?>>()
        val bodies = mutableListOf<String?>()
        val routes = mutableMapOf<String, MutableList<TeamServerApi.Response>>()
        fun on(method: String, path: String, vararg responses: TeamServerApi.Response) { routes.getOrPut("$method $path") { mutableListOf() }.addAll(responses) }
        override fun send(method: String, url: String, body: String?, token: String?): TeamServerApi.Response {
            val path = url.removePrefix(BASE)
            calls.add(Triple(method, path, token)); bodies.add(body)
            val queue = routes["$method $path"] ?: error("unexpected $method $path")
            return if (queue.size > 1) queue.removeAt(0) else queue.first()
        }
    }

    private fun ok(json: String) = TeamServerApi.Response(200, json)
    private fun loginRoutes(server: FakeServer, access: String = "access-1") {
        server.on("POST", "app/user/sign-up", ok("{\"idx\":1}"))
        server.on("POST", "app/user/login", ok("{\"accessToken\":\"$access\",\"refreshToken\":\"refresh-1\"}"))
    }

    @Test fun `first call signs in as a guest and keeps only the issued tokens`() {
        val server = FakeServer(); loginRoutes(server)
        server.on("GET", "app/categories", ok("{\"items\":[{\"id\":\"c1\",\"name\":\"음식 개발\",\"kind\":\"default\",\"guideType\":\"food\"}]}"))
        val tokens = MemoryTokens()
        val api = TeamServerApi(BASE, tokens, server)

        val category = api.resolveCategory("food")

        assertEquals("c1", category.id)
        assertEquals(listOf("app/user/sign-up", "app/user/login", "app/categories"), server.calls.map { it.second })
        assertEquals("access-1", server.calls.last().third)
        val saved = JSONObject(tokens.value!!)
        assertEquals("access-1", saved.getString("accessToken"))
        assertTrue(saved.getString("id").startsWith("guest_"))
        assertTrue("password must not be stored", !tokens.value!!.contains("\"pw\""))
    }

    @Test fun `saved token is reused without signing up again`() {
        val server = FakeServer()
        server.on("POST", "app/words/draw", ok("{\"words\":[{\"id\":\"w1\",\"text\":\"김치\",\"locked\":false},{\"id\":\"w2\",\"text\":\"캠핑\",\"locked\":false},{\"id\":\"w3\",\"text\":\"새벽\",\"locked\":false}]}"))
        val api = TeamServerApi(BASE, MemoryTokens("{\"accessToken\":\"saved\",\"refreshToken\":\"r\",\"id\":\"guest_a\"}"), server)

        val words = api.draw("c1")

        assertEquals(listOf("김치", "캠핑", "새벽"), words.map { it.text })
        assertEquals(listOf("app/words/draw"), server.calls.map { it.second })
        assertEquals("saved", server.calls.single().third)
    }

    @Test fun `expired token is refreshed once and the request is retried`() {
        val server = FakeServer()
        server.on("POST", "app/ideas", TeamServerApi.Response(401, "{\"message\":\"expired\"}"), ok(IDEA))
        server.on("POST", "app/user/refresh-token", ok("{\"accessToken\":\"fresh\"}"))
        val tokens = MemoryTokens("{\"accessToken\":\"old\",\"refreshToken\":\"r\",\"id\":\"guest_a\"}")
        val api = TeamServerApi(BASE, tokens, server)

        val idea = api.createIdea("c1", listOf("w1", "w2", "w3"), "1인 가구")

        assertEquals("새벽 김치 캠핑", idea.title)
        assertEquals(listOf("old", null, "fresh"), server.calls.map { it.third })
        assertEquals("fresh", JSONObject(tokens.value!!).getString("accessToken"))
        assertEquals("1인 가구", JSONObject(server.bodies.first()!!).getString("direction"))
    }

    @Test fun `rate limit message tells when to retry`() {
        val server = FakeServer()
        server.on("POST", "app/ideas", TeamServerApi.Response(429, "{\"message\":\"요청이 너무 많아요.\",\"code\":\"RATE_LIMITED\"}", "42"))
        val api = TeamServerApi(BASE, MemoryTokens("{\"accessToken\":\"a\",\"refreshToken\":\"r\"}"), server)
        try {
            api.createIdea("c1", listOf("w1", "w2", "w3")); fail("expected rate limit")
        } catch (failure: TeamServerApi.ServerException) {
            assertEquals(429, failure.status)
            assertEquals("RATE_LIMITED", failure.code)
            assertEquals("요청이 너무 많아요. 42초 뒤에 다시 시도해 주세요.", failure.message)
        }
    }

    @Test fun `empty direction is not sent`() {
        val server = FakeServer(); server.on("POST", "app/ideas", ok(IDEA))
        TeamServerApi(BASE, MemoryTokens("{\"accessToken\":\"a\"}"), server).createIdea("c1", listOf("w1", "w2", "w3"))
        assertNull(JSONObject(server.bodies.single()!!).opt("direction"))
    }

    @Test fun `custom topic creates a server category`() {
        val server = FakeServer()
        server.on("POST", "app/categories", ok("{\"category\":{\"id\":\"mine\",\"name\":\"반려동물 여행\",\"kind\":\"custom\",\"guideType\":\"general\"},\"created\":true}"))
        val category = TeamServerApi(BASE, MemoryTokens("{\"accessToken\":\"a\"}"), server).resolveCategory("custom", "반려동물 여행")
        assertEquals("mine", category.id)
        assertEquals("반려동물 여행", JSONObject(server.bodies.single()!!).getString("name"))
    }

    @Test fun `guide is flattened into readable lines`() {
        val server = FakeServer()
        server.on("POST", "app/ideas/i1/guide", ok("{\"guide\":{\"label\":\"만드는 법\",\"requirementsLabel\":\"재료\",\"summary\":\"요약\",\"requirements\":[{\"name\":\"김치\",\"detail\":\"200g\"}],\"steps\":[{\"order\":1,\"title\":\"썰기\",\"description\":\"잘게 썬다\"}],\"source\":\"mock\"},\"cached\":false}"))
        val guide = TeamServerApi(BASE, MemoryTokens("{\"accessToken\":\"a\"}"), server).guide("i1")
        assertEquals(listOf("김치: 200g"), guide.requirements)
        assertEquals(listOf("썰기 · 잘게 썬다"), guide.steps)
        assertEquals("만드는 법", guide.label)
    }

    @Test fun `locked words stay in their slots even when the server reorders them`() {
        val previous = listOf(TeamServerApi.Word("a", "김치"), TeamServerApi.Word("b", "캠핑"), TeamServerApi.Word("c", "새벽"))
        val drawn = listOf(TeamServerApi.Word("c", "새벽"), TeamServerApi.Word("x", "두부"), TeamServerApi.Word("y", "지도"))
        val result = TeamServerApi.keepLockedSlots(previous, setOf(2), drawn)
        assertEquals(listOf("x", "y", "c"), result.map { it.id })
    }

    @Test fun `direction joins condition and development label within 200 chars`() {
        assertEquals("1인 가구 · 더 독특하게", TeamServerApi.direction("1인 가구", "더 독특하게"))
        assertEquals("더 독특하게", TeamServerApi.direction("", "더 독특하게"))
        assertEquals(200, TeamServerApi.direction("가".repeat(250), null).length)
    }

    @Test fun `first sentence is used as the one-liner`() {
        assertEquals("첫 문장입니다.", TeamServerApi.firstSentence("첫 문장입니다. 둘째 문장."))
        assertNotNull(TeamServerApi.firstSentence(""))
    }

    companion object {
        const val BASE = "https://example.test/team3/"
        const val IDEA = "{\"idea\":{\"id\":\"i1\",\"categoryId\":\"c1\",\"words\":[{\"id\":\"w1\",\"text\":\"김치\"},{\"id\":\"w2\",\"text\":\"캠핑\"},{\"id\":\"w3\",\"text\":\"새벽\"}],\"direction\":\"\",\"title\":\"새벽 김치 캠핑\",\"content\":\"설명입니다.\",\"parentIdeaId\":null,\"source\":\"mock\",\"hasRecipe\":false,\"createdAt\":\"2026-12-10T00:00:00Z\",\"guideLabel\":\"만드는 법\"},\"cached\":false}"
    }
}
