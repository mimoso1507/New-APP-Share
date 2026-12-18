package com.ilmer.apkextractor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.Manifest
import java.io.File
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.text.format.Formatter
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val io = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    private var allApps: List<AppEntry> = emptyList()
    private val adapter = AppAdapter()

    private lateinit var search: EditText
    private lateinit var showSystem: CheckBox
    private lateinit var loading: ProgressBar

    /** App elegida mientras el usuario escoge dónde guardar el ZIP. */
    private var pendingExport: AppEntry? = null

    /** Carpetas de datos elegidas para la exportación en curso. */
    private val pendingExtras = mutableListOf<ExtraSource>()

    /** Paso actual al pedir carpetas de datos: 0 = Android/data, 1 = Android/obb, 2 = listo. */
    private var dataStep = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        search = findViewById(R.id.search)
        showSystem = findViewById(R.id.showSystem)
        loading = findViewById(R.id.loading)
        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ -> confirmExport(adapter.getItem(position)) }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })
        showSystem.setOnCheckedChangeListener { _, _ -> applyFilter() }

        savedInstanceState?.getString(KEY_PENDING)?.let { pkg -> restorePending(pkg) }
        savedInstanceState?.getStringArrayList(KEY_EXTRAS)?.mapNotNullTo(pendingExtras) { ExtraSource.deserialize(it) }
        dataStep = savedInstanceState?.getInt(KEY_STEP) ?: 0
        loadApps()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingExport?.let { outState.putString(KEY_PENDING, it.packageName) }
        outState.putStringArrayList(KEY_EXTRAS, ArrayList(pendingExtras.map { it.serialize() }))
        outState.putInt(KEY_STEP, dataStep)
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    // ---------- Lista de apps ----------

    private fun loadApps() {
        loading.visibility = View.VISIBLE
        io.execute {
            val pm = packageManager
            val apps = installedPackages(pm).mapNotNull { pi ->
                val ai = pi.applicationInfo ?: return@mapNotNull null
                if (ai.packageName == packageName) return@mapNotNull null
                AppEntry(
                    label = ai.loadLabel(pm).toString(),
                    packageName = ai.packageName,
                    versionName = pi.versionName ?: "?",
                    versionCode = versionCodeOf(pi),
                    isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0,
                    info = ai,
                )
            }.sortedBy { it.label.lowercase() }
            main.post {
                allApps = apps
                loading.visibility = View.GONE
                applyFilter()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun versionCodeOf(pi: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun installedPackages(pm: PackageManager) =
        if (Build.VERSION.SDK_INT >= 33) pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
        else pm.getInstalledPackages(0)

    private fun applyFilter() {
        val q = search.text.toString().trim().lowercase()
        val withSystem = showSystem.isChecked
        adapter.items = allApps.filter { app ->
            (withSystem || !app.isSystem) &&
                (q.isEmpty() || app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q))
        }
    }

    // ---------- Exportar ----------

    private fun confirmExport(app: AppEntry) {
        val msg = buildString {
            appendLine("Paquete: ${app.packageName}")
            appendLine("Versión: ${app.versionName}")
            appendLine("Archivos APK: ${app.apkFiles.size}${if (app.isSplit) " (split APKs)" else ""}")
            append("Tamaño: ${Formatter.formatFileSize(this@MainActivity, app.totalBytes)}")
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        box.addView(TextView(this).apply { text = msg })
        val withData = CheckBox(this).apply {
            text = "Incluir también los datos descargados (Android/data y Android/obb)"
        }
        box.addView(withData)
        AlertDialog.Builder(this)
            .setTitle(app.label)
            .setView(box)
            .setPositiveButton("Guardar ZIP") { _, _ ->
                pendingExtras.clear()
                if (withData.isChecked) startDataFlow(app) else askWhereToSave(app)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---------- Datos extra (Android/data y Android/obb) ----------

    private fun startDataFlow(app: AppEntry) {
        pendingExport = app
        dataStep = 0
        if (Build.VERSION.SDK_INT in 23..29 &&
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), REQ_PERM)
        } else {
            continueDataFlow()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Sin permiso de almacenamiento: se guardan solo los APK", Toast.LENGTH_LONG).show()
            }
            continueDataFlow()
        }
    }

    private fun continueDataFlow() {
        val app = pendingExport ?: return
        val kinds = listOf("data", "obb")
        while (dataStep < kinds.size) {
            val kind = kinds[dataStep]
            val dir = File(Environment.getExternalStorageDirectory(), "Android/$kind/${app.packageName}")
            if (Build.VERSION.SDK_INT <= 29) {
                // Android 10 o anterior: se lee directo si la carpeta existe.
                if (dir.isDirectory && dir.list() != null) {
                    pendingExtras += ExtraSource.Folder(dir, "datos/Android/$kind/${app.packageName}/")
                }
                dataStep++
                continue
            }
            // Android 11 o superior: hay que elegir la carpeta con el selector del sistema.
            askForTree(app, kind)
            return
        }
        dataStep = 0
        askWhereToSave(app)
    }

    private fun askForTree(app: AppEntry, kind: String) {
        val path = "Android/$kind/${app.packageName}"
        val note = if (Build.VERSION.SDK_INT >= 33) {
            "\n\nOjo: en Android 13 o superior el sistema normalmente no deja abrir Android/$kind de otras apps. " +
                "Si te dice \"No se puede usar esta carpeta\", toca Omitir. También puedes elegir otra carpeta donde " +
                "la app guarde cosas (por ejemplo una carpeta en Descargas)."
        } else ""
        AlertDialog.Builder(this)
            .setTitle(if (kind == "data") "Datos de la app (1 de 2)" else "Archivos OBB (2 de 2)")
            .setMessage(
                "Te abro el selector de carpetas en:\n$path\n\n" +
                    "Si la carpeta existe, toca \"Usar esta carpeta\" y luego \"Permitir\". " +
                    "Si no existe o no la ves, vuelve atrás y se omite." + note
            )
            .setPositiveButton("Elegir carpeta") { _, _ -> launchTreePicker(path) }
            .setNegativeButton("Omitir") { _, _ ->
                dataStep++
                continueDataFlow()
            }
            .setCancelable(false)
            .show()
    }

    private fun launchTreePicker(path: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (Build.VERSION.SDK_INT >= 26) {
                putExtra(
                    DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:$path"),
                )
            }
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_TREE)
        } catch (e: Exception) {
            Toast.makeText(this, "No se pudo abrir el selector de carpetas", Toast.LENGTH_SHORT).show()
            dataStep++
            continueDataFlow()
        }
    }

    private fun askWhereToSave(app: AppEntry) {
        pendingExport = app
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, ApkZipper.suggestedFileName(app))
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_SAVE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_TREE) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) pendingExtras += ExtraSource.Tree(uri)
            dataStep++
            continueDataFlow()
            return
        }
        if (requestCode != REQ_SAVE) return
        val app = pendingExport
        pendingExport = null
        val uri = data?.data
        val extras = pendingExtras.toList()
        pendingExtras.clear()
        if (resultCode == RESULT_OK && app != null && uri != null) export(app, uri, extras)
    }

    private fun restorePending(pkg: String) {
        try {
            val pm = packageManager
            @Suppress("DEPRECATION")
            val pi = pm.getPackageInfo(pkg, 0)
            val ai = pi.applicationInfo ?: return
            pendingExport = AppEntry(
                label = ai.loadLabel(pm).toString(),
                packageName = pkg,
                versionName = pi.versionName ?: "?",
                versionCode = versionCodeOf(pi),
                isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                info = ai,
            )
        } catch (_: Exception) {
        }
    }

    private fun export(app: AppEntry, uri: Uri, extras: List<ExtraSource>) {
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        val label = TextView(this).apply { text = "Preparando…" }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            addView(bar)
            addView(label)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Extrayendo ${app.label}")
            .setView(box)
            .setCancelable(false)
            .show()

        io.execute {
            var lastUpdate = 0L
            val result = runCatching {
                val out = contentResolver.openOutputStream(uri, "w")
                    ?: error("No se pudo abrir el archivo de destino")
                out.use { stream ->
                    ApkZipper.writeZip(this, app, stream, extras) { done, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 100 || done == total) {
                            lastUpdate = now
                            main.post {
                                bar.progress = if (total > 0) (done * 1000 / total).toInt() else 0
                                label.text = "${Formatter.formatFileSize(this, done)} / ${Formatter.formatFileSize(this, total)}"
                            }
                        }
                    }
                }
            }
            main.post {
                if (isFinishing) return@post
                dialog.dismiss()
                result.onSuccess { showDone(app, uri) }
                    .onFailure { e ->
                        AlertDialog.Builder(this)
                            .setTitle("No se pudo extraer")
                            .setMessage(e.message ?: e.toString())
                            .setPositiveButton("OK", null)
                            .show()
                    }
            }
        }
    }

    private fun showDone(app: AppEntry, uri: Uri) {
        AlertDialog.Builder(this)
            .setTitle("ZIP listo")
            .setMessage("Se guardó ${ApkZipper.suggestedFileName(app)}.\n\nPuedes compartirlo directamente o buscarlo en la carpeta que elegiste.")
            .setPositiveButton("Compartir") { _, _ -> share(uri) }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun share(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(send, "Compartir ZIP"))
        } catch (e: Exception) {
            Toast.makeText(this, "No hay apps para compartir", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- Adaptador ----------

    private inner class AppAdapter : BaseAdapter() {
        var items: List<AppEntry> = emptyList()
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        private val icons = LruCache<String, Drawable>(150)

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_app, parent, false)
            val app = items[position]
            view.findViewById<TextView>(R.id.name).text = app.label
            view.findViewById<TextView>(R.id.pkg).text = app.packageName
            view.findViewById<TextView>(R.id.details).text = buildString {
                append("v${app.versionName} · ${Formatter.formatFileSize(this@MainActivity, app.totalBytes)}")
                if (app.isSplit) append(" · ${app.apkFiles.size} APKs")
                if (app.isSystem) append(" · sistema")
            }

            val iconView = view.findViewById<ImageView>(R.id.icon)
            iconView.tag = app.packageName
            val cached = icons.get(app.packageName)
            if (cached != null) {
                iconView.setImageDrawable(cached)
            } else {
                iconView.setImageDrawable(null)
                io.execute {
                    val d = runCatching { app.info.loadIcon(packageManager) }.getOrNull() ?: return@execute
                    main.post {
                        icons.put(app.packageName, d)
                        if (iconView.tag == app.packageName) iconView.setImageDrawable(d)
                    }
                }
            }
            return view
        }
    }

    companion object {
        private const val REQ_SAVE = 42
        private const val KEY_PENDING = "pending_pkg"
        private const val KEY_EXTRAS = "pending_extras"
        private const val KEY_STEP = "data_step"
        private const val REQ_TREE = 43
        private const val REQ_PERM = 44
        private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    }
}
