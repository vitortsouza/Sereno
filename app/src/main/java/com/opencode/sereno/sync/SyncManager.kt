package com.opencode.sereno.sync

import android.content.Context
import android.util.Log
import com.opencode.sereno.data.JournalEntry
import com.opencode.sereno.data.JournalStore
import com.opencode.sereno.data.MixStore
import com.opencode.sereno.data.Prefs
import com.opencode.sereno.data.SavedMix
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Sincronização/backup na nuvem via Cloudflare Worker.
 *
 * Offline-first: o app funciona sem conta. Quando o usuário cadastra/faz login,
 * os dados locais são enviados e mesclados com o que está na nuvem.
 */
object SyncManager {
    private const val TAG = "SerenoSync"
    private const val PREFS = "sereno_sync"
    private const val DEFAULT_BASE_URL = "https://sereno-sync.sky-rel-9ae.workers.dev"
    // Permitir override via build/manifest? Fixo por enquanto; pode ser alterado em Settings.
    private lateinit var context: Context
    private lateinit var tombstoneFile: File

    private val _state = MutableStateFlow<SyncState>(SyncState.SignedOut)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private val tombstones = mutableMapOf<String, MutableSet<String>>() // kind -> ids
    private val tombstoneTimes = mutableMapOf<String, MutableMap<String, Long>>()

    data class SyncState(
        val signedIn: Boolean = false,
        val email: String = "",
        val userId: String = "",
        val token: String = "",
        val baseUrl: String = DEFAULT_BASE_URL,
        val lastSync: Long = 0L,
        val busy: Boolean = false,
        val message: String = ""
    ) {
        companion object {
            val SignedOut = SyncState()
        }
    }

