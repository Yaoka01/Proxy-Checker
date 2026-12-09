package com.bakarma.proxycheck

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.URL
import java.net.HttpURLConnection

class MainActivity : AppCompatActivity() {

    private sealed class Row {
        data class Header(val title: String) : Row()
        data class Item(val entry: ProxyEntry) : Row()
    }

    private val allEntries = mutableListOf<ProxyEntry>()
    private var rows: List<Row> = emptyList()
    private lateinit var adapter: ProxyAdapter
    private lateinit var summary: TextView
    private lateinit var chipGroup: ChipGroup
    private lateinit var spinnerCountry: Spinner
    private lateinit var checkSort: CheckBox
    private lateinit var checkGroup: CheckBox
    private lateinit var btnCheck: Button
    private lateinit var btnStop: Button

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var checkJob: Job? = null
    private var pendingConnect: ProxyEntry? = null

    private val filePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.bufferedReader()?.readText() ?: ""
            }
            addImported(text)
        }
    }

    private val exportPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@registerForActivityResult
        val live = allEntries.filter { it.status == CheckStatus.LIVE }
        scope.launch(Dispatchers.IO) {
            contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { w ->
                live.forEach { w.write(it.toLine()); w.newLine() }
            }
        }
        toast("${live.size} proxy live diexport")
    }

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val entry = pendingConnect
        pendingConnect = null
        if (res.resultCode == Activity.RESULT_OK && entry != null) startVpn(entry)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        summary = findViewById(R.id.textSummary)
        chipGroup = findViewById(R.id.chipGroupStatus)
        spinnerCountry = findViewById(R.id.spinnerCountry)
        checkSort = findViewById(R.id.checkSortLatency)
        checkGroup = findViewById(R.id.checkGroupCountry)
        btnCheck = findViewById(R.id.btnCheck)
        btnStop = findViewById(R.id.btnStopCheck)

        val recycler = findViewById<RecyclerView>(R.id.recycler)
        recycler.layoutManager = LinearLayoutManager(this)
        adapter = ProxyAdapter { entry -> showEntryActions(entry) }
        recycler.adapter = adapter

        chipGroup.setOnCheckedStateChangeListener { _, _ -> refreshList() }
        spinnerCountry.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = refreshList()
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
        checkSort.setOnCheckedChangeListener { _, _ -> refreshList() }
        checkGroup.setOnCheckedChangeListener { _, _ -> refreshList() }

        findViewById<Button>(R.id.btnImport).setOnClickListener { showImportDialog() }
        findViewById<Button>(R.id.btnScrape).setOnClickListener { showScrapeDialog() }
        findViewById<Button>(R.id.btnBrowser).setOnClickListener {
            startActivity(Intent(this, BrowserActivity::class.java))
        }
        btnCheck.setOnClickListener { startChecking() }
        btnStop.setOnClickListener { scope.launch { checkJob?.cancelAndJoin() } }
        findViewById<Button>(R.id.btnExportLive).setOnClickListener {
            if (allEntries.none { it.status == CheckStatus.LIVE }) toast("Belum ada proxy live")
            else exportPicker.launch("proxy-live.txt")
        }
        findViewById<Button>(R.id.btnDeleteDead).setOnClickListener {
            val before = allEntries.size
            allEntries.removeAll { it.status == CheckStatus.DEAD }
            toast("Dihapus ${before - allEntries.size} proxy dead")
            refreshCountrySpinner(); refreshList()
        }
        findViewById<Button>(R.id.btnDisconnect).setOnClickListener {
            startService(Intent(this, ProxyVpnService::class.java).setAction(ProxyVpnService.ACTION_STOP))
            toast("VPN diputus")
        }
        refreshCountrySpinner()
        refreshList()
    }

    private fun statusFilter(): String = when (chipGroup.checkedChipId) {
        R.id.chipLive -> "Live"
        R.id.chipDead -> "Dead"
        R.id.chipUnchecked -> "Belum dicek"
        else -> "Semua"
    }

    // ---------------- import & scrape ----------------

    private fun showImportDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_import, null)
        val editText = view.findViewById<EditText>(R.id.editImportText)
        val editUrl = view.findViewById<EditText>(R.id.editImportUrl)
        val dialog = AlertDialog.Builder(this)
            .setTitle("Import proxy list")
            .setView(view)
            .setPositiveButton("Import teks") { _, _ -> addImported(editText.text.toString()) }
            .setNegativeButton("Batal", null)
            .create()
        view.findViewById<Button>(R.id.btnImportFile).setOnClickListener {
            dialog.dismiss(); filePicker.launch("text/plain")
        }
        view.findViewById<Button>(R.id.btnImportUrl).setOnClickListener {
            val url = editUrl.text.toString().trim()
            if (url.isEmpty()) { toast("Isi URL dulu"); return@setOnClickListener }
            dialog.dismiss()
            fetchAndAdd(url)
        }
        dialog.show()
    }

    private fun showScrapeDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 8)
        }
        val boxes = ScrapeSources.SOURCES.map { src ->
            CheckBox(this).apply {
                text = "${src.name} (${src.type.name.lowercase()})"
                tag = src
            }.also { container.addView(it) }
        }
        val customUrl = EditText(this).apply {
            hint = "atau URL list mentah lain (raw .txt)"
            setSingleLine(true)
        }
        container.addView(customUrl)
        val note = TextView(this).apply {
            text = "List publik kualitasnya campur & cepat mati — habis scrape langsung Check."
            textSize = 12f
        }
        container.addView(note)

        AlertDialog.Builder(this)
            .setTitle("Scrape proxy gratisan")
            .setView(container)
            .setPositiveButton("Ambil") { _, _ ->
                val chosen = boxes.filter { it.isChecked }.map { it.tag as ScrapeSources.Source }
                val custom = customUrl.text.toString().trim()
                if (chosen.isEmpty() && custom.isEmpty()) { toast("Pilih minimal satu sumber"); return@setPositiveButton }
                scope.launch {
                    for (src in chosen) {
                        try {
                            val text = withContext(Dispatchers.IO) { downloadText(src.url) }
                            addImported(text, src.type, quiet = true)
                            toast("${src.name}: selesai")
                        } catch (e: Exception) {
                            toast("${src.name} gagal: ${e.message}")
                        }
                    }
                    if (custom.isNotEmpty()) fetchAndAdd(custom)
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun fetchAndAdd(url: String, defaultType: ProxyType = ProxyType.UNKNOWN) {
        scope.launch {
            try {
                val parsedUrl = URL(url)
                require(parsedUrl.protocol == "http" || parsedUrl.protocol == "https") {
                    "Hanya URL HTTP/HTTPS yang didukung"
                }
                val text = withContext(Dispatchers.IO) { downloadText(url) }
                addImported(text, defaultType)
            } catch (e: Exception) {
                toast("Gagal ambil URL: ${e.message}")
            }
        }
    }

    /** Bounded HTTP fetch so a bad/custom source cannot hang forever or exhaust memory. */
    private fun downloadText(rawUrl: String): String {
        val url = URL(rawUrl)
        require(url.protocol == "http" || url.protocol == "https") { "URL harus HTTP/HTTPS" }
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", "ProxyChecker/2.1 Android")
        }
        try {
            val code = connection.responseCode
            require(code in 200..299) { "HTTP $code" }
            val output = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 4 * 1024 * 1024) { "File list melebihi batas 4 MB" }
                    output.write(buffer, 0, count)
                }
            }
            return output.toString(Charsets.UTF_8.name())
        } finally {
            connection.disconnect()
        }
    }

    private fun addImported(text: String, defaultType: ProxyType = ProxyType.UNKNOWN, quiet: Boolean = false) {
        val parsed = ProxyEntry.parseList(text, defaultType)
        if (parsed.isEmpty()) { if (!quiet) toast("Tidak ada proxy valid di list itu"); return }
        var added = 0
        for (p in parsed) {
            val duplicate = allEntries.any {
                it.host.equals(p.host, ignoreCase = true) && it.port == p.port &&
                    it.type == p.type && it.username == p.username && it.password == p.password
            }
            if (!duplicate) { allEntries.add(p); added++ }
        }
        if (!quiet) toast("$added proxy ditambahkan (${parsed.size - added} duplikat dilewati)")
        refreshCountrySpinner(); refreshList()
    }

    // ---------------- checking ----------------

    private fun startChecking() {
        if (checkJob?.isActive == true) { toast("Checker sedang berjalan"); return }
        val targets = allEntries.filter { it.status != CheckStatus.CHECKING }
        if (targets.isEmpty()) { toast("List kosong — import atau scrape dulu"); return }
        btnCheck.isEnabled = false; btnStop.isEnabled = true
        targets.forEach { it.status = CheckStatus.CHECKING }
        refreshList()
        val gate = Semaphore(30)
        checkJob = scope.launch {
            try {
                // Phase 1: basic check + geo
                targets.map { entry ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val r = ProxyChecker.check(entry, timeoutMs = 10_000)
                            withContext(Dispatchers.Main) {
                                if (r.live) {
                                    entry.status = CheckStatus.LIVE
                                    if (r.detectedType != null && r.detectedType != ProxyType.UNKNOWN)
                                        entry.type = r.detectedType
                                    entry.latencyMs = r.latencyMs
                                    entry.exitIp = r.exitIp
                                    entry.country = r.country
                                    entry.countryCode = r.countryCode
                                    entry.city = r.city
                                    entry.isp = r.isp
                                    entry.asn = r.asn
                                    entry.error = null
                                } else {
                                    entry.status = CheckStatus.DEAD
                                    entry.latencyMs = -1
                                    entry.error = r.error
                                }
                                refreshCountrySpinner(); refreshList()
                            }
                        }
                    }
                }.awaitAll()
                // Phase 2: big-site access for the live ones
                val liveNow = targets.filter { it.status == CheckStatus.LIVE }
                if (liveNow.isNotEmpty()) {
                    toast("Fase 2: cek akses Google/YouTube/GitHub/Muse/Meta buat ${liveNow.size} proxy live…")
                    val gate2 = Semaphore(10)
                    liveNow.map { entry ->
                        async(Dispatchers.IO) {
                            gate2.withPermit {
                                val res = SiteChecker.checkAll(entry)
                                withContext(Dispatchers.Main) {
                                    entry.siteAccess = res.toMutableMap()
                                    refreshList()
                                }
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    allEntries.forEach {
                        if (it.status == CheckStatus.CHECKING) it.status = CheckStatus.UNCHECKED
                    }
                    btnCheck.isEnabled = true; btnStop.isEnabled = false
                    refreshCountrySpinner(); refreshList()
                }
            }
        }
    }

    // ---------------- list / grouping ----------------

    private fun refreshCountrySpinner() {
        val countries = listOf("Semua negara") + allEntries
            .mapNotNull { it.countryCode }
            .distinct().sorted()
        val current = spinnerCountry.selectedItem?.toString()
        spinnerCountry.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, countries
        )
        val idx = countries.indexOf(current)
        if (idx >= 0) spinnerCountry.setSelection(idx)
    }

    private fun refreshList() {
        val sf = statusFilter()
        val countryFilter = spinnerCountry.selectedItem?.toString() ?: "Semua negara"
        var list = allEntries.filter { e ->
            val okStatus = when (sf) {
                "Live" -> e.status == CheckStatus.LIVE
                "Dead" -> e.status == CheckStatus.DEAD
                "Belum dicek" -> e.status == CheckStatus.UNCHECKED
                else -> true
            }
            val okCountry = countryFilter == "Semua negara" || e.countryCode == countryFilter
            okStatus && okCountry
        }
        if (checkSort.isChecked) {
            list = list.sortedWith(compareBy({ it.status != CheckStatus.LIVE },
                { if (it.latencyMs < 0) Long.MAX_VALUE else it.latencyMs }))
        }
        rows = if (checkGroup.isChecked) {
            val grouped = list.groupBy { e ->
                when {
                    e.status == CheckStatus.DEAD -> "❌ Dead"
                    e.status == CheckStatus.UNCHECKED || e.status == CheckStatus.CHECKING -> "❔ Belum dicek"
                    else -> "${e.flagEmoji()} ${e.country ?: e.countryCode ?: "Tidak diketahui"}"
                }
            }
            val order = grouped.keys.sortedWith(compareBy(
                { k -> when { k.startsWith("❌") -> 2; k.startsWith("❔") -> 3; else -> 1 } },
                { it }
            ))
            order.flatMap { key ->
                listOf(Row.Header("$key — ${grouped[key]!!.size}")) +
                    grouped[key]!!.map { Row.Item(it) }
            }
        } else {
            list.map { Row.Item(it) }
        }
        adapter.notifyDataSetChanged()
        val live = allEntries.count { it.status == CheckStatus.LIVE }
        val dead = allEntries.count { it.status == CheckStatus.DEAD }
        val conn = ProxyVpnService.connectedLabel
        summary.text = "${allEntries.size} proxy • $live live • $dead dead" +
            (if (conn != null) " • 🔌 $conn" else "")
    }

    // ---------------- per-entry actions ----------------

    private fun showEntryActions(entry: ProxyEntry) {
        val title = "${entry.flagEmoji()} ${entry.host}:${entry.port}"
        val options = mutableListOf<String>()
        if (entry.status == CheckStatus.LIVE) {
            options += "Connect (semua aplikasi)"
            options += "Buka browser via proxy ini"
            options += "Speed test download"
            options += "Cek ulang akses situs besar"
        }
        options += "Copy proxy"
        options += "Hapus dari list"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Connect (semua aplikasi)" -> requestConnect(entry)
                    "Buka browser via proxy ini" -> {
                        val i = Intent(this, BrowserActivity::class.java).apply {
                            putExtra(BrowserActivity.EXTRA_HOST, entry.host)
                            putExtra(BrowserActivity.EXTRA_PORT, entry.port)
                            putExtra(BrowserActivity.EXTRA_TYPE, entry.type.name)
                        }
                        startActivity(i)
                    }
                    "Speed test download" -> runSpeedTest(entry)
                    "Cek ulang akses situs besar" -> {
                        toast("Mengecek akses situs…")
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { SiteChecker.checkAll(entry) }
                            entry.siteAccess = res.toMutableMap()
                            refreshList()
                            val ok = res.count { it.value }
                            toast("Akses situs: $ok/${res.size} bisa")
                        }
                    }
                    "Copy proxy" -> {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm.setPrimaryClip(ClipData.newPlainText("proxy", entry.toLine()))
                        toast("Disalin: ${entry.toLine()}")
                    }
                    "Hapus dari list" -> {
                        allEntries.remove(entry); refreshCountrySpinner(); refreshList()
                    }
                }
            }
            .show()
    }

    private fun runSpeedTest(entry: ProxyEntry) {
        toast("Speed test via ${entry.host}:${entry.port} (download 2 MB)…")
        scope.launch {
            val mbps = withContext(Dispatchers.IO) { SpeedTester.testDownload(entry) }
            entry.downloadMbps = mbps
            refreshList()
            if (mbps > 0) toast("Speed: ${"%.1f".format(mbps)} Mbps")
            else toast("Speed test gagal — proxy terlalu lambat / putus")
        }
    }

    private fun requestConnect(entry: ProxyEntry) {
        if (entry.type == ProxyType.UNKNOWN) {
            toast("Tipe proxy belum ketahuan — Check dulu sampai live")
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            pendingConnect = entry
            vpnPermission.launch(prepare)
        } else startVpn(entry)
    }

    private fun startVpn(entry: ProxyEntry) {
        val intent = Intent(this, ProxyVpnService::class.java).apply {
            action = ProxyVpnService.ACTION_START
            putExtra(ProxyVpnService.EXTRA_HOST, entry.host)
            putExtra(ProxyVpnService.EXTRA_PORT, entry.port)
            putExtra(ProxyVpnService.EXTRA_TYPE, entry.type.name)
            putExtra(ProxyVpnService.EXTRA_USER, entry.username)
            putExtra(ProxyVpnService.EXTRA_PASS, entry.password)
        }
        ContextCompat.startForegroundService(this, intent)
        toast("Menghubungkan ke ${entry.host}:${entry.port}… cek whoer buat verifikasi")
        scope.launch { kotlinx.coroutines.delay(1500); refreshList() }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------- adapter ----------------

    inner class ProxyAdapter(private val onClick: (ProxyEntry) -> Unit) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        inner class HeaderVH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.textHeader)
        }

        inner class ItemVH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.textTitle)
            val detail: TextView = view.findViewById(R.id.textDetail)
            val sites: TextView = view.findViewById(R.id.textSites)
        }

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Header -> 0
            is Row.Item -> 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == 0) {
                HeaderVH(inflater.inflate(R.layout.item_header, parent, false))
            } else {
                ItemVH(inflater.inflate(R.layout.item_proxy, parent, false))
            }
        }

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Header -> (holder as HeaderVH).title.text = row.title
                is Row.Item -> {
                    val e = row.entry
                    val vh = holder as ItemVH
                    val statusIcon = when (e.status) {
                        CheckStatus.LIVE -> "🟢"
                        CheckStatus.DEAD -> "🔴"
                        CheckStatus.CHECKING -> "🟡"
                        CheckStatus.UNCHECKED -> "⚪"
                    }
                    val typeLabel = if (e.type == ProxyType.UNKNOWN) "?" else e.type.name
                    vh.title.text = "$statusIcon ${e.host}:${e.port} • $typeLabel" +
                        (if (e.latencyMs >= 0) " • ${e.latencyMs} ms (${e.speedCategory()})" else "") +
                        (if (e.downloadMbps > 0) " • ⬇ ${"%.1f".format(e.downloadMbps)} Mbps" else "")
                    vh.detail.text = when (e.status) {
                        CheckStatus.LIVE -> listOfNotNull(
                            e.exitIp?.let { "exit $it" },
                            listOfNotNull(e.city, e.country).joinToString(", ").ifEmpty { null },
                            e.isp
                        ).joinToString(" • ")
                        CheckStatus.DEAD -> "dead — ${e.error ?: "no response"}"
                        CheckStatus.CHECKING -> "lagi dicek…"
                        CheckStatus.UNCHECKED -> "belum dicek"
                    }
                    val sa = e.siteAccess
                    vh.sites.text = when {
                        e.status != CheckStatus.LIVE -> ""
                        sa == null -> "situs: belum dicek"
                        else -> SiteChecker.SITES.joinToString("  ") { site ->
                            val ok = sa[site.name]
                            "${site.name} ${if (ok == true) "✅" else "❌"}"
                        }
                    }
                    vh.itemView.setOnClickListener { onClick(e) }
                }
            }
        }
    }
}
