package io.github.akrishna87.dayline.model

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * iCalendar (.ics, RFC 5545): events in and out. Exported files open in Google Calendar, Outlook
 * and Apple Calendar; invitations go out the same way, as an .ics file attached to an email.
 */
object Ics {
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    /** A calendar file with [events]; [method] is PUBLISH for sharing, REQUEST for an invitation. */
    fun export(events: List<Event>, calendarName: String? = null, method: String = "PUBLISH"): String {
        val out = StringBuilder()
        fun line(s: String) {
            // Lines longer than 75 octets are folded, continuing with a space.
            var rest = s
            var first = true
            while (rest.toByteArray().size > 73) {
                var cut = minOf(rest.length, 73)
                while (rest.substring(0, cut).toByteArray().size > 73) cut--
                if (rest[cut - 1].isHighSurrogate()) cut-- // Don't split an emoji in two.
                out.append(if (first) "" else " ").append(rest, 0, cut).append("\r\n")
                rest = rest.substring(cut)
                first = false
            }
            out.append(if (first) "" else " ").append(rest).append("\r\n")
        }
        line("BEGIN:VCALENDAR")
        line("VERSION:2.0")
        line("PRODID:-//Akrishna87//Dayline//EN")
        line("CALSCALE:GREGORIAN")
        line("METHOD:$method")
        if (calendarName != null) line("X-WR-CALNAME:" + escape(calendarName))
        val now = ZonedDateTime.now(ZoneOffset.UTC).format(stamp) + "Z"
        for (e in events) {
            line("BEGIN:VEVENT")
            line("UID:${e.id}@dayline")
            line("DTSTAMP:$now")
            line("SUMMARY:" + escape(e.title))
            if (e.allDay) {
                line("DTSTART;VALUE=DATE:" + DateTimeFormatter.BASIC_ISO_DATE.format(e.date))
                line("DTEND;VALUE=DATE:" + DateTimeFormatter.BASIC_ISO_DATE.format(e.endDate.plusDays(1)))
            } else {
                val zone = e.zone ?: ZoneId.systemDefault().id
                val end = e.end ?: e.start!!.plusHours(1)
                line("DTSTART;TZID=$zone:" + LocalDateTime.of(e.date, e.start).format(stamp))
                line("DTEND;TZID=$zone:" + LocalDateTime.of(e.endDate, end).format(stamp))
            }
            e.rule?.let { line("RRULE:" + it.toRRule(e.date, if (e.allDay) null else e.zoneId ?: ZoneId.systemDefault())) }
            for (d in e.skipped) {
                if (e.allDay) line("EXDATE;VALUE=DATE:" + DateTimeFormatter.BASIC_ISO_DATE.format(d))
                else line("EXDATE;TZID=${e.zone ?: ZoneId.systemDefault().id}:" + LocalDateTime.of(d, e.start).format(stamp))
            }
            if (e.location.isNotBlank()) line("LOCATION:" + escape(e.location))
            if (e.notes.isNotBlank()) line("DESCRIPTION:" + escape(e.notes))
            if (e.availability == Availability.FREE) line("TRANSP:TRANSPARENT")
            for (g in e.guests) line("ATTENDEE;ROLE=REQ-PARTICIPANT;PARTSTAT=NEEDS-ACTION;RSVP=TRUE:mailto:$g")
            for (m in e.reminders) {
                line("BEGIN:VALARM")
                line("ACTION:DISPLAY")
                line("DESCRIPTION:" + escape(e.title))
                line("TRIGGER:" + if (m == 0) "PT0M" else "-PT${m}M")
                line("END:VALARM")
            }
            line("END:VEVENT")
        }
        line("END:VCALENDAR")
        return out.toString()
    }