    fun init(context: Context) {
        this.context = context.applicationContext
        tombstoneFile = File(this.context.filesDir, "sync_tombstones.json")
        loadTombstones()
        JournalStore.onDeleteEntry = { id -> recordDelete("journal", id.toString()) }
        MixStore.onDeleteMix = { name -> recordDelete("mixes", name) }
        val sp = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val token = sp.getString("token", "") ?: ""
        val email = sp.getString("email", "") ?: ""
        val userId = sp.getString("userId", "") ?: ""
        val baseUrl = sp.getString("baseUrl", DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        val lastSync = sp.getLong("lastSync", 0L)
        _state.value = if (token.isNotBlank()) {
            SyncState(true, email, userId, token, baseUrl, lastSync)
        } else {
            SyncState(baseUrl = baseUrl)
        }
    }

    fun setBaseUrl(url: String) {
        val clean = url.trim().ifEmpty { DEFAULT_BASE_URL }
        persist { it.putString("baseUrl", clean) }
        _state.value = _state.value.copy(baseUrl = clean)
    }

    suspend fun register(email: String, password: String): Result<Unit> = withContext(Dispatchers.IO) {
        callAuth("register", email, password)
    }

    suspend fun login(email: String, password: String): Result<Unit> = withContext(Dispatchers.IO) {
        callAuth("login", email, password)
    }

    private suspend fun callAuth(endpoint: String, email: String, password: String): Result<Unit> {
        return try {
            _state.value = _state.value.copy(busy = true, message = "")
            val body = JSONObject().put("email", email).put("password", password).toString()
            val resp = httpPost("${baseUrl()}/auth/$endpoint", body, null)
            val code = resp.first
            val text = resp.second
            if (code in 200..299) {
                val obj = JSONObject(text)
                val token = obj.getString("token")
                val userId = obj.optString("userId", "")
                persist {
                    it.putString("token", token)
                        .putString("email", email.trim().lowercase())
                        .putString("userId", userId)
                }
                _state.value = _state.value.copy(
                    signedIn = true, email = email.trim().lowercase(),
                    userId = userId, token = token, busy = false, message = "Conectado"
                )
                // sync inicial
                sync()
                Result.success(Unit)
            } else {
                _state.value = _state.value.copy(busy = false, message = "Erro: $text")
                Result.failure(Exception(text))
            }
        } catch (e: Throwable) {
            _state.value = _state.value.copy(busy = false, message = e.message ?: "erro")
            Result.failure(e)
        }
    }

    fun logout() {
        persist { it.clear() }
        _state.value = SyncState(baseUrl = _state.value.baseUrl)
    }

    fun recordDelete(kind: String, id: String) {
        tombstones.getOrPut(kind) { mutableSetOf() }.add(id)
        tombstoneTimes.getOrPut(kind) { mutableMapOf() }[id] = System.currentTimeMillis()
        saveTombstones()
    }

    suspend fun sync(): Result<Unit> = withContext(Dispatchers.IO) {
        val s = _state.value
        if (!s.signedIn) return@withContext Result.failure(Exception("Não conectado"))
        try {
            _state.value = s.copy(busy = true, message = "Sincronizando…")
            // 1. push local
            pushKind("journal", journalItems(), journalTombstones())
            pushKind("mixes", mixItems(), mixTombstones())
            // prefs
            pushPrefs()
            // 2. pull
            pullKind("journal")
            pullKind("mixes")
            pullPrefs()
            val now = System.currentTimeMillis()
            persist { it.putLong("lastSync", now) }
            _state.value = _state.value.copy(busy = false, lastSync = now, message = "Sincronizado")
            Result.success(Unit)
        } catch (e: Throwable) {
            Log.w(TAG, "sync falhou", e)
            _state.value = _state.value.copy(busy = false, message = e.message ?: "erro")
            Result.failure(e)
        }
    }

    suspend fun backup(): Result<Unit> = withContext(Dispatchers.IO) {
        val s = _state.value
        if (!s.signedIn) return@withContext Result.failure(Exception("Não conectado"))
        try {
            _state.value = s.copy(busy = true, message = "Enviando backup…")
            val snapshot = JSONObject()
            // journal
            val jArr = JSONArray()
            for (e in JournalStore.entries.value) {
                jArr.put(JSONObject().put("id", e.id).put("createdAt", e.createdAt)
                    .put("text", e.text).put("mood", e.mood ?: JSONObject.NULL))
            }
            snapshot.put("journal", jArr)
            // mixes
            val mArr = JSONArray()
            for (m in MixStore.mixes.value) {
                val lArr = JSONArray()
                for (l in m.layers) lArr.put(JSONObject().put("soundId", l.soundId).put("gain", l.gain.toDouble()))
                mArr.put(JSONObject().put("name", m.name).put("durationMs", m.durationMs).put("layers", lArr))
            }
            snapshot.put("mixes", mArr)
            snapshot.put("prefs", prefsJson())
            val code = httpPostRaw("${baseUrl()}/backup", snapshot.toString(), s.token).first
            if (code in 200..299) {
                _state.value = _state.value.copy(busy = false, message = "Backup enviado")
                Result.success(Unit)
            } else {
                throw Exception("HTTP $code")
            }
        } catch (e: Throwable) {
            _state.value = _state.value.copy(busy = false, message = e.message ?: "erro")
            Result.failure(e)
        }
    }

    suspend fun restore(): Result<Unit> = withContext(Dispatchers.IO) {
        val s = _state.value
        if (!s.signedIn) return@withContext Result.failure(Exception("Não conectado"))
        try {
            _state.value = s.copy(busy = true, message = "Restaurando…")
            val resp = httpGet("${baseUrl()}/backup", s.token)
            if (resp.first !in 200..299) throw Exception("HTTP ${resp.first}")
            val snapshot = JSONObject(resp.second)
            // journal
            val jArr = snapshot.optJSONArray("journal")
            if (jArr != null) {
                val entries = mutableListOf<JournalEntry>()
                for (i in 0 until jArr.length()) {
                    val o = jArr.getJSONObject(i)
                    entries.add(JournalEntry(
                        id = o.optLong("id", o.optLong("createdAt", 0L)),
                        createdAt = o.optLong("createdAt", 0L),
                        text = o.optString("text", "").take(4000),
                        mood = if (o.has("mood") && !o.isNull("mood")) o.getString("mood") else null
                    ))
                }
                // replace local journal file by re-adding? Simpler: deleteAll then add
                JournalStore.deleteAll()
                // add in chronological order (add sorts by createdAt desc)
                for (e in entries.sortedBy { it.createdAt }) {
                    // bypass store id preservation: use reflection? store generates id. Instead write file directly.
                }
                // To preserve ids, write file directly:
                writeJournalFile(entries)
                JournalStore.init(context)
            }
            // mixes
            val mArr = snapshot.optJSONArray("mixes")
            if (mArr != null) {
                val mixes = mutableListOf<SavedMix>()
                for (i in 0 until mArr.length()) {
                    val o = mArr.getJSONObject(i)
                    val lArr = o.optJSONArray("layers") ?: JSONArray()
                    val layers = mutableListOf<com.opencode.sereno.data.SavedLayer>()
                    for (j in 0 until lArr.length()) {
                        val lo = lArr.getJSONObject(j)
                        layers.add(com.opencode.sereno.data.SavedLayer(lo.getString("soundId"), lo.optDouble("gain", 0.62).toFloat()))
                    }
                    if (layers.isNotEmpty()) {
                        mixes.add(SavedMix(o.optString("name", "Mistura"), o.optLong("durationMs", 15 * 60_000L), layers.take(3)))
                    }
                }
                writeMixesFile(mixes)
                MixStore.init(context)
            }
            // prefs
            val pObj = snapshot.optJSONObject("prefs")
            if (pObj != null) applyPrefs(pObj)
            _state.value = _state.value.copy(busy = false, message = "Restaurado")
            Result.success(Unit)
        } catch (e: Throwable) {
            Log.w(TAG, "restore falhou", e)
            _state.value = _state.value.copy(busy = false, message = e.message ?: "erro")
            Result.failure(e)
        }
    }

    // ---- helpers ----

    private fun baseUrl(): String = _state.value.baseUrl

    private fun persist(block: (android.content.SharedPreferences.Editor) -> Unit) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = sp.edit()
        block(e)
        e.apply()
    }

