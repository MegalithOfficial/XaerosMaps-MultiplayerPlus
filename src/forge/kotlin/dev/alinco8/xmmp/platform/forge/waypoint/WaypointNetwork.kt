package dev.alinco8.xmmp.platform.forge.waypoint

import dev.alinco8.xmmp.XMMP
import java.io.IOException
import java.util.UUID
import net.minecraft.network.Connection
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.storage.LevelResource
import net.minecraftforge.api.distmarker.Dist
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.server.ServerStoppedEvent
import net.minecraftforge.fml.DistExecutor
import net.minecraftforge.network.NetworkDirection
import net.minecraftforge.network.NetworkRegistry
import net.minecraftforge.network.PacketDistributor

internal object WaypointNetwork {
    private const val VERSION = "1"
    private val storePath = LevelResource("xmmp/waypoints.dat")
    private val channel = NetworkRegistry.newSimpleChannel(
        XMMP.loc("waypoints"), { VERSION },
        NetworkRegistry.acceptMissingOr(VERSION), NetworkRegistry.acceptMissingOr(VERSION),
    )

    enum class Action { SUBSCRIBE, ADD, UPDATE, DELETE }

    data class Request(
        val action: Action,
        val ticket: Int = 0,
        val id: UUID? = null,
        val revision: Long = 0,
        val markers: List<WaypointStore.Marker> = emptyList(),
    )

    data class Snapshot(
        val worldId: UUID?,
        val ticket: Int,
        val result: WaypointStore.Result,
        val entries: List<WaypointStore.Entry>,
    )

    private class World {
        val nextRequest = mutableMapOf<UUID, Long>()
        var store: WaypointStore? = null
        var nextOpenAttempt = 0L
    }

    private val worlds = mutableMapOf<MinecraftServer, World>()

    fun initialize() {
        channel.messageBuilder(Request::class.java, 0, NetworkDirection.PLAY_TO_SERVER)
            .encoder(::encodeRequest).decoder(::decodeRequest)
            .consumerMainThread { request, context -> context.get().sender?.let { handle(it, request) } }
            .add()
        channel.messageBuilder(Snapshot::class.java, 1, NetworkDirection.PLAY_TO_CLIENT)
            .encoder(::encodeSnapshot).decoder(::decodeSnapshot)
            .consumerMainThread { snapshot, context ->
                val connection = context.get().networkManager
                DistExecutor.unsafeRunWhenOn(Dist.CLIENT) { Runnable { WaypointClient.receive(connection, snapshot) } }
            }.add()
        MinecraftForge.EVENT_BUS.addListener<ServerStoppedEvent> { worlds.remove(it.server) }
        MinecraftForge.EVENT_BUS.addListener<PlayerEvent.PlayerLoggedOutEvent> {
            val player = it.entity as? ServerPlayer ?: return@addListener
            worlds[player.server]?.nextRequest?.remove(player.uuid)
        }
    }

    fun available(connection: Connection) = channel.isRemotePresent(connection)

    fun send(request: Request) = channel.sendToServer(request)

    private fun handle(player: ServerPlayer, request: Request) {
        val server = player.server
        if (server.playerList.getPlayer(player.uuid) !== player) return

        val world = worlds.getOrPut(server, ::World)
        val now = server.overworld().gameTime
        if (now < (world.nextRequest[player.uuid] ?: 0L)) return
        world.nextRequest[player.uuid] = now + 4

        if (world.store == null && now >= world.nextOpenAttempt) {
            try {
                world.store = WaypointStore.open(server.getWorldPath(storePath))
            } catch (failure: IOException) {
                world.nextOpenAttempt = now + 100
                XMMP.LOGGER.error("Cannot open shared waypoint store", failure)
            }
        }
        val store = world.store
        if (store == null) {
            reply(player, Snapshot(null, request.ticket, WaypointStore.Result.SAVE_FAILED, emptyList()))
            return
        }

        val result = try {
            if (request.markers.any { !validLocation(server, it) }) WaypointStore.Result.INVALID
            else when (request.action) {
                Action.SUBSCRIBE -> WaypointStore.Result.OK
                Action.ADD -> store.add(player.uuid, player.gameProfile.name, request.markers)
                Action.UPDATE, Action.DELETE -> store.change(
                    player.uuid, player.gameProfile.name, checkNotNull(request.id), request.revision,
                    request.markers.firstOrNull(),
                )
            }
        } catch (failure: IOException) {
            XMMP.LOGGER.error("Cannot update shared waypoint store", failure)
            WaypointStore.Result.SAVE_FAILED
        }

        val snapshot = Snapshot(store.worldId, request.ticket, result, store.snapshot())
        reply(player, snapshot)
        if (request.action != Action.SUBSCRIBE && result == WaypointStore.Result.OK) {
            val update = snapshot.copy(ticket = 0)
            for (recipient in server.playerList.players) {
                if (recipient !== player && recipient.uuid in world.nextRequest) reply(recipient, update)
            }
        }
    }

