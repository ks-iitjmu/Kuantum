package app.kuantum.core

import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * What a user chooses to show the people they chat with. It travels end-to-end encrypted like a
 * message, so the server never sees it.
 */
data class Profile(
    val name: String,
    val about: String,
    val birthday: String?, // ISO date, yyyy-MM-dd
    val photo: ByteArray?, // small square JPEG
    val updatedAt: Long,
    /** Lets contacts send us sealed-sender messages and see our presence; never shown. */
    val accessKey: ByteArray? = null,
) {
    val birthdayDate: LocalDate? get() = birthday?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    companion object {
        const val MAX_NAME = 40
        const val MAX_ABOUT = 140
        /** Keeps a profile message well inside the server's 128 KB envelope limit. */
        const val MAX_PHOTO_BYTES = 80 * 1024
        const val ACCESS_KEY_BYTES = 16

        fun isValidBirthday(value: String): Boolean = try {
            LocalDate.parse(value).let { !it.isAfter(LocalDate.now()) && it.year >= 1900 }
        } catch (_: DateTimeParseException) {
            false
        }
    }
}

/** The name to show for [username]: their chosen name, or the username itself. */
fun displayName(username: String, profile: Profile?): String = profile?.name?.takeIf { it.isNotBlank() } ?: username