    /** The events in an .ics file, put on [calendarId]. Repeats, exceptions, places, notes and notifications come across. */
    fun import(text: String, calendarId: String, zone: ZoneId = ZoneId.systemDefault()): List<Event> {
        val lines = unfold(text)
        val events = mutableListOf<Read>()
        var inEvent = false
        var inAlarm = false
        var props = mutableListOf<Pair<String, String>>()
        val alarms = mutableListOf<Int>()
        for (raw in lines) {
            val (name, params, value) = split(raw) ?: continue
            when {
                name == "BEGIN" && value == "VEVENT" -> { inEvent = true; props = mutableListOf(); alarms.clear() }
                name == "BEGIN" && value == "VALARM" -> inAlarm = true
                name == "END" && value == "VALARM" -> inAlarm = false
                name == "END" && value == "VEVENT" -> {
                    inEvent = false
                    // One event that can't be read doesn't lose the rest.
                    runCatching { toEvent(props, alarms.toList(), calendarId, zone) }.getOrNull()?.let { events += it }
                }
                inAlarm && name == "TRIGGER" -> parseTrigger(value)?.let { alarms += it }
                inEvent && !inAlarm -> props += (name + params) to value
            }
        }
        // A changed or cancelled occurrence comes as an event of its own; its day comes out of the series.
        val moved = events.mapNotNull { it.replaces }.groupBy({ it.first }, { it.second })
        return events.filter { !it.cancelled }.map { r ->
            val e = r.event
            if (e.rule == null) e else e.copy(skipped = (e.skipped + moved[e.id].orEmpty().mapNotNull { time(it, r.zone)?.first }).distinct())
        }.distinctBy { it.id }
    }

    /** An event as read. [replaces] is the series' id and the RECURRENCE-ID of the occurrence it stands in for; [zone] is the one its times are in. */
    private class Read(val event: Event, val zone: ZoneId, val replaces: Pair<String, Pair<String, String>>?, val cancelled: Boolean)

    private fun toEvent(props: List<Pair<String, String>>, alarms: List<Int>, calendarId: String, phoneZone: ZoneId): Read? {
        fun get(name: String) = props.firstOrNull { it.first == name || it.first.startsWith("$name;") }
        val startP = get("DTSTART") ?: return null
        // A repeating event keeps its own time zone: its weekdays and summer time follow that, not the phone's.
        val zone = if (get("RRULE") != null) zoneOf(startP) ?: phoneZone else phoneZone
        val start = time(startP, zone) ?: return null
        val endP = get("DTEND")
        val title = unescape(get("SUMMARY")?.second ?: "")
        val rrule = get("RRULE")?.second?.let { Rule.fromRRule(it, zone) }
        val exdates = props.filter { it.first == "EXDATE" || it.first.startsWith("EXDATE;") }.flatMap { p ->
            p.second.split(',').mapNotNull { v -> time(p.first to v, zone)?.first }
        }
        val guests = props.filter { it.first.startsWith("ATTENDEE") }.map { it.second.removePrefix("mailto:").removePrefix("MAILTO:") }.filter { it.contains('@') }
        // Keep the UID as the id, so importing the same file twice doesn't add everything twice.
        val uid = get("UID")?.second?.trim().orEmpty()
        val seriesId = when {
            uid.endsWith("@dayline") -> uid.removeSuffix("@dayline")
            uid.isNotEmpty() -> "ics:" + uid
            else -> newId()
        }
        val replaced = get("RECURRENCE-ID")
        val base = Event(
            id = if (replaced == null) seriesId else seriesId + "/" + replaced.second.trim(),
            title = title,
            date = start.first,
            calendarId = calendarId,
            location = unescape(get("LOCATION")?.second ?: ""),
            // Say so when a repeat can't be shown, rather than quietly keeping only the first date.
            notes = listOfNotNull(
                get("DESCRIPTION")?.second?.let { unescape(it) }?.takeIf { it.isNotBlank() },
                get("RRULE")?.second?.takeIf { rrule == null }?.let { "Repeats in a way Dayline can't show ($it), so only the first date was imported." },
            ).joinToString("\n"),
            rule = rrule,
            skipped = exdates,
            // All-day notifications go off at a set time, so they count in whole days (09:00 the day before is 15 hours before midnight).
            reminders = (if (start.second == null) alarms.filter { it > -1440 }.map { (it.coerceAtLeast(0) + 1439) / 1440 * 1440 } else alarms.filter { it >= 0 }).distinct().sorted(),
            guests = guests,
            availability = if (get("TRANSP")?.second == "TRANSPARENT") Availability.FREE else Availability.BUSY,
        )
        val duration = get("DURATION")?.second?.let { minutes(it) }?.takeIf { it > 0 }
        val event = if (start.second == null) {
            // All day: DTEND is the day after the last day.
            val endDay = (endP?.let { time(it, zone)?.first } ?: duration?.let { start.first.plusDays(it / 1440) })?.minusDays(1)?.takeIf { !it.isBefore(start.first) } ?: start.first
            base.copy(endDate = endDay)
        } else {
            val end = endP?.let { time(it, zone) }?.takeIf { it.second != null }
                ?: LocalDateTime.of(start.first, start.second).plusMinutes(duration ?: 60).let { it.toLocalDate() to it.toLocalTime() }
            base.copy(start = start.second, endDate = end.first, end = end.second, zone = zone.id.takeIf { zone != phoneZone })
        }
        return Read(event, zone, replaced?.let { seriesId to it }, get("STATUS")?.second?.trim().equals("CANCELLED", true))
    }

