package com.pocketsamp.config

import androidx.compose.runtime.Immutable
import com.pocketsamp.core.AppConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Dari mana konfigurasi server dibaca. */
enum class ConfigSource {
    /** server.cfg (samp03svr). */
    SERVER_CFG,

    /** config.json (open.mp / omp-server). */
    CONFIG_JSON
}

/** Jenis server yang dijalankan. Generik — tidak terikat gamemode tertentu. */
enum class ServerKind {
    /** SA-MP (samp03svr, server.cfg). */
    SAMP,

    /** open.mp (omp-server, config.json). */
    OPEN_MP
}

/**
 * Deteksi jenis server.
 * Prioritas (ditentukan):
 * 1. Nama executable di profil — sinyal UTAMA karena itulah binary yang
 *    benar-benar dijalankan: "omp-server" -> OPEN_MP, "samp03svr" -> SAMP.
 * 2. File konfigurasi di folder server — sinyal pendukung, dipakai kalau
 *    nama executable bukan salah satu yang dikenal (mis. binary custom):
 *    config.json ada -> OPEN_MP, server.cfg ada -> SAMP.
 * 3. Default: SAMP (perilaku lama).
 * Konsekuensi: executable "omp-server" + hanya server.cfg tetap OPEN_MP;
 * executable "samp03svr" + ada config.json tetap SAMP.
 */
fun detectServerKind(executableName: String, folderPath: String): ServerKind {
    val baseName = executableName.substringAfterLast('/').substringAfterLast('\\')
        .let { if (it.endsWith(".exe", ignoreCase = true)) it.dropLast(4) else it }
    if (baseName.equals("omp-server", ignoreCase = true)) return ServerKind.OPEN_MP
    if (baseName.equals("samp03svr", ignoreCase = true)) return ServerKind.SAMP
    val folder = File(folderPath)
    if (File(folder, AppConstants.OMP_CFG_FILE).isFile) return ServerKind.OPEN_MP
    if (File(folder, AppConstants.SAMP_CFG_FILE).isFile) return ServerKind.SAMP
    return ServerKind.SAMP
}

@Immutable
data class ServerCfgData(
    val hostname: String = "SA-MP Server",
    val port: String = AppConstants.DEFAULT_SAMP_PORT.toString(),
    val maxPlayers: String = "50",
    val rconPassword: String = "",
    val password: String = "",
    val gamemode0: String = "",
    val plugins: String = "",
    val sleepMs: String = "5",
    val streamRateMs: String = "1000",
    val lanMode: Boolean = false,
    val announce: Boolean = false,
    val rawContent: String = "",
    // Bidang tambahan (di akhir, dengan default — konstruksi lama tetap jalan).
    val filterscripts: String = "",
    val source: ConfigSource = ConfigSource.SERVER_CFG,
    val logFileName: String = AppConstants.SAMP_SERVER_LOG_FILE
)

class ServerCfgRepository {

