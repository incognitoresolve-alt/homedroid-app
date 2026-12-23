package dev.homedroid

import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Runs the real village server on a computer, for the game's own interoperability test:
 * `java -cp … dev.homedroid.VillageLauncher <village.json> <state file> <code> [port]`.
 * It listens on 127.0.0.1 only. Lines typed on its standard input drive it: "avance 3600"
 * moves its clock forward, "ia texte" sets what the pretend model answers ("ia" alone makes it
 * hang, "ia -" makes it fail), "etat" prints the works.
 */
object VillageLauncher {
    @JvmStatic fun main(args: Array<String>) {
        val state = File(args[1])
        val ahead = AtomicLong()
        val clock = { System.currentTimeMillis() + ahead.get() }
        var says = "-"
        val core = VillageCore(VillageData(JSONObject(File(args[0]).readText())), if (state.isFile) state.readText() else "{}") { writeDurably(state, it.toByteArray()) }
        val server = VillageServer(core, args[2], clock) { chat, left ->
            when (says) {
                "-" -> null
                "" -> { Thread.sleep(left + 20_000L); "Trop tard, la nuit est tombée." }
                else -> { File(state.path + ".chat").writeText(chat.toString()); says }
            }
        }
        val http = Http(args.getOrNull(3)?.toInt() ?: 0, threads = 8, bindAddress = NetworkCore.LOOPBACK_V4, handler = server::handle)
        http.start()
        println("port ${http.localPort}")
        for (line in generateSequence(::readLine)) when {
            line.startsWith("avance ") -> { ahead.addAndGet(line.substring(7).trim().toLong() * 1000); println("ok") }
            line.startsWith("ia") -> { says = line.substring(2).trim(); println("ok") }
            line == "etat" -> println(server.summary().put("players", server.players()))
        }
        server.stop()
        http.stop()
    }
}
