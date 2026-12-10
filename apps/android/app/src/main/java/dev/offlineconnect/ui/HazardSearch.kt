package dev.offlineconnect.ui

import dev.offlineconnect.proto.MapCategory
import java.text.Normalizer
import java.util.Locale

private val accents = Regex("\\p{M}+")
private val separators = Regex("[^\\p{L}\\p{N}]+")

private fun normalized(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
    .replace(accents, "").lowercase(Locale.ROOT)

private val hazardIndex = mapOf(
    MapCategory.ROAD_BLOCKED to "closed road closure street detour barricade nepriechodná uzávierka",
    MapCategory.CRASH to "traffic accident collision wreck dopravná nehoda",
    MapCategory.FLOOD to "water flooding submerged záplava povodeň",
    MapCategory.FIRE to "smoke blaze požiar",
    MapCategory.DEBRIS to "fallen tree rocks obstacle landslide spadnutý strom zosuv",
    MapCategory.OTHER_HAZARD to "danger nebezpečenstvo",
).mapValues { (category, keywords) -> normalized("${category.label} $keywords") }

internal fun findHazardTypes(query: String): List<MapCategory> {
    val terms = normalized(query).split(separators).filter { it.isNotEmpty() }
    return hazardIndex.mapNotNull { (category, searchable) ->
        category.takeIf { terms.all(searchable::contains) }
    }
}
