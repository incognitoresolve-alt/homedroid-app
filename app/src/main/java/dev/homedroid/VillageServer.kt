package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A network interface with one of its IPv4 addresses. */
class VillageLink(val name: String, val address: InetAddress, val prefix: Int)

/**
 * The game's shared village, spoken over plain HTTP on the home network but sealed end to end
 * with keys derived from the village code (see [VillageCryptoCore]). Free of Android, so the
 * real game client is tested against this very class on a computer.
 *
 * Three requests, all POST with a small binary body:
 * - /village/bonjour (empty) → version (1) | PBKDF2 rounds (4) | salt (16) | challenge (32)
 * - /village/entrer: challenge | nonce (16) | box number 0 holding {"nom", "secret", "donnees"}
 * - /village/message: session number (16) | box holding {"p", "r", "actions", "q", "fin"}
 *
 * The answer to the last two is a box sealed with the server's keys that repeats the request's
 * number, so the game knows it speaks to the holder of the code and that the answer is to this
 * very request. Numbers only go up, a challenge serves once, and anything else, whether a wrong
 * code, an old message or nonsense, gets the same bare 403.
 */
class VillageServer(
    private val core: VillageCore,
    code: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val iterations: Int = VillageCryptoCore.ITERATIONS,
    /** One answer from the on-phone model for a chat, within the milliseconds given; null when there is none. */
    private val model: ((JSONArray, Int) -> String?)? = null,
) {
    private class Session(val member: VillageCore.Member, val keys: VillageCryptoCore.Keys, var seen: Long) {
        var number = 0L
        var place: JSONObject? = null
        var placedAt = 0L
        var asked = 0L
        var question: Asked? = null
    }
    private class Asked(val id: String, val until: Long) { @Volatile var answer: String? = null }

    private val salt = VillageCryptoCore.random(VillageCryptoCore.SALT_BYTES)
    private val master = VillageCryptoCore.master(code, salt, iterations)
    private val challengeKey = VillageCryptoCore.random(32)
    private val used = HashMap<String, Long>()
    private val sessions = LinkedHashMap<String, Session>()
    private val answers = VillageAnswerCore(core.data.rules)
    // Same limits as the dashboard password: 5 wrong codes per address, 50 in all, then 15 minutes.
    // Players already in don't pass through it.
    private val guard = AuthSecurity(clock = clock)
    /** One question at a time: the model has the phone's cores to itself. */
    private val thinker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(core.data.maxPlayers)) { r ->
        Thread(r, "village-answers").apply { isDaemon = true }
    }

    @Synchronized fun stop() {
        thinker.shutdownNow()
        sessions.clear()
        core.save(clock())
    }

    fun handle(r: Request): Response {
        // Browsers and tunnels have no business here; they announce themselves with these headers.
        if (r.method != "POST" || r.length !in 0..MAX_REQUEST || BLOCKED_HEADERS.any { it in r.headers }) return REFUSED
        val body = r.body
        return when (r.path) {
            "/village/bonjour" -> if (body.isEmpty()) binary(hello()) else REFUSED
            "/village/entrer" -> enter(body, r.remote)
            "/village/message" -> message(body)
            else -> REFUSED
        }
    }

    // --- joining ----------------------------------------------------------------------------

    /** Nothing is remembered until a valid seal comes back, so strangers can't fill the phone's memory. */
    private fun hello(): ByteArray {
        val fresh = ByteBuffer.allocate(16).putLong(clock()).put(VillageCryptoCore.random(8)).array()
        return ByteBuffer.allocate(HELLO_BYTES).put(PROTOCOL).putInt(iterations).put(salt)
            .put(fresh).put(VillageCryptoCore.hmac(challengeKey, fresh).copyOf(16)).array()
    }

    private fun validChallenge(c: ByteArray): Boolean {
        val fresh = c.copyOf(16)
        val age = clock() - ByteBuffer.wrap(fresh).long
        return MessageDigest.isEqual(c.copyOfRange(16, 32), VillageCryptoCore.hmac(challengeKey, fresh).copyOf(16)) &&
            age in 0..CHALLENGE_MS && VillageCore.hex(c) !in used
    }

    @Synchronized private fun enter(body: ByteArray, remote: String): Response {
        if (body.size < 48 + VillageCryptoCore.MIN_BOX) return REFUSED
        val challenge = body.copyOf(32)
        // A stale challenge says nothing about the code, so it doesn't count as a wrong one.
        if (!validChallenge(challenge)) return REFUSED
        val keys = VillageCryptoCore.Keys(master, challenge, body.copyOfRange(32, 48))
        var opened: VillageCryptoCore.Opened? = null
        val result = guard.password(remote) {
            opened = VillageCryptoCore.open(keys, false, ENTER + body.copyOf(48), body.copyOfRange(48, body.size))
            opened != null
        }
        val box = opened ?: return if (result.retrySeconds > 0) LIMITED else REFUSED
        val now = clock()
        used.values.removeAll { now - it > CHALLENGE_MS }
        used[VillageCore.hex(challenge)] = now
        val o = parse(box.plain) ?: return REFUSED
        val secret = o.optString("secret")
        if (box.number != 0L || !Regex("[0-9a-f]{32}").matches(secret)) return REFUSED
        expire(now)
        fun no(why: String) = reply(keys, 0, JSONObject().put("ok", false).put("erreur", why))
        if (o.optInt("donnees") != core.data.version) return no("version")
        val m = core.member(secret.toByteArray(), o.optString("nom")) { m -> sessions.values.any { it.member === m } } ?: return no("plein")
        // The same player coming back after a cut replaces their old session.
        sessions.values.removeAll { it.member === m }
        core.advance(now)
        sessions[VillageCore.hex(keys.id)] = Session(m, keys, now)
        core.save(now)
        return reply(keys, 0, JSONObject().put("ok", true).put("n", m.number).put("nom", m.name).put("village", core.village)
            .put("ia", model != null).put("rev", core.revision).put("chantier", core.json(m, now)).put("avoir", m.share))
    }

    // --- playing ----------------------------------------------------------------------------

    @Synchronized private fun message(body: ByteArray): Response {
        if (body.size < 16 + VillageCryptoCore.MIN_BOX) return REFUSED
        val now = clock()
        expire(now)
        val id = body.copyOf(16)
        val s = sessions[VillageCore.hex(id)] ?: return REFUSED
        val box = VillageCryptoCore.open(s.keys, false, MESSAGE + id, body.copyOfRange(16, body.size)) ?: return REFUSED
        if (box.number <= s.number) return REFUSED
        s.number = box.number
        s.seen = now
        val o = parse(box.plain) ?: return REFUSED
        core.advance(now)
        val out = JSONObject()
        place(o.optJSONObject("p"))?.let { s.place = it; s.placedAt = now }
        o.optJSONArray("actions")?.let { a ->
            out.put("actions", JSONArray((0 until minOf(a.length(), MAX_ACTIONS)).mapNotNull(a::optJSONObject).map { core.act(s.member, it, now) }))
        }
        o.optJSONObject("q")?.let { ask(s, it, now)?.let { answer -> out.put("reponse", answer) } }
        s.question?.let { q ->
            // The hard limit: whatever the model is still doing, the game gets its cue to speak for itself.
            if (q.answer != null || now >= q.until) {
                out.put("reponse", JSONObject().put("id", q.id).put("texte", q.answer.orEmpty()))
                s.question = null
            }
        }
        out.put("autres", JSONArray(sessions.values.filter { it !== s && it.place != null && now - it.placedAt < AWAY_MS }.map {
            JSONObject(it.place.toString()).put("n", it.member.number).put("nom", it.member.name)
        }))
        out.put("avoir", s.member.share).put("rev", core.revision)
        if (o.optInt("r", -1) != core.revision) out.put("chantier", core.json(s.member, now))
        if (o.optBoolean("fin")) { sessions.values.remove(s); core.save(now) }
        return reply(s.keys, box.number, out)
    }

    /** Where a player stands, rebuilt from known fields only: nothing else is passed on to the others. */
    private fun place(p: JSONObject?): JSONObject? {
        if (p == null) return null
        fun number(key: String, limit: Double) = p.optDouble(key, 0.0).takeIf { it.isFinite() }?.coerceIn(-limit, limit) ?: 0.0
        fun word(key: String) = p.optString(key).takeIf { Regex("[a-z_]{1,16}").matches(it) }.orEmpty()
        return JSONObject().put("x", number("x", 5000.0)).put("y", number("y", 1000.0)).put("z", number("z", 5000.0))
            .put("a", number("a", 7.0)).put("w", number("w", 60.0)).put("h", word("h")).put("v", word("v"))
    }

    /** Hands a question to the model, or answers at once with an empty text: the game then uses its own lines. */
    private fun ask(s: Session, q: JSONObject, now: Long): JSONObject? {
        val id = q.optString("id").takeIf { Regex("[0-9a-f]{16,32}").matches(it) } ?: return null
        val nothing = JSONObject().put("id", id).put("texte", "")
        val resident = core.data.residents.firstOrNull { it.id == q.optString("h") }
        val question = answers.question(q.optString("texte"))
        val model = model
        if (model == null || resident == null || question.reason.isNotEmpty() || s.question != null || now - s.asked < BETWEEN_QUESTIONS_MS) return nothing
        s.asked = now
        val asked = Asked(id, now + ANSWER_MS)
        s.question = asked
        try {
            thinker.execute {
                val left = (asked.until - clock()).toInt()
                val text = if (left < 1000) null else try { model(answers.messages(resident.persona, question.text), left) } catch (_: Exception) { null }
                val clean = answers.clean(text.orEmpty(), resident.name)
                asked.answer = if (answers.verify(clean).isEmpty()) clean else ""
            }
        } catch (_: RejectedExecutionException) { asked.answer = "" }
        return null
    }

    // --- for the dashboard --------------------------------------------------------------------

    @Synchronized fun players(): JSONArray = JSONArray(core.members.map { m ->
        JSONObject().put("number", m.number).put("name", m.name).put("invested", m.paid.values.sum())
            .put("online", sessions.values.any { it.member === m && clock() - it.seen < AWAY_MS })
    })

    @Synchronized fun summary(): JSONObject = core.summary(clock())

    @Synchronized fun remove(number: Int): Boolean {
        sessions.values.removeAll { it.member.number == number }
        return core.remove(number).also { if (it) core.save(clock()) }
    }

    // --- helpers ----------------------------------------------------------------------------

    private fun expire(now: Long) { sessions.values.removeAll { now - it.seen > SESSION_MS } }

    private fun reply(k: VillageCryptoCore.Keys, number: Long, o: JSONObject) =
        binary(VillageCryptoCore.seal(k, true, number, REPLY + k.id, o.toString().toByteArray()))

    /** Small and shallow, or nothing: deep nesting could exhaust the stack of Android's JSON parser. */
    private fun parse(plain: ByteArray): JSONObject? {
        val s = String(plain, Charsets.UTF_8)
        if (s.count { it == '{' || it == '[' } > 32) return null
        return try { JSONObject(s) } catch (_: Exception) { null }
    }

    companion object {
        const val PORT = 8820
        const val PROTOCOL: Byte = 1
        const val HELLO_BYTES = 53
        const val MAX_REQUEST = 4096L
        const val ANSWER_MS = 12_000L
        private const val CHALLENGE_MS = 60_000L
        private const val AWAY_MS = 6_000L
        private const val SESSION_MS = 30_000L
        private const val BETWEEN_QUESTIONS_MS = 5_000L
        private const val MAX_ACTIONS = 8
        private val ENTER = "entrer".toByteArray()
        private val MESSAGE = "message".toByteArray()
        private val REPLY = "reponse".toByteArray()
        private val BLOCKED_HEADERS = listOf("origin", "cf-connecting-ip", "x-forwarded-for", "forwarded")
        private val REFUSED = Response(403, "refus".toByteArray(), "text/plain")
        private val LIMITED = Response(429, "attends".toByteArray(), "text/plain")

        private fun binary(b: ByteArray) = Response(200, b, "application/octet-stream")

        private val HOME = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16").map { FirewallCore.parseCidr(it)!! }
        // Wi-Fi, Ethernet, then the phone's own hotspot. Mobile data and VPN interfaces have other names.
        private val NAMES = listOf("wlan", "eth", "en", "swlan", "softap", "ap")

        /** Where to listen: a private address on the home network, never every interface. Null without one. */
        fun home(links: List<VillageLink>): VillageLink? = links
            .filter { l -> l.prefix in 8..30 && HOME.any { it.contains(l.address.address) } }
            .mapNotNull { l -> NAMES.indexOfFirst { Regex("$it\\d*(_ap)?").matches(l.name) }.takeIf { it >= 0 }?.to(l) }
            .minByOrNull { it.first }?.second

        /** Whether [remote] is on the same network as [home]. */
        fun near(home: VillageLink, remote: String): Boolean = FirewallCore.parseIp(remote)?.let {
            FirewallCore.parseCidr("${home.address.hostAddress}/${home.prefix}")?.contains(it)
        } == true
    }
}
