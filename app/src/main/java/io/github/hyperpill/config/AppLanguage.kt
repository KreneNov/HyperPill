package io.github.hyperpill.config

/** Language of the settings app. Android 13+ applies it; the preference mirrors the choice. */
enum class AppLanguage(val prefValue: String) {
    SYSTEM("system"),
    VIETNAMESE("vi"),
    ENGLISH("en");

    /** An empty list hands the decision back to the system. */
    val languageTags get() = if (this == SYSTEM) "" else prefValue

    companion object {
        /** Reads the app locales, which the user can also change from the system settings. */
        fun fromTags(tags: String?): AppLanguage {
            val language = tags.orEmpty().substringBefore(',').substringBefore('-').trim().lowercase()
            return entries.firstOrNull { it != SYSTEM && it.prefValue == language } ?: SYSTEM
        }
    }
}
