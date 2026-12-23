package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Against vectors computed with Python's hashlib and OpenSSL; the game runs the same file. */
class VillageCryptoCoreTest {
    private val v = JSONObject(File("src/test/resources/village-vectors.json").readText())
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val keys = VillageCryptoCore.Keys(bytes(v.getString("maitre")), bytes(v.getString("defi")), bytes(v.getString("alea")))

    @Test fun derivesTheSharedKeys() {
        assertEquals(v.getInt("iterations"), VillageCryptoCore.ITERATIONS)
        assertEquals(v.getString("maitre"), VillageCore.hex(VillageCryptoCore.master(v.getString("code"), bytes(v.getString("sel")))))
        val k = v.getJSONObject("cles")
        assertEquals(k.getString("client-chiffre"), VillageCore.hex(keys.clientCipher))
        assertEquals(k.getString("client-sceau"), VillageCore.hex(keys.clientSeal))
        assertEquals(k.getString("serveur-chiffre"), VillageCore.hex(keys.serverCipher))
        assertEquals(k.getString("serveur-sceau"), VillageCore.hex(keys.serverSeal))
        assertEquals(v.getString("numero"), VillageCore.hex(keys.id))
        assertEquals(4, k.keys().asSequence().map(k::getString).toSet().size)
    }

    @Test fun sealsAndOpensTheSharedBoxes() {
        val list = v.getJSONArray("boites")
        for (i in 0 until list.length()) {
            val b = list.getJSONObject(i)
            val server = b.getString("sens") == "serveur"
            val header = bytes(b.getString("entete")); val box = bytes(b.getString("boite"))
            val plain = b.getString("clair").toByteArray()
            assertEquals(b.getString("boite"), VillageCore.hex(VillageCryptoCore.seal(keys, server, b.getLong("n"), header, plain, bytes(b.getString("iv")))))
            val o = VillageCryptoCore.open(keys, server, header, box)!!
            assertEquals(b.getLong("n"), o.number); assertArrayEquals(plain, o.plain)
            assertNull("the other direction has its own keys", VillageCryptoCore.open(keys, !server, header, box))
            assertNull("the header is sealed too", VillageCryptoCore.open(keys, server, header + 0, box))
        }
    }

    @Test fun refusesAnyChangedByteAndAnyLength() {
        val header = "message".toByteArray()
        val box = VillageCryptoCore.seal(keys, false, 3, header, "bonjour".toByteArray())
        for (i in box.indices) assertNull(VillageCryptoCore.open(keys, false, header, box.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }))
        for (n in 0 until box.size) assertNull(VillageCryptoCore.open(keys, false, header, box.copyOf(n)))
        assertFalse("a fresh IV each time", box.contentEquals(VillageCryptoCore.seal(keys, false, 3, header, "bonjour".toByteArray())))
    }

    @Test fun readsCodesTheWayPeopleTypeThem() {
        val list = v.getJSONArray("codes")
        for (i in 0 until list.length()) list.getJSONArray(i).let { assertEquals(it.getString(1), VillageCryptoCore.normalize(it.getString(0)).orEmpty()) }
        assertEquals(v.getString("code_affiche"), VillageCryptoCore.display(v.getString("code")))
        val codes = List(500) { VillageCryptoCore.newCode() }
        assertEquals(500, codes.toSet().size)
        assertTrue(codes.all { VillageCryptoCore.normalize(it) == it })
        assertEquals("every symbol is used", 32, codes.joinToString("").toSet().size)
        assertTrue(VillageCryptoCore.CODE_LENGTH * 5 >= 60)
    }
}
