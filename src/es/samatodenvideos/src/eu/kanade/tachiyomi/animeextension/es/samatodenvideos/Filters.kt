package eu.kanade.tachiyomi.animeextension.es.samatodenvideos

import eu.kanade.tachiyomi.animesource.model.AnimeFilter

internal class LabelFilter : AnimeFilter.Group<Label>("Etiquetas", LABELS.map(::Label)) {
    fun toQuery(): String = state.filterNot { it.isIgnored() }.joinToString(" ") { label ->
        "${if (label.isExcluded()) "-" else ""}label:\"${label.name}\""
    }
}

internal class Label(name: String) : AnimeFilter.TriState(name)

// The labels of the posts with videos
private val LABELS = listOf(
    "fap hero",
    "furry",
    "futanari",
    "hentai",
    "hypnosis",
    "joi",
    "pmv",
    "porn",
    "yaoi",
    "yiff",
    "ymv",
)
