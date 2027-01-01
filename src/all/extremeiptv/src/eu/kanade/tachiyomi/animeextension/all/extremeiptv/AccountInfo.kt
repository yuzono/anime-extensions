package eu.kanade.tachiyomi.animeextension.all.extremeiptv

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Xtream user_info fields shown in settings. expDateSeconds may be null. */
data class AccountInfo(
    val username: String?,
    val status: String?,
    val expDateSeconds: Long?,
    val isTrial: Boolean,
    val activeConnections: String?,
    val maxConnections: String?,
    val createdAtSeconds: Long?,
)

/** Pure formatting for the account-status section (unit-tested on the JVM). */
object AccountInfoFormatter {
    fun formatExpiry(
        expDateSeconds: Long?,
        nowMillis: Long = System.currentTimeMillis(),
    ): String {
        if (expDateSeconds == null || expDateSeconds <= 0L) {
            return "No expiry date reported by provider"
        }
        val format = SimpleDateFormat("d MMMM yyyy", Locale.ENGLISH)
        val date = format.format(Date(expDateSeconds * 1000))
        val diffMillis = expDateSeconds * 1000 - nowMillis
        val days = Math.floorDiv(diffMillis, 24L * 60 * 60 * 1000)
        return when {
            diffMillis < 0 -> "Expired: $date (${-days} day${if (days == -1L) "" else "s"} ago)"
            date == format.format(Date(nowMillis)) -> "Expires: $date (today)"
            days == 0L -> "Expires: $date (less than 24 hours left)"
            days == 1L -> "Expires: $date (1 day left)"
            else -> "Expires: $date ($days days left)"
        }
    }

    fun formatStatus(info: AccountInfo): String {
        val parts = mutableListOf<String>()
        info.status?.takeIf { it.isNotBlank() }?.let { parts += it }
        if (info.isTrial) parts += "Trial account"
        info.username?.takeIf { it.isNotBlank() }?.let { parts += "User: $it" }
        return if (parts.isEmpty()) "Logged in" else parts.joinToString(" • ")
    }

    fun formatConnections(info: AccountInfo): String? {
        val active = info.activeConnections?.takeIf { it.isNotBlank() }
        val max = info.maxConnections?.takeIf { it.isNotBlank() }
        return when {
            active != null && max != null -> "$active of $max connections in use"
            max != null -> "Up to $max connections"
            active != null -> "$active connections in use"
            else -> null
        }
    }
}
