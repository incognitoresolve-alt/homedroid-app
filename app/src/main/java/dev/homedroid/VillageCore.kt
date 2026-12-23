package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** village.json: the shared works, the villagers and the answer rules. The game carries the same file. */
class VillageData(json: JSONObject) {
    class Project(o: JSONObject) {
        val id: String = o.getString("id")
        val title: String = o.getString("titre")
        val sector: String = o.getString("secteur")
        val cost = o.getInt("cout")
        val buildMs = (o.getDouble("travaux_h") * HOUR).toLong()
        val gross = o.getDouble("brut_h")
        val charges = o.getDouble("charges_h")
        val effects: Map<String, Double> = o.optJSONObject("effet")?.let { e -> e.keys().asSequence().associateWith(e::getDouble) }.orEmpty()
    }
    class Resident(o: JSONObject) {
        val id: String = o.getString("id")
        val name: String = o.getString("nom")
        val persona: String = o.getString("persona")
    }

    val version = json.getInt("version")
    val absenceMs = json.getLong("absence_max_h") * HOUR
    val maxPlayers = json.getInt("joueurs_max")
    val projects = json.getJSONArray("projets").let { a -> (0 until a.length()).map { Project(a.getJSONObject(it)) } }
    val residents = json.getJSONArray("habitants").let { a -> (0 until a.length()).map { Resident(a.getJSONObject(it)) } }
    val rules: JSONObject = json.getJSONObject("verification")

    companion object { const val HOUR = 3_600_000L }
}

/**
 * The village's shared works: who paid what, what the works earn, and what each player may take
 * back. This is the only authority: a game asks, it never announces a result.
 *
 * - Works earn in real time once built, but time without any player counts for 24 hours at most
 *   ([VillageData.absenceMs]). Only [advance], called for connected players, moves that clock.
 * - Each hour's net gain is split between the players in proportion to what they put into the
 *   works that are running, whichever works those are: paying for the evening school, which
 *   sells nothing itself, is worth as much as paying for what it helps.
 * - Every action carries an id chosen by the game. Asking twice gives the first result again,
 *   so a lost answer on bad Wi-Fi never pays or withdraws twice.
 *
 * Not thread safe: [VillageServer] holds a lock.
 */
class VillageCore(val data: VillageData, saved: String = "{}", private val persist: (String) -> Unit = {}) {
    /** [id] is a hash of the secret the player's game keeps; it never leaves this phone. */
    class Member(val id: String, val number: Int) {
        var name = ""
        /** What the works earned for this player and is still here, in F. */
        var share = 0.0
        val paid = LinkedHashMap<String, Int>()
        val results = LinkedHashMap<String, JSONObject>()
    }

    val village: String
    val members = ArrayList<Member>()
    private val paid = HashMap<String, Int>()
    /** When each fully paid project is built. */
    private val ready = HashMap<String, Long>()
    private var clock = 0L
    /** Changes whenever a game should be sent the works again. */
    var revision = 1
        private set
    private var savedAt = 0L

    init {
        val o = try { JSONObject(saved) } catch (_: Exception) { JSONObject() }
        village = o.optString("village").takeIf { Regex("[0-9a-f]{16}").matches(it) } ?: hex(VillageCryptoCore.random(8))
        clock = o.optLong("clock")
        for (p in data.projects) {
            val s = o.optJSONObject("projects")?.optJSONObject(p.id) ?: continue
            paid[p.id] = s.optInt("paid").coerceIn(0, p.cost)
            if (paid[p.id] == p.cost) ready[p.id] = s.optLong("ready")
        }
        val list = o.optJSONArray("members") ?: JSONArray()
        for (i in 0 until minOf(list.length(), data.maxPlayers)) {
            val m = list.optJSONObject(i) ?: continue
            members += Member(m.optString("id"), m.optInt("number", i + 1)).apply {
                name = cleanName(m.optString("name"))
                share = m.optDouble("share", 0.0).takeIf { it.isFinite() && it >= 0 } ?: 0.0
                m.optJSONObject("paid")?.let { p -> p.keys().forEach { k -> paid[k] = p.optInt(k).coerceAtLeast(0) } }
                m.optJSONArray("results")?.let { r -> for (j in 0 until r.length()) r.optJSONObject(j)?.let { results[it.optString("id")] = it } }
            }
        }
    }

    // --- players ----------------------------------------------------------------------------

    /**
     * The player holding [secret], remembered from last time or new. When the village already
     * has its four players, a new one takes the place of someone who never paid anything and
     * isn't [present]; null if there is no such place.
     */
    fun member(secret: ByteArray, name: String, present: (Member) -> Boolean = { false }): Member? {
        val id = hex(MessageDigest.getInstance("SHA-256").digest(secret))
        val m = members.firstOrNull { it.id == id } ?: run {
            if (members.size >= data.maxPlayers) {
                val idle = members.firstOrNull { it.paid.isEmpty() && it.share < 1 && !present(it) } ?: return null
                members.remove(idle)
            }
            Member(id, (1..data.maxPlayers).first { n -> members.none { it.number == n } }).also { members += it }
        }
        val clean = cleanName(name).ifEmpty { "Voyageur ${m.number}" }
        if (m.name != clean) { m.name = clean; changed() }
        return m
    }

    /** Forgets a player. What they paid stays in the works; from now on the others share what it earns. */
    fun remove(number: Int): Boolean = members.removeAll { it.number == number }.also { if (it) changed() }

    // --- time -------------------------------------------------------------------------------

