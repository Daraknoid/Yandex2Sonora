package com.yandex2sonora.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("yandex2sonora_prefs", Context.MODE_PRIVATE) }

    private var yaToken: String? = null
    private var yaAccount: YaAccount? = null
    private var yaPlaylists: List<YaPlaylist> = emptyList()
    private val selectedPlaylistIds = linkedSetOf<String>()

    private val localTracksMap = linkedMapOf<String, LocalAudioTrack>()
    private var lastBuiltPackage: BuiltSonoraPackage? = null
    private var wifiServer: SonoraWifiServer? = null

    // UI refs
    private lateinit var tvYandexStatus: TextView
    private lateinit var btnLoginYandex: Button
    private lateinit var btnRefreshYandex: Button
    private lateinit var llPlaylistsContainer: LinearLayout
    private lateinit var llPlaylistSelectTools: LinearLayout
    private lateinit var btnSelectAllPl: Button
    private lateinit var btnClearAllPl: Button

    private lateinit var tvLocalStatus: TextView
    private lateinit var btnScanLocal: Button
    private lateinit var btnPickFolder: Button
    private lateinit var btnPickFiles: Button
    private lateinit var cbIncludeAudio: CheckBox
    private lateinit var cbIncludeUnmatched: CheckBox
    private lateinit var cbGenrePlaylists: CheckBox

    private lateinit var btnBuildAndWifi: Button
    private lateinit var btnSaveZip: Button
    private lateinit var btnSaveJsonCsv: Button
    private lateinit var btnSharePackage: Button

    private lateinit var cardWifiBridge: LinearLayout
    private lateinit var ivQrCode: ImageView
    private lateinit var tvWifiUrl: TextView
    private lateinit var btnCopyWifiUrl: Button
    private lateinit var btnStopWifi: Button

    private lateinit var pbWork: ProgressBar
    private lateinit var tvWorkStatus: TextView
    private lateinit var tvLog: TextView

    private val authLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            val token = res.data?.getStringExtra(AuthWebViewActivity.EXTRA_TOKEN).orEmpty()
            if (token.isNotBlank()) {
                yaToken = token
                prefs.edit().putString("ya_token", token).apply()
                appendLog("Токен Яндекс Музыки получен. Загружаю плейлисты...")
                loadYandexPlaylists()
            }
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            scanDeviceAudio()
        } else {
            toast("Нет разрешения на чтение аудио. Можно выбрать папку вручную.")
            appendLog("Разрешение на медиатеку не выдано — используй «Добавить папку» или «Выбрать файлы».")
        }
    }

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            scanFolderUri(uri)
        }
    }

    private val filesPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            addPickedFiles(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupListeners()

        yaToken = prefs.getString("ya_token", null)
        if (!yaToken.isNullOrBlank()) {
            tvYandexStatus.text = "Яндекс Музыка: сохранённая сессия — проверяю..."
            loadYandexPlaylists()
        }
        updateLocalAudioSummary()
    }

    override fun onDestroy() {
        wifiServer?.stop()
        wifiServer = null
        super.onDestroy()
    }

    private fun bindViews() {
        tvYandexStatus = findViewById(R.id.tvYandexStatus)
        btnLoginYandex = findViewById(R.id.btnLoginYandex)
        btnRefreshYandex = findViewById(R.id.btnRefreshYandex)
        llPlaylistsContainer = findViewById(R.id.llPlaylistsContainer)
        llPlaylistSelectTools = findViewById(R.id.llPlaylistSelectTools)
        btnSelectAllPl = findViewById(R.id.btnSelectAllPl)
        btnClearAllPl = findViewById(R.id.btnClearAllPl)

        tvLocalStatus = findViewById(R.id.tvLocalStatus)
        btnScanLocal = findViewById(R.id.btnScanLocal)
        btnPickFolder = findViewById(R.id.btnPickFolder)
        btnPickFiles = findViewById(R.id.btnPickFiles)
        cbIncludeAudio = findViewById(R.id.cbIncludeAudio)
        cbIncludeUnmatched = findViewById(R.id.cbIncludeUnmatched)
        cbGenrePlaylists = findViewById(R.id.cbGenrePlaylists)

        btnBuildAndWifi = findViewById(R.id.btnBuildAndWifi)
        btnSaveZip = findViewById(R.id.btnSaveZip)
        btnSaveJsonCsv = findViewById(R.id.btnSaveJsonCsv)
        btnSharePackage = findViewById(R.id.btnSharePackage)

        cardWifiBridge = findViewById(R.id.cardWifiBridge)
        ivQrCode = findViewById(R.id.ivQrCode)
        tvWifiUrl = findViewById(R.id.tvWifiUrl)
        btnCopyWifiUrl = findViewById(R.id.btnCopyWifiUrl)
        btnStopWifi = findViewById(R.id.btnStopWifi)

        pbWork = findViewById(R.id.pbWork)
        tvWorkStatus = findViewById(R.id.tvWorkStatus)
        tvLog = findViewById(R.id.tvLog)
    }

    private fun setupListeners() {
        btnLoginYandex.setOnClickListener {
            authLauncher.launch(Intent(this, AuthWebViewActivity::class.java))
        }

        btnRefreshYandex.setOnClickListener {
            if (yaToken.isNullOrBlank()) {
                authLauncher.launch(Intent(this, AuthWebViewActivity::class.java))
            } else {
                loadYandexPlaylists()
            }
        }

        btnSelectAllPl.setOnClickListener {
            selectedPlaylistIds.clear()
            yaPlaylists.forEach { selectedPlaylistIds.add(it.id) }
            renderPlaylistCheckboxes()
        }

        btnClearAllPl.setOnClickListener {
            selectedPlaylistIds.clear()
            renderPlaylistCheckboxes()
        }

        btnScanLocal.setOnClickListener {
            requestAudioPermissionAndScan()
        }

        btnPickFolder.setOnClickListener {
            folderPicker.launch(null)
        }

        btnPickFiles.setOnClickListener {
            filesPicker.launch(arrayOf("audio/*"))
        }

        btnBuildAndWifi.setOnClickListener {
            runFullBuild(startWifiAfter = true, saveZipToDownloads = false, saveJsonOnly = false)
        }

        btnSaveZip.setOnClickListener {
            runFullBuild(startWifiAfter = false, saveZipToDownloads = true, saveJsonOnly = false)
        }

        btnSaveJsonCsv.setOnClickListener {
            runFullBuild(startWifiAfter = false, saveZipToDownloads = false, saveJsonOnly = true)
        }

        btnSharePackage.setOnClickListener {
            val pkg = lastBuiltPackage
            if (pkg == null) {
                toast("Сначала собери пакет или выгрузи плейлисты")
                return@setOnClickListener
            }
            val fileToShare = pkg.zipFile?.takeIf { it.exists() } ?: pkg.jsonFile
            shareFile(fileToShare)
        }

        btnCopyWifiUrl.setOnClickListener {
            val url = tvWifiUrl.text.toString()
            if (url.startsWith("http")) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Sonora Wi-Fi URL", url))
                toast("Ссылка скопирована")
            }
        }

        btnStopWifi.setOnClickListener {
            stopWifiServer()
            appendLog("Wi-Fi сервер остановлен.")
        }
    }

    // ---------- Step 1: Yandex Music ----------

    private fun loadYandexPlaylists() {
        val token = yaToken ?: return
        setBusy(true, "Подключаюсь к Яндекс Музыке...")
        lifecycleScope.launch {
            try {
                val api = YandexMusicApi(token)
                val (account, playlists) = withContext(Dispatchers.IO) {
                    val acc = api.fetchAccount()
                    val pls = api.fetchPlaylists(acc.uid)
                    acc to pls
                }
                yaAccount = account
                yaPlaylists = playlists
                selectedPlaylistIds.clear()
                playlists.forEach { selectedPlaylistIds.add(it.id) }

                tvYandexStatus.text = "Яндекс Музыка: ${account.displayName} (${playlists.size} плейлистов)"
                btnLoginYandex.text = "Сменить аккаунт"
                btnRefreshYandex.visibility = View.VISIBLE
                llPlaylistSelectTools.visibility = View.VISIBLE
                renderPlaylistCheckboxes()
                appendLog("Подключено: ${account.displayName}. Найдено плейлистов: ${playlists.size}.")
            } catch (e: Exception) {
                tvYandexStatus.text = "Яндекс Музыка: ошибка авторизации"
                appendLog("Ошибка Яндекс Музыки: ${e.message}")
                toast("Войдите в Яндекс Музыку заново")
            } finally {
                setBusy(false, "Готово")
            }
        }
    }

    private fun renderPlaylistCheckboxes() {
        llPlaylistsContainer.removeAllViews()
        for (pl in yaPlaylists) {
            val cb = CheckBox(this).apply {
                text = "${pl.title} (${pl.trackCount})"
                setTextColor(Color.parseColor("#F5F5F7"))
                isChecked = pl.id in selectedPlaylistIds
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedPlaylistIds.add(pl.id) else selectedPlaylistIds.remove(pl.id)
                }
            }
            llPlaylistsContainer.addView(cb)
        }
    }

    // ---------- Step 2: Local Audio Scanner ----------

    private fun requestAudioPermissionAndScan() {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            scanDeviceAudio()
        } else {
            audioPermissionLauncher.launch(perm)
        }
    }

    private fun scanDeviceAudio() {
        setBusy(true, "Сканирую аудиофайлы на устройстве...")
        lifecycleScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    LocalAudioScanner.scanMediaStore(this@MainActivity)
                }
                found.forEach { localTracksMap[it.id] = it }
                updateLocalAudioSummary()
                appendLog("Сканирование MediaStore завершено: найдено ${found.size} аудиофайлов.")
            } catch (e: Exception) {
                appendLog("Ошибка сканирования: ${e.message}")
            } finally {
                setBusy(false, "Готово")
            }
        }
    }

    private fun scanFolderUri(treeUri: Uri) {
        setBusy(true, "Читаю выбранную папку...")
        lifecycleScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    LocalAudioScanner.scanDocumentTree(this@MainActivity, treeUri)
                }
                found.forEach { localTracksMap[it.id] = it }
                updateLocalAudioSummary()
                appendLog("Из папки добавлено аудиофайлов: ${found.size}.")
            } catch (e: Exception) {
                appendLog("Ошибка чтения папки: ${e.message}")
            } finally {
                setBusy(false, "Готово")
            }
        }
    }

    private fun addPickedFiles(uris: List<Uri>) {
        setBusy(true, "Читаю выбранные файлы (${uris.size})...")
        lifecycleScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    LocalAudioScanner.scanPickedFiles(this@MainActivity, uris)
                }
                found.forEach { localTracksMap[it.id] = it }
                updateLocalAudioSummary()
                appendLog("Добавлено вручную аудиофайлов: ${found.size}.")
            } catch (e: Exception) {
                appendLog("Ошибка чтения файлов: ${e.message}")
            } finally {
                setBusy(false, "Готово")
            }
        }
    }

    private fun updateLocalAudioSummary() {
        val list = localTracksMap.values
        val totalBytes = list.sumOf { it.sizeBytes }
        tvLocalStatus.text = if (list.isEmpty()) {
            "Локальные аудиофайлы: пока не выбраны (нажми «Сканировать всю музыку» или «Добавить папку»)"
        } else {
            "Найдено локальных аудиофайлов: ${list.size} (${formatMb(totalBytes)})"
        }
    }

    // ---------- Step 3: Build Sonora Package + Wi-Fi Bridge ----------

    private fun runFullBuild(
        startWifiAfter: Boolean,
        saveZipToDownloads: Boolean,
        saveJsonOnly: Boolean
    ) {
        val chosenPlaylists = yaPlaylists.filter { it.id in selectedPlaylistIds }
        val localTracks = localTracksMap.values.toList()

        if (chosenPlaylists.isEmpty() && localTracks.isEmpty()) {
            toast("Войди в Яндекс Музыку или добавь локальные аудиофайлы")
            return
        }

        val includeAudio = !saveJsonOnly && cbIncludeAudio.isChecked && localTracks.isNotEmpty()
        val includeUnmatched = cbIncludeUnmatched.isChecked
        val genGenres = cbGenrePlaylists.isChecked

        setBusy(true, "Подготовка переноса...")
        lifecycleScope.launch {
            try {
                val exportedPlaylists = mutableListOf<ExportedPlaylistData>()

                if (chosenPlaylists.isNotEmpty() && !yaToken.isNullOrBlank() && yaAccount != null) {
                    val api = YandexMusicApi(yaToken!!)
                    val uid = yaAccount!!.uid
                    for ((i, pl) in chosenPlaylists.withIndex()) {
                        updateProgress("Читаю «${pl.title}» (${i + 1}/${chosenPlaylists.size})...", i, chosenPlaylists.size)
                        val tracks = withContext(Dispatchers.IO) {
                            api.fetchPlaylistTracks(uid, pl) { done, total ->
                                runOnUiThread {
                                    updateProgress("«${pl.title}»: $done / $total треков", done, total)
                                }
                            }
                        }
                        exportedPlaylists.add(ExportedPlaylistData(pl, tracks))
                        appendLog("✓ «${pl.title}»: ${tracks.size} треков")
                    }
                }

                val built = withContext(Dispatchers.IO) {
                    SonoraBundleBuilder.buildPackage(
                        context = this@MainActivity,
                        yandexPlaylists = exportedPlaylists,
                        localAudioTracks = localTracks,
                        includeAudioInZip = includeAudio,
                        includeUnmatchedLocalAudio = includeUnmatched,
                        generateGenrePlaylists = genGenres
                    ) { stage, cur, tot ->
                        runOnUiThread { updateProgress(stage, cur, tot) }
                    }
                }

                lastBuiltPackage = built
                btnSharePackage.isEnabled = true

                appendLog(
                    "Пакет собран: плейлистов ${built.playlistsCount}, треков ЯМ ${built.totalTracksCount}, " +
                        "связано совпадений ${built.matchedTracksCount}, аудио в ZIP: ${built.includedAudioCount}" +
                        if (built.totalZipBytes > 0) " (${formatMb(built.totalZipBytes)})" else ""
                )

                if (saveZipToDownloads) {
                    withContext(Dispatchers.IO) {
                        val zf = built.zipFile
                        if (zf != null && zf.exists()) {
                            val dest = SonoraBundleBuilder.copyToDownloads(
                                this@MainActivity, zf, "sonora-bundle.zip", "application/zip"
                            )
                            runOnUiThread {
                                appendLog("Сохранено в $dest")
                                toast("ZIP сохранён в Загрузки/Sonora/")
                            }
                        } else {
                            val destJson = SonoraBundleBuilder.copyToDownloads(
                                this@MainActivity, built.jsonFile, "sonora-export.json", "application/json"
                            )
                            runOnUiThread {
                                appendLog("Локальных аудио не было — сохранён JSON: $destJson")
                                toast("JSON сохранён в Загрузки/Sonora/")
                            }
                        }
                    }
                }

                if (saveJsonOnly) {
                    withContext(Dispatchers.IO) {
                        val pJson = SonoraBundleBuilder.copyToDownloads(
                            this@MainActivity, built.jsonFile, "sonora-export.json", "application/json"
                        )
                        val pCsv = SonoraBundleBuilder.copyToDownloads(
                            this@MainActivity, built.csvFile, "yandex_music_sonora.csv", "text/csv"
                        )
                        runOnUiThread {
                            appendLog("Сохранено: $pJson и $pCsv")
                            toast("JSON и CSV сохранены в Загрузки/Sonora/")
                        }
                    }
                }

                if (startWifiAfter) {
                    startWifiBridge(built)
                }
            } catch (e: Exception) {
                appendLog("Ошибка сборки: ${e.message}")
                toast("Ошибка: ${e.message}")
            } finally {
                setBusy(false, "Готово!")
            }
        }
    }

    private fun startWifiBridge(pkg: BuiltSonoraPackage) {
        stopWifiServer()
        try {
            val server = SonoraWifiServer(pkg) { evt ->
                runOnUiThread { appendLog("Wi-Fi: $evt") }
            }
            val url = server.start()
            wifiServer = server
            cardWifiBridge.visibility = View.VISIBLE
            tvWifiUrl.text = url
            ivQrCode.setImageBitmap(generateQrBitmap(url, 520))
            appendLog("Wi-Fi сервер запущен: $url — открой эту ссылку или QR на iPhone!")
            toast("Wi-Fi сервер запущен!")
        } catch (e: Exception) {
            appendLog("Не удалось запустить Wi-Fi сервер: ${e.message}")
            toast("Ошибка Wi-Fi сервера: ${e.message}")
        }
    }

    private fun stopWifiServer() {
        wifiServer?.stop()
        wifiServer = null
        cardWifiBridge.visibility = View.GONE
    }

    private fun shareFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        val mime = if (file.name.endsWith(".zip")) "application/zip" else "application/json"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Sonora пакет переноса")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Отправить пакет для Sonora"))
    }

    private fun generateQrBitmap(content: String, sizePx: Int): Bitmap {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        for (x in 0 until sizePx) {
            for (y in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }

    private fun setBusy(busy: Boolean, status: String) {
        pbWork.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) pbWork.isIndeterminate = true
        tvWorkStatus.text = status
        btnBuildAndWifi.isEnabled = !busy
        btnSaveZip.isEnabled = !busy
        btnSaveJsonCsv.isEnabled = !busy
        btnScanLocal.isEnabled = !busy
    }

    private fun updateProgress(text: String, cur: Int, total: Int) {
        tvWorkStatus.text = text
        if (total > 0) {
            pbWork.isIndeterminate = false
            pbWork.max = total
            pbWork.progress = cur.coerceIn(0, total)
        }
    }

    private fun appendLog(line: String) {
        val current = tvLog.text.toString()
        val next = if (current.isBlank()) line else "$current\n$line"
        tvLog.text = next.lines().takeLast(30).joinToString("\n")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format(Locale.US, "%.2f ГБ", mb / 1024.0)
        else String.format(Locale.US, "%.1f МБ", mb)
    }
}
