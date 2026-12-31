package com.orderassistant.agent

import com.orderassistant.console.HoursRow
import com.orderassistant.console.SellingTerms
import com.orderassistant.domain.Business
import com.orderassistant.domain.Variant
import com.orderassistant.intent.CustomerIntent
import com.orderassistant.intent.IntentType
import com.orderassistant.intent.RequestedItem
import com.orderassistant.shop.Booking
import com.orderassistant.shop.BusyRange
import com.orderassistant.shop.DayHours
import com.orderassistant.shop.DeliveryZone
import com.orderassistant.shop.OrderLineView
import com.orderassistant.shop.OrderView
import com.orderassistant.shop.Selling
import com.orderassistant.shop.SellingMode
import com.orderassistant.shop.ServiceAt
import com.orderassistant.shop.ShopContext
import com.orderassistant.shop.ShopProduct
import com.orderassistant.shop.Slots
import com.orderassistant.shop.TimeHint
import com.orderassistant.shop.TimeHints
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.UUID

/** Phase C.3: services booked into free slots, decided in code. "Now" is Monday 4 Jan 2027, 08:00 Ghana time. */
class BookingsTest {
    private val biz = Business(UUID.randomUUID(), "Efua's Braids", "PN")
    private val monday: LocalDate = LocalDate.of(2027, 1, 4)
    private val saturday: LocalDate = LocalDate.of(2027, 1, 9)
    private val now: Instant = Slots.instant(monday.atTime(8, 0))

    private fun service(code: String, minutes: Int, at: ServiceAt): ShopProduct {
        val id = UUID.randomUUID()
        return ShopProduct(id, code, code, emptyList(), null, 20000, null, listOf(Variant(UUID.randomUUID(), biz.id, id, emptyList(), 0, 0)),
            emptyList(), Selling(SellingMode.SERVICE, durationMinutes = minutes, serviceAt = at))
    }

    private val braids = service("BRAIDS", 180, ServiceAt.SHOP)
    private val nails = service("NAILS", 60, ServiceAt.BOTH)
    private val hours = (1..6).map { DayHours(it, "09:00", "18:00") } // closed on Sundays
    private val shop = ShopContext(biz, null, null, listOf(braids, nails), listOf(DeliveryZone(UUID.randomUUID(), "Madina", emptyList(), 3000)),
        hours = hours, now = now)

    private fun order(vararg items: RequestedItem, location: String? = null, time: String? = null) =
        CustomerIntent(IntentType.PLACE_ORDER, items.toList(), location, time)
    private fun at(d: LocalDate, h: Int, m: Int = 0): LocalDateTime = d.atTime(h, m)

    @Test
    fun `free slots sit inside opening hours on half-hour marks`() {
        val free = Slots.free(shop, 180)
        assertEquals(at(monday, 9), free.first())
        assertEquals(13, free.count { it.toLocalDate() == monday }) // 09:00 to 15:00, ending by 18:00
        assertTrue(free.none { it.dayOfWeek == DayOfWeek.SUNDAY })
        assertTrue(free.all { it.minute % 30 == 0 })
        assertTrue(free.all { it.toLocalDate() < monday.plusDays(Slots.HORIZON_DAYS) })
    }

    @Test
    fun `a slot needs an hour's notice`() {
        val later = shop.copy(now = Slots.instant(at(monday, 9, 45)))
        assertEquals(at(monday, 11), Slots.free(later, 60).first())
        assertFalse(Slots.isFree(later, at(monday, 10, 30), 60))
    }

    @Test
    fun `confirmed bookings fill the shop's places`() {
        val busy = shop.copy(bookings = listOf(BusyRange(Slots.instant(at(monday, 10)), Slots.instant(at(monday, 13)))))
        assertFalse(Slots.isFree(busy, at(monday, 9), 180)) // overlaps 10:00-13:00
        assertTrue(Slots.isFree(busy, at(monday, 13), 180)) // starts as the other ends
        assertTrue(Slots.isFree(busy.copy(capacity = 2), at(monday, 10), 180))
        assertTrue(Slots.free(shop.copy(hours = emptyList()), 60).isEmpty())
    }

