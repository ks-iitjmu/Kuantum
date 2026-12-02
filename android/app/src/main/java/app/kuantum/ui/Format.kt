package app.kuantum.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

private val zone: ZoneId get() = ZoneId.systemDefault()
private val timeFormat = DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())
private val dayFormat = DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.getDefault())
private val shortDate = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())

fun Long.localDate(): LocalDate = Instant.ofEpochMilli(this).atZone(zone).toLocalDate()

/** "9:41 am" for message bubbles. */
fun formatTime(ms: Long): String = Instant.ofEpochMilli(ms).atZone(zone).format(timeFormat).lowercase()

/** Chat list: time today, "Yesterday", weekday this week, otherwise a date. */
fun formatListTime(ms: Long): String {
    val date = ms.localDate()
    val days = ChronoUnit.DAYS.between(date, LocalDate.now(zone))
    return when {
        days == 0L -> formatTime(ms)
        days == 1L -> "Yesterday"
        days < 7 -> date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
        else -> date.format(shortDate)
    }
}

/** Date chips between message groups. */
fun formatDay(date: LocalDate): String {
    val days = ChronoUnit.DAYS.between(date, LocalDate.now(zone))
    return when (days) {
        0L -> "Today"
        1L -> "Yesterday"
        else -> date.format(dayFormat)
    }
}

private val birthdayFormat = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.getDefault())

/** "12 March 2001" for profiles. */
fun formatBirthday(date: LocalDate): String = date.format(birthdayFormat)

/** "last seen today at 9:41 am", "last seen yesterday at …", "last seen 12 Mar". */
fun formatLastSeen(ms: Long): String {
    val date = ms.localDate()
    return when (ChronoUnit.DAYS.between(date, LocalDate.now(zone))) {
        0L -> "last seen today at ${formatTime(ms)}"
        1L -> "last seen yesterday at ${formatTime(ms)}"
        in 2..6 -> "last seen ${date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())} at ${formatTime(ms)}"
        else -> "last seen ${date.format(shortDate)}"
    }
}
