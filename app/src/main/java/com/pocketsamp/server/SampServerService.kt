package com.pocketsamp.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process as AndroidOsProcess
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.pocketsamp.MainActivity
import com.pocketsamp.R
import com.pocketsamp.config.ServerCfgRepository
import com.pocketsamp.config.ServerKind
import com.pocketsamp.config.detectServerKind
import com.pocketsamp.core.AppConstants
import com.pocketsamp.core.ProcessUtils
import com.pocketsamp.runtime.RuntimeInstaller
import com.pocketsamp.runtime.RuntimePaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

class SampServerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val clients = CopyOnWriteArraySet<Messenger>()
    private val logBuffer = ArrayDeque<String>(AppConstants.CONSOLE_MAX_LINES)
    private val logLock = Any()

    @Volatile
    private var snapshot = ServerRuntimeSnapshot()

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var activeFolderPath: String = ""

    @Volatile
    private var activeRconPassword: String = ""

    @Volatile
    private var activeServerKind: ServerKind = ServerKind.SAMP

    private val stopRequested = AtomicBoolean(false)
    private var monitorJobs: List<Job> = emptyList()
    private var startEpochMs: Long = 0L

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                AppConstants.MSG_REGISTER_CLIENT -> {
                    val replyTo = msg.replyTo ?: return
                    clients.add(replyTo)
                    sendSnapshotTo(replyTo, snapshot)
                    val lines = synchronized(logLock) { logBuffer.toList() }
                    if (lines.isNotEmpty()) {
                        sendLogsTo(replyTo, lines, reset = true)
                    }
                }
                AppConstants.MSG_UNREGISTER_CLIENT -> {
                    msg.replyTo?.let { clients.remove(it) }
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            AppConstants.ACTION_START_SERVER -> {
                val profileName = intent.getStringExtra(AppConstants.EXTRA_PROFILE_NAME).orEmpty()
                val folderPath = intent.getStringExtra(AppConstants.EXTRA_FOLDER_PATH).orEmpty()
                val executable = intent.getStringExtra(AppConstants.EXTRA_EXECUTABLE)
                    ?.ifBlank { AppConstants.DEFAULT_SAMP_EXECUTABLE }
                    ?: AppConstants.DEFAULT_SAMP_EXECUTABLE
                val lowPriority = intent.getBooleanExtra(AppConstants.EXTRA_LOW_PRIORITY, true)
                startForegroundWithStatus(
                    profileName.ifBlank { getString(R.string.app_name) },
                    snapshot.port,
                    getString(R.string.server_status_starting)
                )
                serviceScope.launch {
                    startServerInternal(profileName, folderPath, executable, lowPriority)
                }
            }

            AppConstants.ACTION_STOP_SERVER -> {
                serviceScope.launch {
                    stopServerInternal()
                }
            }

            AppConstants.ACTION_SEND_RCON -> {
                val cmd = intent.getStringExtra(AppConstants.EXTRA_RCON_COMMAND).orEmpty()
                serviceScope.launch {
                    sendRconInternal(cmd)
                }
            }

            AppConstants.ACTION_CLEAR_LOGS -> {
                synchronized(logLock) {
                    logBuffer.clear()
                }
                broadcastLogReset()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun startServerInternal(
        profileName: String,
        folderPath: String,
        executableName: String,
        lowPriority: Boolean
    ) = lifecycleMutex.withLock {
        if (activeProcess?.isAlive == true) {
            appendLog("[PocketSamp] Server sudah berjalan.")
            return@withLock
        }

        stopRequested.set(false)
        // Deteksi jenis server (generik, bukan Mave-spesifik): nama executable
        // di profil adalah sinyal utama, file konfigurasi adalah pendukung.
        val serverKind = detectServerKind(executableName, folderPath)
        activeServerKind = serverKind
        updateSnapshot(
            ServerRuntimeSnapshot(
                status = ServiceStatus.STARTING,
                profileName = profileName,
                serverKind = serverKind
            )
        )

        val installer = RuntimeInstaller(applicationContext)
        val runtimeResult = installer.ensureInstalled()
        val paths = runtimeResult.getOrElse { err ->
            val msg = err.message ?: "Runtime gagal disiapkan"
            appendLog("[PocketSamp] Error runtime: $msg")
            updateSnapshot(
                snapshot.copy(
                    status = ServiceStatus.ERROR,
                    errorDetail = msg
                )
            )
            stopSelfCleanly()
            return@withLock
        }

        val serverDir = File(folderPath)
        val targetExe = File(serverDir, executableName)
        if (!serverDir.isDirectory || !targetExe.isFile) {
            val msg = "Berkas $executableName tidak ditemukan di $folderPath"
            appendLog("[PocketSamp] $msg")
            updateSnapshot(
                snapshot.copy(
                    status = ServiceStatus.ERROR,
                    errorDetail = msg
                )
            )
            stopSelfCleanly()
            return@withLock
        }

        val exeElf = ProcessUtils.inspectElfFile(targetExe)
        if (!exeElf.isValidI386Elf) {
            val msg = "$executableName tidak valid: ${exeElf.summary}"
            appendLog("[PocketSamp] $msg")
            updateSnapshot(
                snapshot.copy(
                    status = ServiceStatus.ERROR,
                    errorDetail = msg
                )
            )
            stopSelfCleanly()
            return@withLock
        }

        val ldLinuxResolved = File(paths.sysrootDir, "lib/ld-linux.so.2").canonicalFile
        val ldElf = ProcessUtils.inspectElfFile(ldLinuxResolved)
        if (!ldElf.isValidI386Elf) {
            val msg = "Interpreter sysroot bermasalah (${ldLinuxResolved.absolutePath}): ${ldElf.summary}"
            appendLog("[PocketSamp] $msg")
            updateSnapshot(
                snapshot.copy(
                    status = ServiceStatus.ERROR,
                    errorDetail = msg
                )
            )
            stopSelfCleanly()
            return@withLock
        }

        val execCacheDir = File(
            File(applicationContext.filesDir, AppConstants.RUNTIME_DIR),
            AppConstants.EXEC_CACHE_DIR
        )
        val preparedExe = try {
            ProcessUtils.prepareExecutableForQemu(targetExe, execCacheDir)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare executable for QEMU", e)
            val msg = e.message ?: "Gagal menyiapkan izin eksekusi $executableName"
            appendLog("[PocketSamp] $msg")
            updateSnapshot(
                snapshot.copy(
                    status = ServiceStatus.ERROR,
                    errorDetail = msg
                )
            )
            stopSelfCleanly()
            return@withLock
        }

        // Normalisasi daftar plugin — perilaku berbeda per jenis server:
        // - SA-MP: normalisasi baris plugins di server.cfg (nama file .so
        //   persis + huruf besar/kecil) supaya samp03svr bisa menemukan
        //   pluginnya. Perilaku lama, jangan diubah.
        // - open.mp: komponen LegacyConfig TIDAK membaca baris plugins di
        //   server.cfg (terbukti dari strings LegacyConfig.so — tidak ada
        //   kunci "plugins" di kamusnya), plugin open.mp hanya dari
        //   pawn.legacy_plugins di config.json. Jadi normalisasi server.cfg
        //   DILEWATI untuk open.mp, dan yang dinormalisasi adalah daftar
        //   legacy_plugins di config.json (nama ditulis TANPA .so, sesuai
        //   dokumen resmi open.mp). Generik untuk daftar plugin APAPUN.
        val cfgFirst = ServerCfgRepository().load(folderPath, serverKind).getOrNull()
        val pluginsChanged = if (serverKind == ServerKind.OPEN_MP) {
            normalizeLegacyPluginsJson(serverDir)
        } else {
            normalizePluginsLine(serverDir)
        }
        val cfg = if (pluginsChanged) ServerCfgRepository().load(folderPath, serverKind).getOrNull() else cfgFirst
        val port = cfg?.port?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: AppConstants.DEFAULT_SAMP_PORT
        activeRconPassword = cfg?.rconPassword.orEmpty()
        activeFolderPath = folderPath

        // File log server: samp03svr menulis server_log.txt, open.mp menulis
        // log.txt (kunci logging.file di config.json, default "log.txt").
        // Kalau file log salah, konsol Pocket tidak menampilkan log server.
        // Kalau konfigurasi tidak terbaca (cfg null), pakai file log default
        // sesuai jenis server yang terdeteksi.
        val logFileName = cfg?.logFileName
            ?: if (serverKind == ServerKind.OPEN_MP) AppConstants.OMP_DEFAULT_LOG_FILE else AppConstants.SAMP_SERVER_LOG_FILE
        val logFile = File(serverDir, logFileName)
        val initialLogOffset = if (logFile.isFile) logFile.length() else 0L

        val memoryProfiles = buildQemuMemoryProfiles()
        launchQemuLocked(
            profileName = profileName,
            serverDir = serverDir,
            targetExe = targetExe,
            executableName = executableName,
            exeElf = exeElf,
            preparedExe = preparedExe,
            paths = paths,
            port = port,
            logFile = logFile,
            initialLogOffset = initialLogOffset,
            lowPriority = lowPriority,
            memoryProfiles = memoryProfiles,
            profileIndex = 0,
            serverKind = serverKind
        )
    }

    private data class QemuMemoryProfile(
        // null = JANGAN pakai -R sama sekali (tanpa reservasi VA). Dipakai
        // sebagai fallback terakhir: qemu tidak memanggil probe_guest_base,
        // jadi tidak bisa gagal "Unable to find a guest_base". Guest di-load
        // di alamat ELF-nya (rendah) yang biasanya masih kosong di Android.
        // Catatan: -R 0 TIDAK sama dengan tanpa -R — di qemu 9.1.1, -R 0
        // malah meminta reservasi selebar alamat guest (4 GB) sehingga
        // selalu gagal di HP RAM 4 GB.
        val reservedVa: String?,
        val guestBase: String? = null
    ) {
        fun describeArgs(): String = when {
            reservedVa == null -> "tanpa reservasi VA"
            guestBase != null -> "-R $reservedVa -B $guestBase"
            else -> "-R $reservedVa"
        }
    }

    private fun buildQemuMemoryProfiles(): List<QemuMemoryProfile> {
        return if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) {
            listOf(
                QemuMemoryProfile(AppConstants.QEMU_RESERVED_VA, null),
                QemuMemoryProfile(AppConstants.QEMU_RESERVED_VA, AppConstants.QEMU_GUEST_BASE_4G),
                QemuMemoryProfile(AppConstants.QEMU_RESERVED_VA, AppConstants.QEMU_GUEST_BASE_64G),
                QemuMemoryProfile(AppConstants.QEMU_RESERVE_512M, AppConstants.QEMU_GUEST_BASE_4G),
                QemuMemoryProfile(AppConstants.QEMU_RESERVE_512M, AppConstants.QEMU_GUEST_BASE_8G),
                QemuMemoryProfile(AppConstants.QEMU_RESERVE_256M, AppConstants.QEMU_GUEST_BASE_4G),
                QemuMemoryProfile(AppConstants.QEMU_RESERVE_256M, AppConstants.QEMU_GUEST_BASE_512M),
                QemuMemoryProfile(null, null)
            )
        } else {
            listOf(
                QemuMemoryProfile(AppConstants.QEMU_RESERVED_VA, null),
                QemuMemoryProfile(AppConstants.QEMU_RESERVE_512M, null),
                QemuMemoryProfile(AppConstants.QEMU_RESERVE_256M, null),
                QemuMemoryProfile(null, null)
            )
        }
    }

    private fun launchQemuLocked(
        profileName: String,
        serverDir: File,
        targetExe: File,
        executableName: String,
        exeElf: ProcessUtils.ElfInspection,
        preparedExe: ProcessUtils.PreparedExecutable,
        paths: RuntimePaths,
        port: Int,
        logFile: File,
        initialLogOffset: Long,
        lowPriority: Boolean,
        memoryProfiles: List<QemuMemoryProfile>,
        profileIndex: Int,
        serverKind: ServerKind = ServerKind.SAMP
    ) {
        val memoryProfile = memoryProfiles[profileIndex]
        val command = buildList {
            add(paths.qemuBinary.absolutePath)
            if (memoryProfile.reservedVa != null) {
                add("-R")
                add(memoryProfile.reservedVa)
            }
            if (memoryProfile.guestBase != null) {
                add("-B")
                add(memoryProfile.guestBase)
            }
            add("-L")
            add(paths.sysrootDir.absolutePath)
            if (preparedExe.wasStaged) {
                add("-0")
                add(targetExe.absolutePath)
            }
            add("-E")
            add("POCKETSAMP_SYSROOT=${paths.sysrootDir.absolutePath}")
            add("-E")
            add(
                "LD_LIBRARY_PATH=${paths.sysrootDir.absolutePath}/lib:" +
                    "${paths.sysrootDir.absolutePath}/lib/i386-linux-gnu:" +
                    "${paths.sysrootDir.absolutePath}/usr/lib:" +
                    "${paths.sysrootDir.absolutePath}/usr/lib/i386-linux-gnu:" +
                    "${serverDir.absolutePath}/plugins:${serverDir.absolutePath}"
            )
            add("-E")
            add("LD_PRELOAD=${paths.shimLibrary.absolutePath}")
            add("-E")
            add("HOME=${serverDir.absolutePath}")
            add(preparedExe.execFile.absolutePath)
        }

        appendLog("[PocketSamp] Memulai $executableName (${exeElf.summary}, ${memoryProfile.describeArgs()}) di port $port...")

        val process = try {
            val pb = ProcessBuilder(command)
                .directory(serverDir)
                .redirectErrorStream(true)
            // SIGSYS net (host): preload helper ke proses qemu supaya trap
            // seccomp (guest glibc -> set_robust_list/rseq) dijawab -ENOSYS
            // dan tidak membunuh qemu dengan SIGSYS (exit 159). Ini env
            // host, terpisah dari -E LD_PRELOAD milik guest di atas.
            val sigsysNet = paths.sigsysNetLibrary
            if (sigsysNet.isFile) {
                pb.environment()["LD_PRELOAD"] = sigsysNet.absolutePath
                appendLog("[PocketSamp] SIGSYS net aktif (${sigsysNet.name}).")
            } else {
                appendLog("[PocketSamp] libsigsysnet.so tidak ditemukan, lanjut tanpa SIGSYS net.")
            }
            if (lowPriority) {
                AndroidOsProcess.setThreadPriority(AndroidOsProcess.THREAD_PRIORITY_BACKGROUND)
            }
            try {
                pb.start()
            } finally {
                if (lowPriority) {
                    AndroidOsProcess.setThreadPriority(AndroidOsProcess.THREAD_PRIORITY_DEFAULT)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start qemu-i386", e)
            val msg = e.message ?: "Gagal memulai proses qemu-i386"
            appendLog("[PocketSamp] $msg")
            updateSnapshot(
                snapshot.copy(
                    status = ServiceStatus.ERROR,
                    errorDetail = msg
                )
            )
            stopSelfCleanly()
            return
        }

        activeProcess = process
        startEpochMs = System.currentTimeMillis()
        val pid = ProcessUtils.extractPid(process)
        val initialRss = ProcessUtils.readProcessRssKb(pid)
        val sawGuestBaseError = AtomicBoolean(false)

        updateSnapshot(
            ServerRuntimeSnapshot(
                status = ServiceStatus.RUNNING,
                pid = pid,
                rssKb = initialRss,
                uptimeSec = 0L,
                port = port,
                profileName = profileName,
                errorDetail = "",
                serverKind = serverKind
            )
        )
        startForegroundWithStatus(
            profileName.ifBlank { getString(R.string.app_name) },
            port,
            getString(R.string.server_status_running)
        )

        val stdoutJob = serviceScope.launch {
            try {
                BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        if (line.contains("Unable to find a guest_base", ignoreCase = true) ||
                            line.contains("requires virtual address space that is in use", ignoreCase = true) ||
                            line.contains("does not satisfy host minimum alignment", ignoreCase = true)
                        ) {
                            sawGuestBaseError.set(true)
                        }
                        if (line.isNotBlank()) {
                            appendLog(line)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val logTailJob = serviceScope.launch {
            tailServerLog(logFile, initialLogOffset)
        }

        val statsJob = serviceScope.launch {
            while (isActive && process.isAlive) {
                val uptime = ((System.currentTimeMillis() - startEpochMs) / 1000L).coerceAtLeast(0L)
                val rss = ProcessUtils.readProcessRssKb(pid)
                updateSnapshot(
                    snapshot.copy(
                        rssKb = rss,
                        uptimeSec = uptime
                    )
                )
                delay(AppConstants.PROCESS_POLL_INTERVAL_MS)
            }
        }

        val waitJob = serviceScope.launch {
            val exitCode = try {
                process.waitFor()
            } catch (_: InterruptedException) {
                -1
            }
            activeProcess = null
            logTailJob.cancel()
            statsJob.cancel()
            stdoutJob.join()

            val nextIndex = profileIndex + 1
            val uptimeMs = System.currentTimeMillis() - startEpochMs
            val diedAtStartup = uptimeMs < AppConstants.QEMU_STARTUP_RETRY_WINDOW_MS
            // Exit 159 = 128 + SIGSYS (31): seccomp Android membunuh qemu saat
            // guest glibc memanggil set_robust_list/rseq di awal start. Ini
            // bukan salah server.cfg/plugin — retry profil memori berikutnya.
            val sigsysAtStartup = diedAtStartup && exitCode == 159
            val shouldRetry = !stopRequested.get() &&
                exitCode != 0 &&
                nextIndex < memoryProfiles.size &&
                (sawGuestBaseError.get() || sigsysAtStartup)
            if (shouldRetry) {
                val nextProfile = memoryProfiles[nextIndex]
                val reason = if (sawGuestBaseError.get()) {
                    "Mode memori ${memoryProfile.describeArgs()} ditolak kernel"
                } else {
                    "Proses mati SIGSYS (kode 159, kemungkinan seccomp Android) setelah ${uptimeMs}ms"
                }
                appendLog(
                    "[PocketSamp] $reason, mencoba ${nextProfile.describeArgs()}..."
                )
                lifecycleMutex.withLock {
                    if (!stopRequested.get() && activeProcess == null) {
                        launchQemuLocked(
                            profileName = profileName,
                            serverDir = serverDir,
                            targetExe = targetExe,
                            executableName = executableName,
                            exeElf = exeElf,
                            preparedExe = preparedExe,
                            paths = paths,
                            port = port,
                            logFile = logFile,
                            initialLogOffset = initialLogOffset,
                            lowPriority = lowPriority,
                            memoryProfiles = memoryProfiles,
                            profileIndex = nextIndex,
                            serverKind = serverKind
                        )
                    }
                }
                return@launch
            }

            if (stopRequested.get()) {
                appendLog("[PocketSamp] Server berhenti (kode keluar $exitCode).")
                updateSnapshot(
                    ServerRuntimeSnapshot(
                        status = ServiceStatus.STOPPED,
                        port = port,
                        profileName = profileName,
                        serverKind = serverKind
                    )
                )
            } else {
                if (sawGuestBaseError.get()) {
                    logGuestSpaceDiagnostic(paths, serverDir, preparedExe)
                }
                val msg = "Proses server berhenti tak terduga (kode keluar $exitCode)"
                appendLog("[PocketSamp] $msg")
                updateSnapshot(
                    ServerRuntimeSnapshot(
                        status = ServiceStatus.ERROR,
                        port = port,
                        profileName = profileName,
                        errorDetail = msg,
                        serverKind = serverKind
                    )
                )
            }
            stopSelfCleanly()
        }

        monitorJobs = listOf(stdoutJob, logTailJob, statsJob, waitJob)
    }

    private suspend fun logGuestSpaceDiagnostic(
        paths: RuntimePaths,
        serverDir: File,
        preparedExe: ProcessUtils.PreparedExecutable
    ) {
        val abis = Build.SUPPORTED_ABIS.joinToString(",")
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(-1L)
        appendLog("[PocketSamp] Diagnostik kernel: ABI=[$abis], pageSize=$pageSize")

        val diagCommand = buildList {
            add(paths.qemuBinary.absolutePath)
            add("-d")
            add("page")
            add("-R")
            add(AppConstants.QEMU_RESERVE_256M)
            if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) {
                add("-B")
                add(AppConstants.QEMU_GUEST_BASE_4G)
            }
            add("-L")
            add(paths.sysrootDir.absolutePath)
            add(preparedExe.execFile.absolutePath)
        }

        withTimeoutOrNull(1500L) {
            var diagProcess: Process? = null
            try {
                diagProcess = ProcessBuilder(diagCommand)
                    .directory(serverDir)
                    .redirectErrorStream(true)
                    .start()
                BufferedReader(InputStreamReader(diagProcess.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    var count = 0
                    while (count < 12) {
                        val line = reader.readLine() ?: break
                        if (line.contains("mmap_min_addr", ignoreCase = true) ||
                            line.contains("Locating guest", ignoreCase = true) ||
                            line.contains("guest_base", ignoreCase = true) ||
                            line.contains("requires", ignoreCase = true) ||
                            line.contains("Unable to find", ignoreCase = true)
                        ) {
                            appendLog("[QEMU Diag] $line")
                            count++
                        }
                    }
                }
            } catch (e: Exception) {
                appendLog("[QEMU Diag] Gagal menjalankan diagnostik: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                runCatching {
                    if (diagProcess?.isAlive == true) {
                        diagProcess.destroyForcibly()
                    }
                }
            }
        }
    }

    private suspend fun tailServerLog(logFile: File, startOffset: Long) {
        var offset = startOffset
        var carry = ""
        while (activeProcess?.isAlive == true) {
            try {
                if (logFile.isFile) {
                    val len = logFile.length()
                    if (len < offset) {
                        offset = 0L
                        carry = ""
                    }
                    if (len > offset) {
                        RandomAccessFile(logFile, "r").use { raf ->
                            raf.seek(offset)
                            val chunkSize = (len - offset).coerceAtMost(64 * 1024L).toInt()
                            val bytes = ByteArray(chunkSize)
                            val read = raf.read(bytes)
                            if (read > 0) {
                                offset += read
                                val text = carry + String(bytes, 0, read, StandardCharsets.UTF_8)
                                val parts = text.split('\n')
                                carry = if (text.endsWith('\n')) "" else parts.lastOrNull().orEmpty()
                                val completeLines = if (text.endsWith('\n')) parts else parts.dropLast(1)
                                val nonEmpty = completeLines.map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
                                if (nonEmpty.isNotEmpty()) {
                                    appendLogs(nonEmpty)
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            delay(AppConstants.LOG_TAIL_INTERVAL_MS)
        }
    }

    private suspend fun stopServerInternal() = lifecycleMutex.withLock {
        val process = activeProcess
        if (process == null || !process.isAlive) {
            stopRequested.set(true)
            updateSnapshot(snapshot.copy(status = ServiceStatus.STOPPED, pid = -1, rssKb = -1L))
            stopSelfCleanly()
            return@withLock
        }

        // Idempotent: stop sudah berjalan (STOPPING) atau sudah pernah dicoba
        // dan gagal (ERROR + stopRequested) untuk proses ini — abaikan
        // pemanggilan berikutnya supaya tidak spam log "Menghentikan server..."
        // dan tidak mengulang urutan stop. Proses yang nyangkut setelah
        // SIGKILL hanya bisa mati dengan restart HP (lihat pesan ERROR).
        if (snapshot.status == ServiceStatus.STOPPING) {
            return@withLock
        }
        if (snapshot.status == ServiceStatus.ERROR && stopRequested.get()) {
            return@withLock
        }

        stopRequested.set(true)
        updateSnapshot(snapshot.copy(status = ServiceStatus.STOPPING))
        appendLog("[PocketSamp] Menghentikan server...")

        // Langkah 1 — "exit" lewat stdin. qemu-user tidak memproksi stdin,
        // guest mewarisi fd 0 host yang sama, jadi tulis ke outputStream
        // (stdin proses qemu) sampai ke console guest samp03svr. Konsol
        // SA-MP di Linux biasanya membaca stdin; kalau tidak merespons,
        // langkah RCON/SIGTERM/SIGKILL di bawah tetap berjalan.
        try {
            process.outputStream.write("exit\n".toByteArray(StandardCharsets.UTF_8))
            process.outputStream.flush()
            waitForExit(process, 2000L)
        } catch (e: Exception) {
            appendLog("[PocketSamp] stdin 'exit' gagal (${e.message}), lanjut RCON.")
        }

        if (process.isAlive && activeRconPassword.isNotBlank()) {
            RconClient.sendCommand(snapshot.port, activeRconPassword, "exit")
            waitForExit(process, AppConstants.STOP_GRACE_TIMEOUT_MS)
        }

        if (process.isAlive) {
            process.destroy()
            waitForExit(process, 1200L)
        }
        if (process.isAlive) {
            // SIGKILL via Os.kill supaya kegagalan pengiriman sinyal ketahuan
            // (Java Process.destroyForcibly() mengabaikan error kill() secara
            // diam-diam). SIGKILL tidak bisa ditangkap/diblokir userspace;
            // kalau Os.kill melempar EPERM/ESRCH, masalahnya izin/PID.
            val pid = ProcessUtils.extractPid(process)
            var sigkillSent = false
            if (pid > 0) {
                try {
                    Os.kill(pid, OsConstants.SIGKILL)
                    sigkillSent = true
                } catch (e: ErrnoException) {
                    appendLog("[PocketSamp] Os.kill SIGKILL gagal: errno=${e.errno} (${e.message})")
                } catch (e: Exception) {
                    appendLog("[PocketSamp] Os.kill SIGKILL gagal: ${e.message}")
                }
            }
            if (!sigkillSent) {
                process.destroyForcibly()
            }
            // Tunggu proses benar-benar mati setelah SIGKILL, jangan
            // sekadar memanggil destroyForcibly() lalu pergi.
            waitForExit(process, 5000L)
        }
        if (process.isAlive) {
            // Fallback: kill -9 lewat shell (toybox). Pada dasarnya sama
            // dengan destroyForcibly(), tapi melewati kemungkinan quirk Java
            // Process dan memberi exit code yang bisa dibaca. Kalau ini pun
            // gagal membunuh, masalahnya di kernel/izin (mis. D-state).
            val pid = ProcessUtils.extractPid(process)
            if (pid > 0) {
                try {
                    val killer = Runtime.getRuntime().exec(arrayOf("kill", "-9", pid.toString()))
                    val killerDeadline = System.currentTimeMillis() + 3000L
                    while (killer.isAlive && System.currentTimeMillis() < killerDeadline) {
                        delay(100L)
                    }
                    val killerCode = if (!killer.isAlive) killer.exitValue() else -1
                    if (killer.isAlive) runCatching { killer.destroyForcibly() }
                    appendLog("[PocketSamp] kill -9 $pid selesai, exit=$killerCode")
                } catch (e: Exception) {
                    appendLog("[PocketSamp] kill -9 gagal: ${e.message}")
                }
                waitForExit(process, 3000L)
            }
        }

        if (!process.isAlive) {
            activeProcess = null
            updateSnapshot(
                ServerRuntimeSnapshot(
                    status = ServiceStatus.STOPPED,
                    port = snapshot.port,
                    profileName = snapshot.profileName,
                    serverKind = snapshot.serverKind
                )
            )
            appendLog("[PocketSamp] Server berhenti.")
            stopSelfCleanly()
        } else {
            // SIGKILL + kill -9 pun tidak membunuh proses. Baca diagnostik
            // dari /proc supaya ketahuan penyebabnya (D-state vs izin):
            // State D = uninterruptible sleep (kernel, tidak bisa dibunuh
            // sinyal apa pun); Uid harus sama dengan UID aplikasi.
            val diagPid = ProcessUtils.extractPid(process)
            if (diagPid > 0) {
                logStopDiagnostics(diagPid)
            } else {
                appendLog("[PocketSamp] Diagnostik /proc tidak bisa dibaca: PID tidak diketahui")
            }
            // SIGKILL pun tidak membunuh proses — kemungkinan besar D-state
            // (uninterruptible sleep). Jangan loop/spam, jangan biarkan
            // status nyangkut di STOPPING: keluar ke ERROR dengan pesan jelas.
            val msg = "Server tidak bisa dihentikan — proses nyangkut, restart HP"
            appendLog("[PocketSamp] $msg")
            updateSnapshot(
                snapshot.copy(
                    status = ServiceStatus.ERROR,
                    errorDetail = msg
                )
            )
        }
    }

    /**
     * Diagnostik stop dari /proc (tanpa Termux/adb): State proses (D =
     * uninterruptible sleep, S/R = hidup normal, Z = zombie, T = stopped),
     * Uid pemilik proses, dan state tiap thread. Satu baris log ringkas.
     */
    private fun logStopDiagnostics(pid: Int) {
        try {
            var state = "?"
            var uid = "?"
            val statusFile = File("/proc/$pid/status")
            if (statusFile.isFile) {
                for (line in statusFile.readLines()) {
                    when {
                        line.startsWith("State:") -> state = line.substringAfter("State:")
                            .trim().split(" ").firstOrNull().orEmpty()
                        line.startsWith("Uid:") -> uid = line.substringAfter("Uid:")
                            .trim().split(Regex("\\s+")).firstOrNull().orEmpty()
                    }
                }
            }
            val threads = StringBuilder()
            File("/proc/$pid/task").listFiles()?.forEach { taskDir ->
                try {
                    // Format stat: pid (comm) state ... — comm bisa berisi
                    // spasi/kurung, jadi potong setelah ") " terakhir.
                    val stat = File(taskDir, "stat").readText().trim()
                    val tstate = stat.substringAfterLast(") ").split(" ").firstOrNull().orEmpty()
                    if (threads.isNotEmpty()) threads.append(",")
                    threads.append("${taskDir.name}:$tstate")
                } catch (_: Exception) {
                }
            }
            appendLog("[PocketSamp] Diagnostik stop: PID $pid State=$state Uid=$uid threads=$threads")
        } catch (e: Exception) {
            appendLog("[PocketSamp] Diagnostik /proc tidak bisa dibaca: ${e.message}")
        }
    }

    private suspend fun waitForExit(process: Process, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (process.isAlive && System.currentTimeMillis() < deadline) {
            delay(100L)
        }
    }

    /**
     * Normalisasi baris `plugins` di server.cfg sebelum qemu dijalankan.
     * samp03svr di Linux memanggil dlopen dengan nama PERSIS dari server.cfg
     * (case-sensitive, tanpa penambahan ".so" otomatis), jadi token yang
     * tidak cocok persis dengan file di plugins/ gagal load ("ga kebaca").
     * Per token: (1) cocok persis -> biarkan; (2) cocok tanpa peduli huruf
     * -> pakai nama file aslinya; (3) tambah ".so" lalu cocok persis -> pakai
     * "<token>.so"; (4) tambah ".so" lalu cocok tanpa peduli huruf -> pakai
     * nama file aslinya; (5) tidak cocok -> biarkan (server yang melaporkan).
     * Kalau dua file hanya beda huruf, token dibiarkan + peringatan (ambigu).
     * Backup server.cfg.bak hanya dibuat sekali saat pertama ada perubahan.
     * Idempotent: kalau sudah benar, file tidak diubah.
     */
    private fun normalizePluginsLine(serverDir: File): Boolean {
        val cfgFile = File(serverDir, AppConstants.SAMP_CFG_FILE)
        if (!cfgFile.isFile) return false
        val pluginsDir = File(serverDir, "plugins")
        if (!pluginsDir.isDirectory) return false
        val pluginFiles = pluginsDir.listFiles()
            ?.filter { it.isFile }
            ?.map { it.name }
            .orEmpty()
        if (pluginFiles.isEmpty()) return false

        val lines = try {
            cfgFile.readLines(Charsets.UTF_8)
        } catch (_: Exception) {
            return false
        }
        var changed = false
        var logOld = ""
        var logNew = ""
        val newLines = mutableListOf<String>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) {
                newLines.add(line)
                continue
            }
            val sep = trimmed.indexOfFirst { it == ' ' || it == '\t' }
            if (sep <= 0) {
                newLines.add(line)
                continue
            }
            val key = trimmed.substring(0, sep).lowercase()
            if (key != "plugins") {
                newLines.add(line)
                continue
            }
            val value = trimmed.substring(sep + 1).trim()
            val tokens = value.split(Regex("\\s+")).filter { it.isNotEmpty() }
            // Token 'plugins' duplikat (mis. "plugins plugins PawnPlus.so")
            // bukan nama plugin — samp03svr akan mencoba me-load file
            // "plugins/plugins" dan gagal. Lewati + beri peringatan.
            val hasKeywordToken = tokens.any { it.equals("plugins", ignoreCase = true) }
            if (hasKeywordToken) {
                appendLog("[PocketSamp] Peringatan: token 'plugins' duplikat diabaikan.")
            }
            val keptTokens = tokens.filterNot { it.equals("plugins", ignoreCase = true) }
            val joined = keptTokens.map { resolvePluginToken(it, pluginFiles) }.joinToString(" ")
            if (joined != value) {
                changed = true
                if (logOld.isEmpty()) {
                    logOld = value
                    logNew = joined
                }
                newLines.add("plugins $joined")
            } else {
                newLines.add(line)
            }
        }
        if (!changed) return false
        // Backup sekali saja (jangan timpa backup yang sudah ada).
        val backupFile = File(serverDir, AppConstants.SAMP_CFG_FILE + ".bak")
        if (!backupFile.isFile) {
            runCatching { cfgFile.copyTo(backupFile, overwrite = false) }
        }
        try {
            cfgFile.writeText(newLines.joinToString("\n") + "\n", Charsets.UTF_8)
        } catch (_: Exception) {
            return false
        }
        appendLog("[PocketSamp] plugins di server.cfg dinormalisasi: $logOld -> $logNew")
        return true
    }

    /**
     * Normalisasi daftar pawn.legacy_plugins di config.json (open.mp).
     * Logika pencocokan sama seperti server.cfg (cocok persis, lalu
     * case-insensitive, lalu tambah ".so"), tapi yang DITULIS adalah nama
     * TANPA .so — dokumen resmi open.mp menulis legacy_plugins tanpa
     * ekstensi ("mysql", "streamer", "PawnPlus"), omp-server yang
     * menambahkan ekstensi platform sendiri. Token 'plugins' duplikat
     * juga di-skip. Backup config.json.bak sekali saja, idempotent.
     * Mengembalikan true kalau file diubah.
     */
    private fun normalizeLegacyPluginsJson(serverDir: File): Boolean {
        val jsonFile = File(serverDir, AppConstants.OMP_CFG_FILE)
        if (!jsonFile.isFile) return false
        val pluginsDir = File(serverDir, "plugins")
        if (!pluginsDir.isDirectory) return false
        val pluginFiles = pluginsDir.listFiles()
            ?.filter { it.isFile }
            ?.map { it.name }
            .orEmpty()
        if (pluginFiles.isEmpty()) return false

        val raw = try {
            jsonFile.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            return false
        }
        val root = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return false
        }
        val pawn = root.optJSONObject("pawn") ?: return false
        val legacy = pawn.optJSONArray("legacy_plugins") ?: return false
        val tokens = mutableListOf<String>()
        for (i in 0 until legacy.length()) {
            val s = legacy.optString(i, "").trim()
            if (s.isNotEmpty()) tokens.add(s)
        }
        if (tokens.isEmpty()) return false

        val hasKeywordToken = tokens.any { it.equals("plugins", ignoreCase = true) }
        if (hasKeywordToken) {
            appendLog("[PocketSamp] Peringatan: token 'plugins' duplikat diabaikan.")
        }
        val keptTokens = tokens.filterNot { it.equals("plugins", ignoreCase = true) }
        val resolved = keptTokens.map { token ->
            if (token.contains('/') || token.contains('\\')) {
                token
            } else {
                val fileName = resolvePluginToken(token, pluginFiles)
                // Tulis nama TANPA .so (dok resmi open.mp).
                if (fileName.endsWith(".so", ignoreCase = true)) fileName.dropLast(3) else fileName
            }
        }
        val oldJoined = tokens.joinToString(" ")
        val newJoined = resolved.joinToString(" ")
        if (newJoined == oldJoined) return false

        val newLegacy = JSONArray()
        resolved.forEach { newLegacy.put(it) }
        pawn.put("legacy_plugins", newLegacy)
        // Backup sekali saja (jangan timpa backup yang sudah ada).
        val backupFile = File(serverDir, AppConstants.OMP_CFG_FILE + ".bak")
        if (!backupFile.isFile) {
            runCatching { jsonFile.copyTo(backupFile, overwrite = false) }
        }
        try {
            // JSONObject tidak mempertahankan urutan kunci — isi (nilai)
            // tetap sama, hanya urutan/format yang berubah.
            jsonFile.writeText(root.toString(2) + "\n", Charsets.UTF_8)
        } catch (_: Exception) {
            return false
        }
        appendLog("[PocketSamp] legacy_plugins di config.json dinormalisasi: $oldJoined -> $newJoined")
        return true
    }

    private fun resolvePluginToken(token: String, pluginFiles: List<String>): String {
        // Token berupa path (mengandung / atau \) dibiarkan utuh.
        if (token.contains('/') || token.contains('\\')) return token
        // (1) cocok persis.
        if (pluginFiles.contains(token)) return token
        // (2) cocok tanpa peduli besar-kecil huruf.
        val ciMatches = pluginFiles.filter { it.equals(token, ignoreCase = true) }
        if (ciMatches.size == 1) return ciMatches[0]
        if (ciMatches.size > 1) {
            appendLog("[PocketSamp] Peringatan: plugin '$token' ambigu (cocok dengan ${ciMatches.joinToString(", ")}), dibiarkan.")
            return token
        }
        // (3) tambah ".so" lalu cocok persis.
        val withSo = "$token.so"
        if (pluginFiles.contains(withSo)) return withSo
        // (4) tambah ".so" lalu cocok tanpa peduli huruf.
        val ciSoMatches = pluginFiles.filter { it.equals(withSo, ignoreCase = true) }
        if (ciSoMatches.size == 1) return ciSoMatches[0]
        if (ciSoMatches.size > 1) {
            appendLog("[PocketSamp] Peringatan: plugin '$token' ambigu (cocok dengan ${ciSoMatches.joinToString(", ")}), dibiarkan.")
            return token
        }
        // (5) tidak ada yang cocok — biarkan, server yang akan melaporkan.
        return token
    }

    private suspend fun sendRconInternal(command: String) {
        if (activeProcess?.isAlive != true) {
            appendLog("[PocketSamp] Server tidak sedang berjalan.")
            return
        }
        val latestCfg = if (activeFolderPath.isNotBlank()) {
            ServerCfgRepository().load(activeFolderPath, activeServerKind).getOrNull()
        } else {
            null
        }
        val password = latestCfg?.rconPassword?.ifBlank { activeRconPassword } ?: activeRconPassword
        if (password.isBlank()) {
            appendLog("[PocketSamp] rcon_password belum diatur.")
            return
        }
        activeRconPassword = password
        appendLog("> $command")
        val result = RconClient.sendCommand(snapshot.port, password, command)
        result.onSuccess { lines ->
            if (lines.isEmpty()) {
                appendLog("[RCON] Perintah dikirim.")
            } else {
                appendLogs(lines.map { "[RCON] $it" })
            }
        }.onFailure { err ->
            appendLog("[RCON Error] ${err.message ?: err.javaClass.simpleName}")
        }
    }

    private fun appendLog(line: String) {
        appendLogs(listOf(line))
    }

    private fun appendLogs(lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(logLock) {
            for (line in lines) {
                if (logBuffer.size >= AppConstants.CONSOLE_MAX_LINES) {
                    logBuffer.removeFirst()
                }
                logBuffer.addLast(line)
            }
        }
        for (client in clients) {
            sendLogsTo(client, lines, reset = false)
        }
    }

    private fun updateSnapshot(newSnapshot: ServerRuntimeSnapshot) {
        snapshot = newSnapshot
        for (client in clients) {
            sendSnapshotTo(client, newSnapshot)
        }
    }

    private fun sendSnapshotTo(client: Messenger, snap: ServerRuntimeSnapshot) {
        val bundle = Bundle().apply {
            putString(AppConstants.BUNDLE_STATUS, snap.status.name)
            putInt(AppConstants.BUNDLE_PID, snap.pid)
            putLong(AppConstants.BUNDLE_RSS_KB, snap.rssKb)
            putLong(AppConstants.BUNDLE_UPTIME_SEC, snap.uptimeSec)
            putInt(AppConstants.BUNDLE_PORT, snap.port)
            putString(AppConstants.BUNDLE_PROFILE_NAME, snap.profileName)
            putString(AppConstants.BUNDLE_ERROR, snap.errorDetail)
        }
        val msg = Message.obtain(null, AppConstants.MSG_SERVER_STATE).apply { data = bundle }
        try {
            client.send(msg)
        } catch (_: Exception) {
            clients.remove(client)
        }
    }

    private fun sendLogsTo(client: Messenger, lines: List<String>, reset: Boolean) {
        val bundle = Bundle().apply {
            putStringArrayList(AppConstants.BUNDLE_LOG_LINES, ArrayList(lines))
        }
        val what = if (reset) AppConstants.MSG_SERVER_LOG_RESET else AppConstants.MSG_SERVER_LOG_BATCH
        val msg = Message.obtain(null, what).apply { data = bundle }
        try {
            client.send(msg)
        } catch (_: Exception) {
            clients.remove(client)
        }
    }

    private fun broadcastLogReset() {
        for (client in clients) {
            sendLogsTo(client, emptyList(), reset = true)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                AppConstants.CHANNEL_SERVER_ID,
                getString(R.string.notif_channel_server),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_server_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithStatus(profileName: String, port: Int, statusText: String) {
        val notification = buildNotification(profileName, port, statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                AppConstants.NOTIF_SERVER_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(AppConstants.NOTIF_SERVER_ID, notification)
        }
    }

    private fun buildNotification(profileName: String, port: Int, statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, SampServerService::class.java).apply {
            action = AppConstants.ACTION_STOP_SERVER
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, AppConstants.CHANNEL_SERVER_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notif_server_title, profileName))
            .setContentText(getString(R.string.notif_server_text, port, statusText))
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(0, getString(R.string.server_stop), stopPending)
            .build()
    }

    private fun stopSelfCleanly() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        monitorJobs.forEach { it.cancel() }
        activeProcess?.let { proc ->
            if (proc.isAlive) proc.destroyForcibly()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SampServerService"
    }
}
