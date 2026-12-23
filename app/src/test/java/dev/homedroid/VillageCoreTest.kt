package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class VillageCoreTest {
    private val data = VillageData(JSONObject(File("src/main/assets/village.json").readText()))
    private val h = VillageData.HOUR
    private val t0 = 1_800_000_000_000L
    private var ids = 0
    private fun act(t: String, project: String = "", f: Int = 0, id: String = "%016x".format(++ids)) =
        JSONObject().put("id", id).put("t", t).put("projet", project).put("somme", f)
    private fun VillageCore.join(name: String) = member(name.toByteArray(), name)!!

    @Test fun dataIsSound() {
        assertEquals(data.projects.size, data.projects.map { it.id }.toSet().size)
        assertEquals(24 * h, data.absenceMs); assertEquals(4, data.maxPlayers)
        assertTrue(data.projects.all { it.cost > 0 && it.buildMs > 0 && it.charges > 0 })
        assertTrue(data.residents.all { it.persona.length in 100..700 })
        // Alone or all together, the works pay for themselves in days, not minutes.
        val all = data.projects.sumOf { it.cost } / fullVillage().netPerHour(t0 + 10 * h)
        assertTrue("$all h", all in 20.0..60.0)
    }

    private fun fullVillage() = VillageCore(data).apply {
        val m = join("Aya"); advance(t0)
        data.projects.forEach { act(m, act("verser", it.id, it.cost), t0) }
    }

    @Test fun nothingComesInBeforeTheWorksAreDone() {
        val c = VillageCore(data); val m = c.join("Aya")
        c.advance(t0)
        assertTrue(c.act(m, act("verser", "pompe", 150), t0).getBoolean("ok"))
        c.advance(t0 + 5 * h)
        assertEquals("not fully paid", 0.0, m.share, 0.0)
        val r = c.act(m, act("verser", "pompe", 500), t0 + 5 * h)
        assertEquals("only what was missing", 50, r.getInt("somme"))
        c.advance(t0 + 6 * h)
        assertEquals("one hour of building", 0.0, m.share, 0.0)
        c.advance(t0 + 8 * h)
        assertEquals(2 * 6.0, m.share, 1e-6)
        assertEquals("complet", c.act(m, act("verser", "pompe", 1), t0 + 8 * h).getString("erreur"))
    }

    @Test fun anAbsenceCountsForOneDayAtMost() {
        val c = fullVillage(); val m = c.members[0]
        c.advance(t0 + 4 * h); val before = m.share; val net = c.netPerHour(t0 + 4 * h)
        c.advance(t0 + 4 * h + 72 * h)
        assertEquals(net * 24, m.share - before, 1e-6)
        val after = m.share
        c.summary(t0 + 500 * h) // looking from the dashboard changes nothing
        c.advance(t0 + 76 * h)
        assertEquals(after, m.share, 0.0)
        c.advance(t0) // the clock was set back
        c.advance(t0 + h / 2)
        assertEquals(after, m.share, 0.0)
    }

    @Test fun manySmallStepsPayTheSameAsOneBigOne() {
        val a = fullVillage(); val b = fullVillage()
        a.advance(t0 + 20 * h)
        for (i in 1..2400) b.advance(t0 + i * 20 * h / 2400)
        assertEquals(a.members[0].share, b.members[0].share, 1e-6)
    }

    @Test fun theSchoolRaisesTheOthersAndIsPaidForItsShare() {
        val c = VillageCore(data); val a = c.join("Aya"); val b = c.join("Ben")
        c.advance(t0)
        c.act(a, act("verser", "sechoir", 360), t0); c.act(b, act("verser", "cours", 240), t0)
        assertEquals(17 * 1.3 - 6 - 2, c.netPerHour(t0 + 2 * h), 1e-9)
        c.advance(t0 + 12 * h)
        assertEquals("shared like what was paid, 360 to 240", 1.5, a.share / b.share, 1e-9)
        assertEquals(10 * c.netPerHour(t0 + 2 * h), a.share + b.share, 1e-6)
    }

    @Test fun aLoneSchoolNeverPutsAnyoneInDebt() {
        val c = VillageCore(data); val a = c.join("Aya"); c.advance(t0)
        c.act(a, act("verser", "cours", 240), t0)
        c.advance(t0 + 20 * h)
        assertEquals(0.0, a.share, 0.0)
    }

    @Test fun theSameActionTwiceIsDoneOnce() {
        var saved = "{}"
        val c = VillageCore(data) { saved = it }; val m = c.join("Aya"); c.advance(t0)
        val pay = act("verser", "pompe", 200)
        val first = c.act(m, pay, t0).toString()
        assertEquals(first, c.act(m, pay, t0).toString())
        assertEquals(200, m.paid["pompe"])
        c.advance(t0 + 11 * h)
        val take = act("retirer")
        assertEquals(60, c.act(m, take, t0 + 11 * h).getInt("somme"))
        assertEquals(60, c.act(m, take, t0 + 11 * h).getInt("somme"))
        // Even after Homedroid restarts.
        val again = VillageCore(data, saved)
        assertEquals(60, again.act(again.join("Aya"), take, t0 + 11 * h).getInt("somme"))
        assertEquals("vide", again.act(again.join("Aya"), act("retirer"), t0 + 11 * h).getString("erreur"))
        assertEquals(c.village, again.village)
    }

    @Test fun withdrawalsNeverExceedWhatWasEarned() {
        val c = VillageCore(data); val a = c.join("Aya"); val b = c.join("Ben"); c.advance(t0)
        c.act(a, act("verser", "pompe", 133), t0); c.act(b, act("verser", "pompe", 67), t0)
        var taken = 0
        for (i in 1..2000) { val t = t0 + h + i * 7 * 60_000L; taken += c.act(if (i % 3 == 0) a else b, act("retirer"), t).getInt("somme") }
        val earned = 6.0 * 2000 * 7 / 60
        assertTrue(taken <= earned); assertTrue("$taken of $earned", taken > earned - 3)
        assertTrue(a.results.size <= VillageCore.KEPT_RESULTS)
    }

    @Test fun refusesWhatIsNotAnHonestAction() {
        val c = VillageCore(data); val m = c.join("Aya"); c.advance(t0)
        for (f in listOf(0, -5, Int.MIN_VALUE, 10_001, Int.MAX_VALUE)) assertEquals("somme", c.act(m, act("verser", "pompe", f), t0).getString("erreur"))
        assertEquals("projet", c.act(m, act("verser", "banque", 5), t0).getString("erreur"))
        assertEquals("action", c.act(m, act("voler"), t0).getString("erreur"))
        for (id in listOf("", "x", "../../etc", "A".repeat(16), "a".repeat(33))) assertEquals("action", c.act(m, act("verser", "pompe", 5, id), t0).getString("erreur"))
        assertTrue(m.paid.isEmpty())
    }

    @Test fun fourPlayersAndTheirPlaces() {
        val c = VillageCore(data); c.advance(t0)
        val m = listOf("Aya", "Ben", "Cle", "Dia").map { c.join(it) }
        assertEquals(listOf(1, 2, 3, 4), m.map { it.number })
        assertSame(m[1], c.member("Ben".toByteArray(), "Benoît")); assertEquals("Benoît", m[1].name)
        m.forEach { p -> c.act(p, act("verser", "garage", 10), t0) }
        assertNull("everyone has paid something", c.member("Eli".toByteArray(), "Eli"))
        assertTrue(c.remove(2)); assertFalse(c.remove(2))
        assertEquals(2, c.member("Eli".toByteArray(), "Eli")!!.number)
        assertEquals("what was paid stays in the works", 40, c.json(m[0], t0).getJSONArray("projets").getJSONObject(2).getInt("verse"))
        // Someone who never paid gives way to a newcomer, unless they are here.
        assertNull(c.member("Fan".toByteArray(), "Fan") { true })
        assertEquals("Fan", c.member("Fan".toByteArray(), "Fan")!!.name)
    }

    @Test fun namesAreCleanedAndDamagedFilesDontStopTheVillage() {
        assertEquals("Éya d'ici-bas", VillageCore.cleanName("  Éya \n<d'ici-bas>\u202E "))
        assertEquals(16, VillageCore.cleanName("x".repeat(99)).length)
        assertEquals("Voyageur 1", VillageCore(data).member(ByteArray(3), "<>")!!.name)
        for (s in listOf("", "[]", "{", "null", """{"members":[null,{"id":"a","number":1,"share":"NaN","paid":{"pompe":-9}}],"projects":{"pompe":{"paid":99999}}}"""))
            VillageCore(data, s).apply { advance(t0); advance(t0 + h); assertTrue(members.all { it.share.isFinite() && it.share >= 0 }) }
    }
}