    private fun httpPost(url: String, body: String, token: String?): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 20000
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "application/json")
        if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.readText() ?: ""
        conn.disconnect()
        return code to text
    }

    private fun httpPostRaw(url: String, body: String, token: String): Pair<Int, String> =
        httpPost(url, body, token)

    private fun httpGet(url: String, token: String): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 20000
        conn.readTimeout = 30000
        conn.setRequestProperty("Authorization", "Bearer $token")
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.readText() ?: ""
        conn.disconnect()
        return code to text
    }

    private fun journalItems(): List<Pair<String, JSONObject>> {
        return JournalStore.entries.value.map { e ->
            e.id.toString() to JSONObject()
                .put("createdAt", e.createdAt)
                .put("text", e.text)
                .put("mood", e.mood ?: JSONObject.NULL)
        }
    }

    private fun mixItems(): List<Pair<String, JSONObject>> {
        return MixStore.mixes.value.map { m ->
            val lArr = JSONArray()
            for (l in m.layers) lArr.put(JSONObject().put("soundId", l.soundId).put("gain", l.gain.toDouble()))
            m.name to JSONObject().put("name", m.name).put("durationMs", m.durationMs).put("layers", lArr)
        }
    }

    private fun journalTombstones(): List<String> =
        tombstones["journal"]?.toList() ?: emptyList()

    private fun mixTombstones(): List<String> =
        tombstones["mixes"]?.toList() ?: emptyList()

    private suspend fun pushKind(kind: String, items: List<Pair<String, JSONObject>>, tombs: List<String>) {
        val arr = JSONArray()
        for ((id, data) in items) {
            arr.put(JSONObject().put("id", id).put("data", data).put("updatedAt", System.currentTimeMillis()).put("deleted", false))
        }
        for (id in tombs) {
            arr.put(JSONObject().put("id", id).put("data", JSONObject()).put("updatedAt", tombstoneTimes[kind]?.get(id) ?: System.currentTimeMillis()).put("deleted", true))
        }
        val body = JSONObject().put("kind", kind).put("items", arr).toString()
        val s = _state.value
        val code = httpPost("${baseUrl()}/items", body, s.token).first
        if (code !in 200..299) throw Exception("push $kind HTTP $code")
        // clear tombstones after successful push
        tombstones[kind]?.clear()
        tombstoneTimes[kind]?.clear()
        saveTombstones()
    }

    private suspend fun pushPrefs() {
        // prefs sent as a single item kind "prefs"
        val arr = JSONArray()
        arr.put(JSONObject().put("id", "prefs").put("data", prefsJson()).put("updatedAt", System.currentTimeMillis()).put("deleted", false))
        val body = JSONObject().put("kind", "prefs").put("items", arr).toString()
        val s = _state.value
        httpPost("${baseUrl()}/items", body, s.token)
    }

    private suspend fun pullKind(kind: String) {
        val s = _state.value
        val resp = httpGet("${baseUrl()}/items?kind=$kind", s.token)
        if (resp.first !in 200..299) throw Exception("pull $kind HTTP ${resp.first}")
        val obj = JSONObject(resp.second)
        val items = obj.optJSONArray("items") ?: JSONArray()
        if (kind == "journal") {
            // apply
            val remoteIds = mutableSetOf<String>()
            for (i in 0 until items.length()) {
                val it = items.getJSONObject(i)
                val id = it.getString("id")
                remoteIds.add(id)
                val deleted = it.optBoolean("deleted", false)
                val updatedAt = it.optLong("updatedAt", 0L)
                val data = it.optJSONObject("data")
                if (deleted) {
                    JournalStore.delete(id.toLong())
                } else if (data != null) {
                    // upsert: if exists update? Store has no update; delete+add loses id order but ok.
                    // We'll handle by replacing file entries.
                }
            }
            // Rebuild journal file from remote merge (simple: remote wins for ids present; keep local-only)
            rebuildJournal(items)
        } else if (kind == "mixes") {
            rebuildMixes(items)
        }
    }

    private suspend fun pullPrefs() {
        val s = _state.value
        val resp = httpGet("${baseUrl()}/items?kind=prefs", s.token)
        if (resp.first !in 200..299) return
        val obj = JSONObject(resp.second)
        val items = obj.optJSONArray("items") ?: JSONArray()
        if (items.length() == 0) return
        val data = items.getJSONObject(0).optJSONObject("data") ?: return
        applyPrefs(data)
    }

    private fun rebuildJournal(remoteItems: JSONArray) {
        // read current local
        val local = JournalStore.entries.value.associateBy { it.id }.toMutableMap()
        for (i in 0 until remoteItems.length()) {
            val it = remoteItems.getJSONObject(i)
            val id = it.getString("id").toLongOrNull() ?: continue
            val deleted = it.optBoolean("deleted", false)
            val data = it.optJSONObject("data")
            if (deleted) {
                local.remove(id)
                continue
            }
            if (data != null) {
                local[id] = JournalEntry(
                    id = id,
                    createdAt = data.optLong("createdAt", id),
                    text = data.optString("text", "").take(4000),
                    mood = if (data.has("mood") && !data.isNull("mood")) data.getString("mood") else null
                )
            }
        }
        writeJournalFile(local.values.toList())
        JournalStore.init(context)
    }

    private fun rebuildMixes(remoteItems: JSONArray) {
        val local = MixStore.mixes.value.associateBy { it.name }.toMutableMap()
        for (i in 0 until remoteItems.length()) {
            val it = remoteItems.getJSONObject(i)
            val id = it.getString("id")
            val deleted = it.optBoolean("deleted", false)
            val data = it.optJSONObject("data")
            if (deleted) {
                local.remove(id)
                continue
            }
            if (data != null) {
                val lArr = data.optJSONArray("layers") ?: JSONArray()
                val layers = mutableListOf<com.opencode.sereno.data.SavedLayer>()
                for (j in 0 until lArr.length()) {
                    val lo = lArr.getJSONObject(j)
                    layers.add(com.opencode.sereno.data.SavedLayer(lo.getString("soundId"), lo.optDouble("gain", 0.62).toFloat()))
                }
                if (layers.isNotEmpty()) {
                    local[id] = SavedMix(data.optString("name", id), data.optLong("durationMs", 15 * 60_000L), layers.take(3))
                }
            }
        }
        writeMixesFile(local.values.toList())
        MixStore.init(context)
    }

    private fun writeJournalFile(entries: List<JournalEntry>) {
        val file = File(context.filesDir, "journal.json")
        val array = JSONArray()
        for (e in entries) {
            val obj = JSONObject().put("id", e.id).put("createdAt", e.createdAt).put("text", e.text)
            e.mood?.let { obj.put("mood", it) }
            array.put(obj)
        }
        com.opencode.sereno.data.JsonFile.write(file, array.toString())
    }

    private fun writeMixesFile(mixes: List<SavedMix>) {
        val file = File(context.filesDir, "mixes.json")
        val array = JSONArray()
        for (m in mixes) {
            val obj = JSONObject().put("name", m.name).put("durationMs", m.durationMs)
            val lArr = JSONArray()
            for (l in m.layers) lArr.put(JSONObject().put("soundId", l.soundId).put("gain", l.gain.toDouble()))
            obj.put("layers", lArr)
            array.put(obj)
        }
        com.opencode.sereno.data.JsonFile.write(file, array.toString())
    }

    private fun prefsJson(): JSONObject {
        val o = JSONObject()
        o.put("fadeSeconds", Prefs.fadeSeconds.value)
        o.put("headphonesWarning", Prefs.headphonesWarning.value)
        o.put("autoPlay", Prefs.autoPlay.value)
        o.put("layersEnabled", Prefs.layersEnabled.value)
        o.put("sleepMode", Prefs.sleepMode.value)
        o.put("themeMode", Prefs.themeMode.value.name)
        o.put("breathHaptics", Prefs.breathHaptics.value)
        o.put("breathCues", Prefs.breathCues.value)
        o.put("breathAmbient", Prefs.breathAmbient.value)
        o.put("breathAmbientVolume", Prefs.breathAmbientVolume.value.toDouble())
        o.put("breathCueVolume", Prefs.breathCueVolume.value.toDouble())
        o.put("meditationAmbient", Prefs.meditationAmbient.value)
        o.put("meditationAmbientVolume", Prefs.meditationAmbientVolume.value.toDouble())
        o.put("meditationSpeechRate", Prefs.meditationSpeechRate.value.toDouble())
        o.put("ttsVoice", Prefs.ttsVoice.value)
        o.put("breathNarration", Prefs.breathNarration.value)
        o.put("breathNarrationVolume", Prefs.breathNarrationVolume.value.toDouble())
        o.put("breathCountdown", Prefs.breathCountdown.value)
        o.put("favoriteSounds", JSONArray(Prefs.favoriteSounds.value.toList()))
        o.put("journalReminder", Prefs.journalReminder.value)
        return o
    }

    private fun applyPrefs(o: JSONObject) {
        if (o.has("fadeSeconds")) Prefs.setFadeSeconds(o.optInt("fadeSeconds", 20))
        if (o.has("headphonesWarning")) Prefs.setHeadphonesWarning(o.optBoolean("headphonesWarning", true))
        if (o.has("autoPlay")) Prefs.setAutoPlay(o.optBoolean("autoPlay", true))
        if (o.has("layersEnabled")) Prefs.setLayersEnabled(o.optBoolean("layersEnabled", true))
        if (o.has("sleepMode")) Prefs.setSleepMode(o.optBoolean("sleepMode", true))
        if (o.has("themeMode")) {
            runCatching { Prefs.setThemeMode(com.opencode.sereno.data.ThemeMode.valueOf(o.getString("themeMode"))) }
        }
        if (o.has("breathHaptics")) Prefs.setBreathHaptics(o.optBoolean("breathHaptics", true))
        if (o.has("breathCues")) Prefs.setBreathCues(o.optBoolean("breathCues", true))
        if (o.has("breathAmbient")) Prefs.setBreathAmbient(o.optString("breathAmbient", "none"))
        if (o.has("breathAmbientVolume")) Prefs.setBreathAmbientVolume(o.optDouble("breathAmbientVolume", 0.45).toFloat())
        if (o.has("breathCueVolume")) Prefs.setBreathCueVolume(o.optDouble("breathCueVolume", 0.8).toFloat())
        if (o.has("meditationAmbient")) Prefs.setMeditationAmbient(o.optString("meditationAmbient", "none"))
        if (o.has("meditationAmbientVolume")) Prefs.setMeditationAmbientVolume(o.optDouble("meditationAmbientVolume", 0.55).toFloat())
        if (o.has("meditationSpeechRate")) Prefs.setMeditationSpeechRate(o.optDouble("meditationSpeechRate", 0.7).toFloat())
        if (o.has("ttsVoice")) Prefs.setTtsVoice(o.optString("ttsVoice", ""))
        if (o.has("breathNarration")) Prefs.setBreathNarration(o.optBoolean("breathNarration", false))
        if (o.has("breathNarrationVolume")) Prefs.setBreathNarrationVolume(o.optDouble("breathNarrationVolume", 0.85).toFloat())
        if (o.has("breathCountdown")) Prefs.setBreathCountdown(o.optBoolean("breathCountdown", true))
        if (o.has("journalReminder")) Prefs.setJournalReminder(o.optBoolean("journalReminder", false))
        if (o.has("favoriteSounds")) {
            val arr = o.optJSONArray("favoriteSounds")
            val set = mutableSetOf<String>()
            if (arr != null) for (i in 0 until arr.length()) set.add(arr.getString(i))
            // replace
            val sp = context.getSharedPreferences("sereno_prefs", Context.MODE_PRIVATE)
            sp.edit().putStringSet("favorite_sounds", set).apply()
            Prefs.favoriteSounds.value = set
        }
    }

    // ---- tombstones persistence ----

    private fun loadTombstones() {
        if (!tombstoneFile.exists()) return
        runCatching {
            val text = tombstoneFile.readText()
            val obj = JSONObject(text)
            for (kind in obj.keys()) {
                val arr = obj.optJSONArray(kind) ?: continue
                val set = mutableSetOf<String>()
                val times = mutableMapOf<String, Long>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    set.add(o.getString("id"))
                    times[o.getString("id")] = o.optLong("updatedAt", 0L)
                }
                tombstones[kind] = set
                tombstoneTimes[kind] = times
            }
        }
    }

    private fun saveTombstones() {
        val obj = JSONObject()
        for (kind in tombstones.keys) {
            val arr = JSONArray()
            for (id in tombstones[kind] ?: emptySet()) {
                arr.put(JSONObject().put("id", id).put("updatedAt", tombstoneTimes[kind]?.get(id) ?: 0L))
            }
            obj.put(kind, arr)
        }
        runCatching { tombstoneFile.writeText(obj.toString()) }
    }

    enum class SyncStateKind { SignedOut, SignedIn }
}

sealed class SyncStateHolder
// placeholder removed; using data class above

// Re-expose state type alias for UI
typealias SyncUiState = SyncManager.SyncState