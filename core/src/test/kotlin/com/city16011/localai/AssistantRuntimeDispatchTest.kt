package com.city16011.localai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssistantRuntimeDispatchTest {

    @Test
    fun hostDispatchRequiresExactRegisteredSkillAndCurrentPermissions() {
        val registry = SkillRegistry().apply {
            register(
                SkillDescriptor(
                    id = "app_navigation",
                    version = 1,
                    description = "APP 頁面導覽",
                    requiredCapabilities = setOf("app-navigation"),
                    requiredPermissions = setOf("app-page-navigation"),
                    operations = setOf(AssistantOperation.SHOW_REPORT)
                )
            )
        }
        val runtime = AssistantRuntime(
            engine = LocalAiEngine(),
            diagnostics = StartupDiagnostics(emptyList()),
            capabilities = setOf("app-navigation"),
            skillRegistry = registry,
            grantedPermissions = setOf("app-page-navigation")
        )
        assertTrue(runtime.start().coreReady)

        val response = runtime.handle(AssistantRequest("看統計", "dispatch-test"))
        assertEquals(NextStep.PROPOSE_SKILL, response.decision.nextStep)
        assertTrue(runtime.mayDispatch(response))
        assertFalse(runtime.mayDispatch(response.copy(operation = AssistantOperation.SHOW_HOME)))
        assertFalse(runtime.mayDispatch(response.copy(proposedSkillId = "different-skill")))

        runtime.stop()
        assertFalse(runtime.mayDispatch(response))
    }

    @Test
    fun restrictedDeclinesMayReachHostOnlyToExplainRefusal() {
        val runtime = AssistantRuntime(
            engine = LocalAiEngine(),
            diagnostics = StartupDiagnostics(emptyList())
        )
        assertTrue(runtime.start().coreReady)

        val response = runtime.handle(AssistantRequest("回到桌面", "restricted-test"))
        assertEquals(AssistantOperation.APP_TO_BACKGROUND, response.operation)
        assertEquals(NextStep.DECLINE, response.decision.nextStep)
        assertTrue(runtime.mayDispatch(response))

        val ordinary = runtime.handle(AssistantRequest("我今天先去跑幾個小時", "restricted-test"))
        assertEquals(Intent.CHAT, ordinary.intent)
        assertFalse(runtime.mayDispatch(ordinary))
        runtime.stop()
    }

    @Test
    fun latestCasualConversationBehaviorStaysStable() {
        val engine = LocalAiEngine()
        val leaving = engine.process("我今天先去跑幾個小時")
        assertEquals(Intent.CHAT, leaving.intent)
        assertEquals(null, leaving.operation)

        val returning = engine.process("我回來了")
        assertEquals("回來啦，辛苦了。今天跑得還順嗎？", returning.reply)

        val agreement = engine.process("嗯對啊")
        assertTrue(agreement.reply.contains("我回來了"))
    }
}
