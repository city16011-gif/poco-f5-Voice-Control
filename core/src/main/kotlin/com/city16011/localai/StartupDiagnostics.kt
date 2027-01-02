package com.city16011.localai

enum class DiagnosticStatus { PASS, WARN, FAIL }

data class DiagnosticItem(
    val id: String,
    val status: DiagnosticStatus,
    val message: String,
    val remediationHint: String? = null,
    val blocksStartup: Boolean = status == DiagnosticStatus.FAIL
) {
    init {
        require(id.isNotBlank()) { "Diagnostic id must not be blank" }
        require(remediationHint == null || remediationHint.isNotBlank()) {
            "Remediation hint must not be blank when supplied."
        }
        require(status != DiagnosticStatus.PASS || !blocksStartup) {
            "A passing diagnostic cannot block startup."
        }
    }
}

data class DiagnosticReport(val items: List<DiagnosticItem>) {
    val coreReady: Boolean
        get() = items.none { it.blocksStartup }

    val readiness: RuntimeReadiness
        get() = when {
            !coreReady -> RuntimeReadiness.NOT_READY
            items.any { it.status == DiagnosticStatus.WARN || it.status == DiagnosticStatus.FAIL } ->
                RuntimeReadiness.LIMITED
            else -> RuntimeReadiness.READY
        }

    val blockingFailures: List<DiagnosticItem>
        get() = items.filter { it.status == DiagnosticStatus.FAIL && it.blocksStartup }

    val actionableItems: List<DiagnosticItem>
        get() = items.filter {
            it.status != DiagnosticStatus.PASS || it.remediationHint != null
        }

    fun summary(): String = when (readiness) {
        RuntimeReadiness.READY -> "核心檢查通過。"
        RuntimeReadiness.LIMITED -> "核心可運作，但有項目需要留意。"
        RuntimeReadiness.NOT_READY -> "核心尚未就緒，請先處理阻擋項目。"
    }
}

/** Endpoint adapters supply checks; the portable core only coordinates results. */
fun interface DiagnosticCheck {
    fun run(): DiagnosticItem
}

class StartupDiagnostics(private val checks: List<DiagnosticCheck>) {
    fun run(): DiagnosticReport {
        val results = checks.map { check ->
            try {
                check.run()
            } catch (error: Exception) {
                DiagnosticItem(
                    id = "diagnostic_exception",
                    status = DiagnosticStatus.FAIL,
                    message = error.message ?: "Diagnostic check failed",
                    remediationHint = "檢查對應模組的初始化與依賴設定。"
                )
            }
        }
        return DiagnosticReport(results)
    }
}
