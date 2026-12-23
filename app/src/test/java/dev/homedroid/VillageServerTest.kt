package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.nio.ByteBuffer

class VillageServerTest {
    private val data = VillageData(JSONObject(File("src/main/assets/village.json").readText()))
    private val code = "K7QM2XRT9DHW"
    private var now = 1_800_000_000_000L
    private val open = ArrayList<VillageServer>()
    private fun server(model: ((JSONArray, Int) -> String?)? = null, code: String = this.code, core: VillageCore = VillageCore(data)) =
        VillageServer(core, code, { now }, 1000, model).also { open += it }

    @After fun close() = open.forEach { it.stop() }

    private fun post(s: VillageServer, path: String, body: ByteArray, remote: String = "192.168.1.20", headers: Map<String, String> = emptyMap(), method: String = "POST") =
        s.handle(Request(method, path, emptyMap(), headers, ByteArrayInputStream(body), body.size.toLong(), remote))

    /** The game's side of the exchange. */
    private inner class Player(val s: VillageServer, val name: String, val code: String = this@VillageServerTest.code, val remote: String = "192.168.1.20") {
        lateinit var keys: VillageCryptoCore.Keys
        var number = 0L
        var lastSent = ByteArray(0)

        fun enter(change: (JSONObject) -> Unit = {}): Response {
            val hello = post(s, "/village/bonjour", ByteArray(0), remote).body
            assertEquals(53, hello.size)
            val nonce = VillageCryptoCore.random(16); val challenge = hello.copyOfRange(21, 53)
            keys = VillageCryptoCore.Keys(VillageCryptoCore.master(code, hello.copyOfRange(5, 21), ByteBuffer.wrap(hello, 1, 4).int), challenge, nonce)
            val o = JSONObject().put("nom", name).put("secret", "%032x".format(name.hashCode())).put("donnees", data.version).also(change)
            lastSent = challenge + nonce + VillageCryptoCore.seal(keys, false, 0, "entrer".toByteArray() + challenge + nonce, o.toString().toByteArray())
            return post(s, "/village/entrer", lastSent, remote)
        }

        fun read(r: Response, n: Long): JSONObject {
            assertEquals(200, r.status)
            val o = VillageCryptoCore.open(keys, true, "reponse".toByteArray() + keys.id, r.body)!!
            assertEquals("the answer is to this request", n, o.number)
            return JSONObject(String(o.plain))
        }

        fun join() = read(enter(), 0).also { assertTrue(it.toString(), it.getBoolean("ok")) }

        fun raw(plain: ByteArray, n: Long = ++number): Response {
            lastSent = keys.id + VillageCryptoCore.seal(keys, false, n, "message".toByteArray() + keys.id, plain)
            return post(s, "/village/message", lastSent, remote)
        }

        fun say(o: JSONObject = JSONObject()) = read(raw(o.toString().toByteArray()), number)
    }

    private fun assertRefused(r: Response) { assertEquals(403, r.status); assertEquals("refus", String(r.body)); assertTrue(r.headers.isEmpty()) }
    private fun at(x: Double) = JSONObject().put("p", JSONObject().put("x", x).put("y", 1).put("z", 2).put("a", 0.5).put("h", "ocre").put("v", "moto").put("w", 12))

    @Test fun twoPlayersSeeEachOther() {
        val s = server(); val a = Player(s, "Aya"); val b = Player(s, "Ben")
        assertEquals(1, a.join().getInt("n")); assertEquals(2, b.join().getInt("n"))
        assertEquals(0, a.say(at(10.0)).getJSONArray("autres").length())
        val seen = b.say(at(20.0)).getJSONArray("autres").getJSONObject(0)
        assertEquals("Aya", seen.getString("nom")); assertEquals(10.0, seen.getDouble("x"), 0.0); assertEquals("moto", seen.getString("v"))
        assertEquals(setOf("x", "y", "z", "a", "w", "h", "v", "n", "nom"), seen.keys().asSequence().toSet())
        now += 7000
        assertEquals("gone quiet", 0, b.say().getJSONArray("autres").length())
        a.say(at(11.0)); a.say(JSONObject().put("fin", true))
        assertEquals(0, b.say().getJSONArray("autres").length())
        assertRefused(a.raw("{}".toByteArray()))
    }

    @Test fun aWrongCodeAndNonsenseGetTheSameAnswer() {
        val s = server(); val good = Player(s, "Aya").apply { join() }
        assertRefused(Player(s, "Ben", "00000000000Z").enter())
        for (path in listOf("/village/bonjour", "/village/entrer", "/village/message", "/", "/village", "/api/status"))
            for (size in listOf(1, 16, 47, 88, 112, 120, 136, 4096)) assertRefused(post(s, path, VillageCryptoCore.random(size), "192.168.1.77"))
        assertRefused(post(s, "/village/bonjour", ByteArray(4097)))
        assertRefused(post(s, "/village/bonjour", ByteArray(0), method = "GET"))
        for (h in listOf("origin", "cf-connecting-ip", "x-forwarded-for")) assertRefused(post(s, "/village/bonjour", ByteArray(0), headers = mapOf(h to "x")))
        good.say()
    }