    /** A DTSTART-like value as a date and time in [zone]; time is null for a date on its own. */
    private fun time(p: Pair<String, String>, zone: ZoneId): Pair<LocalDate, LocalTime?>? = runCatching {
        val (name, v) = p
        val value = v.trim()
        val upper = name.uppercase()
        if (upper.contains("VALUE=DATE") && !upper.contains("VALUE=DATE-TIME") || value.length == 8) {
            return@runCatching LocalDate.parse(value.take(8), DateTimeFormatter.BASIC_ISO_DATE) to null
        }
        val local = LocalDateTime.parse(value.take(15), stamp)
        val at = zoneOf(p)?.let { ZonedDateTime.of(local, it).withZoneSameInstant(zone).toLocalDateTime() } ?: local
        at.toLocalDate() to at.toLocalTime()
    }.getOrNull()

    /** The time zone a DTSTART-like value is written in, or null if it doesn't say (or it isn't one Java knows). */
    private fun zoneOf(p: Pair<String, String>): ZoneId? {
        if (p.second.trim().endsWith("Z")) return ZoneId.of("UTC")
        val at = p.first.uppercase().indexOf("TZID=").takeIf { it >= 0 } ?: return null
        return runCatching { ZoneId.of(p.first.substring(at + 5).substringBefore(';').trim('"')) }.getOrNull()
    }

    /** "-PT15M", "-P1D", "PT0S", "-P1DT2H" as minutes before (below zero for after). */
    private fun parseTrigger(v: String): Int? =
        minutes(v)?.let { -it }?.takeIf { it in -Int.MAX_VALUE.toLong()..Int.MAX_VALUE.toLong() / 2 }?.toInt()

    /** An RFC 5545 duration ("PT90M", "P1W", "-P1DT2H") in minutes. */
    private fun minutes(v: String): Long? {
        val m = Regex("([+-]?)P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?").matchEntire(v.trim()) ?: return null
        fun g(i: Int) = m.groupValues[i].ifEmpty { "0" }.toIntOrNull()?.toLong() ?: 0L
        val minutes = g(2) * 10080 + g(3) * 1440 + g(4) * 60 + g(5)
        return if (m.groupValues[1] == "-") -minutes else minutes
    }

    /** Joins folded lines (a line starting with a space or tab continues the one before). */
    private fun unfold(text: String): List<String> {
        val out = mutableListOf<String>()
        for (l in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            if ((l.startsWith(" ") || l.startsWith("\t")) && out.isNotEmpty()) out[out.lastIndex] = out.last() + l.substring(1)
            else if (l.isNotEmpty()) out += l
        }
        return out
    }

    /** "DTSTART;TZID=Europe/London:20261005T090000" as name, ";TZID=Europe/London", value. */
    private fun split(line: String): Triple<String, String, String>? {
        // The value starts after the first colon that isn't inside a quoted parameter.
        var quoted = false
        for ((i, c) in line.withIndex()) {
            if (c == '"') quoted = !quoted
            if (c == ':' && !quoted) {
                val head = line.substring(0, i)
                val semi = head.indexOf(';')
                val name = (if (semi < 0) head else head.substring(0, semi)).uppercase()
                val params = if (semi < 0) "" else head.substring(semi)
                return Triple(name, params, line.substring(i + 1))
            }
        }
        return null
    }

    fun escape(s: String): String = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\n", "\\n")

    fun unescape(s: String): String = Regex("\\\\(.)").replace(s) { if (it.groupValues[1].equals("n", true)) "\n" else it.groupValues[1] }
}