    /** What the works running at [t] earn per hour, charges paid. Never below zero: nobody ends up owing. */
    fun netPerHour(t: Long): Double {
        val on = data.projects.filter { running(it.id, t) }
        return on.sumOf { p -> p.gross * on.fold(1.0) { m, q -> if (q === p) m else m * (q.effects[p.sector] ?: 1.0) } - p.charges }.coerceAtLeast(0.0)
    }

    private fun running(id: String, t: Long) = ready[id]?.let { it <= t } == true

    /** What [m] put into the works running at [t]. */
    private fun stake(m: Member, t: Long) = m.paid.entries.sumOf { (id, f) -> if (running(id, t)) f else 0 }

    /** The part of the gains that goes to [m], 0 to 1. */
    fun part(m: Member, t: Long): Double {
        val total = members.sumOf { stake(it, t) }
        return if (total == 0) 0.0 else stake(m, t).toDouble() / total
    }

    /** Pays out the gains since the last call, for 24 hours at most, piece by piece as works were completed in between. */
    fun advance(now: Long) {
        val start = clock
        clock = now
        // First call ever, or the phone's clock was set back: nothing to pay, start from here.
        if (start == 0L || now <= start) return
        val end = minOf(now, start + data.absenceMs)
        val finished = ready.values.filter { it in (start + 1)..now }
        val cuts = (listOf(start) + finished.filter { it < end }.sorted() + end).distinct()
        for ((from, to) in cuts.zipWithNext()) {
            val gain = netPerHour(from) * (to - from) / VillageData.HOUR
            val parts = members.map { part(it, from) }
            members.forEachIndexed { i, m -> m.share += gain * parts[i] }
        }
        if (finished.isNotEmpty()) changed() else if (now - savedAt > 60_000) save(now)
    }

    // --- actions ----------------------------------------------------------------------------

    /** Runs {"id", "t": "verser" or "retirer", "projet", "somme"} once; the same id always gets the same answer. */
    fun act(m: Member, action: JSONObject, now: Long): JSONObject {
        val id = action.optString("id")
        if (!Regex("[0-9a-f]{16,32}").matches(id)) return JSONObject().put("id", "").put("ok", false).put("erreur", "action")
        m.results[id]?.let { return it }
        advance(now)
        val r = JSONObject().put("id", id)
        when (action.optString("t")) {
            "verser" -> pay(m, action, now, r)
            "retirer" -> {
                val f = m.share.toInt()
                m.share -= f
                r.put("ok", f > 0).put("somme", f)
                if (f == 0) r.put("erreur", "vide")
            }
            else -> r.put("ok", false).put("somme", 0).put("erreur", "action")
        }
        m.results[id] = r
        while (m.results.size > KEPT_RESULTS) m.results.remove(m.results.keys.first())
        changed()
        save(now)
        return r
    }

    /** Takes what is still missing at most: the game gives the player back the rest. */
    private fun pay(m: Member, action: JSONObject, now: Long, r: JSONObject) {
        val p = data.projects.firstOrNull { it.id == action.optString("projet") }
        val asked = action.optInt("somme", 0)
        val missing = p?.let { it.cost - (paid[it.id] ?: 0) } ?: 0
        val error = when {
            p == null -> "projet"
            asked !in 1..MAX_PAYMENT -> "somme"
            missing == 0 -> "complet"
            else -> null
        }
        if (p == null || error != null) { r.put("ok", false).put("somme", 0).put("erreur", error); return }
        val f = minOf(asked, missing)
        paid[p.id] = (paid[p.id] ?: 0) + f
        m.paid[p.id] = (m.paid[p.id] ?: 0) + f
        if (f == missing) ready[p.id] = now + p.buildMs
        r.put("ok", true).put("somme", f)
    }

    // --- what is shown and kept ---------------------------------------------------------------

    /** The works as [m] sees them. Times are seconds from now, so the two clocks never have to agree. */
    fun json(m: Member, now: Long): JSONObject = JSONObject()
        .put("projets", JSONArray(data.projects.map { p ->
            JSONObject().put("id", p.id).put("verse", paid[p.id] ?: 0).put("moi", m.paid[p.id] ?: 0)
                .put("reste_s", ready[p.id]?.let { ((it - now + 999) / 1000).coerceAtLeast(0) } ?: -1)
        }))
        .put("joueurs", JSONArray(members.map { JSONObject().put("n", it.number).put("nom", it.name).put("verse", it.paid.values.sum()) }))
        .put("gain_h", netPerHour(now)).put("part", part(m, now))

    /** For the dashboard; looking doesn't make time pass. */
    fun summary(now: Long): JSONObject = JSONObject().put("netPerHour", netPerHour(now)).put("projects", JSONArray(data.projects.map { p ->
        JSONObject().put("id", p.id).put("title", p.title).put("cost", p.cost).put("paid", paid[p.id] ?: 0)
            .put("state", if (p.id !in ready) "funding" else if (running(p.id, now)) "running" else "building")
    }))

    private fun changed() { revision++; savedAt = 0 }

    fun save(now: Long) {
        savedAt = now
        persist(JSONObject().put("village", village).put("clock", clock)
            .put("projects", JSONObject().apply { paid.forEach { (id, f) -> put(id, JSONObject().put("paid", f).put("ready", ready[id] ?: 0)) } })
            .put("members", JSONArray(members.map { m ->
                JSONObject().put("id", m.id).put("number", m.number).put("name", m.name).put("share", m.share)
                    .put("paid", JSONObject(m.paid as Map<*, *>)).put("results", JSONArray(m.results.values.toList()))
            })).toString())
    }

    companion object {
        const val KEPT_RESULTS = 32
        const val MAX_PAYMENT = 10_000

        fun cleanName(s: String) = s.filter { it.isLetterOrDigit() || it in " -'" }.replace(Regex("\\s+"), " ").trim().take(16).trim()

        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }
}
