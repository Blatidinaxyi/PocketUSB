package io.pocketusb.app

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

internal fun formatDriveBytes(context: Context, bytes: Long): String = when {
    bytes >= (1L shl 30) -> context.getString(R.string.gib_value, bytes.toDouble() / (1L shl 30))
    bytes >= (1L shl 20) -> context.getString(R.string.mib_value, bytes.toDouble() / (1L shl 20))
    bytes >= 1024 -> context.getString(R.string.kib_value, bytes / 1024.0)
    else -> context.getString(R.string.bytes_value, bytes)
}

internal inline fun TextView.onText(crossinline change: (String) -> Unit) {
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = change(s.toString())
        override fun afterTextChanged(s: Editable?) = Unit
    })
}

internal class DriveScreens(private val ui: PocketUI) {
    private fun getString(id: Int, vararg args: Any) = ui.activity.getString(id, *args)
    private fun formatBytes(bytes: Long) = formatDriveBytes(ui.activity, bytes)

    enum class CreateKind { REGULAR, VENTOY, WINDOWS, RAW, AUTO, OPTICAL }

    data class CreateForm(
        val kind: CreateKind,
        var name: String,
        var size: String = if (kind == CreateKind.WINDOWS) "" else "8",
        var iso: ImageBridge.Pick? = null,
    )

