package dev.alinco8.xmmp.platform.forge.waypoint

import java.io.IOException
import java.util.UUID
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.ConfirmScreen
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

internal class WaypointScreen : Screen(Component.literal("XMMP Waypoints")) {
    private var personal = false
    private var page = 0
    private var selected: UUID? = null
    private var publicEntries = emptyList<WaypointStore.Entry>()
    private var personalEntries = emptyList<XaeroWaypoints.Personal>()
    private var wasBusy = false
    private var wasSynced = false

    override fun init() {
        clearWidgets()
        val player = minecraft?.player ?: return
        wasBusy = WaypointClient.busy
        wasSynced = WaypointClient.synced
        publicEntries = WaypointClient.entries

        val contentWidth = minOf(384, width - 16)
        val left = (width - contentWidth) / 2
        val half = (contentWidth - 4) / 2
        button(if (personal) "Show Public" else "Show Private", left, 24, half) {
            personal = !personal
            page = 0
            init()
        }
        button("New Waypoint", left + half + 4, 24, half) {
            val marker = WaypointStore.Marker(
                player.level().dimension().location().toString(),
                player.blockX, player.blockY, player.blockZ, "Waypoint", "W", 0,
            )
            openEditor(marker)
        }

        if (personal) personalEntries = WaypointClient.xaero.personal(player.level().dimension())
        val count = if (personal) personalEntries.size else publicEntries.size
        val rows = maxOf(1, (height - 111) / 22)
        val lastPage = maxOf(0, (count - 1) / rows)
        page = minOf(page, lastPage)

        for (index in page * rows until minOf((page + 1) * rows, count)) {
            val y = 48 + (index % rows) * 22
            val actionX = left + contentWidth - 60
            if (personal) {
                val local = personalEntries[index]
                val label = "${local.marker.label}  ${local.marker.coordinates()}"
                button(label, left, y, contentWidth - 64) { openEditor(local.marker, local = local) }
                    .active = wasSynced && !wasBusy
                button("Share", actionX, y, 60) { openEditor(local.marker, local = local) }
                    .active = wasSynced && !wasBusy
            } else {
                val entry = publicEntries[index]
                val owner = player.uuid == entry.owner
                val suffix = entry.ownerSuffix(player.uuid)
                val rowWidth = contentWidth - 64
                val nameWidth = (rowWidth - 8 - font.width(suffix)).coerceAtLeast(0)
                val name = font.plainSubstrByWidth(entry.marker.label, nameWidth)
                val coordinates = entry.marker.coordinates()
                val row = button("$name$suffix  $coordinates", left, y, rowWidth) {
                    if (owner) openEditor(entry.marker, shared = entry)
                    else selected = entry.id
                }
                row.tooltip = Tooltip.create(Component.literal("${entry.marker.label}$suffix  $coordinates"))
                row.active = !owner || !wasBusy
                if (owner) {
                    button("Edit", actionX, y, 60) { openEditor(entry.marker, shared = entry) }.active = !wasBusy
                } else {
                    button(if (WaypointClient.hidden(entry.id)) "Show" else "Hide", actionX, y, 60) {
                        selected = entry.id
                        WaypointClient.toggleHidden(entry.id)
                        init()
                    }
                }
            }
        }

        val footer = height - 52
        button("Previous", left, footer, 72) { page--; init() }.active = page > 0
        button("Next", left + 76, footer, 54) { page++; init() }.active = page < lastPage
        if (personal) {
            button("Share Set", left + 134, footer, 68, ::confirmImport).active =
                wasSynced && !wasBusy && personalEntries.size in 1..WaypointStore.MAX_IMPORT
        }
        button("Done", left + contentWidth - 60, footer, 60, ::onClose)
    }

    private fun button(label: String, x: Int, y: Int, width: Int, click: () -> Unit): Button =
        addRenderableWidget(Button.builder(Component.literal(font.plainSubstrByWidth(label, width - 8))) {
            click()
        }.bounds(x, y, width, 20).build())

    private fun openEditor(
        marker: WaypointStore.Marker,
        shared: WaypointStore.Entry? = null,
        local: XaeroWaypoints.Personal? = null,
    ) {
        minecraft?.setScreen(Editor(this, marker, shared, local))
    }

    private fun confirmImport() {
        val markers = personalEntries.map { it.marker }
        minecraft?.setScreen(ConfirmScreen({ confirmed ->
            minecraft?.setScreen(this)
            if (confirmed) WaypointClient.send(WaypointNetwork.Action.ADD, markers = markers)
        }, Component.literal("Share the active Xaero set?"),
            Component.literal("${markers.size} waypoints will become Public copies. The originals stay Private."),
        ))
    }

    override fun tick() {
        if (minecraft?.player == null) {
            onClose()
            return
        }
        if (publicEntries !== WaypointClient.entries || wasBusy != WaypointClient.busy || wasSynced != WaypointClient.synced) init()
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        renderBackground(graphics)
        graphics.drawCenteredString(font, title, width / 2, 9, 0xffffff)
        super.render(graphics, mouseX, mouseY, partialTick)
        val entry = publicEntries.find { it.id == selected }
        val status = WaypointClient.status.ifEmpty {
            when {
                !WaypointClient.synced -> "Public sync is unavailable in this world."
                personal && personalEntries.size > WaypointStore.MAX_IMPORT -> "This set is too large. Share waypoints individually."
                personal -> "Private waypoints in the active Xaero set."
                publicEntries.isEmpty() -> "No public waypoints yet."
                entry != null -> "${entry.ownerName} · ${entry.marker.dimension} · ${entry.marker.coordinates()}"
                else -> ""
            }
        }
        graphics.drawCenteredString(font, font.plainSubstrByWidth(status, width - 12), width / 2, height - 23, 0xffffff)
    }

