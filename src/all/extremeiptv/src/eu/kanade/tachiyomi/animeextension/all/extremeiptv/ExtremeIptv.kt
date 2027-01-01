package eu.kanade.tachiyomi.animeextension.all.extremeiptv

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.text.InputType
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.getPreferencesLazy
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Missing, JSON null and blank all count as absent; optString turns null into "null". */
private fun JSONObject.textOrNull(name: String): String? = if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

private fun JSONArray.textOrNull(index: Int): String? = if (isNull(index)) null else optString(index).takeIf { it.isNotBlank() }

/**
 * Extreme IPTV — Xtream Codes VOD (movies + series only, no live TV).
 *
 * Login is configured in the extension settings, either by pasting a whole
 * Xtream link or by entering server / username / password separately.
 * Series are a single entry; seasons are separated inside the episode list
 * by non-playable "— Season N —" header episodes instead of
 * AniZen's native season sub-entries (FetchType.Seasons).
 */

@Source
abstract class ExtremeIptv :
    AniSource(),
    ConfigurableAnimeSource {
    override val supportsLatest = true

    override val baseUrl: String
        get() = credentials()?.server ?: "http://localhost"

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Runs a preference UI mutation safely: always on the main thread, posted so it
     * cannot land during a RecyclerView layout/scroll pass (which crashes with
     * "Cannot call this method while RecyclerView is computing a layout or scrolling"
     * via Preference.notifyChanged). If a layout pass still wins the race, retries
     * a few times with a delay instead of crashing the host app.
     */
    private fun safeUi(
        attempt: Int = 0,
        block: () -> Unit,
    ) {
        mainHandler.post {
            try {
                block()
            } catch (e: IllegalStateException) {
                if (attempt < 3) {
                    mainHandler.postDelayed({ safeUi(attempt + 1, block) }, 300L)
                }
                // Give up quietly after retries: a stale summary beats a crash.
            }
        }
    }

    private val statusGeneration = AtomicInteger()
    private val loginGeneration = AtomicInteger()

    // Large catalogues can take minutes to download, so there is no overall call timeout.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)

    // ------------------------------------------------------------------ login

    /**
     * Saved playlists. A pre-16.5 single login becomes "Default" only while no
     * playlist list has ever been stored, so deleted playlists stay deleted.
     */
    private fun profiles(): List<Profile> {
        preferences.getString(PREF_PROFILES, null)?.let { return ProfileStore.decode(it) }
        val migrated =
            ProfileStore.migrate(
                emptyList(),
                preferences.getString(PREF_LOGIN_MODE, MODE_LINK) ?: MODE_LINK,
                preferences.getString(PREF_LOGIN_LINK, "") ?: "",
                preferences.getString(PREF_SERVER, "") ?: "",
                preferences.getString(PREF_USERNAME, "") ?: "",
                preferences.getString(PREF_PASSWORD, "") ?: "",
            )
        preferences
            .edit()
            .putString(PREF_PROFILES, ProfileStore.encode(migrated))
            .putString(PREF_ACTIVE_PROFILE, migrated.firstOrNull()?.name)
            .apply()
        return migrated
    }

    private fun activeProfile(): Profile? {
        val all = profiles()
        val active = preferences.getString(PREF_ACTIVE_PROFILE, null)
        return all.firstOrNull { it.name == active } ?: all.firstOrNull()
    }

    private fun credentialsOf(profile: Profile): XtreamCredentials? = if (profile.mode == MODE_SEPARATE) {
        XtreamLinkParser.parseSeparate(profile.server, profile.username, profile.password)
    } else {
        XtreamLinkParser.parseLink(profile.link)
    }

    /** The login in the settings fields. Saved playlists only change when the user saves one. */
    private fun credentials(): XtreamCredentials? = if (preferences.getString(PREF_LOGIN_MODE, MODE_LINK) == MODE_SEPARATE) {
        XtreamLinkParser.parseSeparate(
            preferences.getString(PREF_SERVER, ""),
            preferences.getString(PREF_USERNAME, ""),
            preferences.getString(PREF_PASSWORD, ""),
        )
    } else {
        XtreamLinkParser.parseLink(preferences.getString(PREF_LOGIN_LINK, ""))
    }

    /** The login a saved title belongs to: the current one, or a saved playlist. */
    private fun credentialsFor(accountId: String?): XtreamCredentials {
        if (accountId == null) return requireCredentials()
        credentials()?.takeIf { AccountTag.id(it) == accountId }?.let { return it }
        return profiles().firstNotNullOfOrNull { profile ->
            credentialsOf(profile)?.takeIf { AccountTag.id(it) == accountId }
        } ?: throw Exception(
            "This title came from a login that is no longer saved. Add that playlist again, or find the title in Browse.",
        )
    }

    private fun groupDuplicatesEnabled(): Boolean = preferences.getBoolean(PREF_GROUP_DUPLICATES, true)

    private fun parentalLocked(): Boolean = preferences.getBoolean(PREF_PARENTAL_ENABLED, false) &&
        preferences.getString(PREF_PIN_HASH, null) != null && !parentalUnlocked

    private fun adultCategoryIds(cat: Catalogue): Pair<Set<String>, Set<String>> = cat.movieCategories
        .filter { AdultFilter.isAdultCategory(it.name) }
        .map { it.id }
        .toSet() to
        cat.seriesCategories
            .filter { AdultFilter.isAdultCategory(it.name) }
            .map { it.id }
            .toSet()

    /** Hides adult-category titles while parental lock is on and locked. */
    private fun visibleItems(
        cat: Catalogue,
        items: List<Item>,
    ): List<Item> {
        if (!parentalLocked()) return items
        val (adultMovies, adultSeries) = adultCategoryIds(cat)
        if (adultMovies.isEmpty() && adultSeries.isEmpty()) return items
        return items.filter { item ->
            val adult = if (item.isSeries) adultSeries else adultMovies
            item.categoryIds.none { it in adult }
        }
    }

    private fun requireCredentials(): XtreamCredentials = credentials() ?: throw Exception(
        "Extreme IPTV is not set up yet. Open this extension's settings and add your " +
            "Xtream login — either paste your whole link, or enter server, username and password.",
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val context = screen.context

        fun header(title: String) {
            screen.addPreference(makePreference(context, title, null, category = true))
        }

        // ---- Account / login ----
        header("Account — Xtream login")

        lateinit var modePref: ListPreference
        lateinit var linkPref: EditTextPreference
        lateinit var serverPref: EditTextPreference
        lateinit var usernamePref: EditTextPreference
        lateinit var passwordPref: EditTextPreference
        lateinit var statusPref: Preference
        lateinit var expiryPref: Preference
        lateinit var connectionsPref: Preference

        fun applyVisibility(
            mode: String?,
            safe: Boolean = false,
        ) {
            val separate = mode == MODE_SEPARATE
            val update = {
                linkPref.setVisible(!separate)
                serverPref.setVisible(separate)
                usernamePref.setVisible(separate)
                passwordPref.setVisible(separate)
            }
            // During initial setup the screen is not laid out yet, so apply directly
            // (no flash of the hidden method); from change listeners, defer safely.
            if (safe) safeUi(block = update) else update()
        }

        fun linkSummary(value: String?): String {
            val creds = XtreamLinkParser.parseLink(value)
            return if (creds == null) {
                if (value.isNullOrBlank()) {
                    "Not set — paste the link from your provider"
                } else {
                    "Link not recognised — check it and try again"
                }
            } else {
                "Server: ${creds.server} • User: ${creds.username}" + XtreamLinkParser.httpWarning(creds.server)
            }
        }

        fun serverSummary(value: String?): String {
            if (value.isNullOrBlank()) return "Not set — e.g. http://host:8080"
            val server = XtreamLinkParser.parseSeparate(value, "user", "password")?.server
            return value + XtreamLinkParser.httpWarning(server)
        }

        fun refreshStatus() {
            refreshAccountStatus(statusPref, expiryPref, connectionsPref)
        }

        /** Puts a playlist's login into the preferences and the open dialogs. */
        fun loadIntoFields(profile: Profile) {
            preferences
                .edit()
                .putString(PREF_LOGIN_MODE, profile.mode)
                .putString(PREF_LOGIN_LINK, profile.link)
                .putString(PREF_SERVER, profile.server)
                .putString(PREF_USERNAME, profile.username)
                .putString(PREF_PASSWORD, profile.password)
                .apply()
            loginChanged()
            val load = loginGeneration.get()
            safeUi {
                if (load != loginGeneration.get()) return@safeUi
                modePref.value = profile.mode
                linkPref.text = profile.link
                serverPref.text = profile.server
                usernamePref.text = profile.username
                passwordPref.text = profile.password
                linkPref.summary = linkSummary(profile.link)
                serverPref.summary = serverSummary(profile.server)
                usernamePref.summary = profile.username.ifBlank { "Not set" }
                passwordPref.summary = if (profile.password.isEmpty()) "Not set" else "••••••••"
                applyVisibility(profile.mode)
            }
            mainHandler.postDelayed({ refreshStatus() }, 350L)
        }

        modePref =
            ListPreference(context).apply {
                key = PREF_LOGIN_MODE
                title = "Login method"
                summary = "%s"
                entries = arrayOf("Paste whole Xtream link", "Enter server / username / password")
                entryValues = arrayOf(MODE_LINK, MODE_SEPARATE)
                setDefaultValue(MODE_LINK)
                setOnPreferenceChangeListener { _, newValue ->
                    loginChanged()
                    applyVisibility(newValue as? String, safe = true)
                    // New value is persisted after this returns; refresh shortly after.
                    mainHandler.postDelayed({ refreshStatus() }, 350L)
                    true
                }
                screen.addPreference(this)
            }
        linkPref =
            EditTextPreference(context).apply {
                key = PREF_LOGIN_LINK
                title = "Xtream link"
                summary = linkSummary(preferences.getString(PREF_LOGIN_LINK, ""))
                dialogTitle = "Xtream link"
                dialogMessage = "Paste the full link from your provider, e.g. http://host:port/get.php?username=…&password=…"
                setOnPreferenceChangeListener { pref, newValue ->
                    loginChanged()
                    val summary = linkSummary(newValue as? String)
                    safeUi { pref.summary = summary }
                    mainHandler.postDelayed({ refreshStatus() }, 350L)
                    true
                }
                screen.addPreference(this)
            }
        serverPref =
            EditTextPreference(context).apply {
                key = PREF_SERVER
                title = "Server"
                summary = serverSummary(preferences.getString(PREF_SERVER, ""))
                dialogTitle = "Server (URL:port)"
                dialogMessage = "Server address with port, e.g. http://host:8080"
                setOnPreferenceChangeListener { pref, newValue ->
                    loginChanged()
                    val summary = serverSummary(newValue as? String)
                    safeUi { pref.summary = summary }
                    mainHandler.postDelayed({ refreshStatus() }, 350L)
                    true
                }
                screen.addPreference(this)
            }
        usernamePref =
            EditTextPreference(context).apply {
                key = PREF_USERNAME
                title = "Username"
                summary = preferences.getString(PREF_USERNAME, "")?.takeIf { it.isNotBlank() } ?: "Not set"
                dialogTitle = "Username"
                setOnPreferenceChangeListener { pref, newValue ->
                    loginChanged()
                    val summary = (newValue as? String)?.takeIf { it.isNotBlank() } ?: "Not set"
                    safeUi { pref.summary = summary }
                    mainHandler.postDelayed({ refreshStatus() }, 350L)
                    true
                }
                screen.addPreference(this)
            }
        passwordPref =
            EditTextPreference(context).apply {
                key = PREF_PASSWORD
                title = "Password"
                summary = if (preferences.getString(PREF_PASSWORD, "").isNullOrEmpty()) "Not set" else "••••••••"
                dialogTitle = "Password"
                setOnBindEditTextListener { editText ->
                    editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                setOnPreferenceChangeListener { pref, newValue ->
                    loginChanged()
                    val summary = if ((newValue as? String).isNullOrEmpty()) "Not set" else "••••••••"
                    safeUi { pref.summary = summary }
                    mainHandler.postDelayed({ refreshStatus() }, 350L)
                    true
                }
                screen.addPreference(this)
            }
        applyVisibility(preferences.getString(PREF_LOGIN_MODE, MODE_LINK))

        // ---- Playlists (profiles) ----
        header("Playlists")
        val profilePref =
            ListPreference(context).apply {
                key = PREF_ACTIVE_PROFILE
                title = "Active playlist"
                summary = "%s"
                val all = profiles()
                entries = all.map { it.name }.toTypedArray()
                entryValues = entries
                setDefaultValue(activeProfile()?.name)
                setOnPreferenceChangeListener { _, newValue ->
                    val profile = profiles().firstOrNull { it.name == newValue }
                    if (profile != null) loadIntoFields(profile)
                    true
                }
                screen.addPreference(this)
            }
        var newProfileName = ""
        EditTextPreference(context).apply {
            key = PREF_NEW_PROFILE_NAME
            title = "New playlist name"
            summary = "Name for saving the login above. Reuse a name to update that playlist."
            dialogTitle = "New playlist name"
            setOnPreferenceChangeListener { _, newValue ->
                newProfileName = (newValue as? String)?.trim().orEmpty()
                true
            }
            screen.addPreference(this)
        }

        fun refreshProfileEntries() {
            val all = profiles()
            safeUi {
                profilePref.entries = all.map { it.name }.toTypedArray()
                profilePref.entryValues = profilePref.entries
                profilePref.value = activeProfile()?.name
            }
        }
        screen.addPreference(
            makePreference(
                context,
                "Save login as playlist",
                "Saves the login above under the new playlist name and switches to it",
                clickable = true,
            ).apply {
                setOnPreferenceClickListener {
                    val name =
                        newProfileName.ifBlank {
                            preferences.getString(PREF_NEW_PROFILE_NAME, "")?.trim().orEmpty()
                        }
                    if (name.isNotBlank()) {
                        val profile =
                            Profile(
                                name = name,
                                mode = preferences.getString(PREF_LOGIN_MODE, MODE_LINK) ?: MODE_LINK,
                                link = preferences.getString(PREF_LOGIN_LINK, "") ?: "",
                                server = preferences.getString(PREF_SERVER, "") ?: "",
                                username = preferences.getString(PREF_USERNAME, "") ?: "",
                                password = preferences.getString(PREF_PASSWORD, "") ?: "",
                            )
                        preferences
                            .edit()
                            .putString(PREF_PROFILES, ProfileStore.encode(ProfileStore.upsert(profiles(), profile)))
                            .putString(PREF_ACTIVE_PROFILE, name)
                            .apply()
                        loginChanged()
                        refreshProfileEntries()
                        refreshAccountStatus(statusPref, expiryPref, connectionsPref)
                    }
                    true
                }
            },
        )
        screen.addPreference(
            makePreference(
                context,
                "Delete active playlist",
                "Removes the active playlist and loads the next one into the login fields",
                clickable = true,
            ).apply {
                setOnPreferenceClickListener {
                    val active = activeProfile()
                    if (active != null) {
                        val remaining = ProfileStore.remove(profiles(), active.name)
                        preferences
                            .edit()
                            .putString(PREF_PROFILES, ProfileStore.encode(remaining))
                            .putString(PREF_ACTIVE_PROFILE, remaining.firstOrNull()?.name)
                            .apply()
                        refreshProfileEntries()
                        // With no playlist left, the fields are cleared too.
                        loadIntoFields(remaining.firstOrNull() ?: Profile("", active.mode))
                    }
                    true
                }
            },
        )

        // ---- Browsing ----
        header("Browsing")
        CheckBoxPreference(context).apply {
            key = PREF_GROUP_DUPLICATES
            title = "Group duplicates"
            summary = "Same movie in several qualities/languages becomes one entry with version choices"
            setDefaultValue(true)
            setOnPreferenceChangeListener { _, _ ->
                clearCache()
                true
            }
            screen.addPreference(this)
        }

        // ---- Parental control ----
        header("Parental control")
        lateinit var parentalSummaryPref: Preference

        fun parentalSummary(): String = when {
            preferences.getString(PREF_PIN_HASH, null) == null -> "No PIN set"
            !preferences.getBoolean(PREF_PARENTAL_ENABLED, false) -> "PIN set, hiding is off"
            parentalUnlocked -> "Adult categories unlocked for this session"
            else -> "Adult categories hidden (locked)"
        }
        CheckBoxPreference(context).apply {
            key = PREF_PARENTAL_ENABLED
            title = "Hide adult categories"
            summary = "Hides provider categories like Adult/XXX/18+ until the PIN is entered. A casual lock, not real security."
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, _ ->
                if (parentalLocked()) {
                    safeUi { parentalSummaryPref.summary = "Unlock with your PIN before turning this off" }
                    false
                } else {
                    clearCache()
                    mainHandler.postDelayed({ safeUi { parentalSummaryPref.summary = parentalSummary() } }, 350L)
                    true
                }
            }
            screen.addPreference(this)
        }
        EditTextPreference(context).apply {
            key = PREF_PIN_ENTRY
            title = "Set / change PIN"
            summary = "4–8 digits. Stored hashed, never in plain text."
            dialogTitle = "Set parental PIN"
            setOnBindEditTextListener { editText ->
                editText.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                editText.text?.clear()
            }
            setOnPreferenceChangeListener { _, newValue ->
                val pin = (newValue as? String)?.trim().orEmpty()
                if (parentalLocked()) {
                    safeUi { parentalSummaryPref.summary = "Unlock with your PIN before changing it" }
                } else if (PinLogic.isValidPin(pin)) {
                    val salt = System.nanoTime().toString()
                    preferences
                        .edit()
                        .putString(PREF_PIN_SALT, salt)
                        .putString(PREF_PIN_HASH, PinLogic.hash(pin, salt))
                        .remove(PREF_PIN_ENTRY)
                        .apply()
                    parentalUnlocked = true
                    clearCache()
                    safeUi { parentalSummaryPref.summary = parentalSummary() }
                }
                false // never persist the typed PIN
            }
            screen.addPreference(this)
        }
        EditTextPreference(context).apply {
            key = PREF_PIN_UNLOCK
            title = "Unlock with PIN"
            summary = "Shows adult categories until AniZen restarts or you lock again"
            dialogTitle = "Enter PIN"
            setOnBindEditTextListener { editText ->
                editText.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                editText.text?.clear()
            }
            setOnPreferenceChangeListener { _, newValue ->
                val pin = (newValue as? String)?.trim().orEmpty()
                val salt = preferences.getString(PREF_PIN_SALT, "") ?: ""
                val hash = preferences.getString(PREF_PIN_HASH, "") ?: ""
                if (PinLogic.verify(pin, salt, hash)) {
                    parentalUnlocked = true
                    clearCache()
                    safeUi { parentalSummaryPref.summary = "Adult categories unlocked for this session" }
                } else {
                    safeUi { parentalSummaryPref.summary = "Wrong PIN — adult categories stay hidden" }
                }
                false
            }
            screen.addPreference(this)
        }
        screen.addPreference(
            makePreference(
                context,
                "Lock now",
                "Hide adult categories again",
                clickable = true,
            ).apply {
                setOnPreferenceClickListener {
                    parentalUnlocked = false
                    clearCache()
                    safeUi { parentalSummaryPref.summary = parentalSummary() }
                    true
                }
            },
        )
        parentalSummaryPref =
            makePreference(context, "Parental status", parentalSummary())
                .also { screen.addPreference(it) }

        // ---- Connection status ----
        header("Connection status")
        statusPref = makePreference(context, "Account", "Checking…").also { screen.addPreference(it) }
        expiryPref = makePreference(context, "Expiry", "Checking…").also { screen.addPreference(it) }
        connectionsPref = makePreference(context, "Connections", "Checking…").also { screen.addPreference(it) }
        refreshStatus()

        // ---- About ----
        header("About")
        screen.addPreference(
            makePreference(
                context,
                "Extreme IPTV",
                "Movies and series only — no live TV. " +
                    "Your login is only sent to your own provider.",
            ),
        )
    }

    private fun makePreference(
        context: Context,
        title: String,
        summary: String?,
        category: Boolean = false,
        clickable: Boolean = false,
    ): Preference {
        val pref: Preference = if (category) PreferenceCategory(context) else Preference(context)
        pref.title = title
        if (summary != null) pref.summary = summary
        pref.setEnabled(clickable)
        return pref
    }

    /** Fetches user_info (expiry/status/connections) off the UI thread; cached 5 min. */
    private fun refreshAccountStatus(
        statusPref: Preference,
        expiryPref: Preference,
        connectionsPref: Preference,
    ) {
        val generation = statusGeneration.incrementAndGet()
        val isCurrent = { generation == statusGeneration.get() }

        // Drops results that arrive after the login has changed.
        fun update(block: () -> Unit) = safeUi { if (isCurrent()) block() }

        val creds = credentials()
        if (creds == null) {
            update {
                statusPref.summary = "Not logged in — add your Xtream login above"
                expiryPref.summary = "—"
                connectionsPref.summary = "—"
            }
            return
        }
        synchronized(cacheLock) {
            accountCached?.let { (k, at, info) ->
                if (k == creds && System.currentTimeMillis() - at < ACCOUNT_TTL_MS) {
                    showAccount(info, statusPref, expiryPref, connectionsPref, isCurrent)
                    return
                }
            }
        }
        update { statusPref.summary = "Checking ${creds.server}…" }
        Thread {
            try {
                val root =
                    fetchJson(creds, null) as? JSONObject
                        ?: throw Exception("Unexpected response from server")
                val ui =
                    root.optJSONObject("user_info")
                        ?: throw Exception("Server did not return account info — check your login")
                if (ui.opt("auth")?.toString() != "1") {
                    throw Exception("Login rejected by the server — check username and password")
                }

                fun longOrNull(name: String): Long? = ui
                    .opt(name)
                    ?.toString()
                    ?.toLongOrNull()
                    ?.takeIf { it > 0 }
                val info =
                    AccountInfo(
                        username = ui.textOrNull("username"),
                        status = ui.textOrNull("status"),
                        expDateSeconds = longOrNull("exp_date"),
                        isTrial = ui.opt("is_trial")?.toString() == "1",
                        activeConnections = ui.opt("active_cons")?.toString(),
                        maxConnections = ui.opt("max_connections")?.toString(),
                        createdAtSeconds = longOrNull("created_at"),
                    )
                synchronized(cacheLock) { accountCached = Triple(creds, System.currentTimeMillis(), info) }
                showAccount(info, statusPref, expiryPref, connectionsPref, isCurrent)
                // Warm provider categories now (small, fast) so the filter list is
                // populated before the user ever opens Browse/filters.
                runCatching { fetchAndStoreCategories(creds) }
            } catch (e: Exception) {
                val message = "Could not check account: ${e.message ?: "network error"}"
                update {
                    statusPref.summary = message
                    expiryPref.summary = "—"
                    connectionsPref.summary = "—"
                }
            }
        }.start()
    }

    private fun showAccount(
        info: AccountInfo,
        statusPref: Preference,
        expiryPref: Preference,
        connectionsPref: Preference,
        isCurrent: () -> Boolean,
    ) {
        // May be called from the fetch thread; safeUi posts to main, deferred past layout.
        val status = AccountInfoFormatter.formatStatus(info)
        val expiry = AccountInfoFormatter.formatExpiry(info.expDateSeconds) + ExpiryWarning.settingsSuffix(info.expDateSeconds)
        val connections = AccountInfoFormatter.formatConnections(info) ?: "Not reported by provider"
        safeUi {
            if (!isCurrent()) return@safeUi
            statusPref.summary = status
            expiryPref.summary = expiry
            connectionsPref.summary = connections
        }
    }

    // ------------------------------------------------------------------ API

    private fun apiUrl(
        creds: XtreamCredentials,
        action: String?,
        extra: Map<String, String> = emptyMap(),
    ): String {
        val sb =
            StringBuilder(creds.server)
                .append("/player_api.php?username=")
                .append(enc(creds.username))
                .append("&password=")
                .append(enc(creds.password))
        if (action != null) sb.append("&action=").append(action)
        extra.forEach { (k, v) ->
            sb
                .append('&')
                .append(k)
                .append('=')
                .append(enc(v))
        }
        return sb.toString()
    }

    private fun fetchJson(
        creds: XtreamCredentials,
        action: String?,
        extra: Map<String, String> = emptyMap(),
    ): Any {
        val request =
            Request
                .Builder()
                .url(apiUrl(creds, action, extra))
                .headers(headers)
                .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("Xtream server answered HTTP ${response.code}. Check the server address in extension settings.")
            }
            val body =
                response.body
                    ?.string()
                    ?.trim()
                    .orEmpty()
            if (body.isEmpty()) throw Exception("Xtream server returned an empty response.")
            return when {
                body.startsWith("[") -> JSONArray(body)
                body.startsWith("{") -> JSONObject(body)
                else -> throw Exception("Unexpected response from Xtream server (not JSON). Check your login details.")
            }
        }
    }

    private fun fetchArray(
        creds: XtreamCredentials,
        action: String,
    ): JSONArray = fetchJson(creds, action) as? JSONArray
        ?: throw Exception("Unexpected response from the Xtream server: $action did not return a list.")

    private fun checkAuth(creds: XtreamCredentials) {
        val root =
            fetchJson(creds, null) as? JSONObject
                ?: throw Exception("Unexpected response from Xtream server. Check your login details.")
        val userInfo = root.optJSONObject("user_info")
        val auth = userInfo?.opt("auth")?.toString()
        if (auth != "1") {
            throw Exception("Xtream login was rejected by the server. Check your username and password in extension settings.")
        }
        if (userInfo != null) {
            fun longOrNull(name: String): Long? = userInfo
                .opt(name)
                ?.toString()
                ?.toLongOrNull()
                ?.takeIf { it > 0 }
            val info =
                AccountInfo(
                    username = userInfo.textOrNull("username"),
                    status = userInfo.textOrNull("status"),
                    expDateSeconds = longOrNull("exp_date"),
                    isTrial = userInfo.opt("is_trial")?.toString() == "1",
                    activeConnections = userInfo.opt("active_cons")?.toString(),
                    maxConnections = userInfo.opt("max_connections")?.toString(),
                    createdAtSeconds = longOrNull("created_at"),
                )
            synchronized(cacheLock) {
                accountCached = Triple(creds, System.currentTimeMillis(), info)
            }
        }
        val status = userInfo?.textOrNull("status").orEmpty()
        if (status.isNotEmpty() && !status.equals("Active", ignoreCase = true)) {
            throw Exception("Xtream account status is \"$status\", not Active.")
        }
    }

    // ------------------------------------------------------------------ catalogue cache

    private data class Category(
        val id: String,
        val name: String,
        val count: Int = -1,
    )

    private data class Item(
        val id: String,
        val title: String,
        val poster: String?,
        val categoryIds: List<String>,
        val added: Long,
        val isSeries: Boolean,
        val rating: String?,
        val plot: String?,
        val genre: String?,
        val cast: String?,
        val director: String?,
        val releaseDate: String?,
        val containerExtension: String?,
    )

    private class Catalogue(
        val key: String,
        val fetchedAt: Long,
        val movieCategories: List<Category>,
        val seriesCategories: List<Category>,
        val movies: List<Item>,
        val series: List<Item>,
    ) {
        /** Normalized titles for search/sort, computed once per catalogue. */
        val normalizedById: Map<String, String> by lazy {
            (movies + series).associate { (if (it.isSeries) "s" else "m") + it.id to TitleNormalizer.normalize(it.title) }
        }

        fun normalized(item: Item): String =
            normalizedById[(if (item.isSeries) "s" else "m") + item.id] ?: TitleNormalizer.normalize(item.title)
    }

    private fun catalogue(creds: XtreamCredentials): Catalogue {
        val key = creds.server + "|" + creds.username
        synchronized(cacheLock) { cached?.takeIf { it.key == key } }?.let {
            if (System.currentTimeMillis() - it.fetchedAt > DISK_TTL_MS) {
                refreshCatalogueInBackground(creds)
            }
            return it
        }
        // Disk cache: serve immediately (huge catalogues take ~14s to fetch),
        // refresh in the background when older than the disk TTL.
        loadDiskCatalogue(creds)?.let { disk ->
            synchronized(cacheLock) { cached = disk }
            if (System.currentTimeMillis() - disk.fetchedAt > DISK_TTL_MS) {
                refreshCatalogueInBackground(creds)
            }
            return disk
        }
        return fetchCatalogue(creds)
    }

    private fun refreshCatalogueInBackground(creds: XtreamCredentials) {
        synchronized(cacheLock) {
            if (refreshing) return
            refreshing = true
        }
        Thread {
            try {
                fetchCatalogue(creds)
            } catch (e: Exception) {
                // Keep serving the disk copy; next browse retries.
            } finally {
                synchronized(cacheLock) { refreshing = false }
            }
        }.start()
    }

    private fun diskCacheFile(creds: XtreamCredentials): File? = try {
        val dir = applicationContext.filesDir
        File(dir, "extremeiptv_catalogue_" + CatalogueCache.cacheKey(creds.server, creds.username) + ".txt")
    } catch (e: Exception) {
        null
    }

    private fun loadDiskCatalogue(creds: XtreamCredentials): Catalogue? {
        val file = diskCacheFile(creds) ?: return null
        return try {
            if (!file.exists() || file.length() > CatalogueCache.MAX_BYTES) return null
            val parsed =
                CatalogueCache.deserialize(file.readText()) ?: run {
                    file.delete() // corrupt cache: drop it, refetch from network
                    return null
                }
            Catalogue(
                creds.server + "|" + creds.username,
                parsed.fetchedAt,
                parsed.movieCategories.map { Category(it.id, it.name, it.count) },
                parsed.seriesCategories.map { Category(it.id, it.name, it.count) },
                parsed.movies.map { it.toItem() },
                parsed.series.map { it.toItem() },
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun CatalogueCache.CachedItem.toItem(): Item = Item(
        id,
        title,
        poster,
        categoryIds,
        added,
        isSeries,
        rating,
        plot,
        genre,
        cast,
        director,
        releaseDate,
        containerExtension,
    )

    private fun storeDiskCatalogue(
        creds: XtreamCredentials,
        cat: Catalogue,
    ) {
        try {
            val file = diskCacheFile(creds) ?: return

            fun item(it: Item) = CatalogueCache.CachedItem(
                it.id,
                it.title,
                it.poster,
                it.categoryIds,
                it.added,
                it.isSeries,
                it.rating,
                it.plot,
                it.genre,
                it.cast,
                it.director,
                it.releaseDate,
                it.containerExtension,
            )
            val text =
                CatalogueCache.serialize(
                    CatalogueCache.CachedCatalogue(
                        cat.fetchedAt,
                        cat.movieCategories.map { CatalogueCache.CachedCategory(it.id, it.name, it.count) },
                        cat.seriesCategories.map { CatalogueCache.CachedCategory(it.id, it.name, it.count) },
                        cat.movies.map { item(it) },
                        cat.series.map { item(it) },
                    ),
                )
            if (text.length <= CatalogueCache.MAX_BYTES) {
                // One temp file per writer: background refreshes can overlap.
                val tmp = File.createTempFile(file.name, ".tmp", file.parentFile)
                try {
                    tmp.writeText(text)
                    tmp.renameTo(file)
                } finally {
                    tmp.delete() // nothing left to delete after a successful rename
                }
            }
        } catch (e: Exception) {
            // Disk cache is an optimisation; never fail browsing over it.
        }
    }

    private fun fetchCatalogue(creds: XtreamCredentials): Catalogue {
        val key = creds.server + "|" + creds.username
        try {
            checkAuth(creds)
        } catch (e: Exception) {
            throw expiryAwareError(creds, e)
        }

        val (movieCats, seriesCats) = fetchCategories(creds)

        val movies =
            fetchArray(creds, "get_vod_streams").let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.opt("stream_id")?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    Item(
                        id = id,
                        title = o.textOrNull("name") ?: "Movie $id",
                        poster =
                            o.textOrNull("stream_icon")
                                ?: o.textOrNull("cover_big")
                                ?: o.optJSONArray("backdrop_path")?.textOrNull(0),
                        categoryIds = categoryIdsOf(o),
                        added = o.optString("added").toLongOrNull() ?: 0L,
                        isSeries = false,
                        rating = o.opt("rating")?.toString()?.takeIf { (it.toDoubleOrNull() ?: 0.0) > 0.0 },
                        // Real providers send full movie metadata in the catalogue;
                        // keep it so browse/library details aren't empty pre-fetch.
                        plot = o.textOrNull("plot"),
                        genre = o.textOrNull("genre"),
                        cast = o.textOrNull("cast"),
                        director = o.textOrNull("director"),
                        releaseDate =
                            o.textOrNull("release_date")
                                ?: o.textOrNull("releaseDate"),
                        containerExtension = o.textOrNull("container_extension"),
                    )
                }
            }

        val series =
            fetchArray(creds, "get_series").let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.opt("series_id")?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    Item(
                        id = id,
                        title = o.textOrNull("name") ?: "Series $id",
                        poster =
                            o.textOrNull("cover")
                                ?: o.textOrNull("stream_icon")
                                ?: o.textOrNull("cover_big")
                                ?: o.optJSONArray("backdrop_path")?.textOrNull(0),
                        categoryIds = categoryIdsOf(o),
                        added = o.optString("last_modified").toLongOrNull() ?: 0L,
                        isSeries = true,
                        rating = o.opt("rating")?.toString()?.takeIf { (it.toDoubleOrNull() ?: 0.0) > 0.0 },
                        plot = o.textOrNull("plot"),
                        genre = o.textOrNull("genre"),
                        cast = o.textOrNull("cast"),
                        director = o.textOrNull("director"),
                        releaseDate =
                            o.textOrNull("releaseDate")
                                ?: o.textOrNull("release_date"),
                        containerExtension = null,
                    )
                }
            }

        val result = Catalogue(key, System.currentTimeMillis(), movieCats, seriesCats, movies, series)
        synchronized(cacheLock) { cached = result }
        storeCategories(key, movieCats, seriesCats, movies, series)
        Thread { storeDiskCatalogue(creds, result) }.start()
        return result
    }

    /** If auth/catalogue fetch fails and the account is expired/expiring, say so. */
    private fun expiryAwareError(
        creds: XtreamCredentials,
        cause: Exception,
    ): Exception {
        val info = synchronized(cacheLock) { accountCached?.takeIf { it.first == creds }?.third }
        val level = ExpiryWarning.level(info?.expDateSeconds)
        return when (level) {
            ExpiryWarning.Level.EXPIRED -> {
                Exception(
                    "Your Xtream account has expired (" +
                        AccountInfoFormatter.formatExpiry(info?.expDateSeconds) +
                        "). Renew with your provider, then update the login in extension settings.",
                )
            }
            ExpiryWarning.Level.URGENT -> {
                Exception(
                    "Catalogue could not load and your Xtream account expires within 3 days (" +
                        AccountInfoFormatter.formatExpiry(info?.expDateSeconds) + "). " + (cause.message ?: ""),
                )
            }
            else -> {
                cause
            }
        }
    }

    private fun clearCache() {
        synchronized(cacheLock) { cached = null }
    }

    private fun loginChanged() {
        loginGeneration.incrementAndGet()
        statusGeneration.incrementAndGet()
        clearCache()
    }

    private fun Item.toSAnime(accountId: String): SAnime = SAnime.create().apply {
        url = AccountTag.add(if (isSeries) "/series/$id" else "/vod/$id", accountId)
        title = this@toSAnime.title
        thumbnail_url = poster
        genre = this@toSAnime.genre
        description = plot
        author = cast
        artist = director
        status = if (isSeries) SAnime.ONGOING else SAnime.COMPLETED
        fetch_type = FetchType.Episodes
        initialized = false
    }

    private inner class Entry(
        val variants: List<Item>,
    ) {
        val first: Item get() = variants.first()
        val isGroup: Boolean get() = variants.size > 1

        fun toSAnime(accountId: String): SAnime {
            if (!isGroup) return first.toSAnime(accountId)
            val key = TitleNormalizer.groupKey(first.title, first.isSeries, first.releaseDate?.take(4))
            return SAnime.create().apply {
                url = AccountTag.add("/group/" + URLEncoder.encode(key, "UTF-8"), accountId)
                title = TitleNormalizer.cleanDisplay(first.title)
                thumbnail_url = variants.firstNotNullOfOrNull { it.poster }
                genre = first.genre
                description = variants.size.toString() + " versions: " +
                    variants.joinToString(", ") { TitleNormalizer.variantLabel(it.title, it.containerExtension) }
                author = first.cast
                artist = first.director
                status = if (first.isSeries) SAnime.ONGOING else SAnime.COMPLETED
                fetch_type = FetchType.Episodes
                initialized = false
            }
        }
    }

    /**
     * Groups duplicate movies (same normalized title+year, quality/language tags
     * stripped) into one entry. Series are grouped too — variants become choices
     * in the episode list, each expanding to its own seasons, so episode mapping
     * stays intact. Hash-keyed: O(n) over a 42k catalogue.
     */
    private fun groupEntries(items: List<Item>): List<Entry> {
        if (!groupDuplicatesEnabled()) return items.map { Entry(listOf(it)) }
        val groups = LinkedHashMap<String, MutableList<Item>>()
        for (item in items) {
            val key = TitleNormalizer.groupKey(item.title, item.isSeries, item.releaseDate?.take(4))
            // Never group titles that normalize to nothing.
            if (key.substringAfter(':').substringBefore('|').isBlank()) {
                groups["single:" + item.isSeries + ":" + item.id] = mutableListOf(item)
            } else {
                groups.getOrPut(key) { mutableListOf() } += item
            }
        }
        return groups.values.map { Entry(it) }
    }

    private fun findGroup(
        cat: Catalogue,
        encodedKey: String,
    ): List<Item> {
        val key = URLDecoder.decode(encodedKey, "UTF-8")
        val pool = if (key.startsWith("s:")) cat.series else cat.movies
        return visibleItems(cat, pool).filter { TitleNormalizer.groupKey(it.title, it.isSeries, it.releaseDate?.take(4)) == key }
    }

    private fun paginateEntries(
        entries: List<Entry>,
        page: Int,
        accountId: String,
    ): AnimesPage {
        val from = (page - 1) * PAGE_SIZE
        if (from >= entries.size) return AnimesPage(emptyList(), false)
        val slice = entries.subList(from, minOf(from + PAGE_SIZE, entries.size))
        return AnimesPage(slice.map { it.toSAnime(accountId) }, from + PAGE_SIZE < entries.size)
    }

    // ------------------------------------------------------------------ browse / search

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val creds = requireCredentials()
        val cat = catalogue(creds)
        val items = visibleItems(cat, cat.movies + cat.series).sortedByDescending { it.added }
        return paginateEntries(groupEntries(items), page, AccountTag.id(creds))
    }

    /** Latest = recently added by the provider (added / last_modified), newest first. */
    override suspend fun getLatestUpdates(page: Int): AnimesPage = getPopularAnime(page)

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val creds = requireCredentials()
        val cat = catalogue(creds)
        var type = TYPE_ALL
        var movieCategory: String? = null
        var seriesCategory: String? = null
        var sort = SORT_RECENT
        var recentlyAddedOnly = false
        filters.forEach { filter ->
            when (filter) {
                is TypeFilter -> type = filter.values[filter.state]
                is MovieCategoryFilter -> movieCategory = filter.selectedCategoryId()
                is SeriesCategoryFilter -> seriesCategory = filter.selectedCategoryId()
                is SortFilter -> sort = filter.values[filter.state]
                is RecentlyAddedFilter -> recentlyAddedOnly = filter.state
                else -> Unit
            }
        }
        var items: List<Item> =
            when (type) {
                TYPE_MOVIES -> cat.movies
                TYPE_SERIES -> cat.series
                else -> cat.movies + cat.series
            }
        // A chosen provider category narrows to that kind + category; choosing both
        // a movie and a series category shows the union of the two.
        if (movieCategory != null || seriesCategory != null) {
            items =
                items.filter { item ->
                    (movieCategory != null && !item.isSeries && movieCategory in item.categoryIds) ||
                        (seriesCategory != null && item.isSeries && seriesCategory in item.categoryIds)
                }
        }
        items = visibleItems(cat, items)
        if (recentlyAddedOnly) {
            val cutoff = System.currentTimeMillis() / 1000 - 30L * 24 * 60 * 60
            items = items.filter { it.added >= cutoff }
        }
        val ordered: List<Item> =
            if (query.isNotBlank()) {
                // Indexed fuzzy search: normalized titles cached per catalogue,
                // exact > prefix > token > subsequence > typo-tolerant.
                val normalized = items.map { cat.normalized(it) }
                val ranked = FuzzySearch.rank(query, normalized, items.map { it.added })
                ranked.map { items[it] }
            } else {
                when (sort) {
                    SORT_TITLE -> items.sortedBy { cat.normalized(it) }
                    SORT_RATING -> items.sortedByDescending { it.rating?.toDoubleOrNull() ?: 0.0 }
                    else -> items.sortedByDescending { it.added }
                }
            }
        return paginateEntries(groupEntries(ordered), page, AccountTag.id(creds))
    }

    private class SortFilter :
        AnimeFilter.Select<String>(
            "Sort by",
            arrayOf(SORT_RECENT, SORT_TITLE, SORT_RATING),
        )

    private class RecentlyAddedFilter : AnimeFilter.CheckBox("Recently added (last 30 days)", false)

    private class TypeFilter :
        AnimeFilter.Select<String>(
            "Type",
            arrayOf(TYPE_ALL, TYPE_MOVIES, TYPE_SERIES),
        )

    /** Provider category filter: display "Name (count)", remember the provider category_id. */
    private open class CategoryFilter(
        title: String,
        categories: List<Category>,
        items: List<Item>,
    ) : AnimeFilter.Select<String>(
            title,
            arrayOf(ALL_CATEGORIES) +
                categories
                    .map { cat ->
                        val count = if (items.isNotEmpty()) items.count { cat.id in it.categoryIds } else cat.count
                        if (count > 0) "${cat.name} ($count)" else cat.name
                    }.toTypedArray(),
        ) {
        private val ids: List<String?> = listOf(null) + categories.map { it.id }

        fun selectedCategoryId(): String? = ids.getOrNull(state)
    }

    private class MovieCategoryFilter(
        categories: List<Category>,
        items: List<Item>,
    ) : CategoryFilter("Movie category (from provider)", categories, items)

    private class SeriesCategoryFilter(
        categories: List<Category>,
        items: List<Item>,
    ) : CategoryFilter("Series category (from provider)", categories, items)

    override fun getFilterList(): AnimeFilterList {
        // AniZen snapshots this list when the browse screen is created, often
        // before the (large) catalogue has loaded, and calls it on the UI
        // thread — so it must never wait on the catalogue or the network.
        // Provider categories are therefore kept in a small persistent cache,
        // warmed at login-check time and after every catalogue load.
        val creds = credentials()
        // Only this login's catalogue: opening a saved title may have cached another.
        val cat = synchronized(cacheLock) { cached?.takeIf { it.key == creds?.let { c -> c.server + "|" + c.username } } }
        val stored = if (cat == null && creds != null) loadStoredCategories(creds) else null
        if (cat == null && stored == null && creds != null) {
            // First run before any login check/browse: fetch just the category
            // lists (a few KB) in the background; they will be there next time
            // the browse screen opens.
            Thread { runCatching { fetchAndStoreCategories(creds) } }.start()
        }
        var movieCats = cat?.movieCategories ?: stored?.first ?: emptyList()
        var seriesCats = cat?.seriesCategories ?: stored?.second ?: emptyList()
        if (parentalLocked()) {
            movieCats = movieCats.filterNot { AdultFilter.isAdultCategory(it.name) }
            seriesCats = seriesCats.filterNot { AdultFilter.isAdultCategory(it.name) }
        }
        return AnimeFilterList(
            AnimeFilter.Header(
                when {
                    creds == null -> {
                        "Movies and series only — no live TV. Add your Xtream login in extension settings first."
                    }
                    movieCats.isEmpty() && seriesCats.isEmpty() -> {
                        "Movies and series only — no live TV. Provider categories are loading; reopen this source in a moment."
                    }
                    else -> {
                        "Movies and series only — no live TV. Categories are your provider's own."
                    }
                },
            ),
            TypeFilter(),
            SortFilter(),
            RecentlyAddedFilter(),
            MovieCategoryFilter(movieCats, cat?.movies ?: emptyList()),
            SeriesCategoryFilter(seriesCats, cat?.series ?: emptyList()),
        )
    }

    // ------------------------------------------------------------------ provider categories

    private fun fetchCategories(creds: XtreamCredentials): Pair<List<Category>, List<Category>> {
        fun categories(action: String): List<Category> = parseCategories(fetchArray(creds, action))
        return categories("get_vod_categories") to categories("get_series_categories")
    }

    private fun fetchAndStoreCategories(creds: XtreamCredentials) {
        val (movieCats, seriesCats) = fetchCategories(creds)
        if (movieCats.isEmpty() && seriesCats.isEmpty()) return
        val cat = synchronized(cacheLock) { cached?.takeIf { it.key == creds.server + "|" + creds.username } }
        storeCategories(
            creds.server + "|" + creds.username,
            movieCats,
            seriesCats,
            cat?.movies ?: emptyList(),
            cat?.series ?: emptyList(),
        )
    }

    /** Persists category id/name/count only (no credentials) for instant filters. */
    private fun storeCategories(
        key: String,
        movieCats: List<Category>,
        seriesCats: List<Category>,
        movies: List<Item>,
        series: List<Item>,
    ) {
        fun encode(
            cats: List<Category>,
            items: List<Item>,
        ): String {
            val arr = JSONArray()
            cats.forEach { cat ->
                val count = if (items.isNotEmpty()) items.count { cat.id in it.categoryIds } else cat.count
                arr.put(JSONObject().put("id", cat.id).put("name", cat.name).put("count", count))
            }
            return arr.toString()
        }
        preferences
            .edit()
            .putString(PREF_CATEGORIES_KEY, key.hashCode().toString())
            .putString(PREF_MOVIE_CATEGORIES, encode(movieCats, movies))
            .putString(PREF_SERIES_CATEGORIES, encode(seriesCats, series))
            .apply()
    }

    private fun loadStoredCategories(creds: XtreamCredentials): Pair<List<Category>, List<Category>>? {
        val key = creds.server + "|" + creds.username
        if (preferences.getString(PREF_CATEGORIES_KEY, null) != key.hashCode().toString()) return null

        fun decode(raw: String?): List<Category> {
            if (raw.isNullOrBlank()) return emptyList()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.textOrNull("id") ?: return@mapNotNull null
                Category(id, o.optString("name").ifBlank { id }, o.optInt("count", -1))
            }
        }
        val movieCats = decode(preferences.getString(PREF_MOVIE_CATEGORIES, null))
        val seriesCats = decode(preferences.getString(PREF_SERIES_CATEGORIES, null))
        return if (movieCats.isEmpty() && seriesCats.isEmpty()) null else movieCats to seriesCats
    }

    // ------------------------------------------------------------------ details

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val details = if (fetchDetails) loadDetails(anime) else anime
        val list = if (fetchEpisodes) loadEpisodes(details) else episodes
        return SAnimeUpdate(details, list)
    }

    private fun loadDetails(anime: SAnime): SAnime {
        val creds = credentialsFor(AccountTag.idOf(anime.url))
        val (kind, id) = parseAnimeUrl(anime.url)
        if (kind == "group") {
            val variants = findGroup(catalogue(creds), id)
            if (variants.isEmpty()) throw Exception("This grouped title is no longer in the provider catalogue.")
            val first = variants.first()
            val details =
                if (first.isSeries) {
                    seriesDetails(creds, first.id, anime)
                } else {
                    movieDetails(creds, first.id, anime)
                }
            details.title = TitleNormalizer.cleanDisplay(first.title)
            details.description = (details.description ?: "") +
                "\n\n" + variants.size + " versions available — pick one in the episode list:\n" +
                variants.joinToString("\n") {
                    "• " + TitleNormalizer.variantLabel(it.title, it.containerExtension) + " — " + it.title
                }
            return details
        }
        requireVisible(creds, id, kind == "series")
        return if (kind == "series") seriesDetails(creds, id, anime) else movieDetails(creds, id, anime)
    }

    private fun requireVisible(
        creds: XtreamCredentials,
        id: String,
        isSeries: Boolean,
    ) {
        if (!parentalLocked()) return
        val cat = catalogue(creds)
        val item = (if (isSeries) cat.series else cat.movies).firstOrNull { it.id == id }
        // A title that can't be found can't be checked, so it stays locked.
        if (item == null || visibleItems(cat, listOf(item)).isEmpty()) {
            throw Exception("This title is hidden by parental control. Unlock with your PIN in extension settings.")
        }
    }

    /** Audio/subtitle/format lines from provider info, only when actually present. */
    private fun techInfoLines(
        info: JSONObject,
        data: JSONObject,
    ): List<String> {
        val lines = mutableListOf<String>()

        fun field(vararg names: String): String? {
            for (name in names) {
                val v = info.opt(name) ?: data.opt(name) ?: continue
                // Real providers send audio/video as the string "{}" when empty.
                if (v is JSONObject && v.length() == 0) continue
                val text =
                    when (v) {
                        is JSONArray -> {
                            (0 until v.length())
                                .mapNotNull { i ->
                                    val o = v.opt(i)
                                    when (o) {
                                        is JSONObject -> {
                                            o.textOrNull("language") ?: o.textOrNull("name") ?: o.textOrNull("codec_name")
                                        }
                                        else -> {
                                            o?.toString()?.takeIf { it.isNotBlank() && it != "null" }
                                        }
                                    }
                                }.joinToString(", ")
                        }
                        else -> {
                            v.toString()
                        }
                    }
                if (text.isNotBlank() && text != "null" && text != "0" && text != "{}" && text != "[]") return text
            }
            return null
        }
        field("audio", "audio_languages", "audio_language")?.let { lines += "Audio: $it" }
        field("subtitles", "subtitle", "subtitle_languages", "subs")?.let { lines += "Subtitles: $it" }
        field("video_codec", "codec", "video")?.let { lines += "Video: $it" }
        field("resolution", "quality")?.let { lines += "Quality: $it" }
        field("bitrate")?.let { lines += "Bitrate: $it" }
        field("container_extension", "format", "container")?.let { lines += "Format: ${it.uppercase()}" }
        field("duration_secs", "duration_seconds")?.toLongOrNull()?.takeIf { it > 0 }?.let {
            lines += "Runtime: ${it / 60} min"
        }
        return lines
    }

    private fun movieDetails(
        creds: XtreamCredentials,
        id: String,
        anime: SAnime,
    ): SAnime {
        val root =
            fetchJson(creds, "get_vod_info", mapOf("vod_id" to id)) as? JSONObject
                ?: throw Exception("Movie info not found on the Xtream server.")
        val info = root.optJSONObject("info") ?: JSONObject()
        val data = root.optJSONObject("movie_data") ?: JSONObject()
        return anime.apply {
            title = info.textOrNull("name") ?: data.textOrNull("name") ?: title
            thumbnail_url = info.textOrNull("movie_image")
                ?: info.textOrNull("cover_big") ?: thumbnail_url
            background_url = info.optJSONArray("backdrop_path")?.textOrNull(0)
            genre = info.textOrNull("genre")
            author = info.textOrNull("cast")
            artist = info.textOrNull("director")
            status = SAnime.COMPLETED
            fetch_type = FetchType.Episodes
            description = buildDescription(
                plot = info.textOrNull("plot") ?: info.textOrNull("description").orEmpty(),
                rating = info.opt("rating")?.toString(),
                releaseDate = info.textOrNull("releasedate") ?: info.textOrNull("release_date").orEmpty(),
                duration = info.textOrNull("duration").orEmpty(),
            ) +
                techInfoLines(info, data).let { tech ->
                    if (tech.isEmpty()) "" else "\n\n" + tech.joinToString("\n")
                }
            initialized = true
        }
    }

    private fun seriesDetails(
        creds: XtreamCredentials,
        id: String,
        anime: SAnime,
    ): SAnime {
        val root =
            fetchJson(creds, "get_series_info", mapOf("series_id" to id)) as? JSONObject
                ?: throw Exception("Series info not found on the Xtream server.")
        val info = root.optJSONObject("info") ?: JSONObject()
        return anime.apply {
            title = info.textOrNull("name") ?: title
            thumbnail_url = info.textOrNull("cover") ?: thumbnail_url
            background_url = info.optJSONArray("backdrop_path")?.textOrNull(0)
            genre = info.textOrNull("genre")
            author = info.textOrNull("cast")
            artist = info.textOrNull("director")
            status = SAnime.ONGOING
            fetch_type = FetchType.Episodes
            description = buildDescription(
                plot = info.textOrNull("plot").orEmpty(),
                rating = info.opt("rating")?.toString(),
                releaseDate = info.textOrNull("releaseDate") ?: info.textOrNull("release_date").orEmpty(),
                duration = info.textOrNull("episode_run_time")?.takeIf { it != "0" }?.let { "$it min / episode" } ?: "",
            ) +
                techInfoLines(info, JSONObject()).let { tech ->
                    if (tech.isEmpty()) "" else "\n\n" + tech.joinToString("\n")
                }
            initialized = true
        }
    }

    private fun buildDescription(
        plot: String,
        rating: String?,
        releaseDate: String,
        duration: String,
    ): String {
        val lines = mutableListOf<String>()
        rating?.takeIf { (it.toDoubleOrNull() ?: 0.0) > 0.0 }?.let { lines += "Rating: $it" }
        releaseDate.takeIf { it.isNotBlank() }?.let { lines += "Released: $it" }
        duration.takeIf { it.isNotBlank() && it != "0" }?.let { lines += "Duration: $it" }
        if (plot.isNotBlank()) {
            if (lines.isNotEmpty()) lines += ""
            lines += plot
        }
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------------ episodes

    private fun loadEpisodes(anime: SAnime): List<SEpisode> {
        val accountId = AccountTag.idOf(anime.url)
        val creds = credentialsFor(accountId)
        val (kind, id) = parseAnimeUrl(anime.url)
        if (kind == "group") {
            val variants = findGroup(catalogue(creds), id)
            if (variants.isEmpty()) throw Exception("This grouped title is no longer in the provider catalogue.")
            if (!variants.first().isSeries) {
                // Each movie variant is one clearly labelled playable choice.
                return variants.mapIndexed { index, variant ->
                    SEpisode.create().apply {
                        url = AccountTag.add("/play/movie/${variant.id}.${variant.containerExtension ?: "mp4"}", accountId)
                        name = TitleNormalizer.variantLabel(variant.title, variant.containerExtension) +
                            " — " + variant.title
                        episode_number = (index + 1).toFloat()
                        date_upload = if (variant.added > 0) variant.added * 1000 else 0L
                    }
                }
            }
            // Grouped series: each variant expands under its own header so
            // season/episode mapping per variant stays exact.
            val result = mutableListOf<SEpisode>()
            var sequence = 0f
            for (variant in variants) {
                sequence += 1f
                result +=
                    SEpisode.create().apply {
                        url = "/season/variant-${variant.id}"
                        name = "— " + TitleNormalizer.variantLabel(variant.title, variant.containerExtension) +
                            " · " + variant.title + " —"
                        episode_number = sequence
                    }
                val variantAnime =
                    SAnime.create().apply {
                        url = AccountTag.add("/series/${variant.id}", accountId)
                        title = TitleNormalizer.cleanDisplay(variant.title)
                    }
                for (ep in loadEpisodes(variantAnime)) {
                    if (ep.url.startsWith("/season/")) {
                        ep.url = "/season/variant-${variant.id}-" + ep.url.removePrefix("/season/")
                    }
                    sequence += 1f
                    ep.episode_number = sequence
                    result += ep
                }
            }
            return result
        }
        requireVisible(creds, id, kind == "series")
        if (kind != "series") {
            // A movie is a single playable "episode".
            val root = fetchJson(creds, "get_vod_info", mapOf("vod_id" to id)) as? JSONObject
            val ext =
                root
                    ?.optJSONObject("movie_data")
                    ?.textOrNull("container_extension") ?: "mp4"
            return listOf(
                SEpisode.create().apply {
                    url = AccountTag.add("/play/movie/$id.$ext", accountId)
                    name = "Movie"
                    episode_number = 1f
                },
            )
        }

        val root =
            fetchJson(creds, "get_series_info", mapOf("series_id" to id)) as? JSONObject
                ?: throw Exception("Series info not found on the Xtream server.")
        val episodesObj = root.optJSONObject("episodes") ?: JSONObject()

        data class Ep(
            val season: Int,
            val number: Int,
            val id: String,
            val title: String,
            val ext: String,
            val added: Long,
            val plot: String?,
            val thumb: String?,
        )

        val eps = mutableListOf<Ep>()
        val seasonKeys = episodesObj.keys()
        while (seasonKeys.hasNext()) {
            val seasonKey = seasonKeys.next()
            val arr = episodesObj.optJSONArray(seasonKey) ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val epId = o.opt("id")?.toString()?.takeIf { it.isNotBlank() } ?: continue
                val info = o.optJSONObject("info")
                eps +=
                    Ep(
                        season = o.optString("season").toIntOrNull() ?: seasonKey.toIntOrNull() ?: 1,
                        number = o.optString("episode_num").toIntOrNull() ?: o.optInt("episode_num", i + 1),
                        id = epId,
                        title = o.textOrNull("title").orEmpty(),
                        ext = o.textOrNull("container_extension") ?: "mp4",
                        added = o.optString("added").toLongOrNull() ?: 0L,
                        plot = info?.textOrNull("plot"),
                        thumb = info?.textOrNull("movie_image"),
                    )
            }
        }
        eps.sortWith(compareBy({ it.season }, { it.number }))

        // One series entry; a small non-playable season header separates seasons.
        val result = mutableListOf<SEpisode>()
        var sequence = 0f
        var currentSeason: Int? = null
        for (ep in eps) {
            if (ep.season != currentSeason) {
                currentSeason = ep.season
                sequence += 1f
                result +=
                    SEpisode.create().apply {
                        url = "/season/${ep.season}"
                        name = "— Season ${ep.season} —"
                        episode_number = sequence
                    }
            }
            sequence += 1f
            val code = "S%02dE%02d".format(ep.season, ep.number)
            result +=
                SEpisode.create().apply {
                    url = AccountTag.add(SeriesTag.add("/play/series/${ep.id}.${ep.ext}", id), accountId)
                    name =
                        run {
                            // Provider titles repeat series name + "S01 E01"; strip both.
                            var t = ep.title.trim()
                            t = t.replace(Regex("""(?i)\bS0*${ep.season}\s*E0*${ep.number}\b"""), "").trim(' ', '-', ':', '·')
                            val seriesName = anime.title.trim()
                            if (seriesName.isNotBlank() && t.startsWith(seriesName, ignoreCase = true)) {
                                t = t.substring(seriesName.length).trim(' ', '-', ':', '·')
                            }
                            if (t.isNotBlank() && !t.equals(code, ignoreCase = true)) "$code - $t" else code
                        }
                    episode_number = sequence
                    date_upload = if (ep.added > 0) ep.added * 1000 else 0L
                    summary = ep.plot
                    preview_url = ep.thumb
                }
        }
        return result
    }

    // ------------------------------------------------------------------ playback

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        if (episode.url.startsWith("/season/")) {
            throw Exception("That's a season header — pick an episode below it.")
        }
        val creds = credentialsFor(AccountTag.idOf(episode.url))
        // /play/{movie|series}/{id}.{ext}, series episodes followed by #{seriesId}
        val path = AccountTag.strip(episode.url)
        val parts = SeriesTag.strip(path).trim('/').split('/')
        if (parts.size != 3 || parts[0] != "play") throw Exception("Unknown episode link.")
        val kind = parts[1]
        val file = parts[2]
        if (parentalLocked()) {
            val isSeries = kind == "series"
            val titleId =
                if (isSeries) {
                    SeriesTag.idOf(path)
                        ?: throw Exception("Refresh the episode list so the parental lock can check this episode.")
                } else {
                    file.substringBeforeLast('.')
                }
            requireVisible(creds, titleId, isSeries)
        }
        val streamUrl = "${creds.server}/$kind/${enc(creds.username)}/${enc(creds.password)}/$file"
        val video =
            Video(
                videoUrl = streamUrl,
                videoTitle = file.substringAfterLast('.', "Stream").uppercase(),
                preferred = true,
            )
        return listOf(
            Hoster(
                hosterUrl = streamUrl,
                hosterName = "Extreme IPTV",
                videoList = listOf(video),
            ),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> =
        hoster.videoList ?: throw Exception("No stream available for this episode.")

    // ------------------------------------------------------------------ helpers

    private fun parseAnimeUrl(url: String): Pair<String, String> {
        val parts = AccountTag.strip(url).trim('/').split('/')
        if (parts.size != 2) throw Exception("Unknown title link.")
        return parts[0] to parts[1]
    }

    /** Provider category_id (string or int) plus optional category_ids array. */
    private fun categoryIdsOf(o: JSONObject): List<String> {
        val array =
            o.optJSONArray("category_ids")?.let { arr ->
                (0 until arr.length()).map { arr.opt(it) }
            } ?: emptyList()
        return CategoryLogic.mergeIds(o.opt("category_id"), array)
    }

    private fun parseCategories(arr: JSONArray): List<Category> = (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val id = CategoryLogic.normalizeId(o.opt("category_id")) ?: return@mapNotNull null
        Category(id, o.textOrNull("category_name") ?: id)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    companion object {
        private const val PREF_LOGIN_MODE = "login_mode"
        private const val PREF_LOGIN_LINK = "login_link"
        private const val PREF_SERVER = "server"
        private const val PREF_USERNAME = "username"
        private const val PREF_PASSWORD = "password"
        private const val PREF_CATEGORIES_KEY = "categories_key"
        private const val PREF_MOVIE_CATEGORIES = "movie_categories"
        private const val PREF_SERIES_CATEGORIES = "series_categories"
        private const val PREF_PROFILES = "profiles"
        private const val PREF_ACTIVE_PROFILE = "active_profile"
        private const val PREF_NEW_PROFILE_NAME = "new_profile_name"
        private const val PREF_GROUP_DUPLICATES = "group_duplicates"
        private const val PREF_PARENTAL_ENABLED = "parental_enabled"
        private const val PREF_PIN_HASH = "pin_hash"
        private const val PREF_PIN_SALT = "pin_salt"
        private const val PREF_PIN_ENTRY = "pin_entry"
        private const val PREF_PIN_UNLOCK = "pin_unlock"
        private const val MODE_LINK = "link"
        private const val MODE_SEPARATE = "separate"

        private const val SORT_RECENT = "Recently added"
        private const val SORT_TITLE = "Title A–Z"
        private const val SORT_RATING = "Rating"
        private const val TYPE_ALL = "All"
        private const val TYPE_MOVIES = "Movies"
        private const val TYPE_SERIES = "Series"
        private const val ALL_CATEGORIES = "All categories"

        private const val PAGE_SIZE = 50
        private const val DISK_TTL_MS = 6 * 60 * 60 * 1000L
        private const val ACCOUNT_TTL_MS = 5 * 60 * 1000L

        private val cacheLock = Any()
        private var cached: Catalogue? = null
        private var accountCached: Triple<XtreamCredentials, Long, AccountInfo>? = null
        private var refreshing = false

        @Volatile private var parentalUnlocked = false
    }
}