    @Test
    fun `offered times are spread over the days, or over the day the customer named`() {
        val free = Slots.free(shop, 60)
        val general = Slots.offer(free, null)
        assertTrue(general.size <= Slots.MAX_ROWS)
        assertTrue(general.groupBy { it.toLocalDate() }.values.all { it.size <= Slots.PER_DAY })
        assertEquals(at(monday, 9), general.first())

        val sat = Slots.offer(free, TimeHint(date = saturday))
        assertTrue(sat.isNotEmpty() && sat.all { it.toLocalDate() == saturday })
        assertEquals(at(saturday, 9), sat.first())
        assertEquals(at(saturday, 17), sat.last())

        val satMorning = Slots.offer(free, TimeHint(date = saturday, part = TimeHint.Part.MORNING))
        assertTrue(satMorning.all { it.toLocalDate() == saturday && it.hour < 12 })
    }

    @Test
    fun `days and times are read from what the customer wrote`() {
        assertEquals(TimeHint(saturday, null, LocalTime.of(10, 0)), TimeHints.parse("Saturday 10am", monday))
        assertEquals(TimeHint(monday.plusDays(1), TimeHint.Part.AFTERNOON, null), TimeHints.parse("tomorrow afternoon", monday))
        assertEquals(TimeHint(saturday, null, LocalTime.of(15, 0)), TimeHints.parse("sat at 3", monday))
        assertEquals(TimeHint(monday.plusWeeks(1), null, null), TimeHints.parse("next monday", monday))
        assertEquals(TimeHint(monday, null, LocalTime.of(10, 30)), TimeHints.parse("today 10:30", monday))
        assertEquals(TimeHint(null, null, LocalTime.of(14, 0)), TimeHints.parse("2pm please", monday))
        assertNull(TimeHints.parse("as soon as possible", monday))
    }

    @Test
    fun `an at-shop service asks only for a time, then needs no address`() {
        val o = order(RequestedItem("BRAIDS"))
        val booking = Router.settle(Booking(), o, shop)
        assertEquals(false, booking.atHome)
        val slot = Router.firstMissing(o, shop, booking = booking) as Missing.Slot
        assertEquals(0, slot.itemIndex)
        assertEquals(at(monday, 9), slot.offered.first())

        val named = order(RequestedItem("BRAIDS"), time = "Saturday 10am")
        val settled = Router.settle(Booking(), named, shop)
        assertEquals(at(saturday, 10).toString(), settled.start)
        assertNull(Router.firstMissing(named, shop, booking = settled))
        assertFalse(Router.needsAddress(named, shop, settled))
        val b = Router.booked(named, shop, settled)!!
        assertEquals(Slots.instant(at(saturday, 13)), b.end)
        assertFalse(b.atHome)
    }

    @Test
    fun `a service done either way asks where first, and a home visit needs an address in the shop's areas`() {
        val o = order(RequestedItem("NAILS"))
        assertEquals(Missing.ServicePlace(0, "NAILS"), Router.firstMissing(o, shop, booking = Router.settle(Booking(), o, shop)))
        val (_, home) = Drafts.answerBooking(o, Booking(), Field.PLACE, "please come to my house", shop)!!
        assertEquals(true, home.atHome)
        assertEquals(false, Drafts.answerBooking(o, Booking(), Field.PLACE, "SHOP", shop)!!.second.atHome)
        assertNull(Drafts.answerBooking(o, Booking(), Field.PLACE, "hmm", shop))

        val timed = home.copy(start = at(monday, 11).toString())
        assertEquals(Missing.Location, Router.firstMissing(o, shop, booking = timed))
        assertNull(Router.firstMissing(o.copy(deliveryLocation = "Madina"), shop, booking = timed))
        assertTrue(Router.firstMissing(o.copy(deliveryLocation = "Kumasi"), shop, booking = timed).let { it is Missing.NotServed && it.homeVisit })
    }

