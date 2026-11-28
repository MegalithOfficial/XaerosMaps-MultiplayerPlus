package dev.alinco8.xmmp.platform.forge.waypoint

import dev.alinco8.xmmp.XMMP
import java.io.IOException
import java.util.UUID
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.level.Level
import net.minecraftforge.fml.ModList
import xaero.common.minimap.waypoints.Waypoint
import xaero.hud.minimap.BuiltInHudModules
import xaero.hud.minimap.module.MinimapSession
import xaero.hud.minimap.waypoint.WaypointColor
import xaero.hud.minimap.waypoint.WaypointPurpose
import xaero.hud.minimap.waypoint.set.WaypointSet
import xaero.hud.minimap.world.MinimapWorld
import xaero.hud.minimap.world.container.MinimapWorldRootContainer
import xaero.map.mods.SupportMods

internal class XaeroWaypoints {
    private val origin = XMMP.loc("waypoints")
    private var renderedRoot: MinimapWorldRootContainer? = null
    private val session: MinimapSession? get() = BuiltInHudModules.MINIMAP.currentSession
    private val worldMapLoaded = ModList.get().isLoaded("xaeroworldmap")

    data class Personal(
        val session: MinimapSession,
        val world: MinimapWorld,
        val set: WaypointSet,
        val waypoint: Waypoint,
        val marker: WaypointStore.Marker,
    )

    fun render(entries: List<WaypointStore.Entry>, hidden: Set<UUID>, viewer: UUID): Boolean {
        val session = session
        val root = session?.worldManager?.autoRootContainer
        clear()
        renderedRoot = root
        if (session == null || root == null) return false

        for (entry in entries) {
            if (entry.id in hidden) continue
            val id = ResourceLocation.tryParse(entry.marker.dimension) ?: continue
            val dimension = ResourceKey.create(Registries.DIMENSION, id)
            val path = root.path.resolve(session.dimensionHelper.getDimensionDirectoryName(dimension))
            val container = root.addSubContainer(path)
            val markers = container.thirdPartyWaypointManager.get(origin)
            val label = entry.marker.label + entry.ownerSuffix(viewer)
            markers.add(entry.id.toString(), entry.marker.waypoint(label))
        }
        refreshWorldMap()
        return true
    }

    fun clear() {
        val root = renderedRoot ?: return
        for (container in root.subContainers) container.thirdPartyWaypointManager.clearOrigin(origin)
        renderedRoot = null
        refreshWorldMap()
    }

    fun changedWorld() = session?.worldManager?.autoRootContainer !== renderedRoot

    fun savePrivate(marker: WaypointStore.Marker) {
        val session = session ?: throw IOException("Xaero's waypoint session is not ready")
        val id = ResourceLocation.tryParse(marker.dimension) ?: throw IOException("Invalid waypoint dimension")
        val world = nativeWorld(session, ResourceKey.create(Registries.DIMENSION, id))
            ?: throw IOException("Xaero's waypoint world is not ready")
        val set = world.currentWaypointSet ?: throw IOException("Xaero's waypoint set is not ready")
        val waypoint = marker.waypoint(marker.label)
        set.add(waypoint)
        try {
            session.worldManagerIO.saveWorld(world)
        } catch (failure: IOException) {
            set.remove(waypoint)
            throw failure
        }
        refreshWorldMap()
    }

    fun personal(dimension: ResourceKey<Level>): List<Personal> {
        val session = session ?: return emptyList()
        val world = nativeWorld(session, dimension) ?: return emptyList()
        val set = world.currentWaypointSet ?: return emptyList()
        return set.waypoints.mapNotNull { waypoint ->
            if (waypoint.isTemporary || !waypoint.isYIncluded || waypoint.purpose != WaypointPurpose.NORMAL) {
                return@mapNotNull null
            }
            val marker = runCatching { waypoint.marker(dimension.location().toString()) }.getOrNull()
                ?: return@mapNotNull null
            Personal(session, world, set, waypoint, marker)
        }
    }

    fun removePrivate(selected: Personal) {
        if (selected.session !== session || selected.set.waypoints.none { it === selected.waypoint }
            || runCatching { selected.waypoint.marker(selected.marker.dimension) }.getOrNull() != selected.marker
        ) {
            throw IOException("The original Xaero waypoint changed")
        }
        selected.set.remove(selected.waypoint)
        try {
            selected.session.worldManagerIO.saveWorld(selected.world)
        } catch (failure: IOException) {
            selected.set.add(selected.waypoint)
            throw failure
        }
        refreshWorldMap()
    }

    private fun nativeWorld(session: MinimapSession, dimension: ResourceKey<Level>): MinimapWorld? {
        val manager = session.worldManager
        manager.currentWorld?.takeIf { it.dimId == dimension }?.let { return it }
        val root = manager.autoRootContainer ?: return null
        val node = session.worldStateUpdater.getPotentialWorldNode(dimension, false) ?: return null
        val folder = session.dimensionHelper.getDimensionDirectoryName(dimension)
        return manager.getWorld(root.path.resolve(folder).resolve(node))
    }

    private fun Waypoint.marker(dimension: String) =
        WaypointStore.Marker(dimension, x, y, z, name, initials, color)

    private fun WaypointStore.Marker.waypoint(name: String) =
        Waypoint(x, y, z, name, icon, WaypointColor.fromIndex(color), WaypointPurpose.NORMAL, false, true)

    private fun refreshWorldMap() {
        if (worldMapLoaded) SupportMods.xaeroMinimap?.requestWaypointsRefresh()
    }
}