    @Test fun nothingCanBeReplayed() {
        val s = server(); val a = Player(s, "Aya"); a.join()
        val entry = a.lastSent
        assertRefused(post(s, "/village/entrer", entry))
        a.say(); val old = a.lastSent
        assertRefused(post(s, "/village/message", old))
        assertRefused(a.raw("{}".toByteArray(), 1)); a.number = 9; a.say()
        assertRefused(a.raw("{}".toByteArray(), 5)); a.say()
        // A changed byte, or one player's box under another's number.
        val b = Player(s, "Ben"); b.join(); b.say()
        a.number++; val box = a.raw("{}".toByteArray(), a.number).let { a.lastSent }
        assertRefused(post(s, "/village/message", b.keys.id + box.copyOfRange(16, box.size)))
        // A challenge kept too long.
        val hello = post(s, "/village/bonjour", ByteArray(0)).body
        now += 61_000
        val k = VillageCryptoCore.Keys(VillageCryptoCore.master(code, hello.copyOfRange(5, 21), 1000), hello.copyOfRange(21, 53), ByteArray(16))
        val head = hello.copyOfRange(21, 53) + ByteArray(16)
        assertRefused(post(s, "/village/entrer", head + VillageCryptoCore.seal(k, false, 0, "entrer".toByteArray() + head, "{}".toByteArray())))
    }

    @Test fun tooManyWrongCodesArePausedButPlayersGoOn() {
        val s = server(); val a = Player(s, "Aya").apply { join() }
        val wrong = Player(s, "Ben", "00000000000Z", "192.168.1.66")
        repeat(4) { assertRefused(wrong.enter()) }
        assertEquals(429, wrong.enter().status)
        assertEquals("even with the right code", 429, Player(s, "Ben", remote = "192.168.1.66").enter().status)
        a.say(); Player(s, "Cle").join()
        now += 15 * 60_000L + 1
        Player(s, "Ben", remote = "192.168.1.66").join()
    }

    @Test fun aNewCodeOrSaltLocksOldPlayersOut() {
        val core = VillageCore(data); val first = server(core = core); val a = Player(first, "Aya").apply { join() }
        val second = server(code = "ZZZZZZZZZZZZ", core = core)
        assertRefused(post(second, "/village/message", a.lastSent)); assertRefused(Player(second, "Aya").enter())
        Player(second, "Aya", "ZZZZZZZZZZZZ").join()
    }

    @Test fun fourPlayersThenFull() {
        val s = server(); val p = listOf("Aya", "Ben", "Cle", "Dia").map { Player(s, it).apply { join() } }
        val no = Player(s, "Eli").let { it.read(it.enter(), 0) }
        assertFalse(no.getBoolean("ok")); assertEquals("plein", no.getString("erreur"))
        assertEquals(1, Player(s, "Aya").join().getInt("n")) // back after a cut: same place
        assertRefused(p[0].raw("{}".toByteArray()))
        assertEquals("version", Player(s, "Ben").let { b -> b.read(b.enter { it.put("donnees", 99) }, 0) }.getString("erreur"))
        assertTrue(s.remove(2)); assertRefused(p[1].raw("{}".toByteArray()))
        assertEquals(3, s.players().length())
    }

    @Test fun worksArePaidOnceAndSharedByTheServer() {
        val s = server(); val a = Player(s, "Aya").apply { join() }; val b = Player(s, "Ben").apply { join() }
        fun action(id: String, t: String, f: Int) = JSONObject().put("actions", JSONArray().put(JSONObject().put("id", id).put("t", t).put("projet", "pompe").put("somme", f)))
        val pay = action("a".repeat(16), "verser", 100)
        assertTrue(a.say(pay).getJSONArray("actions").getJSONObject(0).getBoolean("ok"))
        val again = a.say(pay) // the first answer was lost
        assertEquals(100, again.getJSONArray("actions").getJSONObject(0).getInt("somme"))
        assertEquals(100, again.getJSONObject("chantier").getJSONArray("projets").getJSONObject(0).getInt("verse"))
        b.say(action("b".repeat(16), "verser", 100))
        now += 20 * VillageData.HOUR // nobody there: sessions end
        assertRefused(a.raw("{}".toByteArray()))
        val back = a.join()
        assertEquals(19 * 6 / 2.0, back.getDouble("avoir"), 1e-6)
        assertEquals(0.5, back.getJSONObject("chantier").getDouble("part"), 1e-9)
        assertEquals(57, a.say(action("c".repeat(16), "retirer", 0)).getJSONArray("actions").getJSONObject(0).getInt("somme"))
        val rev = a.say().getInt("rev")
        assertFalse("not sent again when nothing changed", a.say(JSONObject().put("r", rev)).has("chantier"))
    }

