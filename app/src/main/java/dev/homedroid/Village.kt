package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Hosts the shared village of the game La Traque for up to four players on the same Wi-Fi.
 * Off until the user turns it on. It listens on its own port, on the phone's home network
 * address only, and never on mobile data, a VPN or the tunnel; the protocol and the rules are in
 * [VillageServer] and [VillageCore]. Players get nothing of the phone: they are not signed in
 * to the dashboard, and the on-phone AI, when the user lets it answer, sees the question alone.
 *
 * Every change runs on the one [clock] thread, which also notices when the Wi-Fi address changes.
 */
class Village(paths: Paths, private val cfg: Config, private val ai: Ai, private val assets: (String) -> String) {
    private val file = File(paths.root, "village.json")
    private var clock: ScheduledExecutorService? = null

    /** What is listening now. */
    private class Open(val server: VillageServer, val http: Http, val at: VillageLink)
    @Volatile private var open: Open? = null
    /** Why nothing is listening while it is on: "", "wifi", "port", "locked" or "data". */
    @Volatile private var trouble = ""

    @Synchronized fun start() {
        if (clock != null) return
        clock = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "village").apply { isDaemon = true } }
            .also { it.scheduleWithFixedDelay(::check, 3, 15, TimeUnit.SECONDS) }
    }

    @Synchronized fun stop() {
        clock?.apply { execute(::close); shutdown() }
        clock = null
    }

    fun setEnabled(on: Boolean) { cfg.villageEnabled = on; restart() }

    /** Starts over with the settings as they are now, which sends the players back to the door. */
    private fun restart() {
        val c = synchronized(this) { clock } ?: return
        try { c.submit { close(); check() }.get(8, TimeUnit.SECONDS) } catch (_: Exception) { /* The page shows the state it ends up in. */ }
    }

    private fun check() {
        try {
            val home = if (cfg.villageEnabled) VillageServer.home(links()) else null
            val now = open
            if (now != null && home != null && now.at.address == home.address && now.at.prefix == home.prefix) return
            close()
            if (!cfg.villageEnabled) return
            trouble = if (home == null) "wifi" else open(home)
        } catch (_: Exception) {
            trouble = "data"   // Tried again on the next check.
        }
    }

    private fun open(at: VillageLink): String {
        val code = cfg.villageCode
        if (code.isEmpty()) return "locked"
        val data = VillageData(JSONObject(assets("village.json")))
        val core = VillageCore(data, if (file.isFile) file.readText() else "{}") { writeDurably(file, it.toByteArray()) }
        val server = VillageServer(core, code, model = if (cfg.villageAi) ::answer else null)
        val http = Http(VillageServer.PORT, threads = 8, bindAddress = at.address) { r ->
            if (VillageServer.near(at, r.remote)) server.handle(r) else Response(403, "refus".toByteArray(), "text/plain")
        }
        try { http.start() } catch (_: IOException) { return "port" }
        open = Open(server, http, at)
        Jobs.line("Game village: open on this Wi-Fi")
        return ""
    }

    private fun close() {
        val o = open ?: return
        open = null
        o.http.stop()
        o.server.stop()
        Jobs.line("Game village: closed")
    }

    private fun answer(chat: JSONArray, withinMs: Int): String? = ai.completeLocal(chat, 90, withinMs)

    private fun links(): List<VillageLink> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { n ->
            n.interfaceAddresses.filter { it.address is Inet4Address }.map { VillageLink(n.name, it.address, it.networkPrefixLength.toInt()) }
        }
    } catch (_: SocketException) { emptyList() }

    // --- the API (/api/village) --------------------------------------------------------------

    /** "stopped", "running" or "waiting", for the module card. */
    val state: String get() = if (!cfg.villageEnabled) "stopped" else if (open != null) "running" else "waiting"

    fun json(): JSONObject {
        val o = open
        return JSONObject().put("enabled", cfg.villageEnabled).put("state", state).put("trouble", if (state == "waiting") trouble else "")
            .put("address", o?.at?.address?.hostAddress.orEmpty()).put("port", VillageServer.PORT)
            .put("code", if (cfg.villageEnabled) VillageCryptoCore.display(cfg.villageCode) else "")
            .put("ai", cfg.villageAi).put("aiRunning", ai.running)
            .put("players", o?.server?.players() ?: JSONArray()).put("summary", o?.server?.summary() ?: JSONObject.NULL)
    }

    fun handle(r: Request, seg: List<String>): Response = when {
        seg.isEmpty() && r.method == "GET" -> Response.json(json())
        seg.isEmpty() && r.method == "POST" -> {
            val b = r.json()
            if (b.has("ai")) cfg.villageAi = b.optBoolean("ai")
            if (b.has("enabled")) cfg.villageEnabled = b.optBoolean("enabled")
            restart()
            Response.json(json())
        }
        seg == listOf("code") && r.method == "POST" -> {
            cfg.villageCode = VillageCryptoCore.newCode()
            restart()
            Response.json(json())
        }
        seg.size == 2 && seg[0] == "players" && r.method == "DELETE" -> {
            val o = open ?: return Response.error(409, "The village is closed")
            if (seg[1].toIntOrNull()?.let(o.server::remove) == true) Response.json(json()) else Response.error(404, "No such player")
        }
        else -> Response.error(404, "Not found")
    }
}
