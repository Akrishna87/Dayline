package io.github.akrishna87.dayline

import io.github.akrishna87.dayline.model.EventCalendar
import io.github.akrishna87.dayline.model.QuickEvent
import io.github.akrishna87.dayline.model.Freq
import io.github.akrishna87.dayline.model.Rule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class QuickEventTest {
    // A Monday.
    private val today = LocalDate.of(2026, 10, 12)
    private val work = EventCalendar(id = "work", name = "Work")

    private fun parse(s: String) = QuickEvent.parse(s, today, LocalTime.of(10, 0), listOf(work))

    @Test
    fun dayAndTime() {
        val p = parse("Lunch with Sam friday 1pm")
        assertEquals("Lunch with Sam", p.title)
        assertEquals(LocalDate.of(2026, 10, 16), p.date)
        assertEquals(LocalTime.of(13, 0), p.start)
        assertNull(p.end)
    }

    @Test
    fun timeRanges() {
        val a = parse("Dentist dec 3 2-3pm")
        assertEquals("Dentist", a.title)
        assertEquals(LocalDate.of(2026, 12, 3), a.date)
        assertEquals(LocalTime.of(14, 0), a.start)
        assertEquals(LocalTime.of(15, 0), a.end)

        val b = parse("Workshop tomorrow 9am to 11:30am")
        assertEquals("Workshop", b.title)
        assertEquals(LocalTime.of(9, 0), b.start)
        assertEquals(LocalTime.of(11, 30), b.end)

        val c = parse("Brunch 11-1pm")
        assertEquals(LocalTime.of(11, 0), c.start)
        assertEquals(LocalTime.of(13, 0), c.end)
    }

    @Test
    fun numbersThatArentTimesStayInTheTitle() {
        val p = parse("Read chapters 2-3")
        assertEquals("Read chapters 2-3", p.title)
        assertNull(p.start)
    }

    @Test
    fun repeatsAndCalendars() {
        val p = parse("Standup every weekday 9:30am #work")
        assertEquals("Standup", p.title)
        assertEquals(Rule.workdays(), p.repeat)
        assertEquals(LocalTime.of(9, 30), p.start)
        assertEquals("work", p.calendarId)
        // 9:30 has passed at 10:00, so the first one is tomorrow.
        assertEquals(today.plusDays(1), p.date)
    }

    @Test
    fun aTimeAlreadyPastMeansTomorrow() {
        val p = parse("Call mum 8am")
        assertEquals(today.plusDays(1), p.date)
    }

    @Test
    fun plainTitlesAreLeftAlone() {
        val p = parse("Holiday")
        assertEquals("Holiday", p.title)
        assertNull(p.date)
        assertNull(p.start)
        assertNull(p.repeat)
    }

    @Test
    fun richRepeats() {
        assertEquals(Rule(Freq.DAILY, 3), parse("Water plants every 3 days").repeat)
        assertEquals(Rule(Freq.WEEKLY, weekdays = setOf(java.time.DayOfWeek.MONDAY, java.time.DayOfWeek.THURSDAY)), parse("Swim every mon, thu 7am").repeat)
        // The first date fits the rule: next Thursday is the 15th.
        assertEquals(LocalDate.of(2026, 10, 15), parse("Book club every thursday 7pm").date)
        assertEquals(Rule(Freq.MONTHLY, weekdays = setOf(java.time.DayOfWeek.TUESDAY), nth = 2), parse("Club every 2nd tue").repeat)
        assertEquals(LocalDate.of(2026, 10, 13), parse("Club every 2nd tue").date)
        assertEquals(Rule(Freq.MONTHLY, monthDay = -1), parse("Payday every last day").repeat)
    }

    @Test
    fun tonightWithATime() {
        val day = LocalDate.of(2026, 10, 14)
        fun time(text: String) = QuickEvent.parse(text, day).let { it.title to it.start }
        assertEquals("Dinner" to LocalTime.of(19, 0), time("Dinner tonight"))
        assertEquals("Dinner" to LocalTime.of(20, 0), time("Dinner tonight 8pm"))
        assertEquals("Dinner" to LocalTime.of(20, 0), time("Dinner tonight at 8"))
        assertEquals("Dinner" to LocalTime.of(21, 30), time("Dinner tonight 9:30"))
        assertEquals("Film" to LocalTime.of(18, 30), time("Film 6:30pm tonight"))
    }
}
