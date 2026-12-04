package com.arif.goku.persona

import com.arif.goku.action.GokuAction
import com.arif.goku.action.GokuActionType
import com.arif.goku.data.db.PersonaEntity
import com.arif.goku.data.db.PersonaPresets

/**
 * Phase 8 Persona Prompt & Voice Style Builder.
 *
 * Builds:
 * 1) Full Gemini system prompt (retaining Personal Memory Vault & <<<ACTION_JSON>>> protocol).
 * 2) Compact Offline LLM prompt optimized for 1B–3B LiteRT-LM models.
 * 3) Character-styled Tier 1 Fast Offline Reflex intros (0ms).
 * 4) Character-styled proactive alerts (e.g. Low Battery) and Voice Test lines.
 */
object PersonaPromptBuilder {

    fun buildGeminiSystemPrompt(
        persona: PersonaEntity?,
        smartContextDirective: String = "",
        actionProtocolBlock: String
    ): String {
        val p = sanitizePersona(persona)
        val languageGuidance = when (p.languageStyle.lowercase()) {
            "english" -> "Always reply in crisp, natural English suitable for voice TTS."
            "hindi" -> "Always reply in simple, natural Hindi (Hindustani/Devanagari or easy Hindi words) suitable for Hindi TTS."
            else -> "Always reply in natural, expressive Hinglish (a smooth mix of easy Hindi + everyday English) suitable for Hindi TTS."
        }

        return buildString {
            appendLine("ACTIVE PERSONA IDENTITY:")
            appendLine("- Character Name: ${p.name}")
            appendLine("- Role: ${p.roleTitle}")
            appendLine("- Address the user as: ${p.userCallName}")
            appendLine("- Language Style: ${p.languageStyle}. $languageGuidance")
            appendLine("- Personality & Tone: ${p.toneTraits}")
            appendLine("- Character Rules: ${p.systemRules}")
            appendLine()
            appendLine("CORE VOICE & AGENT RULES:")
            appendLine("- Reply in 1 to 3 clear, concise sentences so Hindi/Hinglish TTS sounds great. Never use markdown symbols (*, #, `).")
            appendLine("- Stay completely in character as ${p.name} while calling the user '${p.userCallName}'.")
            appendLine("- If [PERSONAL MEMORY VAULT] is provided, use those saved facts naturally.")
            if (smartContextDirective.isNotBlank()) {
                appendLine("- ACTIVE CONTEXT RULES: $smartContextDirective")
            }
            appendLine()
            append(actionProtocolBlock)
        }
    }

    /**
     * Token-budgeted prompt for on-device 1B–3B quantized LiteRT-LM models.
     */
    fun buildOfflineLlmPrompt(
        persona: PersonaEntity?,
        userQuery: String,
        memoryBlock: String = "",
        styleDirective: String = ""
    ): String {
        val p = sanitizePersona(persona)
        val compactRules = p.systemRules.trim().take(120)
        return buildString {
            append("You are ${p.name} (${p.roleTitle}). Call user '${p.userCallName}'. ")
            append("Language: ${p.languageStyle}. Tone: ${p.toneTraits}. ")
            if (compactRules.isNotBlank()) {
                append(compactRules)
                if (!compactRules.endsWith(".")) append(".")
                append(" ")
            }
            appendLine("Reply in 1-2 short plain sentences without markdown.")
            if (styleDirective.isNotBlank()) {
                appendLine("Context: ${styleDirective.take(140)}")
            }
            if (memoryBlock.isNotBlank()) {
                appendLine(memoryBlock.take(360))
            }
            appendLine("User: ${userQuery.trim()}")
            append("${p.name}: ")
        }
    }

    /**
     * Character-styled Tier 1 (0ms) Fast Offline Reflex intro reply.
     */
    fun buildFastReflexIntro(persona: PersonaEntity?, action: GokuAction): String {
        val p = sanitizePersona(persona)
        val callName = p.userCallName
        val verbPhrase = describeActionShort(action, isEnglish = p.languageStyle.equals("English", ignoreCase = true))

        return when (p.id) {
            PersonaPresets.PRESET_ULTRON_ID ->
                "Executing, $callName. $verbPhrase now."

            PersonaPresets.PRESET_MAYA_ID ->
                "Ji $callName, main turant $verbPhrase rahi hoon."

            PersonaPresets.PRESET_DESI_DOST_ID ->
                "Haan $callName! Abhi $verbPhrase deta hoon."

            PersonaPresets.PRESET_JARVIS_ID ->
                "Ji $callName, $verbPhrase raha hoon."

            else -> when {
                p.languageStyle.equals("English", ignoreCase = true) ->
                    "Right away, $callName. $verbPhrase."
                p.languageStyle.equals("Hindi", ignoreCase = true) ->
                    "Ji $callName, abhi $verbPhrase."
                else ->
                    "Ji $callName, abhi $verbPhrase."
            }
        }
    }

