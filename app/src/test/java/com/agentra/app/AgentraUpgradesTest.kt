package com.agentra.app

import android.content.Context
import android.content.SharedPreferences
import com.agentra.app.action.ActionExecutor
import com.agentra.app.action.ActionPlanner
import com.agentra.app.agent.SafetyGuard
import com.agentra.app.config.AIProvider
import com.agentra.app.config.AppConfig
import com.agentra.app.llm.LLMInterface
import com.agentra.app.service.WakeWordService
import io.mockk.every
import io.mockk.mockk
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentraUpgradesTest {

    private lateinit var mockWebServer: MockWebServer

    @Before
    fun setUp() {
        mockWebServer = MockWebServer()
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
    }

    private fun createConfig(endpoint: String, model: String, apiKey: String): AppConfig {
        val mockPrefs: SharedPreferences = mockk(relaxed = true)
        every { mockPrefs.getString("api_endpoint", any()) } returns endpoint
        every { mockPrefs.getString("model_name", any()) } returns model
        every { mockPrefs.getString("api_key", any()) } returns apiKey
        every { mockPrefs.getFloat("temperature", any()) } returns 0.3f
        every { mockPrefs.getInt("max_tokens", any()) } returns 2048
        val mockContext: Context = mockk {
            every { getSharedPreferences("agentra_config", Context.MODE_PRIVATE) } returns mockPrefs
        }
        return AppConfig(mockContext)
    }

    // ─── Multimodal OpenAI-compatible & Native Gemini Tests ───

    @Test
    fun `OpenAI compatible request embeds real base64 JPEG image_url`() {
        mockWebServer.enqueue(
            MockResponse().setBody("""{"choices":[{"message":{"content":"[{\"action\":\"FINISHED\"}]"}}]}""")
                .setResponseCode(200)
        )
        val config = createConfig(
            endpoint = mockWebServer.url("/v1/chat/completions").toString(),
            model = "meta-llama/llama-4-scout-17b-16e-instruct",
            apiKey = "gsk_secret_test_key"
        )
        val llm = LLMInterface(config)
        val result = llm.sendMessage("Open YouTube", screenshotBase64 = "FAKEBASE64JPEGDATA")

        assertNotNull(result)
        val req = mockWebServer.takeRequest()
        val body = req.body.readUtf8()
        assertTrue(body.contains("\"type\":\"image_url\""))
        assertTrue(body.contains("data:image/jpeg;base64,FAKEBASE64JPEGDATA"))
        assertEquals("Bearer gsk_secret_test_key", req.getHeader("Authorization"))
    }

    @Test
    fun `Gemini native URL resolution substitutes model placeholder`() {
        val config = createConfig(
            endpoint = AIProvider.GEMINI_FREE.defaultEndpoint,
            model = "gemini-2.5-flash",
            apiKey = "AIzaSyTestKey123456789012345"
        )
        val llm = LLMInterface(config)
        assertTrue(llm.isGeminiNativeEndpoint(AIProvider.GEMINI_FREE.defaultEndpoint))
        val resolved = llm.resolveGeminiUrl(AIProvider.GEMINI_FREE.defaultEndpoint, "gemini-2.5-flash")
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent",
            resolved
        )
    }

    @Test
    fun `SafetyGuard redacts API keys from error logs`() {
        val raw = "Failed calling with Bearer sk-abc1234567890xyz and AIzaSyD1234567890abcdefghijk"
        val redacted = SafetyGuard.redactSecrets(raw, "sk-abc1234567890xyz")
        assertFalse(redacted.contains("sk-abc1234567890xyz"))
        assertFalse(redacted.contains("AIzaSyD1234567890abcdefghijk"))
    }

    // ─── SafetyGuard Tests (Uzbek, Russian, English) ───

    @Test
    fun `SafetyGuard blocks payment and transfer without confirmation`() {
        val tap = ActionExecutor.Action(ActionExecutor.ActionType.TAP, normalizedX = 0.5f, normalizedY = 0.8f)
        val res = SafetyGuard.check(tap, "Clicking Pay Now button", "Pul o'tkazish 50000 so'm", "To'lash")
        assertTrue(res.requiresConfirmation)
        assertEquals("PAYMENT / TRANSFER", res.category)
    }

    @Test
    fun `SafetyGuard blocks deleting data without confirmation`() {
        val tap = ActionExecutor.Action(ActionExecutor.ActionType.TAP, normalizedX = 0.5f, normalizedY = 0.8f)
        val res = SafetyGuard.check(tap, "Tap delete button", "Delete chat", "O'chirish")
        assertTrue(res.requiresConfirmation)
        assertEquals("DELETE DATA", res.category)
    }

    @Test
    fun `SafetyGuard blocks sending message on send button tap`() {
        val tap = ActionExecutor.Action(ActionExecutor.ActionType.TAP, normalizedX = 0.9f, normalizedY = 0.9f)
        val res = SafetyGuard.check(tap, "Tap send button to send message", "Send Hi on WhatsApp", "Send")
        assertTrue(res.requiresConfirmation)
        assertEquals("SEND MESSAGE", res.category)
    }

    @Test
    fun `SafetyGuard allows safe navigation actions without interrupting user`() {
        val scroll = ActionExecutor.Action(ActionExecutor.ActionType.SCROLL, direction = "up")
        val res = SafetyGuard.check(scroll, "Scrolling YouTube feed", "Open YouTube and scroll", "")
        assertFalse(res.requiresConfirmation)
    }

    // ─── WakeWord Multi-language Tests (Uzbek, Russian, English) ───

    @Test
    fun `WakeWord detects English phrase and extracts inline command`() {
        val (detected, cmd) = WakeWordService.matchWakeWordAndExtractCommand(
            "Hey Agentra open YouTube and play music",
            "Hey Agentra"
        )
        assertTrue(detected)
        assertEquals("open YouTube and play music", cmd)
    }

    @Test
    fun `WakeWord detects Russian phonetic variant and extracts command`() {
        val (detected, cmd) = WakeWordService.matchWakeWordAndExtractCommand(
            "Хей аджентра открой телеграм",
            "Hey Agentra"
        )
        assertTrue(detected)
        assertEquals("открой телеграм", cmd)
    }

    @Test
    fun `WakeWord detects Uzbek wake phrase and extracts command`() {
        val (detected, cmd) = WakeWordService.matchWakeWordAndExtractCommand(
            "Ey Agentra sozlamalarni och",
            "Hey Agentra"
        )
        assertTrue(detected)
        assertEquals("sozlamalarni och", cmd)
    }

    // ─── ActionPlanner POCO C65 (720x1600) & Extended Actions Tests ───

    @Test
    fun `ActionPlanner maps normalized coordinates to POCO C65 720x1600 screen`() {
        val planner = ActionPlanner(screenWidth = 720, screenHeight = 1600)
        val actions = planner.parseActions("""[{"action": "TAP", "x": 0.5, "y": 0.5}]""")
        assertEquals(1, actions.size)
        assertEquals(360, actions[0].x)
        assertEquals(800, actions[0].y)
    }

    @Test
    fun `ActionPlanner parses THOUGHT, BACK, HOME, and SELECT_TEXT`() {
        val planner = ActionPlanner(720, 1600)
        val plan = planner.parsePlan(
            """[
                {"action": "THOUGHT", "thought": "Going back then home"},
                {"action": "BACK"},
                {"action": "HOME"},
                {"action": "SELECT_TEXT", "x": 0.5, "y": 0.4}
            ]"""
        )
        assertEquals(listOf("Going back then home"), plan.thoughts)
        assertEquals(3, plan.actions.size)
        assertEquals("back", plan.actions[0].key)
        assertEquals("home", plan.actions[1].key)
        assertEquals(ActionExecutor.ActionType.SELECT_TEXT, plan.actions[2].type)
    }
}
