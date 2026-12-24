package eu.kanade.tachiyomi.animeextension.pt.animeito

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object AnimeItoFilters {
    class GenreCheckBox(name: String, val slug: String) : AnimeFilter.CheckBox(name)

    class GenreFilter :
        AnimeFilter.Group<GenreCheckBox>(
            "Gênero",
            GENRES.map { GenreCheckBox(it.first, it.second) },
        )

    open class SelectFilter(
        name: String,
        val param: String,
        private val options: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        fun selectedValue() = options[state].second
    }

    class StatusFilter : SelectFilter("Status", "status", STATUS)
    class TypeFilter : SelectFilter("Tipo", "type", TYPES)
    class SubFilter : SelectFilter("Legenda", "sub", SUBS)
    class OrderFilter : SelectFilter("Ordem", "order", ORDERS)

    fun getFilterList() = AnimeFilterList(
        GenreFilter(),
        AnimeFilter.Separator(),
        StatusFilter(),
        TypeFilter(),
        SubFilter(),
        OrderFilter(),
    )

    private val STATUS = arrayOf(
        "Todos" to "",
        "Lançamento" to "ongoing",
        "Completo" to "completed",
        "Em Breve" to "upcoming",
        "Incompleto" to "incomplete",
        "Hiato" to "hiatus",
    )

    private val TYPES = arrayOf(
        "Todos" to "",
        "Série de TV" to "tv",
        "OVA" to "ova",
        "Filme" to "movie",
        "Especial" to "special",
        "ONA" to "ona",
    )

    private val SUBS = arrayOf(
        "Todos" to "",
        "Legendado" to "sub",
        "Dublado" to "dub",
    )

    private val ORDERS = arrayOf(
        "A-Z" to "",
        "Z-A" to "titlereverse",
        "Último episódio publicado" to "episode",
        "Última atualização" to "update",
        "Mais recentes" to "latest",
        "Popular" to "popular",
        "Avaliação" to "rating",
    )

    private val GENRES = arrayOf(
        "+18" to "18",
        "Ação" to "action",
        "Ambiente de Trabalho" to "workplace",
        "Animação" to "animacao",
        "Antropomórfico" to "anthropomorphic",
        "Artes Cênicas" to "performing-arts",
        "Artes Marciais" to "martial-arts",
        "Aventura" to "adventure",
        "Boys Love" to "boys-love",
        "CGDCT" to "cgdct",
        "Comédia" to "comedy",
        "Corrida" to "racing",
        "Crime Organizado" to "organized-crime",
        "Crossdressing" to "crossdressing",
        "Cuidado Infantil" to "childcare",
        "Cultura Otaku" to "otaku-culture",
        "Delinquentes" to "delinquents",
        "Detetive" to "detective",
        "Drama" to "drama",
        "Ecchi" to "ecchi",
        "Educational" to "educational",
        "Elenco Adulto" to "adult-cast",
        "Erotica" to "erotica",
        "Escolar" to "school",
        "Espacial" to "space",
        "Esportes" to "sports",
        "Esportes de Combate" to "combat-sports",
        "Esportes em Equipe" to "team-sports",
        "Fantasia" to "fantasy",
        "Fantasia Urbana" to "urban-fantasy",
        "Girls Love" to "girls-love",
        "Gore" to "gore",
        "Gourmet" to "gourmet",
        "Harem" to "harem",
        "Harem Reverso" to "harem-reverso",
        "Histórico" to "historical",
        "Humor Pastelão" to "gag-humor",
        "Idols (Female)" to "idols-female",
        "Idols (Male)" to "idols-male",
        "Infantil" to "kids",
        "Isekai" to "isekai",
        "Iyashikei" to "iyashikei",
        "Jogo de Alto Risco" to "high-stakes-game",
        "Jogo de Estratégia" to "strategy-game",
        "Josei" to "josei",
        "Mahou Shoujo" to "mahou-shoujo",
        "Mecha" to "mecha",
        "Médico" to "medical",
        "Militar" to "military",
        "Mistério" to "mystery",
        "Mitologia" to "mythology",
        "Música" to "music",
        "Paródia" to "parody",
        "Pets" to "pets",
        "Polígono Amoroso" to "love-polygon",
        "Premiado" to "award-winning",
        "Psicológico" to "psychological",
        "Reencarnação" to "reincarnation",
        "Relacionamento Congelado" to "love-status-quo",
        "Reverse Harem" to "reverse-harem",
        "Romance" to "romance",
        "Samurai" to "samurai",
        "Sci-Fi (Ficção Científica)" to "sci-fi",
        "Sci-Fi & Fantasy" to "sci-fi-fantasy",
        "Seinen" to "seinen",
        "Shoujo" to "shoujo",
        "Shounen" to "shounen",
        "Showbiz" to "showbiz",
        "Slice of Life" to "slice-of-life",
        "Sobrenatural" to "supernatural",
        "Sobrevivência" to "survival",
        "Super Poder" to "super-power",
        "Suspense" to "suspense",
        "Terror" to "horror",
        "Mudança Mágica de Sexo" to "magical-sex-shift",
        "Vampiro" to "vampire",
        "Vanguarda" to "avant-garde",
        "Viagem no Tempo" to "time-travel",
        "Video Game" to "video-game",
        "Vilã" to "villainess",
        "Artes Visuais" to "visual-arts",
    )
}