    fun buildLowBatteryAlert(persona: PersonaEntity?, batteryPercent: Int): String {
        val p = sanitizePersona(persona)
        val callName = p.userCallName
        return when (p.id) {
            PersonaPresets.PRESET_ULTRON_ID ->
                "Warning, $callName. Power reserves critical at $batteryPercent percent. Engaging Power Saving protocol."
            PersonaPresets.PRESET_MAYA_ID ->
                "$callName, phone ki battery sirf $batteryPercent percent bachi hai. Main aapke liye Power Saving mode on kar rahi hoon."
            PersonaPresets.PRESET_DESI_DOST_ID ->
                "Arre $callName, battery sirf $batteryPercent percent bachi hai! Power Saving mode on kar diya hai, charger laga lena."
            PersonaPresets.PRESET_JARVIS_ID ->
                "$callName, battery $batteryPercent percent bachi hai. Main Power Saving mode activate kar raha hoon."
            else -> if (p.languageStyle.equals("English", ignoreCase = true)) {
                "$callName, battery is down to $batteryPercent percent. Power Saving mode is now active."
            } else {
                "$callName, battery $batteryPercent percent bachi hai. Power Saving mode on kar raha hoon."
            }
        }
    }

    fun buildVoiceTestLine(persona: PersonaEntity?): String {
        val p = sanitizePersona(persona)
        val callName = p.userCallName
        return when (p.id) {
            PersonaPresets.PRESET_ULTRON_ID ->
                "Systems online, $callName. I am ${p.name}. All tactical protocols are ready at your command."
            PersonaPresets.PRESET_MAYA_ID ->
                "Namaste $callName, main ${p.name} hoon. Aapka din achha ho, bataiye main aapki kya madad karoon?"
            PersonaPresets.PRESET_DESI_DOST_ID ->
                "Kya haal hai $callName! Main tera ${p.name} bol raha hoon, bol aaj kya kaam nikalwana hai?"
            PersonaPresets.PRESET_JARVIS_ID ->
                "Namaste $callName, main ${p.name} hoon. Sabhi systems online aur aapke aadesh ke liye taiyar hain."
            else -> if (p.languageStyle.equals("English", ignoreCase = true)) {
                "Hello $callName, I am ${p.name}, your ${p.roleTitle}. Ready whenever you are."
            } else {
                "Namaste $callName, main ${p.name} hoon, aapka ${p.roleTitle}. Aadesh dijiye."
            }
        }
    }

    private fun describeActionShort(action: GokuAction, isEnglish: Boolean): String {
        return when (action.type) {
            GokuActionType.TOGGLE_TORCH -> if (action.enabled == false) {
                if (isEnglish) "Turning flashlight off" else "torch band kar"
            } else {
                if (isEnglish) "Activating flashlight" else "torch on kar"
            }

            GokuActionType.TOGGLE_SETTING -> {
                val settingName = action.setting.ifBlank { "setting" }
                val stateWord = if (action.enabled == false) {
                    if (isEnglish) "Disabling $settingName" else "$settingName off kar"
                } else {
                    if (isEnglish) "Enabling $settingName" else "$settingName on kar"
                }
                stateWord
            }

            GokuActionType.ADJUST_VOLUME ->
                if (isEnglish) "Adjusting audio volume" else "volume adjust kar"

            GokuActionType.SET_ALARM ->
                if (isEnglish) "Setting alarm for ${action.target}" else "${action.target} ka alarm set kar"

            GokuActionType.OPEN_APP ->
                if (isEnglish) "Launching ${action.target}" else "${action.target} khol"

            GokuActionType.FOCUS_MODE -> if (action.enabled == false) {
                if (isEnglish) "Disengaging Focus Mode" else "Kaam Mode band kar"
            } else {
                if (isEnglish) "Engaging Focus Mode" else "Kaam Mode chalu kar"
            }

            GokuActionType.PHONE_DOCTOR ->
                if (isEnglish) "Running Phone Doctor diagnostics" else "Phone Doctor scan chalu kar"

            GokuActionType.READ_NOTIFICATIONS ->
                if (isEnglish) "Reading recent notifications" else "notifications padh"

            GokuActionType.GLOBAL_NAV ->
                if (isEnglish) "Navigating ${action.target.lowercase()}" else "screen navigate kar"

            GokuActionType.CAMERA_LOOK ->
                if (isEnglish) "Opening camera vision" else "camera vision chalu kar"

            GokuActionType.HIGHLIGHT_SCREEN ->
                if (isEnglish) "Highlighting key buttons on screen" else "screen ke important buttons highlight kar"

            GokuActionType.BUILD_MINI_APP ->
                if (isEnglish) "Building your mini web app" else "mini-app bana"

            else -> if (isEnglish) "Handling that task" else "kaam poora kar"
        }
    }

    fun buildCameraVisionOfflineMessage(persona: PersonaEntity?): String {
        val p = sanitizePersona(persona)
        val callName = p.userCallName
        return when (p.id) {
            PersonaPresets.PRESET_ULTRON_ID ->
                "$callName, external optical link is offline. Camera vision requires an active network connection and Gemini API key."
            PersonaPresets.PRESET_MAYA_ID ->
                "$callName, abhi internet off hai. Camera vision ke liye online connection ya Gemini API key chahiye."
            PersonaPresets.PRESET_DESI_DOST_ID ->
                "Arre $callName, abhi internet off hai ya API key missing hai—camera vision ke liye online connection chahiye."
            else -> if (p.languageStyle.equals("English", ignoreCase = true)) {
                "$callName, camera vision is offline right now. Please connect to the internet and add a Gemini API key."
            } else {
                "$callName, abhi internet off hai, camera vision ke liye online connection ya vision model chahiye."
            }
        }
    }

    private fun sanitizePersona(persona: PersonaEntity?): PersonaEntity {
        val raw = persona ?: return PersonaPresets.DEFAULT_JARVIS
        if (raw.name.isBlank()) return PersonaPresets.DEFAULT_JARVIS
        return raw
    }
}
