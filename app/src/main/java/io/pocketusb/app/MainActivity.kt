package io.pocketusb.app

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentFilter
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.LocaleList
import android.os.StatFs
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CancellationException
import io.pocketusb.app.DriveScreens.CreateKind

class MainActivity : Activity() {
    private enum class Page { HOME, LIBRARY, USB, SETTINGS, CREATE, DISK, DIAGNOSIS, WELCOME, SETUP, ABOUT }
    private data class Image(val file: File, val size: Long)
    private data class Phone(
        val root: Boolean, val online: Boolean, val devices: List<RootEngine.Device>,
        val images: List<Image>, val free: Long, val capacity: Long, val error: String?
    )
    private data class Target(
        val image: File, val directory: String, val entry: ImageBridge.Entry? = null, val backup: File? = null,
    )

    private val prefs by lazy { getSharedPreferences("images", MODE_PRIVATE) }
    private val journal by lazy { OperationJournal(getSharedPreferences("journal", MODE_PRIVATE)) }
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val abi get() = Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "armeabi-v7a" } ?: "unsupported"
    private val shared get() = Environment.getExternalStorageDirectory().canonicalFile
    private val folder get() = File(shared, "PocketUSB")
    private val ui by lazy { PocketUI(this, lightMode) }
    private val screens by lazy { DriveScreens(ui) }
    private val lightMode get() = when (prefs.getInt("theme", 0)) {
        1 -> true
        2 -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_NO
        else -> false
    }

    private enum class SetupStep { FILES, ROOT, CHECK }
    private val setupStep get() = when {
        !fileAccessAllowed() -> SetupStep.FILES
        !setupRoot -> SetupStep.ROOT
        else -> SetupStep.CHECK
    }
    private var setupRoot = false
    private var setupRootError = false
    private var setupChecks: List<RootEngine.Check>? = null
    private var displayedStep: SetupStep? = null
    private var displayedFileAccess: Boolean? = null
    private val tabs by lazy { listOf(
        Triple(Page.HOME, getString(R.string.home), R.drawable.pu_home),
        Triple(Page.LIBRARY, getString(R.string.drives), R.drawable.pu_folder),
        Triple(Page.USB, "USB", R.drawable.pu_usb),
        Triple(Page.SETTINGS, getString(R.string.settings), R.drawable.pu_settings),
    ) }

    private var page = Page.HOME
    private var origin = Page.LIBRARY
    private var diagnosisOrigin = Page.HOME
    private var phone: Phone? = null
    private var form = DriveScreens.CreateForm(CreateKind.REGULAR, "")
    private var disk: File? = null
    private var directory = "/"
    private var contents: ImageBridge.Contents? = null
    private var diskError: String? = null
    private var pending: Target? = null
    private var checks = emptyList<RootEngine.Check>()
    private var checkedAt: String? = null
    private var query = ""
    private var filter = 0
    private var bySize = false
    private var busy = false
    private var refreshing = false
    private var requestedUsb = emptyList<RootEngine.Device>()
    private var usbRecoveryAttempted = false
    private lateinit var frame: FrameLayout
    private lateinit var scroll: ScrollView
    private lateinit var nav: LinearLayout
    private lateinit var top: LinearLayout
    private lateinit var progressBox: LinearLayout
    private lateinit var progressText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var windowsSpace: TextView
    private lateinit var windowsCancel: TextView
    private var windowsActive = false
    private val windowsListener: (WindowsMediaService.Status?) -> Unit = ::showWindowsStatus
    private val scrollPositions = mutableMapOf<Page, Int>()
    private var updateScreen: (() -> Unit)? = null

    private val ticker = object : Runnable {
        override fun run() {
            if (requestedUsb.isNotEmpty() ||
                (prefs.getBoolean("autoRefresh", true) && page in listOf(Page.HOME, Page.USB, Page.LIBRARY))) refresh()
            handler.postDelayed(this, 8000)
        }
    }

    override fun attachBaseContext(base: Context) {
        val language = base.getSharedPreferences("images", Context.MODE_PRIVATE)
            .getString("language", "system")
        val locale = when (language) {
            "ru", "en" -> Locale.forLanguageTag(language)
            else -> base.resources.configuration.locales[0]
        }
        val configuration = Configuration(base.resources.configuration).apply {
            setLocales(LocaleList(locale))
        }
        super.attachBaseContext(base.createConfigurationContext(configuration))
    }

    private val displayLocale get() = resources.configuration.locales[0]
    private fun formatBytes(bytes: Long) = formatDriveBytes(this, bytes)

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(if (lightMode) android.R.style.Theme_Material_Light_NoActionBar else android.R.style.Theme_Material_NoActionBar)
        super.onCreate(savedInstanceState)
        RootEngine.engine = File(applicationInfo.nativeLibraryDir, "libpocketusb.so")
        window.statusBarColor = ui.background
        window.navigationBarColor = ui.background

        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val root = ui.column()
        root.setBackgroundColor(ui.background)
        top = ui.row()
        ui.padding(top, 18, 8)
        root.addView(top)

        progressBox = ui.column()
        ui.padding(progressBox, 20, 8)
        progressText = ui.label("", 13, ui.accent, true)
        progressBox.addView(progressText)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(ui.accent)
            indeterminateTintList = ColorStateList.valueOf(ui.accent)
        }
        progressBox.addView(progressBar, LinearLayout.LayoutParams(-1, ui.dp(7)).apply { topMargin = ui.dp(8) })
        windowsSpace = ui.label("", 12, ui.muted)
        windowsCancel = ui.button(getString(R.string.cancel), PocketUI.Kind.PLAIN, WindowsMediaService::cancel)
        windowsSpace.visibility = View.GONE
        windowsCancel.visibility = View.GONE
        ui.add(progressBox, windowsSpace, 5)
        ui.add(progressBox, windowsCancel, 4)
        progressBox.visibility = View.GONE
        root.addView(progressBox)
        frame = FrameLayout(this)
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        nav = ui.row()
        ui.padding(nav, 10, 5)
        root.addView(nav)
        setContentView(root)
        applySystemBarIcons(root)

        page = if (prefs.getBoolean("setupComplete", false)) {
            savedInstanceState?.getString("page")?.let(Page::valueOf) ?: Page.HOME
        } else if (prefs.getBoolean("welcomeSeen", false)) Page.SETUP else Page.WELCOME
        origin = savedInstanceState?.getString("origin")?.let(Page::valueOf) ?: Page.LIBRARY
        diagnosisOrigin = savedInstanceState?.getString("diagnosisOrigin")?.let(Page::valueOf) ?: Page.HOME
        disk = savedInstanceState?.getString("disk")?.let(::File)
        directory = savedInstanceState?.getString("directory") ?: "/"
        query = savedInstanceState?.getString("query").orEmpty()
        filter = savedInstanceState?.getInt("filter") ?: 0
        bySize = savedInstanceState?.getBoolean("bySize") ?: false
        savedInstanceState?.getBundle("form")?.let { saved ->
            val kind = saved.getString("kind")?.let(CreateKind::valueOf)
                ?: if (saved.getBoolean("ventoy")) CreateKind.VENTOY else CreateKind.REGULAR
            form = DriveScreens.CreateForm(kind, saved.getString("name").orEmpty(),
                saved.getString("size") ?: if (kind == CreateKind.WINDOWS) "" else "8")
            saved.getString("iso")?.let {
                form.iso = ImageBridge.Pick(Uri.parse(it), saved.getString("isoName").orEmpty(),
                    saved.getLong("isoSize", -1).takeIf { length -> length >= 0 })
            }
        }
        savedInstanceState?.getBundle("target")?.let { saved ->
            val entry = saved.getString("entry")?.let { ImageBridge.Entry(it, false, saved.getLong("bytes")) }
            saved.getString("path")?.let { pending = Target(File(it), saved.getString("folder") ?: "/", entry,
                saved.getString("backup")?.let(::File)) }
        }
        if (page == Page.DISK && disk == null) page = Page.LIBRARY
        drawPage()
    }

    @Suppress("DEPRECATION")
    private fun applySystemBarIcons(root: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            root.windowInsetsController?.setSystemBarsAppearance(if (lightMode) bars else 0, bars)
        } else {
            val bars = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            val decor = window.decorView
            decor.systemUiVisibility = if (lightMode) decor.systemUiVisibility or bars
                else decor.systemUiVisibility and bars.inv()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("page", page.name)
        outState.putString("origin", origin.name)
        outState.putString("diagnosisOrigin", diagnosisOrigin.name)
        outState.putString("disk", disk?.path)
        outState.putString("directory", directory)
        outState.putString("query", query)
        outState.putInt("filter", filter)
        outState.putBoolean("bySize", bySize)
        outState.putBundle("form", Bundle().apply {
            putString("kind", form.kind.name)
            putString("name", form.name)
            putString("size", form.size)
            putString("iso", form.iso?.uri?.toString())
            putString("isoName", form.iso?.name)
            putLong("isoSize", form.iso?.size ?: -1)
        })
        pending?.let { target ->
            outState.putBundle("target", Bundle().apply {
                putString("path", target.image.path)
                putString("folder", target.directory)
                putString("entry", target.entry?.name)
                putLong("bytes", target.entry?.size ?: 0)
                putString("backup", target.backup?.path)
            })
        }
    }

    override fun onResume() {
        super.onResume()
        journal.prune()
        updateFileAccessScreen()
        refresh()
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 8000)
    }

    override fun onStart() {
        super.onStart()
        WindowsMediaService.listener = windowsListener
    }

    override fun onStop() {
        if (WindowsMediaService.listener === windowsListener) WindowsMediaService.listener = null
        super.onStop()
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        worker.shutdown()
        super.onDestroy()
    }

    @Deprecated("Platform back navigation")
    override fun onBackPressed() {
        if (busy) return toast(getString(R.string.operation_busy))
        when {
            page == Page.ABOUT -> go(Page.SETTINGS)
            page == Page.DIAGNOSIS -> go(diagnosisOrigin)
            page == Page.WELCOME || page == Page.SETUP -> super.onBackPressed()
            page == Page.DISK && directory != "/" -> loadDisk(directory.substringBeforeLast('/').ifEmpty { "/" })
            page == Page.DISK || page == Page.CREATE -> go(origin)
            page != Page.HOME -> go(Page.HOME)
            else -> super.onBackPressed()
        }
    }

    private fun go(next: Page) {
        if (busy) return toast(getString(R.string.operation_busy))
        if (page == next) return
        scrollPositions[page] = scroll.scrollY
        val fromTab = tabs.indexOfFirst { it.first == page }
        val toTab = tabs.indexOfFirst { it.first == next }
        val direction = when {
            fromTab >= 0 && toTab >= 0 -> if (toTab > fromTab) 1 else -1
            next == origin || next == Page.HOME -> -1
            else -> 1
        }
        page = next
        drawPage(motion = direction)
        if (next in listOf(Page.HOME, Page.USB, Page.LIBRARY)) refresh()
    }

    private fun drawPage(motion: Int = 0) {
        updateScreen = null
        drawHeader()
        frame.removeAllViews()
        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(26))
        }
        val root = ui.column().apply { isFocusableInTouchMode = true }
        scroll.addView(root)
        frame.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        when (page) {
            Page.HOME -> home(root)
            Page.LIBRARY -> library(root)
            Page.USB -> usb(root)
            Page.SETTINGS -> settings(root)
            Page.DIAGNOSIS -> diagnosis(root)
            Page.WELCOME -> welcome(root)
            Page.SETUP -> setup(root)
            Page.ABOUT -> about(root)
            Page.DISK -> diskPage(root)
            Page.CREATE -> screens.create(root, form, phone?.free, ::pickImage,
                { openDocument(REQUEST_ISO, "*/*") }, ::chooseBootMethod,
                { setBootMethod(CreateKind.VENTOY, null) }, ::createImage)
        }
        drawNav()
        if (motion != 0 && ValueAnimator.areAnimatorsEnabled()) {
            scroll.alpha = 0f
            scroll.translationX = ui.dp(14).toFloat() * motion
            scroll.translationY = ui.dp(8).toFloat()
            scroll.animate().alpha(1f).translationX(0f).translationY(0f).setDuration(280)
                .setInterpolator(DecelerateInterpolator()).start()
        }
        val restoreY = scrollPositions[page] ?: 0
        val pageScroll = scroll
        if (restoreY > 0 && page != Page.CREATE && page != Page.DISK) {
            pageScroll.post { pageScroll.scrollTo(0, restoreY) }
        }
    }

    private fun drawHeader() = with(ui) {
        top.removeAllViews()
        top.visibility = if (page == Page.WELCOME) View.GONE else View.VISIBLE
        val subPage = page in listOf(Page.CREATE, Page.DISK, Page.DIAGNOSIS, Page.ABOUT)
        if (subPage) top.addView(iconAction(R.drawable.pu_back, getString(R.string.back), ::onBackPressed))
        else top.addView(brandLogo(44))

        val name = label(when (page) {
            Page.DISK -> getString(R.string.my_drives)
            Page.ABOUT -> getString(R.string.settings)
            else -> "PocketUSB"
        }, 19, ink, true)
        weight(top, name, 10)
        if (page == Page.HOME) top.addView(iconAction(R.drawable.pu_settings, getString(R.string.settings)) { go(Page.SETTINGS) })
    }

    private fun drawNav() = with(ui) {
        nav.removeAllViews()
        nav.visibility = if (page in listOf(Page.DISK, Page.CREATE, Page.DIAGNOSIS, Page.WELCOME, Page.SETUP, Page.ABOUT)) View.GONE else View.VISIBLE
        nav.setBackgroundColor(background)

        for ((target, title, res) in tabs) {
            val selected = page == target
            val tab = column().apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(58)
                isSelected = selected
                setSurface(this, if (selected) soft else ui.background, 14, clickable = true)
                setOnClickListener { go(target) }
                padding(this, 2, 6)
            }
            tab.addView(icon(res, if (selected) accent else muted, 21))
            add(tab, label(title, 11, if (selected) accent else muted, true).apply { gravity = Gravity.CENTER }, 4)
            weight(nav, tab, if (nav.childCount == 0) 0 else 4)
        }
    }

    private fun home(root: LinearLayout) = with(ui) {
        title(root, getString(R.string.home_title), getString(R.string.home_subtitle))
        add(root, choice(getString(R.string.regular_drive), getString(R.string.regular_drive_summary), R.drawable.pu_drive, true) { startCreate(CreateKind.REGULAR) }, 24)
        add(root, choice(getString(R.string.bootable_drive), getString(R.string.bootable_drive_summary), R.drawable.pu_disc) {
            startCreate(CreateKind.AUTO)
        }, 10)
        val status = column()
        add(root, status, 6)
        updateScreen = {
            status.removeAllViews()
            val current = phone
            val box = panel(status, 18)
            val statusRow = row()
            weight(statusRow, label(statusLabel(current), 14, if (current?.online == true) accent else muted, true))
            statusRow.addView(button(getString(R.string.check), PocketUI.Kind.PLAIN) { openDiagnosis() })
            add(box, statusRow)
            if (current != null && current.capacity > 0) {
                divider(box, 5)
                add(box, label(getString(R.string.phone_free), 13, muted), 14)
                add(box, label(formatBytes(current.free), 24, ink, true), 5)
                meter(box, current.free, current.capacity)
                add(box, label(getString(R.string.storage_total, formatBytes(current.capacity)), 13, muted), 7)
                if (current.devices.isNotEmpty()) {
                    add(box, button(getString(R.string.usb_device_count, current.devices.size), PocketUI.Kind.TONAL) { go(Page.USB) }, 13)
                }
            }
            if (!fileAccessAllowed()) add(status, button(getString(R.string.allow_files), action = ::permission), 12)
        }
        updateScreen?.invoke()
    }

    private fun library(root: LinearLayout) = with(ui) {
        title(root, getString(R.string.my_drives), getString(R.string.library_location))
        val search = field(query, getString(R.string.search_by_name), InputType.TYPE_CLASS_TEXT)
        val tools = row()
        val filters = listOf(getString(R.string.all), "IMG", "ISO", getString(R.string.by_usb))
        val filterButton = button(filters[filter], PocketUI.Kind.TONAL) {
            showSheet(getString(R.string.show)) { dialog, list ->
                filters.forEachIndexed { index, type ->
                    add(list, button(type, if (index == filter) PocketUI.Kind.PRIMARY else PocketUI.Kind.TONAL) {
                        filter = index
                        dialog.dismiss()
                        drawPage()
                    }, 4)
                }
            }
        }
        tools.addView(filterButton)
        val sortButton = button(if (bySize) getString(R.string.by_size) else getString(R.string.by_name), PocketUI.Kind.PLAIN) {
            bySize = !bySize
            drawPage()
        }
        weight(tools, sortButton, 8)
        tools.addView(iconAction(R.drawable.pu_plus, getString(R.string.add_existing_image), ::pickImage))
        add(root, search, 14)
        add(root, tools, 9)
        val listing = column()
        add(root, listing, 9)
        updateScreen = {
            listing.removeAllViews()
            val current = phone
            val files = current?.images.orEmpty().filter { image ->
                image.file.name.contains(query, true) && when (filter) {
                    1 -> image.file.extension.equals("img", true)
                    2 -> image.file.extension.equals("iso", true)
                    3 -> active(image.file) != null
                    else -> true
                }
            }.let { if (bySize) it.sortedByDescending(Image::size) else it }
            val box = panel(listing, 4)
            when {
                current == null -> add(box, label(getString(R.string.looking_for_drives), 14, muted))
                !fileAccessAllowed() -> add(box, button(getString(R.string.allow_files), action = ::permission))
                files.isEmpty() -> {
                    add(box, label(if (current.images.isEmpty()) getString(R.string.no_drives) else getString(R.string.no_results), 16, ink, true))
                    if (current.images.isEmpty()) {
                        add(box, button(getString(R.string.create_drive), PocketUI.Kind.PLAIN) { startCreate(CreateKind.REGULAR) }, 8)
                        add(box, button(getString(R.string.pick_existing_image), action = ::pickImage), 4)
                    }
                }
                else -> files.forEachIndexed { i, item ->
                    if (i > 0) divider(box)
                    val format = item.file.extension.uppercase(Locale.ROOT)
                    val attached = if (active(item.file) != null) getString(R.string.usb_suffix) else ""
                    add(box, ui.item(item.file.nameWithoutExtension, "$format · ${formatBytes(item.size)}$attached",
                        if (format == "ISO") R.drawable.pu_disc else R.drawable.pu_drive) { openDisk(item.file) })
                }
            }
        }
        search.onText { query = it; updateScreen?.invoke() }
        updateScreen?.invoke()
    }

    private fun usb(root: LinearLayout) = with(ui) {
        title(root, getString(R.string.usb_connection), getString(R.string.usb_connection_summary))
        val listing = column()
        add(root, listing, 16)
        updateScreen = {
            listing.removeAllViews()
            val current = phone
            val link = panel(listing, 0)
            add(link, label(getString(R.string.usb_diagram), 16, ink, true))
            add(link, label(statusLabel(current), 14, muted), 8)
            if (current?.online == true) {
                if (current.devices.isEmpty()) {
                    add(listing, button(getString(R.string.choose_drive)) { go(Page.LIBRARY) }, 16)
                } else {
                    section(listing, getString(R.string.usb_connected_count, current.devices.size))
                    for (device in current.devices) {
                        val file = File(device.path)
                        val box = panel(listing)
                        add(box, item(file.name, modeLabel(device.mode), R.drawable.pu_drive) { openDisk(file) })
                        add(box, button(getString(R.string.eject), PocketUI.Kind.TONAL) { eject(device) }, 4, -2)
                    }
                    if (current.devices.size > 1) add(listing, button(getString(R.string.eject_all), PocketUI.Kind.DANGER) {
                        confirm(getString(R.string.confirm_eject_all), ejectHint, getString(R.string.eject)) { changeUsb(getString(R.string.disconnecting_usb)) { emptyList() } }
                    }, 18)
                }
            } else add(listing, button(getString(R.string.open_diagnostics), action = ::openDiagnosis), 16)
        }
        updateScreen?.invoke()
    }

    private fun brandLogo(size: Int) = with(ui) {
        ImageView(this@MainActivity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(if (light) R.drawable.pocket_logo_light else R.drawable.pocket_logo)
            setSurface(this, if (light) soft else getColor(R.color.pocket_background), size / 6)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    private fun settings(root: LinearLayout) = with(ui) {
        title(root, getString(R.string.settings))

        section(root, getString(R.string.interface_section))
        val appearance = panel(root)
        val themes = listOf(R.string.theme_dark, R.string.theme_light, R.string.theme_system).map(::getString)
        val themeIndex = prefs.getInt("theme", 0).coerceIn(themes.indices)
        add(appearance, item(getString(R.string.theme), themes[themeIndex], R.drawable.pu_settings) {
            chooseSetting(getString(R.string.theme), themes, themeIndex) { index ->
                prefs.edit().putInt("theme", index).apply()
                recreate()
            }
        })
        divider(appearance)
        val languages = listOf("system", "ru", "en")
        val languageLabels = listOf(getString(R.string.language_system), "Русский", "English")
        val languageIndex = languages.indexOf(prefs.getString("language", "system")).coerceAtLeast(0)
        add(appearance, item(getString(R.string.language), languageLabels[languageIndex], R.drawable.pu_language) {
            chooseSetting(getString(R.string.language), languageLabels, languageIndex) { index ->
                prefs.edit().putString("language", languages[index]).apply()
                recreate()
            }
        })

        section(root, getString(R.string.device_section))
        val device = panel(root)
        displayedFileAccess = fileAccessAllowed()
        add(device, toggle(getString(R.string.auto_refresh_usb), prefs.getBoolean("autoRefresh", true)) { enabled ->
            prefs.edit().putBoolean("autoRefresh", enabled).apply()
            if (enabled) refresh()
        })

        divider(device)
        add(device, item(getString(R.string.file_access),
            getString(if (displayedFileAccess == true) R.string.access_granted else R.string.file_access_required),
            R.drawable.pu_folder, ::permission))
        divider(device)
        add(device, item(getString(R.string.device_status), getString(R.string.device_setup_summary),
            R.drawable.pu_usb, ::openDiagnosis))

        section(root, getString(R.string.support))
        val support = panel(root)
        add(support, item(getString(R.string.journal), getString(R.string.journal_summary), R.drawable.pu_file, ::showJournal))
        divider(support)
        add(support, item(getString(R.string.about), getString(R.string.about_summary), R.drawable.pu_help) {
            go(Page.ABOUT)
        })
    }

    private fun chooseSetting(title: String, choices: List<String>, selected: Int, onSelect: (Int) -> Unit) = with(ui) {
        showSheet(title) { dialog, content ->
            choices.forEachIndexed { index, choice ->
                val kind = if (selected == index) PocketUI.Kind.PRIMARY else PocketUI.Kind.TONAL
                add(content, button(choice, kind) {
                    dialog.dismiss()
                    if (selected != index) onSelect(index)
                }.apply { isSelected = selected == index }, 7)
            }
        }
    }

    private fun about(root: LinearLayout) = with(ui) {
        title(root, getString(R.string.about))
        val card = panel(root, 14)
        val identity = row()
        identity.addView(brandLogo(62))
        val info = column()
        add(info, label("PocketUSB", 20, ink, true))
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        add(info, label(getString(R.string.app_version, version), 13, muted), 5)
        weight(identity, info, 12)
        add(card, identity)
        add(card, label(getString(R.string.about_description), 14, muted), 13)

        val warning = column()
        setSurface(warning, amberSoft, 16)
        padding(warning, 16, 15)
        add(root, warning, 18)
        add(warning, label(getString(R.string.about_warning_title), 17, amber, true))
        add(warning, label(getString(R.string.about_warning_body), 14, ink), 9)

        add(root, choice(getString(R.string.about_github), getString(R.string.about_github_summary), R.drawable.pu_folder_open) {
            val link = Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.about_github_url)))
            runCatching { startActivity(link) }.onFailure { toast(getString(R.string.about_github_unavailable)) }
        }, 12)

        section(root, getString(R.string.drive_storage))
        val location = panel(root)
        add(location, label(getString(R.string.storage_location), 15, ink, true))
        add(location, label(getString(R.string.storage_explanation), 13, muted), 7)

        section(root, getString(R.string.credits_section))
        val credits = panel(root)
        add(credits, label(getString(R.string.credits_msd_ventoy, VentoyPackage.VERSION), 14, muted))
    }

    private fun welcome(root: LinearLayout) = with(ui) {
        val intro = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        intro.addView(brandLogo(116))
        add(intro, label(getString(R.string.welcome_title), 28, ink, true).apply { gravity = Gravity.CENTER }, 20)
        add(intro, label(getString(R.string.welcome_description), 15, muted).apply { gravity = Gravity.CENTER }, 10)
        add(root, intro, 36)
        add(root, button(getString(R.string.start_setup), PocketUI.Kind.PRIMARY) {
            prefs.edit().putBoolean("welcomeSeen", true).apply()
            go(Page.SETUP)
        }, 25)
    }

    private fun setup(root: LinearLayout) = with(ui) {
        val step = setupStep
        displayedStep = step
        val number = step.ordinal + 1
        val steps = row()
        repeat(SetupStep.entries.size) { index ->
            val segment = View(this@MainActivity)
            setSurface(segment, if (index < number) accent else outline, 3)
            steps.addView(segment, LinearLayout.LayoutParams(0, dp(4), 1f).apply {
                if (index > 0) marginStart = dp(6)
            })
        }

        add(root, label(getString(R.string.setup_step, number), 13, accent, true), 8)
        add(root, steps, 9)
        val body = column()
        add(root, body, 22)
        when (step) {
            SetupStep.FILES -> {
                title(body, getString(R.string.file_access),
                    getString(R.string.setup_files_summary))
                val info = panel(body, 18)
                add(info, label(getString(R.string.storage_location), 15, ink, true))
                add(info, label(getString(R.string.setup_storage_folder), 13, muted), 6)
                add(body, button(getString(R.string.allow_files), PocketUI.Kind.PRIMARY, ::permission), 18)
                val instructions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) R.string.setup_files_instructions
                    else R.string.setup_files_instructions_legacy
                add(body, label(getString(instructions), 13, muted), 10)
            }
            SetupStep.ROOT -> {
                title(body, getString(R.string.root_access),
                    getString(R.string.setup_root_summary))
                val info = panel(body, 18)
                add(info, label(getString(R.string.setup_root_manager), 14, muted))
                if (setupRootError) {
                    add(info, label(getString(R.string.setup_root_denied), 14, red, true), 10)
                }
                add(body, button(if (setupRootError) getString(R.string.retry_root) else getString(R.string.request_root), PocketUI.Kind.PRIMARY) {
                    task(getString(R.string.requesting_root), {
                        RootEngine.run("id -u", timeout = 25).let { it.code == 0 && it.output.lineSequence().lastOrNull() == "0" }
                    }, onError = { showSetupRoot(false) }, done = ::showSetupRoot)
                }, 18)
            }
            SetupStep.CHECK -> {
                title(body, getString(R.string.usb_compatibility),
                    getString(R.string.usb_compatibility_summary))
                val result = setupChecks
                if (result == null) {
                    add(body, button(getString(R.string.check_device), PocketUI.Kind.PRIMARY, ::runSetupChecks), 18)
                } else {
                    val passed = result.none { it.state == "error" }
                    val message = when {
                        !passed -> getString(R.string.setup_failed)
                        result.any { it.state == "warn" } -> getString(R.string.setup_warning)
                        else -> getString(R.string.setup_ready)
                    }
                    add(body, label(message, 15, if (passed) accent else red, true), 15)
                    if (passed) {
                        add(body, button(getString(R.string.go_home), PocketUI.Kind.PRIMARY) {
                            if (setupStep != SetupStep.CHECK) {
                                drawPage()
                                return@button
                            }
                            prefs.edit().putBoolean("setupComplete", true).apply()
                            go(Page.HOME)
                        }, 15)
                    } else {
                        add(body, button(getString(R.string.retry_check), PocketUI.Kind.PRIMARY, ::runSetupChecks), 15)
                    }
                    checkResults(body, result)
                }
            }
        }
    }

    private fun showSetupRoot(allowed: Boolean) {
        setupRoot = allowed
        setupRootError = !allowed
        setupChecks = null
        drawPage(motion = if (allowed) 1 else 0)
        if (allowed && setupStep == SetupStep.CHECK) runSetupChecks()
    }

    private fun runSetupChecks() {
        task(getString(R.string.checking_compatibility), ::deviceChecks) { result ->
            recordChecks(result)
            setupChecks = result
            drawPage(motion = 1)
        }
    }

    private fun checkResults(parent: LinearLayout, checks: List<RootEngine.Check>) = with(ui) {
        checks.forEach { check ->
            val (mark, color, fill) = when (check.state) {
                "ok" -> Triple(getString(R.string.status_ok), accent, soft)
                "warn" -> Triple(getString(R.string.status_warning), amber, amberSoft)
                else -> Triple(getString(R.string.status_error), red, redSoft)
            }
            val card = panel(parent, 9)
            val heading = row()
            weight(heading, label(check.name, 15, ink, true))
            heading.addView(label(mark, 12, color, true).apply {
                padding(this, 10, 6)
                setSurface(this, fill, 9)
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }
            })
            add(card, heading)
            add(card, label(check.detail, 13, muted), 5)
        }
    }

    private fun diagnosis(root: LinearLayout) = with(ui) {
        val heading = if (diagnosisOrigin == Page.SETTINGS) R.string.device_status else R.string.diagnostics
        title(root, getString(heading), getString(R.string.diagnostics_summary))
        add(root, button(getString(R.string.run_check), PocketUI.Kind.PRIMARY, ::runDiagnosis), 16)
        val list = column()
        add(root, list)
        checkedAt?.let { time ->
            add(list, label(getString(R.string.last_check, time), 13, muted), 15)
            checkResults(list, checks)
            add(root, button(getString(R.string.copy_report), PocketUI.Kind.PLAIN) {
                clipboard(getString(R.string.diagnostics_title), checks.joinToString("\n") { "${it.name} · ${it.detail}" })
            }, 8)
        }
        add(root, button(getString(R.string.journal), PocketUI.Kind.PLAIN, ::showJournal), 6)
        add(root, button(getString(R.string.active_usb_functions), PocketUI.Kind.PLAIN) {
            task(getString(R.string.reading_usb_functions), { RootEngine.functions(abi) }) { report ->
                ui.showSheet(getString(R.string.usb_functions)) { _, sheet ->
                    ui.add(sheet, ui.label(report.ifBlank { getString(R.string.no_usb_functions) }, 14, ui.muted))
                }
            }
        }, 4)
    }

    private fun diskPage(root: LinearLayout) = with(ui) {
        val image = disk ?: return@with
        val attached = active(image)
        val iso = image.extension.equals("iso", true)
        val raw = ImageBridge.isRaw(this@MainActivity, image)
        title(root, image.nameWithoutExtension, "${image.extension.uppercase(Locale.ROOT)} · ${formatBytes(image.length())}")
        if (attached != null) {
            val block = panel(root, 18)
            add(block, label(getString(R.string.connected_by_usb), 16, ink, true))
            add(block, label(getString(R.string.eject_for_file_access, modeLabel(attached.mode)), 14, muted), 6)
            add(block, button(getString(R.string.eject_from_usb), action = { eject(attached) }), 14)
            help(block, getString(R.string.usb_missing_on_host), getString(R.string.usb_missing_on_host_details))
        } else {
            add(root, button(getString(R.string.connect_by_usb), PocketUI.Kind.PRIMARY, action = {
                if (phone?.online == true) screens.modePicker(image, raw) { mode -> attach(image, mode) }
                else toast(getString(R.string.usb_diagnostics_hint))
            }), 17)
        }

        if (!iso && !raw && attached == null) {
            val data = contents
            if (data != null) {
                screens.stats(root, data)
                val title = if (directory == "/") getString(R.string.files_on_drive) else directory.substringAfterLast('/')
                section(root, title)
                if (directory != "/") {
                    add(root, button(getString(R.string.parent_folder), PocketUI.Kind.PLAIN) {
                        loadDisk(directory.substringBeforeLast('/').ifEmpty { "/" })
                    }, 4, -2)
                    if (data.entries.isEmpty()) add(root, button(getString(R.string.delete_empty_folder), PocketUI.Kind.PLAIN) {
                        val empty = directory
                        confirm(getString(R.string.confirm_delete_folder), getString(R.string.delete_folder_warning), getString(R.string.delete), true) {
                            task(getString(R.string.deleting_folder), { ImageBridge.remove(safeImage(image), empty) }) {
                                loadDisk(empty.substringBeforeLast('/').ifEmpty { "/" })
                            }
                        }
                    }, 4, -2)
                }
                add(root, button(getString(R.string.add_file)) { pickForDisk(Target(image, directory)) }, 8)
                val listing = panel(root, 12)
                if (data.entries.isEmpty()) add(listing, label(getString(R.string.no_files), 14, muted))
                if (data.entries.isNotEmpty()) {
                    val pageSize = 10
                    var first = 0
                    val rows = column()
                    if (data.entries.size > pageSize) {
                        val navigation = row()
                        val previous = iconAction(R.drawable.pu_back, getString(R.string.files_previous)) {}
                        val next = iconAction(R.drawable.pu_forward, getString(R.string.files_next)) {}
                        val range = label("", 13, muted).apply { gravity = Gravity.CENTER }
                        navigation.addView(previous)
                        weight(navigation, range)
                        navigation.addView(next)
                        add(listing, navigation)
                        fun updateNavigation() {
                            range.text = getString(R.string.files_range, first + 1,
                                (first + pageSize).coerceAtMost(data.entries.size), data.entries.size)
                            previous.isEnabled = first > 0
                            next.isEnabled = first + pageSize < data.entries.size
                            previous.alpha = if (previous.isEnabled) 1f else 0.4f
                            next.alpha = if (next.isEnabled) 1f else 0.4f
                        }
                        previous.setOnClickListener {
                            first -= pageSize
                            updateNavigation()
                            showFilePage(rows, data.entries, first, pageSize, image)
                        }
                        next.setOnClickListener {
                            first += pageSize
                            updateNavigation()
                            showFilePage(rows, data.entries, first, pageSize, image)
                        }
                        updateNavigation()
                    }
                    add(listing, rows)
                    showFilePage(rows, data.entries, first, pageSize, image)
                }
            } else {
                val block = panel(root, 16)
                add(block, label(diskError ?: getString(R.string.opening_drive_contents), 14, muted))
                if (diskError != null) add(block, button(getString(R.string.retry), PocketUI.Kind.PLAIN) { loadDisk(directory) }, 6)
            }
        } else if (raw && attached == null) {
            help(root, getString(R.string.linux_raw_usb), getString(R.string.raw_disk_help))
        } else if (iso) {
            val block = panel(root, 16)
            help(block, getString(R.string.what_is_iso), getString(R.string.iso_explanation))
        }

        screens.fileInfo(root, image, attached != null, checksum = { hash(image) })
        if (attached == null) {
            if (image.parentFile != folder || !image.extension.equals("img", true)) add(root, button(getString(R.string.remove_from_list)) {
                forgetImage(image)
            }, 14)
            if (image.parentFile == folder && image.extension.equals("img", true)) {
                add(root, button(getString(R.string.delete_img), PocketUI.Kind.DANGER) {
                    confirm(getString(R.string.confirm_delete_img, image.name), getString(R.string.delete_img_warning), getString(R.string.delete_file), true) {
                        task(getString(R.string.deleting_file), { ImageBridge.deleteImage(safeImage(image)) }) { forgetImage(image) }
                    }
                }, 8)
            }
        }
    }

    private fun showFilePage(rows: LinearLayout, entries: List<ImageBridge.Entry>,
        first: Int, pageSize: Int, image: File) = with(ui) {
        rows.removeAllViews()
        entries.subList(first, (first + pageSize).coerceAtMost(entries.size)).forEachIndexed { index, entry ->
            if (index > 0) divider(rows)
            add(rows, item(entry.name, if (entry.directory) getString(R.string.folder) else formatBytes(entry.size),
                if (entry.directory) R.drawable.pu_folder_open else R.drawable.pu_file) {
                if (entry.directory) loadDisk(pathInside(directory, entry.name))
                else fileMenu(Target(image, directory, entry))
            })
        }
    }

    private fun forgetImage(image: File) {
        ImageBridge.recordRaw(this, image, false)
        DriveDocuments.refresh(this)
        val paths = prefs.getStringSet("paths", emptySet()).orEmpty() - image.path
        prefs.edit().putStringSet("paths", paths).apply()
        phone = phone?.let { state -> state.copy(images = state.images.filterNot { it.file == image }) }
        disk = null
        go(Page.LIBRARY)
        refresh()
    }

    private fun startCreate(kind: CreateKind) {
        if (busy) return toast(getString(R.string.operation_busy))
        if (!hasFiles()) return
        origin = page
        val name = when (kind) {
            CreateKind.REGULAR -> getString(R.string.default_drive_name)
            CreateKind.VENTOY -> "Ventoy"
            CreateKind.WINDOWS -> "Windows USB"
            CreateKind.RAW, CreateKind.AUTO, CreateKind.OPTICAL -> getString(R.string.default_boot_drive_name)
        }
        form = DriveScreens.CreateForm(kind, name)
        go(Page.CREATE)
    }

    private fun chooseBootMethod() = with(ui) {
        val iso = form.iso
        val methods = when {
            iso == null -> listOf(CreateKind.AUTO, CreateKind.VENTOY)
            iso.name.endsWith(".img", true) -> listOf(CreateKind.RAW)
            else -> listOf(CreateKind.WINDOWS, CreateKind.RAW, CreateKind.VENTOY, CreateKind.OPTICAL)
        }
        showSheet(getString(R.string.boot_method)) { dialog, sheet ->
            for (method in methods) {
                add(sheet, button(getString(screens.methodLabel(method)),
                    if (method == form.kind) PocketUI.Kind.PRIMARY else PocketUI.Kind.TONAL) {
                    dialog.dismiss()
                    setBootMethod(method, iso)
                }, 7)
            }
        }
    }

    private fun setBootMethod(method: CreateKind, image: ImageBridge.Pick?) {
        val previous = form
        val ventoySize = image?.size?.let {
            ((it + 64L * 1024 * 1024) / Fat32.GIB + 1).coerceIn(8, 200).toString()
        } ?: "8"
        val size = when {
            method == previous.kind && previous.iso?.uri == image?.uri -> previous.size
            method == CreateKind.WINDOWS -> ""
            else -> ventoySize
        }
        form = previous.copy(kind = method, size = size, iso = image)
        drawPage()
    }

    private fun createImage() {
        if (busy) return toast(getString(R.string.operation_busy))
        val iso = form.iso
        if (form.kind == CreateKind.AUTO) {
            if (iso == null) openDocument(REQUEST_ISO, "*/*") else chooseBootMethod()
            return
        }
        if (form.kind == CreateKind.OPTICAL) {
            if (iso != null) importImage(iso.uri, optical = true)
            return
        }
        val name = form.name.trim().let { if (it.endsWith(".img", true)) it.dropLast(4) else it }
        val size = form.size.toIntOrNull()
        val ventoy = form.kind == CreateKind.VENTOY
        if (!name.matches(Regex("[\\p{L}\\p{N} _.-]{1,64}")) || name.startsWith('.') || name.endsWith('.') || name.endsWith(' ')) {
            return toast(getString(R.string.invalid_drive_name))
        }
        val raw = form.kind == CreateKind.RAW
        if (form.kind == CreateKind.WINDOWS || raw) {
            if (iso == null) return toast(getString(if (raw) R.string.raw_iso_hint else R.string.windows_iso_hint))
            if (!raw && form.size.isNotBlank() && (size == null || size !in 1..200)) {
                return toast(getString(R.string.invalid_drive_size))
            }
            WindowsMediaService.start(this, WindowsMediaService.Request(iso, name, if (raw) 0 else size ?: 0, raw))
            if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("windowsNotificationAsked", false) &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                prefs.edit().putBoolean("windowsNotificationAsked", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_WINDOWS_NOTIFICATION)
            }
            return
        }
        if (size == null || size !in 1..200) return toast(getString(R.string.invalid_drive_size))
        val total = size * Fat32.GIB
        if (iso?.size != null && iso.size >= total - 64L * 1024 * 1024) {
            return toast(getString(R.string.drive_too_small))
        }
        task(if (ventoy) getString(R.string.preparing_ventoy) else getString(R.string.creating_drive), {
            val parent = storageFolder()
            check(StatFs(parent.path).availableBytes >= total + 64L * 1024 * 1024) { getString(R.string.not_enough_phone_storage) }
            val image = File(parent, "$name.img")
            check(!image.exists()) { getString(R.string.drive_name_exists) }
            val stage = File.createTempFile(".pocket-", ".img", parent)
            try {
                if (ventoy) {
                    VentoyPackage.prepare(this, stage, total, ::stage, ::transferProgress)
                    if (iso != null) {
                        stage(getString(R.string.adding_iso, iso.name))
                        ImageBridge.put(this, stage, pathInside("/", iso.name), iso, false, ::transferProgress)
                    }
                } else Fat32.create(stage, size)
                Files.move(stage.toPath(), image.toPath())
                ImageBridge.recordRaw(this, image, false)
                remember(image)
                image
            } finally {
                stage.delete()
            }
        }) { created ->
            DriveDocuments.refresh(this)
            origin = Page.LIBRARY
            openDisk(created, from = Page.LIBRARY)
            toast(if (ventoy) getString(R.string.ventoy_drive_ready) else getString(R.string.drive_created))
        }
    }

    private fun showWindowsStatus(status: WindowsMediaService.Status?) {
        if (isFinishing || isDestroyed || status == null) return
        val result = status.result
        if (result != null) {
            if (windowsActive) {
                windowsActive = false
                busy = false
                progressBox.visibility = View.GONE
                windowsSpace.visibility = View.GONE
                windowsCancel.visibility = View.GONE
            }
            WindowsMediaService.consumeResult()
            result.fold(
                onSuccess = { created ->
                    remember(created)
                    DriveDocuments.refresh(this)
                    openDisk(created, from = Page.LIBRARY)
                    toast(getString(if (status.raw) R.string.raw_ready else R.string.windows_ready))
                },
                onFailure = {
                    if (it is CancellationException) toast(getString(if (status.raw) R.string.raw_cancelled else R.string.windows_cancelled))
                    else errorSheet(it)
                },
            )
            return
        }
        windowsActive = true
        busy = true
        progressBox.visibility = View.VISIBLE
        windowsCancel.visibility = View.VISIBLE
        windowsCancel.isEnabled = !status.cancelling
        windowsSpace.visibility = if (status.imageBytes > 0) View.VISIBLE else View.GONE
        windowsSpace.text = if (status.raw) getString(R.string.raw_size_value, formatBytes(status.imageBytes))
            else getString(R.string.windows_space_value, formatBytes(status.imageBytes), formatBytes(status.temporaryBytes))
        progressBar.isIndeterminate = status.total == 0L || status.cancelling
        progressBar.progress = status.percent
        val label = WindowsMediaService.statusLabel(this, status)
        val elapsed = (SystemClock.elapsedRealtime() - status.started).coerceAtLeast(1)
        val rate = (1000.0 * status.bytes / elapsed).toLong()
        progressText.text = when {
            status.bytes <= 0 || status.cancelling -> label
            status.total <= 0 || rate <= 0 -> getString(R.string.windows_bytes_done, label, formatBytes(status.bytes))
            else -> {
                val eta = ((status.total - status.bytes).coerceAtLeast(0) / rate).coerceAtMost(359999)
                getString(R.string.windows_progress, label, status.percent, formatBytes(status.bytes), formatBytes(status.total),
                    formatBytes(rate), getString(R.string.windows_eta, eta / 60, eta % 60))
            }
        }
    }

    private fun openDisk(file: File, from: Page = page) {
        if (busy) return
        origin = from
        disk = file
        directory = "/"
        contents = null
        diskError = null
        go(Page.DISK)
        if (active(file) == null && file.extension.equals("img", true)) loadDisk("/")
    }

    private fun loadDisk(path: String) {
        val image = disk ?: return
        if (active(image) != null || ImageBridge.isRaw(this, image)) return
        task(getString(R.string.reading_drive), { ImageBridge.list(safeImage(image), path) }, onError = { error ->
            val previous = contents
            if (previous == null) {
                diskError = friendly(error)
                drawPage()
            } else errorSheet(error)
        }) { data ->
            val motion = when {
                path == directory -> 0
                path.length < directory.length -> -1
                else -> 1
            }
            directory = path
            contents = data
            diskError = null
            drawPage(motion)
        }
    }

    private fun fileMenu(target: Target) {
        val file = target.entry ?: return
        ui.showSheet(file.name) { dialog, choices ->
            ui.add(choices, ui.label(formatBytes(file.size), 14, ui.muted))
            ui.add(choices, ui.button(getString(R.string.open), PocketUI.Kind.PRIMARY) { dialog.dismiss(); preview(target) }, 12)
            ui.add(choices, ui.button(getString(R.string.save_copy_to_phone)) { dialog.dismiss(); export(target) }, 8)
            ui.add(choices, ui.button(getString(R.string.replace_file)) { dialog.dismiss(); pickForDisk(target) }, 8)
            ui.add(choices, ui.button(getString(R.string.delete_file), PocketUI.Kind.DANGER) {
                dialog.dismiss()
                removeEntry(target)
            }, 8)
        }
    }

    private fun removeEntry(target: Target) {
        val file = target.entry ?: return
        confirm(getString(R.string.confirm_delete_entry, file.name), getString(R.string.delete_entry_warning), getString(R.string.delete), true) {
            task(getString(R.string.deleting_file), {
                ImageBridge.remove(safeImage(target.image), pathInside(target.directory, file.name))
            }) { loadDisk(target.directory) }
        }
    }

    private fun preview(target: Target) {
        val file = target.entry ?: return
        task(getString(R.string.opening_file, file.name), {
            val cache = File(cacheDir, "previews")
            cache.mkdirs()
            val yesterday = System.currentTimeMillis() - 86400000
            cache.listFiles()?.filter { it.lastModified() < yesterday }?.forEach { it.deleteRecursively() }
            val token = UUID.randomUUID().toString()
            val sub = File(cache, token)
            check(sub.mkdir()) { getString(R.string.temp_folder_failed) }
            val preview = File(sub, file.name)
            try {
                check(preview.canonicalFile.parentFile == sub.canonicalFile) { getString(R.string.open_filename_failed) }
                check(StatFs(cache.path).availableBytes >= file.size) { getString(R.string.temp_copy_no_space) }
                preview.outputStream().use {
                    ImageBridge.export(safeImage(target.image), pathInside(target.directory, file.name), it,
                        file.size, ::transferProgress)
                }
                Uri.Builder().scheme("content").authority("$packageName.preview").appendPath(token).appendPath(file.name).build()
            } catch (e: Exception) {
                sub.deleteRecursively()
                throw e
            }
        }) { uri ->
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentResolver.getType(uri))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { startActivity(intent) }.onFailure {
                toast(getString(R.string.no_viewer))
            }
        }
    }

    private fun pickForDisk(target: Target) {
        pending = target
        openDocument(REQUEST_PUT, "*/*")
    }

    private fun export(target: Target, backupName: String? = null) {
        pending = target
        createDocument(REQUEST_EXPORT, backupName ?: target.entry?.name ?: "PocketUSB-backup", "application/octet-stream")
    }

    private fun put(target: Target, uri: Uri) {
        task(getString(R.string.reading_selected_file), { ImageBridge.picked(this, uri) }) { source ->
            val existing = target.entry ?: if (page == Page.DISK && target.directory == directory) {
                contents?.entries?.firstOrNull { it.name.equals(source.name, true) }
            } else null
            if (existing?.directory == true) return@task toast(getString(R.string.folder_exists))
            val name = existing?.name ?: source.name
            val write = {
                task(getString(R.string.copying_file, name), {
                    ImageBridge.put(this, safeImage(target.image), pathInside(target.directory, name),
                        source, existing != null, ::transferProgress)
                }) { loadDisk(target.directory) }
            }
            if (existing != null) confirm(getString(R.string.confirm_replace_file, name), getString(R.string.replace_file_warning), getString(R.string.replace), true, write)
            else write()
        }
    }

    private fun attach(file: File, mode: String) {
        val extra = when (mode) {
            "disk-rw" -> getString(R.string.usb_rw_warning)
            "cdrom" -> getString(R.string.usb_cdrom_warning)
            else -> getString(R.string.usb_ro_warning)
        }
        val current = if (phone?.devices.orEmpty().isNotEmpty()) "\n\n$ejectHint" else ""
        confirm(getString(R.string.confirm_connect, file.nameWithoutExtension), "$extra$current", getString(R.string.connect)) {
            changeUsb(getString(R.string.connecting_usb)) { old ->
                val safe = safeImage(file)
                old.filterNot { same(it.path, safe.path) } + RootEngine.Device(mode, safe.path)
            }
        }
    }

    private fun eject(device: RootEngine.Device) {
        confirm(getString(R.string.confirm_eject), ejectHint, getString(R.string.eject)) {
            changeUsb(getString(R.string.disconnecting_usb)) { old -> old.filterNot { same(it.path, device.path) } }
        }
    }

    private fun changeUsb(label: String, recovering: Boolean = false,
        change: (List<RootEngine.Device>) -> List<RootEngine.Device>) {
        task(label, {
            val devices = change(RootEngine.active(abi).ifEmpty { requestedUsb })
            devices.forEach { safeImage(File(it.path)) }
            val trace = RootEngine.set(abi, devices)
            devices to trace
        }, onError = { error ->
            contents = null
            errorSheet(error)
            refresh()
        }) { (devices, trace) ->
            requestedUsb = devices
            if (!recovering) {
                usbRecoveryAttempted = false
                if (devices.isNotEmpty()) handler.postDelayed({ refresh() }, 1500)
            }
            phone = phone?.copy(online = true, devices = devices)
            appendLog(trace.takeLast(8000))
            contents = null
            diskError = null
            if (page == Page.DISK) {
                drawPage()
                val selected = disk
                if (selected != null && active(selected) == null && selected.extension.equals("img", true)) loadDisk("/")
            } else {
                updateScreen?.invoke()
            }
            refresh()
        }
    }

    private fun openDiagnosis() {
        if (busy) return toast(getString(R.string.operation_busy))
        diagnosisOrigin = page
        go(Page.DIAGNOSIS)
        runDiagnosis()
    }

    private fun runDiagnosis() {
        task(getString(R.string.checking_usb_root), ::deviceChecks) { result ->
            recordChecks(result)
            if (page == Page.DIAGNOSIS) drawPage(motion = 1)
        }
    }

    private fun deviceChecks(): List<RootEngine.Check> {
        val storageAllowed = fileAccessAllowed()
        val storage = RootEngine.Check(getString(R.string.file_access), if (storageAllowed) "ok" else "error",
            if (storageAllowed) getString(R.string.access_granted) else getString(R.string.files_settings_hint))
        return listOf(storage) + RootEngine.diagnose(this, abi)
    }

    private fun recordChecks(result: List<RootEngine.Check>) {
        checks = result
        checkedAt = DateFormat.getTimeInstance(DateFormat.MEDIUM, displayLocale).format(Date())
        appendLog(result.joinToString("\n") { "${it.name} [${it.state}] ${it.detail}" })
    }

    private val ejectHint get() = getString(R.string.eject_hint)

    private fun statusLabel(current: Phone?): String = when {
        current == null -> getString(R.string.checking_usb)
        current.online -> getString(R.string.usb_ready)
        current.root -> getString(R.string.usb_unavailable)
        else -> getString(R.string.allow_root_hint)
    }

    private fun hash(file: File) {
        task(getString(R.string.calculating_sha256), {
            val image = safeImage(file)
            check(RootEngine.active(abi).none { same(it.path, image.path) }) { getString(R.string.eject_before_hash) }
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(1024 * 1024)
            var size = 0L
            val len = image.length()
            var last = 0L
            image.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                    size += n
                    if (android.os.SystemClock.elapsedRealtime() - last > 170) {
                        transferProgress(size, len)
                        last = android.os.SystemClock.elapsedRealtime()
                    }
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }) { checksum ->
            ui.showSheet(getString(R.string.checksum)) { _, sheet ->
                ui.add(sheet, ui.label(checksum, 14).apply { setTextIsSelectable(true) })
                ui.add(sheet, ui.button(getString(R.string.copy_sha256)) { clipboard("SHA-256", checksum) }, 12)
            }
        }
    }

    private fun refresh() {
        if (page == Page.WELCOME || page == Page.SETUP || refreshing || busy || isDestroyed) return
        refreshing = true
        worker.execute {
            val root = runCatching { RootEngine.checkRoot() }
            val usb = if (root.getOrDefault(false)) runCatching { RootEngine.active(abi) }
                else Result.failure(IllegalStateException(root.exceptionOrNull()?.message ?: getString(R.string.root_unavailable)))
            val space = runCatching { StatFs(shared.path) }.getOrNull()
            val snapshot = Phone(root.getOrDefault(false), usb.isSuccess, usb.getOrDefault(emptyList()),
                runCatching { scan() }.getOrDefault(emptyList()), space?.availableBytes ?: 0L,
                space?.totalBytes ?: 0L, usb.exceptionOrNull()?.message)
            runOnUiThread {
                refreshing = false
                if (isDestroyed) return@runOnUiThread
                val previous = phone
                phone = snapshot
                if (!busy && requestedUsb.isNotEmpty()) {
                    val plugged = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                        ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                    if (plugged != BatteryManager.BATTERY_PLUGGED_USB) usbRecoveryAttempted = false
                    else if (snapshot.online && snapshot.devices.isEmpty() && !usbRecoveryAttempted) {
                        usbRecoveryAttempted = true
                        changeUsb(getString(R.string.connecting_usb), recovering = true) { requestedUsb }
                        return@runOnUiThread
                    }
                }
                if (snapshot != previous) {
                    if (snapshot.error != null && snapshot.error != previous?.error) appendLog(snapshot.error)
                    updateScreen?.invoke()
                    if (page == Page.DISK && !busy && disk != null && active(disk!!) != null) {
                        contents = null
                        drawPage()
                    } else if (page == Page.DISK && !busy && (previous == null || previous.devices.isNotEmpty()) &&
                        disk?.extension.equals("img", true) && contents == null) loadDisk(directory)
                }
            }
        }
    }

    private fun safeImage(file: File): File {
        val canonical = file.canonicalFile
        require(canonical.path.startsWith(shared.path + File.separator) && canonical.isFile &&
            canonical.extension.lowercase(Locale.ROOT) in setOf("img", "iso")) {
            getString(R.string.choose_local_image)
        }
        return canonical
    }

    private fun scan(): List<Image> {
        if (!fileAccessAllowed()) return emptyList()
        val managed = folder.listFiles().orEmpty().filter { !it.isHidden && it.extension.equals("img", true) && it.canonicalFile == it.absoluteFile }
        return (managed + prefs.getStringSet("paths", emptySet()).orEmpty().map(::File))
            .mapNotNull { file -> runCatching { safeImage(file) }.getOrNull() }
            .filterNot { it.name.startsWith(".") }
            .distinctBy { it.path }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .map { Image(it, it.length()) }
    }

    private fun remember(file: File) {
        prefs.edit().putStringSet("paths", prefs.getStringSet("paths", emptySet()).orEmpty() + file.path).apply()
    }

    private fun storageFolder(): File {
        val parent = folder
        check(parent.isDirectory || parent.mkdirs()) { getString(R.string.create_storage_folder_failed) }
        check(parent.canonicalFile.parentFile == shared) { getString(R.string.storage_outside_internal) }
        return parent
    }

    private fun active(file: File): RootEngine.Device? = phone?.devices?.firstOrNull { same(it.path, file.path) }

    private fun same(first: String, second: String): Boolean = first == second ||
        runCatching { RootEngine.canonical(first) == RootEngine.canonical(second) }.getOrDefault(false)

    private fun pathInside(folder: String, name: String): String {
        require('/' !in name && '\\' !in name && name !in listOf("", ".", "..")) { getString(R.string.invalid_file_or_folder) }
        return folder.trimEnd('/') + "/" + name
    }

    private fun fileAccessAllowed(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun updateFileAccessScreen() {
        if (page == Page.SETUP && displayedStep != setupStep) {
            drawPage(motion = 1)
        } else if (page == Page.SETTINGS && displayedFileAccess != fileAccessAllowed()) {
            scrollPositions[page] = scroll.scrollY
            drawPage()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == REQUEST_LEGACY_STORAGE) updateFileAccessScreen()
    }

    private fun permission() {
        if (fileAccessAllowed()) return toast(getString(R.string.access_already_granted))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_LEGACY_STORAGE)
            return
        }
        runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName"))) }.onFailure {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun hasFiles(): Boolean {
        if (fileAccessAllowed()) return true
        permission()
        return false
    }

    private fun pickImage() {
        if (hasFiles()) openDocument(REQUEST_IMAGE, "*/*")
    }

    private fun openDocument(request: Int, mime: String) {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType(mime)
            .addCategory(Intent.CATEGORY_OPENABLE), request)
    }

    private fun createDocument(request: Int, name: String, mime: String) {
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType(mime)
            .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, name), request)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val target = pending.takeIf { requestCode == REQUEST_PUT || requestCode == REQUEST_EXPORT }
        if (requestCode == REQUEST_PUT || requestCode == REQUEST_EXPORT) pending = null
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_IMAGE -> importImage(uri)
            REQUEST_ISO -> {
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                task(getString(R.string.reading_iso), {
                    val picked = ImageBridge.picked(this, uri)
                    val supported = picked.name.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("img", "iso")
                    val method = if (supported) runCatching { ImageBridge.inspect(this, picked) }.getOrNull() else null
                    Triple(picked, supported, method)
                }) { (picked, supported, method) ->
                    if (!supported) return@task toast(getString(R.string.choose_img_or_iso))
                    val chosen = method.takeIf { picked.name.endsWith(".iso", true) || it == CreateKind.RAW }
                    setBootMethod(chosen ?: CreateKind.AUTO, picked)
                }
            }
            REQUEST_PUT -> if (target != null) put(target, uri)
            REQUEST_EXPORT -> if (target != null) {
                task(getString(R.string.saving_copy), {
                    requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { out ->
                        val backup = target.backup
                        val entry = target.entry
                        if (backup != null) backup.inputStream().use { it.copyTo(out, 1024 * 1024) }
                        else if (entry != null) ImageBridge.export(safeImage(target.image),
                            pathInside(target.directory, entry.name), out, entry.size, ::transferProgress)
                    }
                }) { toast(getString(R.string.copy_saved)) }
            }
            REQUEST_LOG -> task(getString(R.string.saving_log), {
                requireNotNull(contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(logText()) }
            }) { toast(getString(R.string.log_saved)) }
        }
    }

    private fun importImage(uri: Uri, optical: Boolean = false) {
        task(getString(R.string.adding_image), {
            val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            if (uri.authority == "com.android.externalstorage.documents" && id?.startsWith("primary:") == true) {
                val image = safeImage(File(shared, id.substringAfter(':')))
                remember(image)
                image
            } else {
                val picked = ImageBridge.picked(this, uri)
                val name = picked.name
                require(name.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("img", "iso") &&
                    '/' !in name && '\\' !in name && !name.startsWith('.')) { getString(R.string.choose_img_or_iso) }
                val parent = storageFolder()
                val image = File(parent, name)
                check(!image.exists()) { getString(R.string.storage_name_exists) }
                val stage = File.createTempFile(".pocket-", ".img", parent)
                try {
                    requireNotNull(contentResolver.openInputStream(uri)).use { input ->
                        stage.outputStream().use { input.copyTo(it, 1024 * 1024) }
                    }
                    Files.move(stage.toPath(), image.toPath())
                    remember(image)
                    image
                } finally {
                    stage.delete()
                }
            }
        }) {
            openDisk(it, from = Page.LIBRARY)
            if (optical) toast(getString(R.string.optical_ready))
        }
    }

    private fun <T> task(
        label: String, work: () -> T, onError: (Throwable) -> Unit = ::errorSheet, done: (T) -> Unit,
    ) {
        if (busy || isDestroyed) return
        busy = true
        progressBox.visibility = View.VISIBLE
        progressText.text = label
        progressBar.isIndeterminate = true
        worker.execute {
            val result = runCatching(work)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                progressBox.visibility = View.GONE
                result.fold(
                    onSuccess = { appendLog(label); done(it) },
                    onFailure = { appendLog("$label · ${it.message}"); onError(it) },
                )
            }
        }
    }

    private fun stage(label: String) {
        runOnUiThread {
            if (!isDestroyed && busy) {
                progressText.text = label
                progressBar.isIndeterminate = true
            }
        }
    }

    private fun transferProgress(bytes: Long, size: Long) {
        if (size <= 0) return
        val percent = (100.0 * bytes / size).toInt().coerceIn(0, 100)
        runOnUiThread {
            if (!isDestroyed && busy) {
                progressBar.isIndeterminate = false
                progressBar.progress = percent
            }
        }
    }

    private fun friendly(error: Throwable): String {
        val message = error.message.orEmpty()
        val detail = message.lineSequence().firstOrNull {
            ("WINDOWS_" in it || "RAW_" in it) && "_HELPER_EXIT" !in it
        }.orEmpty()
        val code = Regex("(?:WINDOWS|RAW)_[A-Z_]+").find(detail)?.value
        return when {
            code == "WINDOWS_NOT_INSTALLER" -> getString(R.string.windows_not_installer)
            code == "RAW_NO_DISK_LAYOUT" || code == "RAW_BAD_IMAGE" -> getString(R.string.raw_bad_image)
            code == "RAW_SOURCE_CHANGED" -> getString(R.string.image_input_incomplete)
            code == "RAW_VERIFY" -> getString(R.string.raw_verify_failed)
            code == "WINDOWS_NAME_EXISTS" -> getString(R.string.drive_name_exists)
            code == "WINDOWS_NO_SPACE" || ("_HELPER_EXIT" in message &&
                message.contains("no space left", ignoreCase = true)) -> {
                val bytes = Regex("WINDOWS_NO_SPACE: (\\d+)").find(detail)?.groupValues?.get(1)?.toLongOrNull()
                if (bytes == null) getString(R.string.not_enough_phone_storage)
                else getString(R.string.windows_storage_required, formatBytes(bytes))
            }
            code == "WINDOWS_SIZE_TOO_SMALL" -> {
                val needed = Regex("WINDOWS_SIZE_TOO_SMALL: (\\d+)").find(detail)?.groupValues?.get(1)
                if (needed == null) getString(R.string.drive_too_small)
                else getString(R.string.windows_size_minimum, needed)
            }
            code == "WINDOWS_MISSING" -> getString(R.string.windows_missing, detail.substringAfter("WINDOWS_MISSING: ").take(150))
            code == "WINDOWS_NOT_X64" -> getString(R.string.windows_wrong_arch)
            code == "WINDOWS_ESD_TOO_LARGE" -> getString(R.string.windows_esd_too_large)
            code == "WINDOWS_WIM_RESOURCE_TOO_LARGE" -> getString(R.string.windows_wim_resource_too_large)
            code == "WINDOWS_FILE_TOO_LARGE" -> getString(R.string.windows_file_too_large, detail.substringAfter("WINDOWS_FILE_TOO_LARGE: ").take(150))
            code in setOf("WINDOWS_WIM_SPLIT", "WINDOWS_SWM_SET", "WINDOWS_WIM_HEADER") -> getString(R.string.windows_wim_failed)
            code in setOf("WINDOWS_BAD_ISO", "WINDOWS_BAD_EFI", "WINDOWS_BAD_BCD", "WINDOWS_ISO_TREE_LIMIT",
                "WINDOWS_ISO_UNSUPPORTED_LAYOUT", "WINDOWS_DUPLICATE_PATH", "WINDOWS_AMBIGUOUS_INSTALL") ->
                getString(R.string.windows_bad_iso)
            code == "WINDOWS_VERIFY" -> getString(R.string.windows_verify_failed)
            code == "WINDOWS_HELPER_MISSING" -> getString(R.string.windows_helper_missing)
            "RAW_HELPER_EXIT" in message -> getString(R.string.raw_failed)
            "WINDOWS_HELPER_EXIT" in message && "IMAGE_" !in message -> getString(R.string.windows_failed)
            "IMAGE_USB_ACTIVE" in message -> getString(R.string.image_usb_active)
            "IMAGE_USB_UNKNOWN" in message -> getString(R.string.image_usb_unknown)
            "IMAGE_UNSUPPORTED" in message || "IMAGE_BAD_PARTITION" in message -> getString(R.string.image_unsupported)
            "IMAGE_FAT_LIMIT" in message -> getString(R.string.image_fat_limit)
            "IMAGE_NO_SPACE" in message || "no space left" in message.lowercase() -> getString(R.string.image_no_space)
            "IMAGE_FILE_EXISTS" in message -> getString(R.string.image_file_exists)
            "IMAGE_INVALID_NAME" in message -> getString(R.string.image_invalid_name)
            "IMAGE_INPUT_INCOMPLETE" in message || "IMAGE_INPUT_LENGTH" in message -> getString(R.string.image_input_incomplete)
            "IMAGE_BACKUP_FAILED" in message -> getString(R.string.image_backup_failed)
            "IMAGE_TIMEOUT" in message -> getString(R.string.image_timeout)
            else -> message.lineSequence().firstOrNull().orEmpty().take(280).ifBlank { getString(R.string.check_log) }
        }
    }

    private fun errorSheet(error: Throwable) {
        val recovery = error.cause as? ImageBridge.RecoveryFile
        ui.showSheet(getString(R.string.operation_failed)) { dialog, sheet ->
            ui.add(sheet, ui.label(friendly(error), 15, ui.muted))
            if (recovery != null) ui.add(sheet, ui.button(getString(R.string.save_backup)) {
                dialog.dismiss()
                export(Target(recovery.backup, "/", backup = recovery.backup), getString(R.string.backup_filename))
            }, 12)
            ui.add(sheet, ui.button(getString(R.string.log_short), PocketUI.Kind.PLAIN) { dialog.dismiss(); showJournal() }, 10)
        }
    }

    private fun confirm(title: String, details: String, action: String, danger: Boolean = false, yes: () -> Unit) {
        ui.showSheet(title) { dialog, sheet ->
            ui.add(sheet, ui.label(details, 15, ui.muted))
            ui.add(sheet, ui.button(action, if (danger) PocketUI.Kind.DANGER else PocketUI.Kind.PRIMARY) {
                dialog.dismiss()
                yes()
            }, 18)
            ui.add(sheet, ui.button(getString(R.string.cancel), PocketUI.Kind.PLAIN) { dialog.dismiss() }, 4)
        }
    }

    private fun showJournal() {
        val data = logText()
        ui.showSheet(getString(R.string.journal)) { _, sheet ->
            ui.add(sheet, ui.label(getString(R.string.journal_retention), 13, ui.muted), 2)
            ui.add(sheet, ui.button(getString(R.string.copy)) { clipboard("PocketUSB", data) }, 10)
            ui.add(sheet, ui.button(getString(R.string.export_journal), PocketUI.Kind.PLAIN) {
                createDocument(REQUEST_LOG, "PocketUSB-log.txt", "text/plain")
            }, 6)
            ui.add(sheet, ui.label(data.takeLast(9000).ifBlank { getString(R.string.empty_log) }, 12, ui.muted)
                .apply { setTextIsSelectable(true) }, 12)
        }
    }

    private fun logText(): String = journal.text()

    private fun appendLog(message: String) {
        if (message.isBlank()) return
        val stamp = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM, displayLocale).format(Date())
        journal.append("$stamp · $message")
    }

    private fun clipboard(label: String, text: String) {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun modeLabel(mode: String): String = when (mode) {
        "disk-rw" -> getString(R.string.read_write)
        "disk-ro" -> getString(R.string.read_only)
        "cdrom" -> getString(R.string.cdrom_read_only)
        else -> mode
    }

    private companion object {
        const val REQUEST_LEGACY_STORAGE = 76
        const val REQUEST_IMAGE = 77
        const val REQUEST_LOG = 78
        const val REQUEST_ISO = 79
        const val REQUEST_PUT = 80
        const val REQUEST_EXPORT = 81
        const val REQUEST_WINDOWS_NOTIFICATION = 82
    }
}
