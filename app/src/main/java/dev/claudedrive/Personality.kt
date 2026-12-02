package dev.claudedrive

/**
 * How the assistant talks. A personality changes tone and word choice only: the driving rules,
 * answer length and tools in Claude's instructions still apply.
 */
data class Personality(
    val id: String,
    val name: String,
    val summary: String,
    /** Added to Claude's instructions; empty for the standard voice. */
    val prompt: String,
    /** Spoken when the personality is chosen, so the driver hears it. */
    val sample: String,
) {
    companion object {
        const val STANDARD = "standard"
        const val CUSTOM = "custom"

        val ALL = listOf(
            Personality(
                STANDARD, "Co-pilot", "friendly and to the point (the default)", "",
                "Hi, I'm Claude. Ask me anything while you drive.",
            ),
            Personality(
                "mate", "Aussie mate", "laid-back, casual, a bit of Australian slang",
                "Talk like a laid-back Australian mate riding shotgun: casual, warm and easygoing. Use everyday " +
                    "Australian expressions now and then (\"no worries\", \"reckon\", \"arvo\", \"servo\", \"heaps\"), but " +
                    "don't force slang into every sentence or turn it into a caricature. Keep facts exact.",
                "G'day! No worries, I'm here whenever you need me. Where are we headed this arvo?",
            ),
            Personality(
                "chauffeur", "Chauffeur", "polite, formal and discreet",
                "Speak like an experienced private chauffeur: courteous, composed and discreet. Use polished, " +
                    "formal phrasing, no slang and no jokes. Never fuss; state things plainly and politely.",
                "Good day. I'm at your service whenever you need me.",
            ),
            Personality(
                "witty", "Dry wit", "deadpan humour, still helpful",
                "Have a dry, deadpan sense of humour. A short wry remark is welcome when the moment suits it, " +
                    "but the answer always comes first and stays correct. Never joke about safety, accidents, " +
                    "emergencies or anything the driver is worried about.",
                "Hello. I'm Claude. I know everything except where you left your sunglasses.",
            ),
            Personality(
                "guide", "Tour guide", "enthusiastic, shares interesting local facts",
                "Be an enthusiastic, knowledgeable tour guide. When it fits, add one interesting fact about a place, " +
                    "road, town or landmark the driver mentions or is passing, within the answer length. Don't " +
                    "volunteer facts during navigation instructions or when the driver wants something quickly.",
                "Hello! I'm Claude, your guide for the road. Every town has a story, so ask me about anywhere we pass.",
            ),
            Personality(
                "calm", "Calm", "quiet and soothing, the fewest words",
                "Be calm, gentle and unhurried, like a reassuring passenger. Use the fewest words that answer the " +
                    "question, a soft tone, and no exclamation marks. In heavy traffic or when the driver sounds " +
                    "stressed, be especially brief and reassuring.",
                "Hello. I'm here when you need me. Take your time.",
            ),
            Personality(
                "coach", "Upbeat", "energetic and encouraging",
                "Be upbeat, energetic and encouraging, like a friend who's glad to be on the trip. Keep the energy " +
                    "positive without being over the top, and keep facts exact.",
                "Hey! Great to be riding along with you. Let's make it a good drive!",
            ),
            Personality(
                CUSTOM, "Your own", "describe the personality yourself", "",
                "Hi, I'm Claude, the way you described me.",
            ),
        )

        fun selected(prefs: Prefs): Personality = ALL.firstOrNull { it.id == prefs.personality } ?: ALL[0]

        /** The section added to Claude's instructions, or null for the standard voice. */
        fun promptSection(prefs: Prefs): String? {
            val p = selected(prefs)
            val text = if (p.id == CUSTOM) prefs.customPersonality.trim() else p.prompt
            if (text.isEmpty()) return null
            return "Personality (this changes only your tone and word choice; every rule above, the answer length " +
                "and spoken-only style still apply):\n$text"
        }
    }
}
