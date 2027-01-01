package eu.kanade.tachiyomi.animeextension.all.extremeiptv

/**
 * Pure category-id logic, kept free of Android/org.json so it is unit-testable.
 * Real Xtream providers send category_id as a string ("99"), sometimes as an
 * int, and may add a category_ids array when a title sits in several
 * categories. Everything is normalised to strings for exact matching.
 */
object CategoryLogic {
    fun normalizeId(raw: Any?): String? = raw?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    /** Merges a single category_id with an optional category_ids array, de-duplicated. */
    fun mergeIds(
        single: Any?,
        array: List<Any?>,
    ): List<String> {
        val ids = linkedSetOf<String>()
        normalizeId(single)?.let { ids += it }
        array.forEach { normalizeId(it)?.let { id -> ids += id } }
        return ids.toList()
    }

    /** A title matches a chosen category if the id is among its category ids. */
    fun matches(
        itemCategoryIds: List<String>,
        selectedCategoryId: String?,
    ): Boolean = selectedCategoryId != null && selectedCategoryId in itemCategoryIds
}
