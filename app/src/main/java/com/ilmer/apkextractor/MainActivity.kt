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
        loadApps()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingExport?.let { outState.putString(KEY_PENDING, it.packageName) }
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
        AlertDialog.Builder(this)
            .setTitle(app.label)
            .setMessage(msg)
            .setPositiveButton("Guardar ZIP") { _, _ -> askWhereToSave(app) }
            .setNegativeButton("Cancelar", null)
            .show()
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
        if (requestCode != REQ_SAVE) return
        val app = pendingExport
        pendingExport = null
        val uri = data?.data
        if (resultCode == RESULT_OK && app != null && uri != null) export(app, uri)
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

    private fun export(app: AppEntry, uri: Uri) {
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
                    ApkZipper.writeZip(this, app, stream) { done, total ->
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
    }
}