    override fun isPauseScreen() = false

    private fun WaypointStore.Marker.coordinates() = "$x, $y, $z"

    private class Editor(
        private val parent: WaypointScreen,
        private val original: WaypointStore.Marker,
        private val shared: WaypointStore.Entry?,
        private val local: XaeroWaypoints.Personal?,
    ) : Screen(Component.literal(when {
        shared != null -> "Edit Waypoint"
        local != null -> "Share Waypoint"
        else -> "New Waypoint"
    })) {
        private var sharing = WaypointClient.synced
        private var error = ""
        private val colorCaption = "Color (0–${WaypointStore.MAX_COLOR})"
        private val fields = linkedMapOf<String, EditBox>()
        private lateinit var saveButton: Button

        override fun init() {
            val span = minOf(308, width - 16)
            val left = (width - span) / 2
            val top = top()
            val third = (span - 8) / 3
            field("Name", left, top + 14, span, WaypointStore.MAX_LABEL, original.label)
            field("X", left, top + 50, third, 10, original.x.toString())
            field("Y", left + third + 4, top + 50, third, 10, original.y.toString())
            field("Z", left + 2 * (third + 4), top + 50, third, 10, original.z.toString())
            field("Icon", left, top + 85, third, WaypointStore.MAX_ICON, original.icon)
            field(colorCaption, left + third + 4, top + 85, third, 2, original.color.toString())
            addRenderableWidget(Button.builder(visibility()) {
                sharing = !sharing
                it.message = visibility()
            }.bounds(left, top + 112, span, 20).build()).active = WaypointClient.synced && local == null

            saveButton = addRenderableWidget(Button.builder(Component.literal(if (local == null) "Save" else "Publish")) {
                save()
            }.bounds(left, top + 136, third, 20).build())

            if (shared != null) {
                addRenderableWidget(Button.builder(Component.literal("Delete")) {
                    minecraft?.setScreen(ConfirmScreen({ confirmed ->
                        minecraft?.setScreen(this)
                        if (confirmed && WaypointClient.send(WaypointNetwork.Action.DELETE, shared)) onClose()
                    }, Component.literal("Delete public waypoint?"), Component.literal(shared.marker.label)))
                }.bounds(left + third + 4, top + 136, third, 20).build())
            }
            addRenderableWidget(Button.builder(Component.literal("Cancel")) { onClose() }
                .bounds(left + 2 * (third + 4), top + 136, third, 20).build())
        }

        private fun top() = maxOf(22, (height - 194) / 2)

        private fun field(name: String, x: Int, y: Int, width: Int, max: Int, initial: String) {
            val value = fields[name]?.value ?: initial
            val box = EditBox(font, x, y, width, 20, Component.literal(name))
            box.setMaxLength(max)
            box.value = value
            fields[name] = addRenderableWidget(box)
        }

        private fun value(name: String) = fields.getValue(name).value.trim()

        private fun visibility() = Component.literal(if (sharing) "Visibility: Public" else "Visibility: Private")

        private fun save() {
            val marker = try {
                WaypointStore.Marker(
                    original.dimension, value("X").toInt(), value("Y").toInt(), value("Z").toInt(),
                    value("Name"), value("Icon"), value(colorCaption).toInt(),
                )
            } catch (_: IllegalArgumentException) {
                error = "Enter a name, icon, valid coordinates and a color from 0 to ${WaypointStore.MAX_COLOR}."
                return
            }
            if (sharing) {
                val action = if (shared == null) WaypointNetwork.Action.ADD else WaypointNetwork.Action.UPDATE
                if (!WaypointClient.send(action, shared, listOf(marker), local?.let { { removeOriginal(it) } })) {
                    error = "Public sync is unavailable or still processing a previous change."
                    return
                }
            } else {
                if (shared != null && (!WaypointClient.synced || WaypointClient.busy)) {
                    error = "Wait until public sync is ready."
                    return
                }
                try {
                    WaypointClient.xaero.savePrivate(marker)
                } catch (failure: IOException) {
                    WaypointClient.error("Could not save the Private waypoint.", failure)
                    error = "Open Xaero’s map in that dimension and try again."
                    return
                }
                if (shared != null && !WaypointClient.send(WaypointNetwork.Action.DELETE, shared)) {
                    error = "Saved privately. The Public waypoint still exists."
                    return
                }
            }
            onClose()
        }

        private fun removeOriginal(original: XaeroWaypoints.Personal) {
            try {
                WaypointClient.xaero.removePrivate(original)
            } catch (failure: IOException) {
                WaypointClient.error("Published. The original Private waypoint could not be removed.", failure)
            }
        }

        override fun tick() {
            if (minecraft?.player == null) {
                minecraft?.setScreen(null)
                return
            }
            saveButton.active = !sharing && shared == null || WaypointClient.synced && !WaypointClient.busy
        }

        override fun onClose() {
            minecraft?.setScreen(parent)
        }

        override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
            renderBackground(graphics)
            val top = top()
            graphics.drawCenteredString(font, title, width / 2, top - 14, 0xffffff)
            for ((caption, box) in fields) graphics.drawString(font, caption, box.x, box.y - 10, 0xffffff)
            super.render(graphics, mouseX, mouseY, partialTick)
            val text = font.plainSubstrByWidth(error.ifEmpty { original.dimension }, width - 12)
            graphics.drawCenteredString(font, text, width / 2, top + 163, if (error.isEmpty()) 0xffffff else 0xff9090)
        }

        override fun isPauseScreen() = false
    }
}
