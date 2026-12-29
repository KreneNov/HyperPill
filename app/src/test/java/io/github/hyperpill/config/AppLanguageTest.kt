package io.github.hyperpill.config

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AppLanguageTest {
    @Test fun storedValuesMatchTheAgreedContract() {
        assertEquals(listOf("system", "vi", "en"), AppLanguage.entries.map { it.prefValue })
        assertEquals(listOf("", "vi", "en"), AppLanguage.entries.map { it.languageTags })
    }

    @Test fun readsRegionalAndUnknownLocales() {
        for (language in AppLanguage.entries) assertEquals(language, AppLanguage.fromTags(language.languageTags))
        assertEquals(AppLanguage.VIETNAMESE, AppLanguage.fromTags("vi-VN,en-US"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTags("en-GB"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTags("fr-FR"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTags(null))
    }

    @Test fun vietnameseCoversEveryTranslatableStringWithTheSamePlaceholders() {
        fun read(folder: String): Map<String, String> {
            val file = File("src/main/res/$folder/strings.xml")
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
                .getElementsByTagName("string")
            return (0 until nodes.length).map { nodes.item(it) }
                .filter { it.attributes.getNamedItem("translatable")?.nodeValue != "false" }
                .associate { it.attributes.getNamedItem("name").nodeValue to it.textContent }
        }
        val placeholder = Regex("%\\d\\$[sd]")
        val english = read("values")
        val vietnamese = read("values-vi")
        assertEquals(english.keys, vietnamese.keys)
        for ((name, text) in english) {
            assertEquals(name, placeholder.findAll(text).map { it.value }.toList(),
                placeholder.findAll(vietnamese.getValue(name)).map { it.value }.toList())
        }
    }
}