    /**
     * Muat konfigurasi server dari folder.
     * - kind SAMP: hanya server.cfg (perilaku lama, jangan diubah).
     * - kind OPEN_MP: config.json dulu; kalau tidak ada (atau gagal parse),
     *   fallback ke server.cfg — komponen LegacyConfig open.mp membaca
     *   server.cfg untuk kunci lama (port/maxplayers/rcon_password/dll),
     *   TAPI tidak untuk baris plugins (plugin open.mp hanya dari
     *   pawn.legacy_plugins di config.json).
     * Nama file log disesuaikan dengan jenis server: open.mp menulis
     * log.txt (atau logging.file dari config.json), samp03svr menulis
     * server_log.txt.
     */
    suspend fun load(
        folderPath: String,
        kind: ServerKind = ServerKind.SAMP
    ): Result<ServerCfgData> = withContext(Dispatchers.IO) {
        try {
            if (kind == ServerKind.OPEN_MP) {
                val jsonFile = File(folderPath, AppConstants.OMP_CFG_FILE)
                if (jsonFile.isFile) {
                    val parsed = runCatching { parseConfigJson(jsonFile.readText(Charsets.UTF_8)) }.getOrNull()
                    if (parsed != null) return@withContext Result.success(parsed)
                }
                val cfgFile = File(folderPath, AppConstants.SAMP_CFG_FILE)
                if (!cfgFile.isFile) {
                    return@withContext Result.failure(
                        IllegalStateException("Berkas ${AppConstants.OMP_CFG_FILE} tidak ditemukan")
                    )
                }
                val raw = cfgFile.readText(Charsets.UTF_8)
                val parsed = parseRaw(raw)
                // Fallback server.cfg untuk open.mp: port/RCON/dll dari
                // server.cfg, tapi file log tetap log.txt (open.mp).
                return@withContext Result.success(parsed.copy(logFileName = AppConstants.OMP_DEFAULT_LOG_FILE))
            }
            val cfgFile = File(folderPath, AppConstants.SAMP_CFG_FILE)
            if (!cfgFile.isFile) {
                return@withContext Result.failure(
                    IllegalStateException("Berkas ${AppConstants.SAMP_CFG_FILE} tidak ditemukan")
                )
            }
            val raw = cfgFile.readText(Charsets.UTF_8)
            Result.success(parseRaw(raw))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun saveStructured(folderPath: String, data: ServerCfgData): Result<ServerCfgData> =
        withContext(Dispatchers.IO) {
            try {
                if (data.source == ConfigSource.CONFIG_JSON) {
                    saveStructuredJson(folderPath, data)
                } else {
                    saveStructuredCfg(folderPath, data)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun saveStructuredCfg(folderPath: String, data: ServerCfgData): Result<ServerCfgData> {
        val cfgFile = File(folderPath, AppConstants.SAMP_CFG_FILE)
        val existingLines = if (cfgFile.isFile) {
            cfgFile.readLines(Charsets.UTF_8)
        } else {
            emptyList()
        }
        val updates = linkedMapOf(
            "hostname" to data.hostname.trim(),
            "port" to data.port.trim(),
            "maxplayers" to data.maxPlayers.trim(),
            "rcon_password" to data.rconPassword.trim(),
            "password" to data.password.trim(),
            "gamemode0" to data.gamemode0.trim(),
            "plugins" to data.plugins.trim(),
            "sleep" to data.sleepMs.trim(),
            "stream_rate" to data.streamRateMs.trim(),
            "lanmode" to if (data.lanMode) "1" else "0",
            "announce" to if (data.announce) "1" else "0"
        )

        val handledKeys = mutableSetOf<String>()
        val outputLines = mutableListOf<String>()
        for (line in existingLines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) {
                outputLines.add(line)
                continue
            }
            val tokenEnd = trimmed.indexOfFirst { it == ' ' || it == '\t' }
            val key = if (tokenEnd > 0) trimmed.substring(0, tokenEnd).lowercase() else trimmed.lowercase()
            if (updates.containsKey(key)) {
                handledKeys.add(key)
                val newVal = updates.getValue(key)
                if (key == "password" && newVal.isEmpty()) {
                    continue
                }
                if (newVal.isNotEmpty()) {
                    outputLines.add("$key $newVal")
                }
            } else {
                outputLines.add(line)
            }
        }

        for ((key, value) in updates) {
            if (key !in handledKeys && value.isNotEmpty()) {
                if (key == "password" && value.isEmpty()) continue
                outputLines.add("$key $value")
            }
        }

        val newRaw = outputLines.joinToString(separator = "\n") + "\n"
        cfgFile.writeText(newRaw, Charsets.UTF_8)
        if (!cfgFile.isFile) {
            return Result.failure(IllegalStateException("Gagal memverifikasi berkas tersimpan"))
        }
        return Result.success(parseRaw(cfgFile.readText(Charsets.UTF_8)))
    }

    private fun saveStructuredJson(folderPath: String, data: ServerCfgData): Result<ServerCfgData> {
        val jsonFile = File(folderPath, AppConstants.OMP_CFG_FILE)
        if (!jsonFile.isFile) {
            return Result.failure(IllegalStateException("Berkas ${AppConstants.OMP_CFG_FILE} tidak ditemukan"))
        }
        val root = JSONObject(jsonFile.readText(Charsets.UTF_8))
        root.put("name", data.hostname.trim())
        val network = root.optJSONObject("network") ?: JSONObject().also { root.put("network", it) }
        data.port.trim().toIntOrNull()?.let { network.put("port", it) }
        network.put("use_lan_mode", data.lanMode)
        data.streamRateMs.trim().toIntOrNull()?.let { network.put("stream_rate", it) }
        data.maxPlayers.trim().toIntOrNull()?.let { root.put("max_players", it) }
        root.put("password", data.password.trim())
        val rcon = root.optJSONObject("rcon") ?: JSONObject().also { root.put("rcon", it) }
        rcon.put("password", data.rconPassword.trim())
        val pawn = root.optJSONObject("pawn") ?: JSONObject().also { root.put("pawn", it) }
        if (data.gamemode0.isNotBlank()) {
            pawn.put("main_scripts", JSONArray().put(data.gamemode0.trim()))
        }
        pawn.put("legacy_plugins", toLegacyPluginsArray(data.plugins))
        pawn.put("side_scripts", toJsonArray(data.filterscripts))
        data.sleepMs.trim().toIntOrNull()?.let { root.put("sleep", it) }
        root.put("announce", data.announce)
        // Catatan: JSONObject tidak mempertahankan urutan kunci, jadi file
        // ditulis ulang dengan urutan berbeda — isi (nilai) tetap sama.
        jsonFile.writeText(root.toString(2) + "\n", Charsets.UTF_8)
        if (!jsonFile.isFile) {
            return Result.failure(IllegalStateException("Gagal memverifikasi berkas tersimpan"))
        }
        return Result.success(parseConfigJson(jsonFile.readText(Charsets.UTF_8)))
    }

    suspend fun saveRaw(
        folderPath: String,
        rawContent: String,
        source: ConfigSource = ConfigSource.SERVER_CFG
    ): Result<ServerCfgData> =
        withContext(Dispatchers.IO) {
            try {
                if (source == ConfigSource.CONFIG_JSON) {
                    val jsonFile = File(folderPath, AppConstants.OMP_CFG_FILE)
                    jsonFile.writeText(rawContent, Charsets.UTF_8)
                    val verifiedText = jsonFile.readText(Charsets.UTF_8)
                    Result.success(parseConfigJson(verifiedText))
                } else {
                    val cfgFile = File(folderPath, AppConstants.SAMP_CFG_FILE)
                    cfgFile.writeText(rawContent, Charsets.UTF_8)
                    val verifiedText = cfgFile.readText(Charsets.UTF_8)
                    Result.success(parseRaw(verifiedText))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    fun parseRaw(raw: String): ServerCfgData {
        val map = mutableMapOf<String, String>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) continue
            val sepIndex = trimmed.indexOfFirst { it == ' ' || it == '\t' }
            if (sepIndex <= 0) continue
            val key = trimmed.substring(0, sepIndex).lowercase()
            val value = trimmed.substring(sepIndex + 1).trim()
            map[key] = value
        }
        return ServerCfgData(
            hostname = map["hostname"] ?: "SA-MP Server",
            port = map["port"] ?: AppConstants.DEFAULT_SAMP_PORT.toString(),
            maxPlayers = map["maxplayers"] ?: "50",
            rconPassword = map["rcon_password"] ?: "",
            password = map["password"] ?: "",
            gamemode0 = map["gamemode0"] ?: "",
            plugins = map["plugins"] ?: "",
            sleepMs = map["sleep"] ?: "5",
            streamRateMs = map["stream_rate"] ?: "1000",
            lanMode = map["lanmode"] == "1",
            announce = map["announce"] == "1",
            rawContent = raw,
            filterscripts = map["filterscripts"] ?: "",
            source = ConfigSource.SERVER_CFG,
            logFileName = AppConstants.SAMP_SERVER_LOG_FILE
        )
    }

    /**
     * Parse config.json open.mp (org.json, bawaan Android) ke ServerCfgData
     * yang sama — supaya port/RCON/plugin dibaca dari sumber yang sama
     * dengan omp-server. Kunci yang dibaca: name, network.port,
     * network.use_lan_mode, network.stream_rate, max_players, password,
     * rcon.password, pawn.main_scripts, pawn.side_scripts,
     * pawn.legacy_plugins, sleep, announce, logging.file (nama file log).
     */
    fun parseConfigJson(raw: String): ServerCfgData {
        val root = JSONObject(raw)
        val network = root.optJSONObject("network")
        val rcon = root.optJSONObject("rcon")
        val pawn = root.optJSONObject("pawn")
        val logging = root.optJSONObject("logging")
        val main = stringList(pawn?.optJSONArray("main_scripts"))
        val side = stringList(pawn?.optJSONArray("side_scripts"))
        val plugins = stringList(pawn?.optJSONArray("legacy_plugins"))
        return ServerCfgData(
            hostname = root.optString("name", "SA-MP Server").ifBlank { "SA-MP Server" },
            port = optIntLenient(network, "port", AppConstants.DEFAULT_SAMP_PORT).toString(),
            maxPlayers = optIntLenient(root, "max_players", 50).toString(),
            rconPassword = rcon?.optString("password", "").orEmpty(),
            password = root.optString("password", "").orEmpty(),
            gamemode0 = main.firstOrNull().orEmpty(),
            plugins = plugins.joinToString(" "),
            filterscripts = side.joinToString(" "),
            sleepMs = optIntLenient(root, "sleep", 5).toString(),
            streamRateMs = optIntLenient(network, "stream_rate", 1000).toString(),
            lanMode = network?.optBoolean("use_lan_mode", false) ?: false,
            announce = root.optBoolean("announce", false),
            rawContent = raw,
            source = ConfigSource.CONFIG_JSON,
            logFileName = logging?.optString("file", AppConstants.OMP_DEFAULT_LOG_FILE)
                ?.takeIf { it.isNotBlank() } ?: AppConstants.OMP_DEFAULT_LOG_FILE
        )
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val s = array.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun optIntLenient(obj: JSONObject?, key: String, default: Int): Int {
        if (obj == null || !obj.has(key)) return default
        return try {
            when (val v = obj.get(key)) {
                is Number -> v.toInt()
                is String -> v.trim().toIntOrNull() ?: default
                else -> default
            }
        } catch (_: Exception) {
            default
        }
    }

    private fun toJsonArray(spaceSeparated: String): JSONArray {
        val arr = JSONArray()
        spaceSeparated.split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { arr.put(it) }
        return arr
    }

    private fun toLegacyPluginsArray(spaceSeparated: String): JSONArray {
        // open.mp mengharapkan nama plugin TANPA .so (dok resmi:
        // "mysql", "streamer", "PawnPlus", ...). Buang akhiran .so kalau
        // ada, supaya yang tertulis cocok dengan yang dibaca omp-server.
        val arr = JSONArray()
        spaceSeparated.split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { token ->
            val base = if (token.endsWith(".so", ignoreCase = true)) token.dropLast(3) else token
            if (base.isNotEmpty()) arr.put(base)
        }
        return arr
    }
}
