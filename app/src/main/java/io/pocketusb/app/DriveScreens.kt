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

    data class CreateForm(
        val ventoy: Boolean,
        var name: String,
        var size: String = "8",
        var iso: ImageBridge.Pick? = null,
    )

    fun create(
        root: LinearLayout, form: CreateForm, available: Long?, library: () -> Unit,
        chooseIso: () -> Unit, submit: () -> Unit,
    ) = with(ui) {
        val type = if (form.ventoy) getString(R.string.bootable_drive) else getString(R.string.new_usb_drive)
        title(root, type, if (form.ventoy) getString(R.string.ventoy_create_summary)
            else getString(R.string.regular_create_summary))
        val fields = panel(root, 20)
        add(fields, label(getString(R.string.drive_name), 14, ink, true))
        val name = field(form.name, getString(R.string.drive_name_example), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        name.onText { form.name = it }
        add(fields, name, 8)
        add(fields, label(getString(R.string.drive_size), 14, ink, true), 18)
        val size = field(form.size, getString(R.string.size_range), InputType.TYPE_CLASS_NUMBER)
        add(fields, size, 8)
        val presets = row()
        val radio = (if (form.ventoy) listOf(8, 16, 32, 64) else listOf(2, 4, 8, 16)).map { gb ->
            button("$gb", PocketUI.Kind.TONAL) { size.setText(gb.toString()) }.also { weight(presets, it, if (presets.childCount == 0) 0 else 6) }
        }
        fun updateChoice(value: String) {
            radio.forEach { chip ->
                val selected = chip.text.toString() == value
                chip.isSelected = selected
                chip.setTextColor(if (selected) onAccent else accent)
                setSurface(chip, if (selected) accent else soft, 12, clickable = true)
            }
        }
        updateChoice(form.size)
        size.onText { form.size = it; updateChoice(it) }
        add(fields, presets, 8)
        available?.let { add(fields, label(getString(R.string.phone_free_value, formatBytes(it)), 13, muted), 12) }

        if (form.ventoy) {
            help(root, getString(R.string.ventoy_and_iso), getString(R.string.ventoy_explanation))
            val iso = form.iso
            add(root, choice(if (iso == null) getString(R.string.choose_iso) else iso.name,
                iso?.size?.let(::formatBytes) ?: getString(R.string.can_add_later), R.drawable.pu_disc, action = chooseIso), 8)
            add(root, label(getString(R.string.exfat_summary), 13, muted), 12)
        } else {
            help(root, getString(R.string.fat32_format), getString(R.string.fat32_explanation))
        }
        add(root, button(if (form.ventoy) getString(R.string.prepare_ventoy) else getString(R.string.create_drive), PocketUI.Kind.PRIMARY, submit), 18)
        add(root, button(getString(R.string.already_have_image), PocketUI.Kind.PLAIN, library), 6)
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

    fun modePicker(file: File, callback: (String) -> Unit) = with(ui) {
        val iso = file.extension.equals("iso", true)
        showSheet(getString(R.string.usb_connection)) { dialog, sheet ->
            add(sheet, label(file.name, 14, muted))
            if (!iso) mode(sheet, getString(R.string.read_write), getString(R.string.usb_rw_summary),
                getString(R.string.usb_rw_details)) {
                dialog.dismiss()
                callback("disk-rw")
            }
            mode(sheet, getString(R.string.read_only), getString(R.string.usb_ro_summary),
                getString(R.string.usb_ro_details)) {
                dialog.dismiss()
                callback("disk-ro")
            }
            mode(sheet, "CD-ROM", getString(R.string.cdrom_summary),
                getString(R.string.cdrom_details)) {
                dialog.dismiss()
                callback("cdrom")
            }
        }
    }

    private fun mode(parent: LinearLayout, title: String, summary: String, details: String, action: () -> Unit) = with(ui) {
        val line = row()
        weight(line, item(title, summary, R.drawable.pu_usb, action))
        line.addView(helpAction(title, details))
        divider(parent, 8)
        add(parent, line, 7)
    }

    fun fileInfo(root: LinearLayout, file: File, active: Boolean, checksum: () -> Unit) = with(ui) {
        val box = panel(root, 18)
        add(box, label(getString(R.string.image_file), 15, ink, true))
        add(box, label(file.path, 13, muted).apply { setTextIsSelectable(true) }, 8)
        help(box, "SHA-256", getString(R.string.sha256_explanation))
        if (!active) add(box, button(getString(R.string.calculate_sha256), PocketUI.Kind.PLAIN, checksum), 2, -2)
    }
}
