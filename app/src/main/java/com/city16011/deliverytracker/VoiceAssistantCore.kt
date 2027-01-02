package com.city16011.deliverytracker

import com.city16011.localai.ActionSafetyGate
import com.city16011.localai.AssistantRequest
import com.city16011.localai.AssistantRuntime
import com.city16011.localai.AuthorizationStatus
import com.city16011.localai.DiagnosticCheck
import com.city16011.localai.DiagnosticItem
import com.city16011.localai.DiagnosticStatus
import com.city16011.localai.InputSource
import com.city16011.localai.LocalAiEngine
import com.city16011.localai.ParsedReportQuery
import com.city16011.localai.ReportQueryParser
import com.city16011.localai.SkillDescriptor
import com.city16011.localai.SkillRegistry
import com.city16011.localai.StartupDiagnostics
import java.util.UUID

/**
 * Android host adapter for the portable Local-AI core.
 * It owns semantic interpretation and cash-write authorization only;
 * actual reads, navigation, speech I/O and persistence stay in OverlayService.
 */
internal class VoiceAssistantCore {
    private val sessionId = "delivery-voice-session"
    private val reportQueryParser = ReportQueryParser()
    private val registry = SkillRegistry().apply {
        register(
            SkillDescriptor(
                id = "cash_write",
                version = 1,
                description = "填寫指定現金訂單金額",
                requiredCapabilities = setOf("cash-write"),
                hasSideEffects = true,
                requiresExplicitConfirmation = true,
                triggerPhrases = setOf("填現金", "補填現金", "現金單填")
            )
        )
    }

    private val runtime = AssistantRuntime(
        engine = LocalAiEngine(maxContext = 6),
        diagnostics = StartupDiagnostics(
            listOf(
                DiagnosticCheck {
                    DiagnosticItem(
                        id = "local_ai_engine",
                        status = DiagnosticStatus.PASS,
                        message = "本地語意核心已載入"
                    )
                }
            )
        ),
        capabilities = setOf("offline-conversation", "delivery-read-query", "app-navigation", "cash-write"),
        skillRegistry = registry,
        actionSafetyGate = ActionSafetyGate()
    )

    private var pendingCashToken: String? = null
    private var pendingCashTarget: String? = null

    fun start(): Boolean = runtime.start().coreReady

    fun interpret(text: String) =
        runtime.handle(
            AssistantRequest(
                text = text,
                sessionId = sessionId,
                source = InputSource.SPEECH
            )
        )

    /** New core extracts report intent/date; APP host performs read-only data access. */
    fun parseReportQuery(text: String, nowEpochMs: Long): ParsedReportQuery? =
        reportQueryParser.parse(text, nowEpochMs)

    fun prepareCashWrite(orderId: String, ordinal: Int, amount: Double, nowEpochMs: Long): Boolean {
        val target = cashTarget(orderId, ordinal, amount)
        val token = UUID.randomUUID().toString()
        val decision = runtime.prepareAction(
            skillId = "cash_write",
            exactTarget = target,
            confirmationToken = token,
            nowEpochMs = nowEpochMs
        )
        if (decision.status != AuthorizationStatus.NEEDS_CONFIRMATION) {
            pendingCashToken = null
            pendingCashTarget = null
            return false
        }
        pendingCashToken = token
        pendingCashTarget = target
        return true
    }

    fun confirmCashWrite(
        utterance: String,
        orderId: String,
        ordinal: Int,
        amount: Double,
        nowEpochMs: Long
    ): Boolean {
        val token = pendingCashToken
        val target = cashTarget(orderId, ordinal, amount)
        if (token == null || pendingCashTarget != target) {
            cancelPendingCashWrite()
            return false
        }
        val decision = runtime.confirmAction(
            utterance = utterance,
            confirmationToken = token,
            skillId = "cash_write",
            exactTarget = target,
            nowEpochMs = nowEpochMs
        )
        pendingCashToken = null
        pendingCashTarget = null
        return decision.status == AuthorizationStatus.ALLOWED
    }

    fun cancelPendingCashWrite() {
        runtime.cancelPendingAction()
        pendingCashToken = null
        pendingCashTarget = null
    }

    fun stop() {
        cancelPendingCashWrite()
        reportQueryParser.clearContext()
        runtime.stop()
    }

    private fun cashTarget(orderId: String, ordinal: Int, amount: Double): String =
        "${orderId}|${ordinal}|${java.lang.Double.toString(amount)}"
}
