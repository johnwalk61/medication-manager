package com.walker.medicationmanager

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Looks up a short "what it's for" description for a medication name:
 * openFDA label indications first (by generic, then brand name), falling back
 * to the Wikipedia summary. Results are cached per cleaned name.
 */
object DrugLookup {

    private const val PREFS = "purpose_lookup_cache"

    suspend fun lookupPurpose(context: Context, rawName: String): String? = withContext(Dispatchers.IO) {
        val name = cleanName(rawName) ?: return@withContext null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cacheKey = name.lowercase()
        prefs.getString(cacheKey, null)?.let { return@withContext it }
        val found = openFdaPurpose(name) ?: wikipediaPurpose(name)
        if (found != null) prefs.edit().putString(cacheKey, found).apply()
        found
    }

    /** Strip dosage/strength tokens ("10 mg", "500", "(" parentheticals) so searches match label names. */
    private fun cleanName(raw: String): String? {
        val base = raw.substringBefore("(").trim()
        val dosageWords = setOf("mg", "mcg", "g", "gram", "grams", "ml", "iu", "unit", "units", "%", "tablet", "tablets", "capsule", "capsules", "oral")
        val tokens = base.split(Regex("\\s+")).filter { token ->
            val t = token.lowercase().trim(',', ')')
            t.isNotBlank() && t !in dosageWords && !t.matches(Regex("^\\d+(\\.\\d+)?(mg|mcg|g|ml|l|iu|%)?$"))
        }
        return tokens.joinToString(" ").trim().trim(',').ifBlank { null }
    }

    private fun openFdaPurpose(name: String): String? {
        for (field in listOf("generic_name", "brand_name")) {
            val search = "openfda.$field:\"$name\""
            val text = httpGet(
                "https://api.openFDA.com/drug/label.json?search=${URLEncoder.encode(search, "UTF-8")}&limit=5"
            ) ?: continue
            val results = runCatching { JSONObject(text).optJSONArray("results") }.getOrNull() ?: continue
            for (i in 0 until results.length()) {
                val indications = results.optJSONObject(i)?.optJSONArray("indications_and_usage") ?: continue
                val cleaned = cleanLabelText(indications.optString(0))
                if (cleaned.isNotBlank()) return cleaned
            }
        }
        return null
    }

    private fun wikipediaPurpose(name: String): String? {
        val title = name.replace(" ", "_").replaceFirstChar { it.uppercase() }
        val text = httpGet(
            "https://en.wikipedia.org/api/rest_v1/page/summary/${URLEncoder.encode(title, "UTF-8")}"
        ) ?: return null
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val description = obj.optString("description").trim()
        if (description.isNotBlank()) return description.take(240)
        val extract = obj.optString("extract").replace(Regex("\\s+"), " ").trim()
        return if (extract.isBlank()) null else firstSentences(extract, 240, 2)
    }

    private fun cleanLabelText(raw: String): String {
        var cleaned = raw.replace(Regex("\\s+"), " ").trim()
        cleaned = cleaned.replace(Regex("(?i)^indications and usage\\s*[:\\-]?\\s*"), "")
        return firstSentences(cleaned, 240, 2)
    }

    private fun firstSentences(text: String, maxChars: Int, maxSentences: Int): String {
        val joined = text.split(Regex("(?<=\\.)\\s+")).take(maxSentences).joinToString(" ").trim()
        return if (joined.length > maxChars) joined.take(maxChars).substringBeforeLast(" ") + "…" else joined
    }

    private fun httpGet(url: String): String? = try {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("User-Agent", "MedicationManager (Android purpose lookup)")
            setRequestProperty("Accept", "application/json")
        }
        if (connection.responseCode !in 200..299) null
        else connection.inputStream.bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        null
    }
}
