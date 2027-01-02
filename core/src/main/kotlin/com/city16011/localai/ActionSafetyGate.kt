package com.city16011.localai

enum class AuthorizationStatus {
    ALLOWED,
    NEEDS_CONFIRMATION,
    DENIED
}

data class AuthorizationDecision(
    val status: AuthorizationStatus,
    val message: String
)

data class PendingAction(
    val token: String,
    val skillId: String,
    val exactTarget: String,
    val expiresAtEpochMs: Long
)

/**
 * Authorization only: this class never executes a skill or changes app data.
 * The host must create an unpredictable token and perform the action only
 * after confirm() returns ALLOWED for the exact pending target.
 */
class ActionSafetyGate {
    private var pending: PendingAction? = null

    fun prepare(
        skill: SkillDescriptor,
        exactTarget: String,
        confirmationToken: String,
        nowEpochMs: Long,
        grantedCapabilities: Set<String>,
        grantedPermissions: Set<String>,
        lifetimeMs: Long = 60_000
    ): AuthorizationDecision {
        require(exactTarget.isNotBlank()) { "Exact target must not be blank" }
        require(confirmationToken.isNotBlank()) { "Confirmation token must not be blank" }
        require(lifetimeMs > 0) { "Confirmation lifetime must be positive" }

        pending = null
        if (!grantedCapabilities.containsAll(skill.requiredCapabilities) ||
            !grantedPermissions.containsAll(skill.requiredPermissions)
        ) {
            return AuthorizationDecision(
                AuthorizationStatus.DENIED,
                "Required capability or permission is unavailable."
            )
        }
        if (!skill.hasSideEffects && !skill.requiresExplicitConfirmation) {
            return AuthorizationDecision(AuthorizationStatus.ALLOWED, "Read-only skill is allowed.")
        }

        pending = PendingAction(
            token = confirmationToken,
            skillId = skill.id,
            exactTarget = exactTarget,
            expiresAtEpochMs = nowEpochMs + lifetimeMs
        )
        return AuthorizationDecision(
            AuthorizationStatus.NEEDS_CONFIRMATION,
            "Explicit confirmation is required for this exact action."
        )
    }

    fun confirm(
        confirmationToken: String,
        skillId: String,
        exactTarget: String,
        nowEpochMs: Long
    ): AuthorizationDecision {
        val action = pending
            ?: return AuthorizationDecision(AuthorizationStatus.DENIED, "No pending action.")
        pending = null

        if (nowEpochMs > action.expiresAtEpochMs) {
            return AuthorizationDecision(AuthorizationStatus.DENIED, "Confirmation expired.")
        }
        if (confirmationToken != action.token ||
            skillId != action.skillId ||
            exactTarget != action.exactTarget
        ) {
            return AuthorizationDecision(AuthorizationStatus.DENIED, "Confirmation does not match the pending action.")
        }
        return AuthorizationDecision(AuthorizationStatus.ALLOWED, "Exact pending action was confirmed.")
    }

    fun cancel() {
        pending = null
    }

    fun hasPendingAction(): Boolean = pending != null
}
