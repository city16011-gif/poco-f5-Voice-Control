package com.city16011.localai

data class SkillDescriptor(
    val id: String,
    val version: Int,
    val description: String,
    val requiredCapabilities: Set<String> = emptySet(),
    val requiredPermissions: Set<String> = emptySet(),
    val hasSideEffects: Boolean = false,
    val requiresExplicitConfirmation: Boolean = hasSideEffects,
    val triggerPhrases: Set<String> = emptySet(),
    val operations: Set<AssistantOperation> = emptySet()
) {
    init {
        require(id.isNotBlank())
        require(version > 0)
        require(description.isNotBlank())
        require(!hasSideEffects || requiresExplicitConfirmation) {
            "Skills with side effects must require explicit confirmation."
        }
        require(triggerPhrases.none { it.isBlank() }) {
            "Skill trigger phrases must not be blank."
        }
    }
}

data class SkillMatch(
    val skill: SkillDescriptor?,
    val ambiguousSkillIds: List<String> = emptyList()
) {
    val isAmbiguous: Boolean get() = ambiguousSkillIds.size > 1
}

/**
 * Registry contains metadata only. It deliberately has no execute() method.
 * Actual app adapters must enforce permissions and confirmation separately.
 */
class SkillRegistry {
    private val skills = LinkedHashMap<String, SkillDescriptor>()

    fun register(skill: SkillDescriptor) {
        require(!skills.containsKey(skill.id)) { "Skill already registered: ${skill.id}" }
        skills[skill.id] = skill
    }

    fun find(id: String): SkillDescriptor? = skills[id]

    fun availableFor(
        grantedCapabilities: Set<String>,
        grantedPermissions: Set<String>
    ): List<SkillDescriptor> = skills.values.filter { skill ->
        grantedCapabilities.containsAll(skill.requiredCapabilities) &&
            grantedPermissions.containsAll(skill.requiredPermissions)
    }

    /** Match only explicitly declared trigger phrases; no fuzzy execution guesses. */
    fun matchForText(
        text: String,
        grantedCapabilities: Set<String>,
        grantedPermissions: Set<String>
    ): SkillMatch {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return SkillMatch(null)
        val matches = availableFor(grantedCapabilities, grantedPermissions).filter { skill ->
            skill.triggerPhrases.any { phrase ->
                val trigger = normalize(phrase)
                trigger.isNotEmpty() && normalized.contains(trigger)
            }
        }
        return when (matches.size) {
            0 -> SkillMatch(null)
            1 -> SkillMatch(matches.single())
            else -> SkillMatch(null, matches.map { it.id })
        }
    }

    /** Resolve an already parsed APP operation to its owning authorized skill. */
    fun matchForOperation(
        operation: AssistantOperation,
        grantedCapabilities: Set<String>,
        grantedPermissions: Set<String>
    ): SkillMatch {
        val matches = availableFor(grantedCapabilities, grantedPermissions).filter { operation in it.operations }
        return when (matches.size) {
            0 -> SkillMatch(null)
            1 -> SkillMatch(matches.single())
            else -> SkillMatch(null, matches.map { it.id })
        }
    }

    fun all(): List<SkillDescriptor> = skills.values.toList()

    private fun normalize(value: String): String =
        value.lowercase().replace(Regex("[\\s，。！、,.!；;：:「」『』（）()～~…？?]+"), "")
}
