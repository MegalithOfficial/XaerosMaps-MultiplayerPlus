package dev.alinco8.xmmp.platform.forge.waypoint

import dev.alinco8.xmmp.XMMP
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.commands.Commands
import net.minecraft.network.Connection
import net.minecraft.network.chat.Component
import net.minecraftforge.client.event.RegisterClientCommandsEvent
import net.minecraftforge.client.event.RegisterKeyMappingsEvent
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.TickEvent
import net.minecraftforge.fml.ModList
import net.minecraftforge.fml.loading.FMLPaths
import org.lwjgl.glfw.GLFW

internal object WaypointClient {
    private val openKey = KeyMapping("key.xmmp.waypoints", GLFW.GLFW_KEY_UNKNOWN, "key.categories.xmmp")
    private var xaeroBridge: XaeroWaypoints? = null
    val xaero get() = checkNotNull(xaeroBridge)

    private var connection: Connection? = null
    private var worldId: UUID? = null
    private val hidden = hashSetOf<UUID>()
    private var redraw = false
    private var openRequested = false
    private var ticks = 0L
    private var nextRequest = 0L
    private var nextTicket = 0
    private var pending: Pending? = null

    var entries: List<WaypointStore.Entry> = emptyList()
        private set
    var status = ""
        private set

    val synced get() = worldId != null
    val busy get() = pending != null || ticks < nextRequest

    private data class Pending(val ticket: Int, val deadline: Long, val onSuccess: (() -> Unit)?)

    fun initialize() {
        if (!ModList.get().isLoaded("xaerominimap")) return
        xaeroBridge = XaeroWaypoints()
        MinecraftForge.EVENT_BUS.addListener<TickEvent.ClientTickEvent>(::tick)
        MinecraftForge.EVENT_BUS.addListener<RegisterClientCommandsEvent> { event ->
            event.dispatcher.register(Commands.literal("xmmp-waypoints").executes {
                openRequested = true
                1
            })
        }
    }

    fun registerKey(event: RegisterKeyMappingsEvent) {
        if (xaeroBridge != null) event.register(openKey)
    }

    private fun tick(event: TickEvent.ClientTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        ticks++
        val mc = Minecraft.getInstance()
        val player = mc.player
        val current = player?.let { mc.connection?.connection }
        if (current !== connection) {
            xaero.clear()
            connection = current
            entries = emptyList()
            hidden.clear()
            worldId = null
            pending = null
            redraw = false
            status = ""
            nextRequest = ticks
        }
        if (current == null) {
            openRequested = false
            return
        }
        if (openRequested) {
            openRequested = false
            mc.setScreen(WaypointScreen())
        }
        while (openKey.consumeClick()) {
            if (mc.screen == null) mc.setScreen(WaypointScreen())
        }
        if (worldId == null && ticks >= nextRequest && WaypointNetwork.available(current)) {
            WaypointNetwork.send(WaypointNetwork.Request(WaypointNetwork.Action.SUBSCRIBE))
            nextRequest = ticks + 100
        }
        if (pending?.let { ticks >= it.deadline } == true) {
            pending = null
            status = "The server did not confirm the change. Check the list before retrying."
        }
        if (synced && (redraw || xaero.changedWorld()) && xaero.render(entries, hidden, player.uuid)) redraw = false
    }

    fun receive(source: Connection, snapshot: WaypointNetwork.Snapshot) {
        if (xaeroBridge == null || connection !== source || Minecraft.getInstance().player == null) return
        if (snapshot.worldId != null) {
            if (snapshot.worldId != worldId) {
                worldId = snapshot.worldId
                hidden.clear()
                loadHidden()
                nextRequest = ticks + 5
                status = ""
            }
            entries = snapshot.entries
            redraw = true
        }

        val request = pending
        if (request != null && snapshot.ticket == request.ticket) {
            pending = null
            status = when (snapshot.result) {
                WaypointStore.Result.OK -> "Shared waypoints updated."
                WaypointStore.Result.MISSING -> "That waypoint was already removed."
                WaypointStore.Result.NOT_OWNER -> "Only the owner can change this waypoint."
                WaypointStore.Result.STALE -> "The waypoint changed. Select it again to see the latest version."
                WaypointStore.Result.FULL -> "This world has reached its shared waypoint limit."
                WaypointStore.Result.INVALID -> "The server rejected the waypoint."
                WaypointStore.Result.SAVE_FAILED -> "The server could not save shared waypoints."
            }
            if (snapshot.result == WaypointStore.Result.OK) request.onSuccess?.invoke()
        } else if (snapshot.worldId == null && snapshot.result == WaypointStore.Result.SAVE_FAILED) {
            status = "The server could not open shared waypoints."
        }
    }

    fun hidden(id: UUID) = id in hidden

    fun error(message: String, failure: IOException) {
        XMMP.LOGGER.warn(message, failure)
        status = message
        Minecraft.getInstance().player?.displayClientMessage(Component.literal(message), false)
    }

    fun send(
        action: WaypointNetwork.Action,
        entry: WaypointStore.Entry? = null,
        markers: List<WaypointStore.Marker> = emptyList(),
        onSuccess: (() -> Unit)? = null,
    ): Boolean {
        val current = connection ?: return false
        if (!synced || !WaypointNetwork.available(current) || busy) return false
        if (nextTicket == Int.MAX_VALUE) nextTicket = 0
        val ticket = ++nextTicket
        pending = Pending(ticket, ticks + 200, onSuccess)
        nextRequest = ticks + 5
        status = "Waiting for the server…"
        WaypointNetwork.send(WaypointNetwork.Request(action, ticket, entry?.id, entry?.revision ?: 0L, markers))
        return true
    }

    fun toggleHidden(id: UUID) {
        if (!synced) return
        val wasHidden = hidden.remove(id)
        if (!wasHidden) hidden.add(id)
        try {
            hidden.retainAll(entries.map { it.id }.toSet())
            writeAtomically(hiddenFile()) { staging -> Files.write(staging, hidden.map(UUID::toString).sorted()) }
            redraw = true
        } catch (failure: IOException) {
            if (wasHidden) hidden.add(id) else hidden.remove(id)
            error("Could not save waypoint visibility.", failure)
        }
    }

    private fun hiddenFile() =
        FMLPaths.CONFIGDIR.get().resolve("xmmp-waypoints").resolve("$worldId-${Minecraft.getInstance().player?.uuid}.txt")

    private fun loadHidden() {
        val path = hiddenFile()
        if (Files.notExists(path)) return
        try {
            if (Files.size(path) > 256 * 1024) throw IOException("Waypoint visibility file too large")
            Files.readAllLines(path).mapTo(hidden, UUID::fromString)
        } catch (failure: Exception) {
            hidden.clear()
            XMMP.LOGGER.warn("Could not load waypoint visibility", failure)
        }
    }
}
