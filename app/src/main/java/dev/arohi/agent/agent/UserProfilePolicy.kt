package dev.arohi.agent.agent

private val USER_PROFILE_TAGS = setOf(
    "name", "identity", "user_name", "user-name", "profile", "personal",
    "preference", "preferences", "like", "likes", "dislike", "dislikes",
    "favorite", "favourite",
)

private val SELF_PROFILE_TEXT_PATTERNS = listOf(
    Regex("(?i)^(my name is|user's name is|the user's name is|user name|name)\\s*:?\\s*.+$"),
    Regex("(?i)^(i (like|love|prefer|dislike|hate|enjoy|speak|live|work)|i'm|my (favorite|favourite|preferred|disliked|liked|age|home|hometown|city|country|job|occupation|language|profession|name))\\b.*$"),
    Regex("(?i)^user likes?\\b.*$"),
    Regex("(?i)^the user's (favorite|favourite|preferred|disliked|liked|name|age|home|hometown|city|country|job|occupation|language)\\b.*$"),
    Regex("(?i)^(user|the user) (likes|loves|prefers|dislikes|hates|enjoys|speaks|lives|works|is)\\b.*$"),
    Regex("^(আমার (নাম|পছন্দ|অপছন্দ|বয়স|বয়স|বাড়ি|বাসা|পেশা|ভাষা)|আমি (পছন্দ করি|ভালোবাসি|অপছন্দ করি|থাকি|কাজ করি))\\s*:?\\s*.+$"),
)

/** Only explicit, stable facts about the user themselves are eligible for user.md. */
internal fun isUserProfileFact(kind: String, source: String, explicitlyMarked: Boolean, text: String): Boolean =
    explicitlyMarked &&
        kind in setOf("fact", "preference") &&
        source == "user_said" &&
        SELF_PROFILE_TEXT_PATTERNS.any { it.matches(text.trim()) }

/** Direct memory_add has no extraction metadata, so require a profile-specific tag and self-focused wording. */
internal fun isDirectUserProfileFact(tags: List<String>, text: String): Boolean =
    tags.any { it.trim().lowercase() in USER_PROFILE_TAGS } &&
        SELF_PROFILE_TEXT_PATTERNS.any { it.matches(text.trim()) }