    @Test
    fun `a typed time is taken when it is free, and a day alone narrows the list`() {
        val o = order(RequestedItem("BRAIDS"))
        val b = Booking(atHome = false)
        assertEquals(at(saturday, 10).toString(), Drafts.answerBooking(o, b, Field.SLOT, at(saturday, 10).toString(), shop)!!.second.start)
        assertEquals(at(saturday, 14).toString(), Drafts.answerBooking(o, b, Field.SLOT, "saturday 2pm", shop)!!.second.start)
        val (draft, same) = Drafts.answerBooking(o, b, Field.SLOT, "saturday", shop)!!
        assertEquals(b, same)
        val slot = Router.firstMissing(draft, shop, booking = same) as Missing.Slot
        assertTrue(slot.offered.all { it.toLocalDate() == saturday })
        // A Sunday is closed: the list falls back to other days and says the day is full.
        val sunday = Router.firstMissing(o.copy(deliveryTime = "sunday"), shop, booking = b) as Missing.Slot
        assertEquals(LocalDate.of(2027, 1, 10), sunday.fullDay)
        assertTrue(sunday.offered.isNotEmpty())
    }

    @Test
    fun `no opening hours hands the chat to the seller`() {
        val closed = shop.copy(hours = emptyList())
        val r = Router.route(order(RequestedItem("BRAIDS")), 1.0, closed, RoutingFacts())
        assertEquals(Route.HAND_OFF, r.route)
        assertEquals("No opening hours set for bookings", r.handOffReason)
    }

    @Test
    fun `the questions and the proposal show the booking`() {
        val composer = ReplyComposer(shop)
        val place = composer.clarify(Missing.ServicePlace(0, "NAILS"))
        assertEquals(Asked(Field.PLACE, 0), place.asked)
        val slot = composer.clarify(Missing.Slot(0, "BRAIDS", listOf(at(saturday, 10)), fullDay = LocalDate.of(2027, 1, 10)))
        assertEquals(Asked(Field.SLOT, 0), slot.asked)
        assertTrue(slot.reply.content.startsWith("Sorry, we're fully booked on Sunday 10 Jan. When would you like the BRAIDS? It takes 3 hours."), slot.reply.content)

        val view = OrderView(
            UUID.randomUUID(), com.orderassistant.domain.OrderStatus.PENDING_CONFIRMATION, null, null, 0, 20000, false, now,
            listOf(OrderLineView("BRAIDS", "", 1, 20000, braids.id)), scheduledAt = Slots.instant(at(saturday, 10)), scheduledEnd = Slots.instant(at(saturday, 13)), serviceAtHome = false,
        )
        val text = composer.proposal(view).content
        assertTrue(text.contains("When: Sat 9 Jan, 10:00–13:00"), text)
        assertTrue(text.contains("Where: at Efua's Braids"), text)
        assertFalse(text.contains("Deliver to"), text)
    }

    @Test
    fun `durations read naturally`() {
        assertEquals("45 minutes", duration(45))
        assertEquals("1 hour", duration(60))
        assertEquals("2 hours 30 minutes", duration(150))
    }

    @Test
    fun `the product form needs a length for a service and refuses quantity prices`() {
        val ok = SellingTerms.clean(mapOf("selling_mode" to "SERVICE", "duration_minutes" to "180", "service_at" to "BOTH"), 20000).getOrThrow()
        assertEquals(180, ok.durationMinutes)
        assertEquals(ServiceAt.BOTH, ok.serviceAt)
        assertTrue(SellingTerms.clean(mapOf("selling_mode" to "SERVICE"), 20000).isFailure)
        assertTrue(SellingTerms.clean(mapOf("selling_mode" to "SERVICE", "duration_minutes" to "2000"), 20000).isFailure)
        assertTrue(SellingTerms.clean(mapOf("selling_mode" to "SERVICE", "duration_minutes" to "60", "price_breaks" to "6+ 100"), 20000).isFailure)
    }

    @Test
    fun `opening hours from the form skip closed days and refuse a day that closes before it opens`() {
        val form = (1..7).associate { "open_$it" to "09:00" } + (1..7).associate { "close_$it" to "17:30" } + mapOf("closed_7" to "1", "capacity" to "2")
        val (parsed, capacity) = HoursRow.parse(form).getOrThrow()
        assertEquals(6, parsed.size)
        assertEquals(DayHours(1, "09:00", "17:30"), parsed.first())
        assertEquals(2, capacity)
        assertEquals("Monday closes before it opens.", HoursRow.parse(form + ("close_1" to "08:00")).exceptionOrNull()?.message)
        assertEquals(7, HoursRow.rows(parsed).size)
        assertTrue(HoursRow.rows(parsed).last().closed)
    }
}
