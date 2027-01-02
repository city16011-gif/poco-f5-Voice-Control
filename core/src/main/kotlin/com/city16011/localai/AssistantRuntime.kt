package com.city16011.localai

/**
 * One in-process assistant runtime owned by the host app's active lifecycle.
 * The Android/host adapter decides when to create and close this object.
 */
class AssistantRuntime(
    private val engine: LocalAiEngine,
    private val diagnostics: StartupDiagnostics,
    val capabilities: Set<String> = setOf("offline-conversation"),
    private val decisionPolicy: DecisionPolicy = DecisionPolicy(),
    private val conversationState: ConversationState = ConversationState(),
    private val skillRegistry: SkillRegistry = SkillRegistry(),
    private val grantedPermissions: Set<String> = emptySet(),
    private val actionSafetyGate: ActionSafetyGate = ActionSafetyGate()
) {
    private val reportQueryParser = ReportQueryParser()
    private var started = false
    private var lastReport: DiagnosticReport? = null
    private var activeSessionId: String? = null
    private var pendingCompletedDate: String? = null
    private var pendingCompletedDateAtMs: Long = 0L
    private var lastReportPeriod: ReportPeriod? = null
    private val announcedOcrOrderIds = LinkedHashSet<String>()

    fun start(): DiagnosticReport = runDiagnostics()

    /** Re-check health on demand; a blocking failure immediately closes the runtime. */
    fun runDiagnostics(): DiagnosticReport {
        val report = diagnostics.run()
        lastReport = report
        started = report.coreReady
        if (!started) clearTransientState()
        return report
    }

    /** Read-only recheck for the user's on-demand self-test; never changes runtime readiness. */
    fun inspectDiagnostics(): DiagnosticReport = diagnostics.run()

    fun handle(request: AssistantRequest): AssistantResponse {
        check(started) { "Assistant runtime is not ready; call start() and resolve diagnostics first." }
        require(request.text.isNotBlank()) { "Request text must not be blank" }
        require(request.sessionId.isNotBlank()) { "Session id must not be blank" }

        if (activeSessionId != request.sessionId) {
            clearTransientState()
            activeSessionId = request.sessionId
        } else if (actionSafetyGate.hasPendingAction() && !isExplicitConfirmation(request.text)) {
            // A pending write is valid for the very next turn only.
            actionSafetyGate.cancel()
        }

        val previousTopic = conversationState.resolveFollowUp()
        conversationState.remember(request.text)
        val result = engine.process(request.text)
        val requestedPeriod = engine.parseReportPeriod(request.text)
        if (requestedPeriod != null) {
            lastReportPeriod = requestedPeriod
        } else if (result.intent != Intent.FOLLOW_UP) {
            // A new non-follow-up request ends the previous period context.
            lastReportPeriod = null
        }
        // A short follow-up such as「那現金」inherits the previous report's date/period.
        val contextualReport = if (result.intent == Intent.FOLLOW_UP && previousTopic != null) {
            reportQueryParser.parse(previousTopic + request.text)
        } else null
        val operation = result.operation ?: if (
            (result.intent == Intent.QUESTION || result.intent == Intent.COMMAND || result.intent == Intent.FOLLOW_UP) &&
            (reportQueryParser.parse(request.text) != null || contextualReport != null)
        ) AssistantOperation.QUERY_PERIOD_REPORT else null
        val restrictedOperation = operation != null && operation in setOf(
            AssistantOperation.APP_TO_BACKGROUND,
            AssistantOperation.DENY_ORDER_MUTATION,
            AssistantOperation.DENY_BACKUP_OPERATION,
            AssistantOperation.DENY_TIME_MUTATION
        )
        val match = if (result.intent == Intent.COMMAND && operation != null && !restrictedOperation) {
            skillRegistry.matchForOperation(operation, capabilities, grantedPermissions)
        } else if ((result.intent == Intent.QUESTION || result.intent == Intent.COMMAND || result.intent == Intent.FOLLOW_UP) && operation == AssistantOperation.QUERY_PERIOD_REPORT) {
            skillRegistry.matchForOperation(operation, capabilities, grantedPermissions)
        } else {
            SkillMatch(null)
        }
        val decision = when {
            restrictedOperation -> Decision(NextStep.DECLINE, "This operation is outside the granted voice permission scope.")
            match.isAmbiguous -> Decision(
                NextStep.ASK_CLARIFICATION,
                "More than one available skill matches the request."
            )
            operation == AssistantOperation.QUERY_PERIOD_REPORT && match.skill != null ->
                Decision(NextStep.PROPOSE_SKILL, "A registered read-only report skill is authorized.")
            else -> decisionPolicy.decide(result, matchingSkillAvailable = match.skill != null)
        }
        val message = when {
            restrictedOperation -> "這項操作目前不允許透過語音執行，APP 資料不會被修改。"
            match.isAmbiguous -> "我找到幾個可能的功能，先確認你要哪一個。"
            decision.nextStep == NextStep.PROPOSE_SKILL && match.skill != null ->
                "我已確認對應功能與權限，可以處理「${match.skill.description}」。"
            decision.nextStep == NextStep.ASK_CLARIFICATION && result.intent == Intent.COMMAND ->
                "我聽懂你想操作 APP，但目前無法安全確認對應功能，先不執行。你可以換個說法嗎？"
            result.intent == Intent.FOLLOW_UP && previousTopic != null ->
                "你是接著「$previousTopic」那件事說的吧？"
            else -> result.reply
        }
        return AssistantResponse(
            intent = result.intent,
            message = message,
            confidence = result.confidence,
            readiness = lastReport?.readiness ?: RuntimeReadiness.NOT_READY,
            decision = decision,
            proposedSkillId = if (decision.nextStep == NextStep.PROPOSE_SKILL) match.skill?.id else null,
            clarificationOptions = match.ambiguousSkillIds,
            operation = operation,
            proposedSkill = if (decision.nextStep == NextStep.PROPOSE_SKILL) match.skill else null
        )
    }

    /**
     * Final host-dispatch gate. A proposal is dispatchable only when its exact registered
     * skill still owns the operation and all grants remain present. Declines may reach the
     * host only for the explicit deny-list so it can explain the refusal without executing.
     */
    fun mayDispatch(response: AssistantResponse): Boolean {
        if (!started) return false
        val operation = response.operation ?: return false
        return when (response.decision.nextStep) {
            NextStep.PROPOSE_SKILL -> {
                val proposed = response.proposedSkill ?: return false
                val registered = skillRegistry.find(proposed.id) ?: return false
                response.proposedSkillId == proposed.id &&
                    registered == proposed &&
                    operation in registered.operations &&
                    capabilities.containsAll(registered.requiredCapabilities) &&
                    grantedPermissions.containsAll(registered.requiredPermissions) &&
                    (!registered.hasSideEffects ||
                        (registered.requiresExplicitConfirmation &&
                            operation == AssistantOperation.PREPARE_CASH_WRITE))
            }
            NextStep.DECLINE -> operation in RESTRICTED_HOST_HANDOFFS
            else -> false
        }
    }

    /**
     * Prepare an action for the host adapter. This only authorizes; it never executes APP code.
     * The host must speak back the exact target when NEEDS_CONFIRMATION is returned.
     */
    fun prepareAction(
        skillId: String,
        exactTarget: String,
        confirmationToken: String,
        nowEpochMs: Long,
        lifetimeMs: Long = 60_000
    ): AuthorizationDecision {
        check(started) { "Assistant runtime is not ready." }
        val skill = skillRegistry.find(skillId)
            ?: return AuthorizationDecision(AuthorizationStatus.DENIED, "這個沒設定。")
        return actionSafetyGate.prepare(
            skill = skill,
            exactTarget = exactTarget,
            confirmationToken = confirmationToken,
            nowEpochMs = nowEpochMs,
            grantedCapabilities = capabilities,
            grantedPermissions = grantedPermissions,
            lifetimeMs = lifetimeMs
        )
    }

    /**
     * Only the literal next-turn utterance「確認」can authorize a pending write.
     * Replies such as「好」or「可以」are deliberately not accepted as authorization.
     */
    fun confirmAction(
        utterance: String,
        confirmationToken: String,
        skillId: String,
        exactTarget: String,
        nowEpochMs: Long
    ): AuthorizationDecision {
        check(started) { "Assistant runtime is not ready." }
        if (!isExplicitConfirmation(utterance)) {
            actionSafetyGate.cancel()
            return AuthorizationDecision(
                AuthorizationStatus.DENIED,
                "需要明確說「確認」；目前操作已取消。"
            )
        }
        return actionSafetyGate.confirm(
            confirmationToken = confirmationToken,
            skillId = skillId,
            exactTarget = exactTarget,
            nowEpochMs = nowEpochMs
        )
    }

    fun cancelPendingAction() {
        actionSafetyGate.cancel()
    }

    private fun isExplicitConfirmation(text: String): Boolean =
        text.trim().replace(Regex("[\\s，。！!？?、,.；;：:]"), "") == "確認"

    /** Parse report intent/date in the runtime; execution remains in the host adapter. */
    fun parsePeriodReportQuery(text: String, nowEpochMs: Long = System.currentTimeMillis()): ParsedPeriodReportQuery? {
        check(started) { "Assistant runtime is not ready." }
        val period = engine.parseReportPeriod(text)
            ?: (if (isPeriodMetricFollowUp(text)) lastReportPeriod else null)
            ?: return null
        val metric = reportQueryParser.parseMetric(text)
        return ParsedPeriodReportQuery(period, metric)
    }

    fun isPeriodReportOpenRequest(text: String): Boolean {
        check(started) { "Assistant runtime is not ready." }
        return engine.isPeriodReportOpenRequest(text)
    }

    private fun isPeriodMetricFollowUp(text: String): Boolean {
        val value = text.trim().replace(" ", "").replace("　", "")
        return value.length in 2..8 &&
            listOf("那", "還有", "另外", "再查").any(value::startsWith) &&
            listOf("收入", "現金", "加成", "獎勵", "小費", "幾單", "幾筆", "公里", "里程", "工時", "時間", "差額", "專法", "時薪")
                .any(value::contains)
    }

    fun parseReportQuery(text: String, nowEpochMs: Long = System.currentTimeMillis()): ParsedReportQuery? {
        check(started) { "Assistant runtime is not ready." }
        return reportQueryParser.parse(text, nowEpochMs)
    }

    /** Decide whether a newly OCR-detected cash order needs a proactive reminder. */
    fun observeOcrOrder(
        orderId: String,
        hasCashPayment: Boolean,
        cashCollected: Double,
        fare: Double,
        distanceKm: Double,
        ocrMinutes: Double?
    ): String? {
        check(started) { "Assistant runtime is not ready." }
        if (orderId.isBlank()) return null
        val warnings = ArrayList<String>()
        // OCR values are untrusted input. Treat NaN / Infinity as invalid as well as
        // zero or negative values; otherwise comparisons can silently miss bad reads.
        val fareValid = fare.isFinite() && fare > 0.0
        val distanceValid = distanceKm.isFinite() && distanceKm > 0.0
        val minutesValid = ocrMinutes != null && ocrMinutes.isFinite() && ocrMinutes > 0.0
        val cashValid = cashCollected.isFinite() && cashCollected >= 0.0

        if (hasCashPayment && (!cashValid || cashCollected <= 0.0)) {
            warnings.add("剛辨識到現金單，記得確認收款後補登現金")
        }
        if (!fareValid || !distanceValid || !minutesValid) {
            warnings.add("這筆訂單的車資、公里或時間欄位辨識異常或不完整，請確認懸浮卡片")
        }
        if (warnings.isEmpty() || !announcedOcrOrderIds.add(orderId)) return null
        // Bound the per-session de-duplication set so long delivery sessions cannot
        // grow memory indefinitely. Old IDs may be checked again only after eviction.
        while (announcedOcrOrderIds.size > 512) {
            val iterator = announcedOcrOrderIds.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            } else break
        }
        return warnings.joinToString("。") + "。"
    }

    fun rememberCompletedDate(date: String, nowEpochMs: Long = System.currentTimeMillis()) {
        check(started) { "Assistant runtime is not ready." }
        pendingCompletedDate = date
        pendingCompletedDateAtMs = nowEpochMs
    }

    fun resolveCompletedOrderFollowUp(text: String, nowEpochMs: Long = System.currentTimeMillis()): CompletedOrderFollowUp? {
        check(started) { "Assistant runtime is not ready." }
        val date = pendingCompletedDate
        if (date == null) return null
        if (nowEpochMs - pendingCompletedDateAtMs > 30_000L) {
            pendingCompletedDate = null
            pendingCompletedDateAtMs = 0L
            return null
        }
        val ordinal = engine.parseOrderOrdinal(text) ?: return null
        pendingCompletedDate = null
        pendingCompletedDateAtMs = 0L
        return CompletedOrderFollowUp(date, ordinal)
    }

    fun parseCashWriteRequest(text: String): ParsedCashWriteRequest {
        check(started) { "Assistant runtime is not ready." }
        return engine.parseCashWriteRequest(text)
    }

    fun parseCompletedDate(text: String, nowEpochMs: Long): String? {
        check(started) { "Assistant runtime is not ready." }
        return engine.parseCompletedDate(text, nowEpochMs)
    }

    fun parseCompletedOrderDetail(text: String): CompletedOrderDetail {
        check(started) { "Assistant runtime is not ready." }
        return engine.parseCompletedOrderDetail(text)
    }

    fun parseOrderDetailField(text: String): OrderDetailField? {
        check(started) { "Assistant runtime is not ready." }
        return engine.parseOrderDetailField(text)
    }

    fun parseOrderOrdinal(text: String): Int? {
        check(started) { "Assistant runtime is not ready." }
        return engine.parseOrderOrdinal(text)
    }

    fun recentTurns(): List<String> = conversationState.recentTurns()

    fun currentTopic(): String? = conversationState.currentTopic()

    fun stop() {
        clearTransientState()
        started = false
        lastReport = null
    }

    private fun clearTransientState() {
        engine.clearSession()
        conversationState.clear()
        reportQueryParser.clearContext()
        lastReportPeriod = null
        pendingCompletedDate = null
        pendingCompletedDateAtMs = 0L
        announcedOcrOrderIds.clear()
        actionSafetyGate.cancel()
        activeSessionId = null
    }

    fun isStarted(): Boolean = started

    private companion object {
        val RESTRICTED_HOST_HANDOFFS = setOf(
            AssistantOperation.APP_TO_BACKGROUND,
            AssistantOperation.DENY_ORDER_MUTATION,
            AssistantOperation.DENY_BACKUP_OPERATION,
            AssistantOperation.DENY_TIME_MUTATION
        )
    }
}
