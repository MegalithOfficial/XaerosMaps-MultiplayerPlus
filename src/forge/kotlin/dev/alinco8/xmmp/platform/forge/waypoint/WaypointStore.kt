package dev.alinco8.xmmp.platform.forge.waypoint

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.math.abs

internal class WaypointStore private constructor(private val file: Path, val worldId: UUID) {
    data class Marker(
        val dimension: String,
        val x: Int,
        val y: Int,
        val z: Int,
        val label: String,
        val icon: String,
        val color: Int,
    ) {
        init {
            require(dimension.length in 1..128 && abs(x.toLong()) <= 30_000_000 && abs(z.toLong()) <= 30_000_000)
            require(validText(label, MAX_LABEL) && validText(icon, MAX_ICON) && color in 0..MAX_COLOR)
        }
    }

    data class Entry(val id: UUID, val owner: UUID, val ownerName: String, val revision: Long, val marker: Marker) {
        fun ownerSuffix(viewer: UUID) = if (owner == viewer) " (Yours)" else " ($ownerName)"
    }

    enum class Result { OK, MISSING, NOT_OWNER, STALE, FULL, INVALID, SAVE_FAILED }

    private val entries = linkedMapOf<UUID, Entry>()

    fun snapshot() = entries.values.toList()

    fun add(owner: UUID, name: String, markers: List<Marker>): Result {
        if (markers.size !in 1..MAX_IMPORT || !validText(name, 16)) return Result.INVALID
        if (markers.size > MAX_WAYPOINTS - entries.size) return Result.FULL
        val updated = LinkedHashMap(entries)
        for (marker in markers) {
            val id = UUID.randomUUID()
            updated[id] = Entry(id, owner, name, 1, marker)
        }
        return commit(updated)
    }

    fun change(owner: UUID, name: String, id: UUID, revision: Long, marker: Marker?): Result {
        val current = entries[id] ?: return Result.MISSING
        if (current.owner != owner) return Result.NOT_OWNER
        if (current.revision != revision) return Result.STALE
        val updated = LinkedHashMap(entries)
        if (marker == null) {
            updated.remove(id)
        } else {
            if (!validText(name, 16) || revision == Long.MAX_VALUE) return Result.INVALID
            updated[id] = current.copy(ownerName = name, revision = revision + 1, marker = marker)
        }
        return commit(updated)
    }

    private fun commit(updated: Map<UUID, Entry>): Result {
        write(updated)
        entries.clear()
        entries.putAll(updated)
        return Result.OK
    }

    private fun write(updated: Map<UUID, Entry>) = writeAtomically(file) { staging ->
        DataOutputStream(Files.newOutputStream(staging)).use { output ->
            output.writeInt(FILE_VERSION)
            output.writeUuid(worldId)
            output.writeInt(updated.size)
            for ((id, owner, name, revision, marker) in updated.values) {
                output.writeUuid(id)
                output.writeUuid(owner)
                output.writeUTF(name)
                output.writeLong(revision)
                output.writeUTF(marker.dimension)
                output.writeInt(marker.x)
                output.writeInt(marker.y)
                output.writeInt(marker.z)
                output.writeUTF(marker.label)
                output.writeUTF(marker.icon)
                output.writeByte(marker.color)
            }
        }
    }

    companion object {
        const val MAX_WAYPOINTS = 128
        const val MAX_IMPORT = 32
        const val MAX_LABEL = 64
        const val MAX_ICON = 3
        const val MAX_COLOR = 20
        private const val FILE_VERSION = 1
        private const val MAX_FILE_BYTES = 512L * 1024

        fun open(file: Path): WaypointStore {
            if (Files.notExists(file)) {
                return WaypointStore(file, UUID.randomUUID()).also { it.write(emptyMap()) }
            }
            if (Files.size(file) > MAX_FILE_BYTES) throw IOException("Shared waypoint store exceeds the size limit")
            try {
                return DataInputStream(Files.newInputStream(file)).use { input ->
                    if (input.readInt() != FILE_VERSION) throw IOException("Unsupported shared waypoint store version")
                    val store = WaypointStore(file, input.readUuid())
                    val count = input.readInt()
                    require(count in 0..MAX_WAYPOINTS)
                    repeat(count) {
                        val id = input.readUuid()
                        val owner = input.readUuid()
                        val name = input.readUTF()
                        val revision = input.readLong()
                        require(validText(name, 16) && revision > 0 && id !in store.entries)
                        val marker = Marker(
                            input.readUTF(), input.readInt(), input.readInt(), input.readInt(),
                            input.readUTF(), input.readUTF(), input.readUnsignedByte(),
                        )
                        store.entries[id] = Entry(id, owner, name, revision, marker)
                    }
                    require(input.read() == -1)
                    store
                }
            } catch (failure: IllegalArgumentException) {
                throw IOException("Invalid shared waypoint store", failure)
            }
        }

        private fun validText(value: String, limit: Int) =
            value.isNotBlank() && value.length <= limit && value.none {
                it.isISOControl() || it.category == CharCategory.FORMAT || it == '§'
            }

        private fun DataInputStream.readUuid() = UUID(readLong(), readLong())

        private fun DataOutputStream.writeUuid(id: UUID) {
            writeLong(id.mostSignificantBits)
            writeLong(id.leastSignificantBits)
        }
    }
}

internal fun writeAtomically(file: Path, write: (Path) -> Unit) {
    Files.createDirectories(file.parent)
    val staging = Files.createTempFile(file.parent, "waypoints-", ".tmp")
    try {
        write(staging)
        Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(staging)
    }
}