    fun create(
        root: LinearLayout, form: CreateForm, available: Long?, library: () -> Unit,
        chooseIso: () -> Unit, chooseMethod: () -> Unit, emptyVentoy: () -> Unit, submit: () -> Unit,
    ) = with(ui) {
        val windows = form.kind == CreateKind.WINDOWS
        val ventoy = form.kind == CreateKind.VENTOY
        val regular = form.kind == CreateKind.REGULAR
        val image = form.iso
        title(root, getString(if (regular) R.string.new_usb_drive else R.string.bootable_drive),
            getString(if (regular) R.string.regular_create_summary else R.string.bootable_drive_summary))
        if (!regular) {
            add(root, choice(image?.name ?: getString(R.string.choose_img_or_iso),
                image?.size?.let(::formatBytes) ?: getString(R.string.boot_pick_summary),
                R.drawable.pu_disc, action = chooseIso), 16)
            if (image != null || ventoy) {
                val method = panel(root)
                add(method, label(getString(methodLabel(form.kind)), 16, ink, true))
                val details = when (form.kind) {
                    CreateKind.WINDOWS -> R.string.windows_summary
                    CreateKind.VENTOY -> R.string.boot_method_ventoy_details
                    CreateKind.RAW -> R.string.linux_raw_summary
                    CreateKind.OPTICAL -> R.string.boot_optical_details
                    else -> R.string.boot_unknown
                }
                add(method, label(getString(details), 14, muted), 6)
                add(method, button(getString(R.string.boot_method), PocketUI.Kind.PLAIN, chooseMethod), 6)
            } else {
                add(root, button(getString(R.string.boot_empty_ventoy), PocketUI.Kind.PLAIN, emptyVentoy), 6)
            }
            if (form.kind == CreateKind.AUTO || form.kind == CreateKind.OPTICAL) {
                if (form.kind == CreateKind.OPTICAL && image != null)
                    add(root, button(getString(R.string.boot_optical_open), PocketUI.Kind.PRIMARY, submit), 18)
                return@with
            }
        }
        val fields = panel(root, 20)
        add(fields, label(getString(R.string.drive_name), 14, ink, true))
        val name = field(form.name, getString(R.string.drive_name_example), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        name.onText { form.name = it }
        add(fields, name, 8)
        if (regular || windows || ventoy) {
            add(fields, label(getString(R.string.drive_size), 14, ink, true), 18)
            val size = field(form.size, getString(if (windows) R.string.windows_auto_size else R.string.size_range),
                InputType.TYPE_CLASS_NUMBER)
            add(fields, size, 8)
            val presets = row()
            val sizes = when (form.kind) {
                CreateKind.REGULAR -> listOf("2", "4", "8", "16")
                CreateKind.VENTOY -> listOf("8", "16", "32", "64")
                CreateKind.WINDOWS -> listOf("", "8", "16", "32")
                else -> emptyList()
            }
            val radio = sizes.map { gib ->
                val label = gib.ifEmpty { getString(R.string.windows_auto) }
                button(label, PocketUI.Kind.TONAL) { size.setText(gib) }.also {
                    weight(presets, it, if (presets.childCount == 0) 0 else 6)
                }
            }
            fun updateChoice(value: String) {
                radio.forEachIndexed { index, chip ->
                    val selected = sizes[index] == value
                    chip.isSelected = selected
                    chip.setTextColor(if (selected) onAccent else accent)
                    setSurface(chip, if (selected) accent else soft, 12, clickable = true)
                }
            }
            updateChoice(form.size)
            size.onText { form.size = it; updateChoice(it) }
            add(fields, presets, 8)
        }
        available?.let { add(fields, label(getString(R.string.phone_free_value, formatBytes(it)), 13, muted), 12) }

        if (windows) help(root, getString(R.string.windows_layout), getString(R.string.windows_space_hint))
        if (ventoy) help(root, getString(R.string.ventoy_and_iso), getString(R.string.ventoy_explanation))
        if (regular) help(root, getString(R.string.fat32_format), getString(R.string.fat32_explanation))
        val action = if (regular) R.string.create_drive else R.string.boot_create
        add(root, button(getString(action), PocketUI.Kind.PRIMARY, submit), 18)
        add(root, button(getString(R.string.already_have_image), PocketUI.Kind.PLAIN, library), 6)
    }

    fun methodLabel(kind: CreateKind): Int = when (kind) {
        CreateKind.REGULAR -> R.string.regular_drive
        CreateKind.AUTO -> R.string.boot_unknown_title
        CreateKind.WINDOWS -> R.string.windows_usb
        CreateKind.VENTOY -> R.string.bootable_ventoy
        CreateKind.RAW -> R.string.linux_raw_usb
        CreateKind.OPTICAL -> R.string.boot_optical
    }

    fun stats(root: LinearLayout, content: ImageBridge.Contents) = with(ui) {
        val card = panel(root, 18)
        val top = row()
        weight(top, label(getString(R.string.free), 14, muted))
        top.addView(label(content.format, 12, accent, true))
        add(card, top)
        add(card, label(formatBytes(content.free), 27, ink, true), 6)
        meter(card, content.free, content.total)
        add(card, label(getString(R.string.used_of_total, formatBytes((content.total - content.free).coerceAtLeast(0)), formatBytes(content.total)), 13, muted), 10)
    }

    fun modePicker(file: File, raw: Boolean, callback: (String) -> Unit) = with(ui) {
        val iso = file.extension.equals("iso", true)
        showSheet(getString(R.string.usb_connection)) { dialog, sheet ->
            add(sheet, label(file.name, 14, muted))
            if (!iso && !raw) mode(sheet, getString(R.string.read_write), getString(R.string.usb_rw_summary),
                getString(R.string.usb_rw_details), R.drawable.pu_drive) {
                dialog.dismiss()
                callback("disk-rw")
            }
            mode(sheet, getString(R.string.read_only), getString(R.string.usb_ro_summary),
                getString(R.string.usb_ro_details), R.drawable.pu_read_only) {
                dialog.dismiss()
                callback("disk-ro")
            }
            if (!raw) mode(sheet, "CD-ROM", getString(R.string.cdrom_summary),
                getString(R.string.cdrom_details), R.drawable.pu_disc) {
                dialog.dismiss()
                callback("cdrom")
            }
        }
    }

    private fun mode(parent: LinearLayout, title: String, summary: String, details: String, symbol: Int, action: () -> Unit) = with(ui) {
        val line = row()
        weight(line, item(title, summary, symbol, action))
        line.addView(helpAction(title, details))
        divider(parent, 8)
        add(parent, line, 7)
    }

    fun fileInfo(root: LinearLayout, file: File, active: Boolean, checksum: () -> Unit) = with(ui) {
        val box = panel(root, 18)
        add(box, label(getString(R.string.image_file), 15, ink, true))
        add(box, label(file.path, 13, muted).apply { setTextIsSelectable(true) }, 8)
        runCatching { android.system.Os.stat(file.path).st_blocks * 512L }.getOrNull()?.let { used ->
            add(box, label(getString(R.string.disk_usage, formatBytes(used)), 13, muted), 6)
        }
        help(box, "SHA-256", getString(R.string.sha256_explanation))
        if (!active) add(box, button(getString(R.string.calculate_sha256), PocketUI.Kind.PLAIN, checksum), 2, -2)
    }
}
