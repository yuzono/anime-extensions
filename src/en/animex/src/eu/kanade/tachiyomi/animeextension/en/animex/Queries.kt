package eu.kanade.tachiyomi.animeextension.en.animex

val CATALOG_QUERY = $$"""
query ($filter: AnimeCatalogFilterInput, $sort: [AnimeSortInput!], $limit: Int, $offset: Int) {
  catalogAnime(filter: $filter, sort: $sort, limit: $limit, offset: $offset) {
    hasNextPage
    items { id anilistId titleEnglish titleRomaji coverImage }
  }
}
""".trim()

val DETAILS_QUERY = $$"""
query ($id: String, $anilistId: Int) {
  anime(id: $id, anilistId: $anilistId) {
    id anilistId titleEnglish titleRomaji coverImage bannerImage description synonyms
    status format genres studios averageScore season seasonYear episodeCount duration
  }
}
""".trim()

val RELATED_QUERY = $$"""
query ($anilistId: Int) {
  anime(anilistId: $anilistId) {
    id anilistId
    relations { animeId anilistId titleEnglish titleRomaji coverImage isAdult }
    recommendations { animeId anilistId titleEnglish titleRomaji coverImage isAdult }
  }
}
""".trim()