    private fun validLocation(server: MinecraftServer, marker: WaypointStore.Marker): Boolean {
        val dimension = ResourceLocation.tryParse(marker.dimension) ?: return false
        if (dimension.toString() != marker.dimension) return false
        val level = server.allLevels.firstOrNull { it.dimension().location() == dimension } ?: return false
        return marker.y in level.minBuildHeight until level.maxBuildHeight
    }

    private fun reply(player: ServerPlayer, snapshot: Snapshot) {
        if (available(player.connection.connection)) channel.send(PacketDistributor.PLAYER.with { player }, snapshot)
    }

    private fun encodeRequest(request: Request, out: FriendlyByteBuf) {
        out.writeEnum(request.action)
        out.writeVarInt(request.ticket)
        if (request.action == Action.UPDATE || request.action == Action.DELETE) {
            out.writeUUID(checkNotNull(request.id))
            out.writeLong(request.revision)
        }
        if (request.action == Action.ADD) out.writeVarInt(request.markers.size)
        request.markers.forEach { out.writeMarker(it) }
    }

    private fun decodeRequest(input: FriendlyByteBuf): Request {
        require(input.readableBytes() <= 24 * 1024)
        val action = input.readEnum(Action::class.java)
        val ticket = input.readVarInt()
        require(ticket >= 0 && (action == Action.SUBSCRIBE) == (ticket == 0))
        val existing = action == Action.UPDATE || action == Action.DELETE
        val id = if (existing) input.readUUID() else null
        val revision = if (existing) input.readLong() else 0L
        val count = when (action) {
            Action.ADD -> input.readVarInt().also { require(it in 1..WaypointStore.MAX_IMPORT) }
            Action.UPDATE -> 1
            else -> 0
        }
        val markers = List(count) { input.readMarker() }
        require(!input.isReadable)
        return Request(action, ticket, id, revision, markers)
    }

    private fun encodeSnapshot(snapshot: Snapshot, out: FriendlyByteBuf) {
        out.writeBoolean(snapshot.worldId != null)
        snapshot.worldId?.let(out::writeUUID)
        out.writeVarInt(snapshot.ticket)
        out.writeEnum(snapshot.result)
        out.writeVarInt(snapshot.entries.size)
        for ((id, owner, name, revision, marker) in snapshot.entries) {
            out.writeUUID(id)
            out.writeUUID(owner)
            out.writeUtf(name, 16)
            out.writeLong(revision)
            out.writeMarker(marker)
        }
    }

    private fun decodeSnapshot(input: FriendlyByteBuf): Snapshot {
        require(input.readableBytes() <= 128 * 1024)
        val worldId = if (input.readBoolean()) input.readUUID() else null
        val ticket = input.readVarInt()
        val result = input.readEnum(WaypointStore.Result::class.java)
        val count = input.readVarInt()
        require(count in 0..WaypointStore.MAX_WAYPOINTS)
        val entries = List(count) {
            WaypointStore.Entry(input.readUUID(), input.readUUID(), input.readUtf(16), input.readLong(), input.readMarker())
        }
        require(!input.isReadable)
        return Snapshot(worldId, ticket, result, entries)
    }

    private fun FriendlyByteBuf.readMarker() = WaypointStore.Marker(
        readUtf(128), readInt(), readInt(), readInt(),
        readUtf(WaypointStore.MAX_LABEL), readUtf(WaypointStore.MAX_ICON), readUnsignedByte().toInt(),
    )

    private fun FriendlyByteBuf.writeMarker(marker: WaypointStore.Marker) {
        writeUtf(marker.dimension, 128)
        writeInt(marker.x)
        writeInt(marker.y)
        writeInt(marker.z)
        writeUtf(marker.label, WaypointStore.MAX_LABEL)
        writeUtf(marker.icon, WaypointStore.MAX_ICON)
        writeByte(marker.color)
    }
}