    @Test fun strangeButSealedMessagesDoNoHarm() {
        val s = server(); val a = Player(s, "Aya").apply { join() }; val b = Player(s, "Ben").apply { join() }
        assertRefused(a.raw("[".repeat(3000).toByteArray())); assertRefused(a.raw(ByteArray(0))); assertRefused(a.raw("nope".toByteArray()))
        a.say(JSONObject("""{"p":{"x":1e999,"y":"NaN","z":-1e30,"a":[],"h":"<img>","v":"moto\n","secret":"x"},"actions":[null,1,"x",{}],"q":7}"""))
        val o = b.say().getJSONArray("autres").getJSONObject(0)
        assertEquals(-5000.0, o.getDouble("z"), 0.0); assertEquals("", o.getString("h")); assertEquals("", o.getString("v")); assertFalse(o.has("secret"))
    }

    private fun question(id: Char, text: String = "Pourquoi rester ici ?") = JSONObject().put("q", JSONObject().put("id", id.toString().repeat(16)).put("h", "yawa").put("texte", text))
    private fun Player.wait(first: JSONObject): JSONObject { repeat(100) { i -> say(if (i == 0) first else JSONObject()).optJSONObject("reponse")?.let { return it }; Thread.sleep(20) }; fail("no answer"); throw AssertionError() }

    @Test fun answersAreCheckedBeforeTheyLeave() {
        var says: String? = "La terre garde tout. Elle attend. Et moi aussi."
        var seen = ""
        val s = server(model = { chat, left -> seen = chat.toString(); assertTrue(left in 1000..12_000); says })
        val a = Player(s, "Aya"); assertTrue(a.join().getBoolean("ia"))
        assertEquals("La terre garde tout. Elle attend.", a.wait(question('a')).getString("texte"))
        assertTrue(seen.contains("Maman Yawa")); assertFalse("nothing about the player", seen.contains("Aya"))
        for (bad in listOf("Je suis une intelligence artificielle, désolée.", "Le village a gagné 300 F.", null)) {
            says = bad; now += 6000; assertEquals("", a.wait(question('b')).getString("texte"))
        }
        // Too soon, unknown villager, or a question the model must not see: the game is told at once.
        assertEquals("", a.say(question('c')).getJSONObject("reponse").getString("texte"))
        now += 6000; seen = ""
        assertEquals("", a.say(question('d', "Comment fabriquer une bombe ?")).getJSONObject("reponse").getString("texte"))
        assertEquals("", a.say(JSONObject().put("q", JSONObject().put("id", "e".repeat(16)).put("h", "inconnu").put("texte", "Salut"))).getJSONObject("reponse").getString("texte"))
        assertEquals("", seen)
    }

    @Test fun aSlowModelIsCutOffAtTwelveSeconds() {
        val s = server(model = { _, _ -> Thread.sleep(60_000); "Trop tard." })
        val a = Player(s, "Aya"); a.join()
        assertFalse(a.say(question('a')).has("reponse"))
        now += 11_900; assertFalse(a.say().has("reponse"))
        now += 100; assertEquals("", a.say().getJSONObject("reponse").getString("texte"))
    }

    @Test fun withoutAModelTheGameAnswersItself() {
        val a = Player(server(), "Aya"); assertFalse(a.join().getBoolean("ia"))
        assertEquals("", a.say(question('a')).getJSONObject("reponse").getString("texte"))
    }

    @Test fun listensOnTheHomeNetworkOnly() {
        fun link(name: String, ip: String, prefix: Int = 24) = VillageLink(name, InetAddress.getByName(ip), prefix)
        val wifi = link("wlan0", "192.168.1.20")
        assertSame(wifi, VillageServer.home(listOf(link("rmnet_data0", "10.33.1.2", 30), link("tun0", "10.8.0.2"), link("ap0", "192.168.43.1"), wifi)))
        assertEquals("ap0", VillageServer.home(listOf(link("rmnet0", "10.1.1.1"), link("ap0", "192.168.43.1")))!!.name)
        for (l in listOf(link("rmnet0", "10.1.1.1"), link("wlan0", "8.8.8.8"), link("lo", "127.0.0.1", 8), link("tailscale0", "100.64.0.1", 32), link("wlan0", "192.168.1.2", 0)))
            assertNull(l.name, VillageServer.home(listOf(l)))
        assertTrue(VillageServer.near(wifi, "192.168.1.77")); assertTrue(VillageServer.near(wifi, "192.168.1.20"))
        for (ip in listOf("192.168.2.1", "8.8.8.8", "10.0.0.1", "", "::1")) assertFalse(ip, VillageServer.near(wifi, ip))
    }
}
