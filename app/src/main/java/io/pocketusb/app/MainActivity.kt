package io.pocketusb.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.View
import android.widget.*
import java.io.File
import java.util.concurrent.Executors
import java.util.Locale

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val abi get() = Build.SUPPORTED_ABIS.firstOrNull { it in listOf("arm64-v8a","armeabi-v7a","x86_64") } ?: "unsupported"
    private val shared get() = Environment.getExternalStorageDirectory().canonicalFile
    private val folder get() = File(shared,"PocketUSB")
    private val prefs by lazy { getSharedPreferences("images", MODE_PRIVATE) }
    private val logs = ArrayDeque<String>()
    private lateinit var body: LinearLayout
    private lateinit var header: TextView
    private lateinit var storage: TextView
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var activeBox: LinearLayout
    private lateinit var imageBox: LinearLayout
    private lateinit var homeActive: TextView
    private lateinit var diagnostics: LinearLayout
    private lateinit var pages: List<ScrollView>
    private val navItems = mutableListOf<TextView>()
    private var selected = 0
    private var checks: List<RootEngine.Check> = emptyList()
    private var busy=false
    private var resumed=false
    private var ready=false
    private var devices: List<RootEngine.Device> = emptyList()
    private val bg=Color.rgb(15,20,29); private val panel=Color.rgb(28,37,52)
    private val fg=Color.rgb(239,244,253); private val muted=Color.rgb(172,187,209)
    private val blue=Color.rgb(135,180,255); private val green=Color.rgb(111,224,166)
    private val ticker=object: Runnable { override fun run() { if(resumed) { if(ready && !busy) refresh(false); handler.postDelayed(this,5000) } } }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor=bg; window.navigationBarColor=bg
        val root=column(); root.setBackgroundColor(bg)
        val heading=column(); heading.setPadding(dp(20),dp(12),dp(20),dp(10))
        heading.addView(text("PocketUSB",26,fg,true)); heading.addView(text("VIRTUAL USB  /  0.2 ALPHA",11,blue,true)); root.addView(heading)
        progress=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal); progress.max=100; progress.visibility=View.GONE; root.addView(progress,LinearLayout.LayoutParams(-1,dp(4)))
        status=text("Проверка устройства",12,muted); status.setPadding(dp(20),0,dp(20),dp(6)); root.addView(status)
        val holder=FrameLayout(this); root.addView(holder,LinearLayout.LayoutParams(-1,0,1f))
        val containers=(0..3).map { column().apply { setPadding(dp(18),dp(4),dp(18),dp(18)) } }
        pages=containers.map { c -> ScrollView(this).apply { isFillViewport=true; addView(c); holder.addView(this,FrameLayout.LayoutParams(-1,-1)); visibility=View.GONE } }
        body=containers[0]; val system=card(body)
        header=text("ROOT / MSD: проверка",18,blue,true); system.addView(header)
        storage=text("Хранилище: —",14,muted); system.addView(storage)
        homeActive=text("Активные накопители: —",15,fg,true); system.addView(homeActive)
        section("Быстрые действия")
        tileRow(body,"＋","Создать USB",{createDialog(false)},"▣","Загрузочный USB",{bootDialog()})
        tileRow(body,"↗","Импорт образа",{pick()},"◎","Диагностика",{showPage(3); runDiagnosis()})
        button(body,"Обновить состояние") { refresh(true) }
        if(!Environment.isExternalStorageManager()) button(body,"Разрешить доступ к файлам") { permission() }
        body=containers[1]; section("Библиотека образов")
        tileRow(body,"＋","Новый IMG",{createDialog(false)},"↗","Импорт ISO / IMG",{pick()})
        imageBox=column(); body.addView(imageBox)
        body=containers[2]; section("Подключённые USB")
        activeBox=column(); body.addView(activeBox)
        button(body,"Обновить состояние") { refresh(true) }
        button(body,"Отключить все") { confirm("Отключение", "Сначала безопасно извлеки все флешки на компьютере.") { change("Отключение всех") { emptyList() } } }
        body=containers[3]; section("Совместимость устройства")
        diagnostics=column(); body.addView(diagnostics)
        diagnostics.addView(text("Запусти проверку совместимости.",14,muted))
        tileRow(body,"◎","Проверить",{runDiagnosis()},"↻","Запустить MSD",{repair(false)})
        button(body,"Восстановить политику MSD") { confirm("Восстановление MSD", "Запустить штатный sepatch MSD для текущего сеанса ROOT, только если отсутствует контекст msd_daemon. SELinux останется Enforcing. Извлеки флешки на ПК перед операцией. Изменение системной политики имеет риск несовместимости.") { repair(true) } }
        button(body,"Журнал операций") { logDialog() }
        val nav=LinearLayout(this); nav.orientation=LinearLayout.HORIZONTAL; nav.setPadding(dp(8),dp(6),dp(8),dp(8)); nav.setBackgroundColor(panel)
        listOf("⌂\nГлавная","▤\nОбразы","▣\nUSB","◎\nПроверка").forEachIndexed { i,label ->
            val t=text(label,13,muted,true); t.gravity=android.view.Gravity.CENTER; t.minHeight=dp(56)
            t.setOnClickListener { showPage(i); if(i==3 && checks.isEmpty() && !busy) runDiagnosis() }; nav.addView(t,LinearLayout.LayoutParams(0,-2,1f)); navItems.add(t)
        }; root.addView(nav); setContentView(root); showPage(0)
    }
    private fun showPage(i:Int) {
        selected=i; pages.forEachIndexed { j,p -> p.visibility=if(i==j) View.VISIBLE else View.GONE }
        navItems.forEachIndexed { j,t -> t.setTextColor(if(i==j) blue else muted); t.background=if(i==j) rounded(Color.rgb(38,53,78),14) else null }
    }
    private fun rounded(color:Int,radius:Int=16)=GradientDrawable().apply { setColor(color); cornerRadius=dp(radius).toFloat() }
    private fun tileRow(parent:LinearLayout,aIcon:String,aLabel:String,aAction:()->Unit,bIcon:String,bLabel:String,bAction:()->Unit) {
        val row=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        fun tile(icon:String,label:String,action:()->Unit) {
            val c=column(); c.background=rounded(panel); c.setPadding(dp(14),dp(12),dp(12),dp(12)); c.minimumHeight=dp(96)
            c.addView(text(icon,24,blue,true)); c.addView(text(label,14,fg,true)); c.setOnClickListener { if(!busy) action() else toast("Операция выполняется") }
            row.addView(c,LinearLayout.LayoutParams(0,-1,1f).apply { setMargins(dp(3),dp(4),dp(3),dp(4)) })
        }; tile(aIcon,aLabel,aAction); tile(bIcon,bLabel,bAction); parent.addView(row,LinearLayout.LayoutParams(-1,-2))
    }
    private fun runDiagnosis() {
        task("Диагностика") {
            val result=RootEngine.diagnose(abi)
            runOnUiThread { if(!isDestroyed) { checks=result; diagnostics.removeAllViews(); for(item in result) {
                val c=card(diagnostics); c.addView(text((when(item.state){"ok"->"✓  "; "error"->"×  "; else->"!  "})+item.name,15,if(item.state=="ok") green else if(item.state=="error") Color.rgb(255,131,145) else Color.rgb(242,194,106),true)); c.addView(text(item.detail,13,muted))
            } } }
        }
    }
    private fun repair(policy:Boolean) {
        task("Восстановление MSD") {
            val script=assets.open("msd-recover.sh").bufferedReader().use { it.readText() }
            val result=RootEngine.run("set -- "+(if(policy) "--repair-policy" else "--start-only")+"\n"+script,90)
            runOnUiThread { log(result.output) }
            check(result.code==0) { result.output.ifBlank { "Сервис не запущен" } }
            runOnUiThread { handler.postDelayed({ refresh(true) },300) }
        }
    }
    override fun onResume() { super.onResume(); resumed=true; handler.removeCallbacks(ticker); refresh(!ready); handler.postDelayed(ticker,5000) }
    override fun onPause() { resumed=false; handler.removeCallbacks(ticker); super.onPause() }
    override fun onDestroy() { handler.removeCallbacks(ticker); worker.shutdown(); super.onDestroy() }
    private fun dp(v:Int)=(v*resources.displayMetrics.density).toInt()
    private fun text(s:String,size:Int=15,color:Int=fg,bold:Boolean=false)=TextView(this).apply { text=s; textSize=size.toFloat(); setTextColor(color); if(bold) setTypeface(typeface,Typeface.BOLD); setPadding(0,dp(3),0,dp(3)); setTextIsSelectable(false) }
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun card(parent:LinearLayout)=column().also { c -> c.background=GradientDrawable().apply { setColor(panel); cornerRadius=dp(16).toFloat() }; c.setPadding(dp(14),dp(12),dp(14),dp(12)); parent.addView(c,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(10); bottomMargin=dp(6) }) }
    private fun section(s:String) { body.addView(text(s,20,fg,true).apply { setPadding(0,dp(14),0,0) }) }
    private fun button(parent:LinearLayout,label:String,action:()->Unit) {
        val t=text(label,14,blue,true); t.gravity=android.view.Gravity.CENTER; t.minHeight=dp(48); t.background=rounded(Color.rgb(34,48,70),12)
        t.setPadding(dp(12),dp(9),dp(12),dp(9)); t.setOnClickListener { if(busy) toast("Операция выполняется") else action() }
        parent.addView(t,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(8); bottomMargin=dp(3) })
    }
    private fun toast(s:String)=Toast.makeText(this,s,Toast.LENGTH_LONG).show()
    private fun permission() { if(Environment.isExternalStorageManager()) { toast("Доступ уже есть"); refresh(true); return }; runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,Uri.parse("package:$packageName"))) }.onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
    private fun hasFiles():Boolean { if(!Environment.isExternalStorageManager()) { permission(); return false }; return true }
    private fun log(s:String) { if(logs.size>=100) logs.removeFirst(); logs.addLast("${java.text.SimpleDateFormat("HH:mm:ss",Locale.ROOT).format(java.util.Date())}  $s") }
    private fun setBusy(value:Boolean,label:String="") { busy=value; progress.visibility=if(value) View.VISIBLE else View.GONE; progress.isIndeterminate=value; if(value) status.text=label }
    private fun task(label:String, reportError:Boolean=true, work:()->Unit) {
        if(busy || isDestroyed) return
        setBusy(true,label)
        worker.execute { try { work(); runOnUiThread { if(!isDestroyed) { setBusy(false); if(label!="Проверка состояния") status.text="Готово: $label"; if(reportError) log(label) } } }
            catch(e:Exception) { runOnUiThread { if(!isDestroyed) { setBusy(false); status.text="Операция не выполнена · см. журнал"; log("ОШИБКА: ${e.message ?: e}"); if(reportError) toast((e.message ?: e.toString()).take(200)) } } } }
    }
    private fun safePath(f:File):File { val c=f.canonicalFile; require(c.path.startsWith(shared.path+File.separator) && c.isFile && c.extension.lowercase(Locale.ROOT) in listOf("iso","img")) { "Разрешены только обычные ISO/IMG во внутренней общей памяти" }; return c }
    private fun fmt(n:Long):String = if(n>=Fat32.GIB) String.format(Locale.US,"%.2f ГиБ",n.toDouble()/Fat32.GIB) else String.format(Locale.US,"%.1f МиБ",n.toDouble()/1048576)
    private fun scan():List<File> {
        if(!Environment.isExternalStorageManager()) return emptyList()
        val dirs=listOf(shared,File(shared,"Download"),folder)
        return (dirs.flatMap { it.listFiles()?.toList() ?: emptyList() } + (prefs.getStringSet("paths",emptySet()) ?: emptySet()).map(::File))
            .mapNotNull { runCatching { safePath(it) }.getOrNull() }.filter { !it.name.startsWith(".") }.distinctBy { it.path }.sortedBy { it.name.lowercase(Locale.ROOT) }
    }
    private fun remember(f:File) { val paths=(prefs.getStringSet("paths",emptySet()) ?: emptySet()).toMutableSet(); paths.add(f.path); prefs.edit().putStringSet("paths",paths).apply() }
    private fun refresh(explicit:Boolean) {
        task("Проверка состояния",explicit) {
            val fs=runCatching { scan() }.getOrDefault(emptyList()); val space=StatFs(shared.path)
            val root=runCatching { RootEngine.checkRoot() }; val state=if(root.getOrDefault(false)) runCatching { RootEngine.active(abi) } else Result.failure(IllegalStateException(root.exceptionOrNull()?.message ?: "ROOT недоступен"))
            runOnUiThread { if(isDestroyed) return@runOnUiThread
                ready=state.isSuccess; devices=state.getOrDefault(emptyList())
                header.text=if(ready) "ROOT доступен  •  MSD работает" else if(root.getOrDefault(false)) "ROOT доступен  •  MSD недоступен" else "ROOT недоступен"
                header.setTextColor(if(ready) green else blue)
                storage.text="Свободно ${fmt(space.availableBytes)} из ${fmt(space.totalBytes)}"
                homeActive.text=if(ready) "Активные накопители: ${devices.size}" else "Активные накопители: неизвестно"
                status.text=if(!ready) "USB-сервис недоступен · открой Проверку" else if(!Environment.isExternalStorageManager()) "Разреши доступ к общей памяти" else "Подключено образов: ${devices.size}"
                render(fs,state.exceptionOrNull()?.message)
                if(!ready && explicit) log("Диагностика: ${state.exceptionOrNull()?.message}")
            }
        }
    }
    private fun render(files:List<File>, error:String?=null) {
        activeBox.removeAllViews(); imageBox.removeAllViews()
        if(!ready) activeBox.addView(text("Состояние неизвестно · открой Проверку",14,muted))
        else if(devices.isEmpty()) activeBox.addView(text("Нет подключённых накопителей",14,muted))
        for(d in devices) {
            val f=File(d.path); val c=card(activeBox); c.addView(text(f.name,17,green,true)); c.addView(text("${d.mode} · ${if(f.isFile) fmt(f.length()) else "размер недоступен"}",14,muted)); c.addView(text(d.path,12,muted))
            button(c,"Отключить") { confirm("Отключить ${f.name}?","Сначала безопасно извлеки все активные флешки на ПК: MSD может переподключить остальные устройства.") { change("Отключение") { list -> list.filterNot { same(it.path,d.path) } } } }
        }
        if(files.isEmpty()) imageBox.addView(text(if(Environment.isExternalStorageManager()) "Нет образов. Создай или добавь ISO/IMG." else "Нужен доступ к общей памяти.",14,muted))
        for(f in files) { val c=card(imageBox); c.addView(text(f.name,17,fg,true)); val a=devices.firstOrNull { same(it.path,f.path) }; c.addView(text("${fmt(f.length())} · ${a?.mode ?: if(ready) "не подключён" else "статус неизвестен"}",14,if(a!=null) green else muted)); c.addView(text(f.path,12,muted)); if(a==null && ready) { val row=LinearLayout(this); c.addView(row); val left=column(); val right=column(); row.addView(left,LinearLayout.LayoutParams(0,-2,1f)); row.addView(right,LinearLayout.LayoutParams(0,-2,1f)); button(left,"Подключить") { modeDialog(f) }; button(right,"SHA-256") { hash(f) } } }
    }
    private fun same(a:String,b:String)=runCatching { RootEngine.canonical(a)==RootEngine.canonical(b) }.getOrDefault(a==b)
    private fun change(label:String, transform:(List<RootEngine.Device>)->List<RootEngine.Device>) {
        task(label) {
            val old=RootEngine.active(abi); val next=transform(old)
            next.forEach { safePath(File(it.path)) }
            RootEngine.set(abi,next)
            runOnUiThread { handler.postDelayed({ refresh(false) },250) }
        }
    }
    private fun confirm(title:String,msg:String,yes:()->Unit) { AlertDialog.Builder(this).setTitle(title).setMessage(msg).setNegativeButton("Отмена",null).setPositiveButton("Продолжить") { _,_->yes() }.show() }
    private fun modeDialog(f:File) {
        val iso=f.extension.equals("iso",true); val modes=if(iso) arrayOf("disk-ro","cdrom") else arrayOf("disk-rw","disk-ro","cdrom")
        AlertDialog.Builder(this).setTitle("Режим: ${f.name}").setItems(modes.map { when(it) { "disk-rw"->"USB — чтение и запись"; "disk-ro"->"USB — только чтение"; else->"CD-ROM — только чтение" } }.toTypedArray()) { _,which ->
            val mode=modes[which]; val warnings=mutableListOf<String>()
            if(iso) warnings.add("Прямое подключение Windows ISO может не работать. Используй Ventoy.")
            if(mode=="cdrom" && f.length()>2L*Fat32.GIB) warnings.add("CD-ROM может обрезать большие образы.")
            if(mode=="disk-rw") warnings.add("Компьютер сможет менять содержимое IMG. Не редактируй его на телефоне одновременно.")
            warnings.add("Если другие флешки подключены, безопасно извлеки их на ПК перед изменением USB-конфигурации.")
            confirm("Подключение",warnings.joinToString("\n\n")) { change("Подключение ${f.name}") { old -> val safe=safePath(f); check(safe.length()>0) { "Пустой образ" }; old.filterNot { same(it.path,safe.path) }+RootEngine.Device(mode,safe.path) } }
        }.setNegativeButton("Отмена",null).show()
    }
    private fun createDialog(ventoy:Boolean) {
        if(!hasFiles()) return
        val layout=column(); layout.setPadding(dp(20),dp(8),dp(20),0)
        val name=EditText(this).apply { setSingleLine(); hint="Имя образа"; setText(if(ventoy) "Ventoy" else "MyUSB") }; layout.addView(name)
        layout.addView(text("Размер в ГиБ (1–128)",14,muted)); val size=EditText(this).apply { inputType=android.text.InputType.TYPE_CLASS_NUMBER; setText("8") }; layout.addView(size)
        layout.addView(text(if(ventoy) "Будет создан IMG для последующей установки Ventoy с компьютера." else "FAT32: максимум 4 ГиБ минус 1 байт на отдельный файл.",13,muted))
        AlertDialog.Builder(this).setTitle(if(ventoy) "Новый IMG для Ventoy" else "Новая FAT32-флешка").setView(layout).setNegativeButton("Отмена",null).setPositiveButton("Создать") { _,_->
            val n=name.text.toString().trim(); val g=size.text.toString().toIntOrNull()
            if(!n.matches(Regex("[\\p{L}\\p{N} _.-]{1,60}")) || n=="." || n==".." || g==null || g !in 1..128) { toast("Неверное имя или размер"); return@setPositiveButton }
            task("Создание ${n}.img") {
                check(folder.isDirectory || folder.mkdirs()) { "Не удалось создать папку PocketUSB" }
                check(folder.canonicalFile.parentFile==shared) { "Небезопасный путь папки" }
                val dest=File(folder,"$n.img"); check(!dest.exists() && dest.createNewFile()) { "Файл уже существует" }
                try { check(StatFs(folder.path).availableBytes>=g*Fat32.GIB+64*1048576L) { "Недостаточно места" }; Fat32.create(dest,g) } catch(e:Exception) { dest.delete(); throw e }
                remember(dest); runOnUiThread { handler.postDelayed({ refresh(false) },250); if(ventoy) toast("IMG создан. Подключи RW и установи Ventoy с ПК.") }
            }
        }.show()
    }
    private fun bootDialog() { AlertDialog.Builder(this).setTitle("Загрузочная флешка").setItems(arrayOf("Импорт готового Ventoy IMG / ISO","Создать IMG для установки Ventoy с ПК")) { _,i -> if(i==0) pick() else createDialog(true) }.setNegativeButton("Отмена",null).show() }
    private fun pick() { if(!hasFiles()) return; startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type="*/*"; putExtra(Intent.EXTRA_LOCAL_ONLY,true) },77) }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) { super.onActivityResult(requestCode,resultCode,data); if(requestCode!=77 || resultCode!=RESULT_OK) return; val uri=data?.data ?: return
        // The picker registers existing primary-storage files without duplicating multi-GB images.
        task("Импорт образа") {
            val id=runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull(); val path=if(id?.startsWith("primary:")==true) File(shared,id.substringAfter(':')) else null
            val f=path?.let { runCatching { safePath(it) }.getOrNull() } ?: error("Выбери ISO/IMG во внутренней памяти через раздел устройства, либо помести файл в Download или PocketUSB. Облачные и внешние провайдеры пока не поддерживаются.")
            remember(f); runOnUiThread { handler.postDelayed({ refresh(false) },250) }
        }
    }
    private fun hash(f:File) { task("SHA-256 ${f.name}") { check(RootEngine.active(abi).none { same(it.path,f.path) }) { "Сначала отключи накопитель" }; val d=java.security.MessageDigest.getInstance("SHA-256"); val bytes=ByteArray(1024*1024); var read=0L; val total=f.length(); f.inputStream().use { input -> while(true) { val n=input.read(bytes); if(n<0) break; d.update(bytes,0,n); read+=n; val p=(read*100/total.coerceAtLeast(1)).toInt(); runOnUiThread { progress.isIndeterminate=false; progress.progress=p } } }; val result=d.digest().joinToString(""){ "%02x".format(it) }; runOnUiThread { AlertDialog.Builder(this).setTitle("SHA-256").setMessage(result).setPositiveButton("OK",null).setNeutralButton("Копировать") { _,_-> (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("SHA-256",result)) }.show() } } }
    private fun logDialog() { val snapshot=logs.joinToString("\n"); AlertDialog.Builder(this).setTitle("Журнал • $abi • Android ${Build.VERSION.RELEASE}").setMessage(snapshot.ifBlank { "Журнал пуст" }).setPositiveButton("Закрыть",null).setNeutralButton("Копировать") { _,_-> (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("PocketUSB",snapshot)) }.setNegativeButton("USB-функции") { _,_-> task("USB-диагностика") { val r=RootEngine.functions(abi); runOnUiThread { AlertDialog.Builder(this).setTitle("Активные USB-функции").setMessage(r).setPositiveButton("OK",null).show() } } }.show() }
}
