package com.habitgame.domain.sync

import android.app.Activity
import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import androidx.room.InvalidationTracker
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.SetOptions
import com.habitgame.core.database.AppDatabase
import com.habitgame.domain.transfer.ProgressTransfer
import com.habitgame.domain.transfer.TransferPayload
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** A phone signed in to the account, when the app was last open on it, and when it last saved progress to the account. */
data class SyncDevice(
    val id: String, val name: String, val lastSeen: Long, val appVersion: String, val isThisPhone: Boolean,
    val savedAt: Long = 0L   // 0: no save recorded (phones on older versions don't record it)
)

/** This phone and the account hold different progress and one has clearly less: the user picks which to keep. */
data class SyncConflict(val phone: ProgressSummary, val account: ProgressSummary, val accountSavedAt: Long, val accountDevice: String)

/** A copy of this phone's progress saved just before the account's progress replaced it. */
data class SyncBackup(val file: java.io.File, val savedAt: Long)

data class SyncState(
    val configured: Boolean = false,        // the Firebase config file was in this build
    val name: String? = null,               // signed-in Google account
    val email: String? = null,
    val syncing: Boolean = false,
    val lastSynced: Long? = null,
    val error: String? = null,
    val devices: List<SyncDevice> = emptyList(),  // most recently used first
    val confirmedAt: Long? = null,                // when the account last confirmed a save from this phone
    val unsavedSince: Long? = null,               // changes here have waited for the account since then
    val conflict: SyncConflict? = null
) {
    val signedIn: Boolean get() = email != null || name != null

    /** Changes here have waited for the account long enough to warn about (normally they're saved within seconds). */
    fun backupOverdue(now: Long = System.currentTimeMillis()): Boolean =
        signedIn && conflict == null && unsavedSince != null && now - unsavedSince > 12 * 60 * 60_000L
}

/**
 * Keeps progress in step across phones signed in to the same Google account, using
 * Firebase's free plan. The whole progress snapshot (the same one a transfer code carries)
 * is saved to the account a few seconds after anything changes, and other phones load it
 * as soon as it arrives. If two phones change things at the same moment, the later one wins.
 * A phone that signs in takes the account's progress (only an empty account is filled from the phone),
 * and before the account's progress replaces what's on a phone, that phone's own progress is backed
 * up so it can be restored from Settings → Manual sync. One copy never silently replaces another with
 * clearly more progress (more active days or a higher level): the user is asked which to keep
 * (see [SyncRules]). A save counts once the server confirms it; until then the changes wait and are
 * sent again. Each phone also notes its name, when the app was last open on it and when it last saved
 * progress, for Settings → Devices.
 */
@Singleton
class CloudSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val transfer: ProgressTransfer,
    private val db: AppDatabase,
    private val rewardManager: com.habitgame.domain.engine.RewardManager
) {
    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private val prefs = context.getSharedPreferences("cloud_sync", Context.MODE_PRIVATE)
    private val deviceId: String = prefs.getString(KEY_DEVICE, null) ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_DEVICE, it).apply() }

    /** When the cloud copy this phone last matched was saved. */
    private var lastSyncedAt: Long
        get() = prefs.getLong(KEY_LAST_SYNCED, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_SYNCED, value).apply() }

    /** Last time something changed here that isn't in the cloud yet (0 = nothing). */
    private var localChangedAt: Long
        get() = prefs.getLong(KEY_LOCAL_CHANGED, 0L)
        set(value) { prefs.edit().putLong(KEY_LOCAL_CHANGED, value).apply() }

    /** When the account last confirmed a save from this phone. */
    private var confirmedAt: Long
        get() = prefs.getLong(KEY_CONFIRMED, 0L)
        set(value) { prefs.edit().putLong(KEY_CONFIRMED, value).apply() }

    /** When the oldest change not yet confirmed by the account was made (real time, for the "not backed up" warning). */
    private var unsavedSince: Long
        get() = prefs.getLong(KEY_UNSAVED_SINCE, 0L)
        set(value) { prefs.edit().putLong(KEY_UNSAVED_SINCE, value).apply() }

    /** The account this phone has finished its first sync with. */
    private var syncedUid: String?
        get() = prefs.getString(KEY_SYNCED_UID, null)
        set(value) { prefs.edit().putString(KEY_SYNCED_UID, value).apply() }

    private lateinit var scope: CoroutineScope
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val lock = Mutex()
    private var listener: ListenerRegistration? = null
    @Volatile private var applyingRemote = false
    @Volatile private var ready = false   // first cloud check done; local changes may upload
    /** The account's copy (code, contents, saved at) waiting while the user chooses between it and this phone's. */
    @Volatile private var pending: Triple<String, TransferPayload, Long>? = null
    @Volatile private var comparedThisSession = false   // the account's copy has been unpacked and compared since sign-in / start
    private var retryJob: Job? = null

    val configured: Boolean get() = FirebaseApp.getApps(context).isNotEmpty()
    private val auth: FirebaseAuth get() = FirebaseAuth.getInstance()
    private fun doc(uid: String) = FirebaseFirestore.getInstance().collection("users").document(uid)

    @OptIn(FlowPreview::class)
    fun start(appScope: CoroutineScope) {
        scope = appScope
        if (!configured) return
        _state.update { it.copy(configured = true) }
        publish()
        auth.addAuthStateListener { onAccountChanged(it.currentUser) }
        db.invalidationTracker.addObserver(object : InvalidationTracker.Observer(SYNCED_TABLES) {
            override fun onInvalidated(tables: Set<String>) = onLocalChange()
        })
        scope.launch { changes.debounce(5_000).collect { upload() } }
    }

    // ─── Signing in and out ─────────────────────────────────────────────────────

    /** Shows Google's sign-in sheet. Returns an error message, or null when signed in (or cancelled). */
    suspend fun signIn(activity: Activity): String? {
        if (!configured) return "Cloud sync isn't set up in this version of the app yet."
        val clientIdRes = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
        if (clientIdRes == 0) return "Google sign-in isn't set up in Firebase yet."
        return try {
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(GetSignInWithGoogleOption.Builder(context.getString(clientIdRes)).build())
                .build()
            val credential = CredentialManager.create(activity).getCredential(activity, request).credential
            if (credential !is CustomCredential || credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                return "Google didn't return an account. Please try again."
            }
            val idToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
            auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await()
            null
        } catch (_: GetCredentialCancellationException) {
            null
        } catch (_: NoCredentialException) {
            "There's no Google account on this phone. Add one in the phone's Settings → Accounts, then try again."
        } catch (e: Exception) {
            "Sign-in didn't work: ${e.message ?: "unknown error"}"
        }
    }

    /** Stops syncing. This phone keeps its progress; the cloud copy stays in the account. */
    suspend fun signOut() {
        if (!configured) return
        // This phone leaves the account's list of devices
        auth.currentUser?.let { user ->
            runCatching { withTimeoutOrNull(3_000) { doc(user.uid).update(FieldPath.of("devices", deviceId), FieldValue.delete()).await() } }
        }
        listener?.remove(); listener = null
        auth.signOut()
        syncedUid = null
        pending = null
        _state.update { it.copy(conflict = null) }
        runCatching { CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest()) }
    }

    fun syncNow() {
        if (configured && auth.currentUser != null) scope.launch { upload(force = true) }
    }

    // ─── Backups ────────────────────────────────────────────────────────────────

    private val backupDir: java.io.File get() = java.io.File(context.filesDir, "sync_backups").apply { mkdirs() }

    /** Copies of this phone's progress from before the account's progress replaced it, newest first. */
    fun backups(): List<SyncBackup> =
        backupDir.listFiles { f -> f.name.startsWith("backup_") }.orEmpty()
            .mapNotNull { f -> f.name.removePrefix("backup_").removeSuffix(".txt").toLongOrNull()?.let { SyncBackup(f, it) } }
            .sortedByDescending { it.savedAt }

    /** Saves this phone's progress as a transfer code, keeping the newest [MAX_BACKUPS]. */
    private suspend fun backUpThisPhone() {
        if (!transfer.hasProgress()) return
        runCatching { saveBackup(transfer.createCode(appVersion())) }
    }

    private fun saveBackup(code: String) = runCatching {
        java.io.File(backupDir, "backup_${System.currentTimeMillis()}.txt").writeText(code)
        backups().drop(MAX_BACKUPS).forEach { it.file.delete() }
    }

    // ─── Devices ────────────────────────────────────────────────────────────────

    @Volatile private var lastTouch = 0L

    /** Notes that the app is open on this phone now (at most once a minute). */
    fun touchDevice(force: Boolean = false) {
        if (!configured || !::scope.isInitialized) return
        val user = auth.currentUser ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastTouch < 60_000) return
        lastTouch = now
        val info = mapOf("name" to deviceName(), "lastSeen" to now, "app" to appVersionName())
        // Merged into the account's document so the progress saved there is left alone
        runCatching { doc(user.uid).set(mapOf("devices" to mapOf(deviceId to info)), SetOptions.merge()) }
    }

    /** Takes a phone off the list (it's added back the next time the app opens on it while signed in). */
    fun removeDevice(id: String) {
        val user = auth.currentUser ?: return
        runCatching { doc(user.uid).update(FieldPath.of("devices", id), FieldValue.delete()) }
    }

    private fun readDevices(snapshot: DocumentSnapshot): List<SyncDevice> {
        val map = snapshot.get("devices") as? Map<*, *> ?: return emptyList()
        return map.mapNotNull { (id, value) ->
            val info = value as? Map<*, *> ?: return@mapNotNull null
            SyncDevice(
                id = id.toString(),
                name = info["name"]?.toString().orEmpty().ifBlank { "Android phone" },
                lastSeen = (info["lastSeen"] as? Number)?.toLong() ?: 0L,
                appVersion = info["app"]?.toString().orEmpty(),
                isThisPhone = id == deviceId,
                savedAt = (info["savedAt"] as? Number)?.toLong() ?: 0L
            )
        }.sortedByDescending { it.lastSeen }
    }

    private fun deviceName(): String {
        val maker = android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        val model = android.os.Build.MODEL
        return if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model"
    }

    private fun appVersionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    // ─── Keeping in step ────────────────────────────────────────────────────────

    private fun onAccountChanged(user: FirebaseUser?) {
        listener?.remove(); listener = null
        ready = false
        pending = null
        comparedThisSession = false
        _state.update { it.copy(name = user?.displayName, email = user?.email, error = null, devices = emptyList(), conflict = null) }
        if (user == null) return
        if (syncedUid != user.uid) { lastSyncedAt = 0L }
        // Live updates from other phones while the app is open. Metadata changes are included so the
        // server's answer arrives even when it matches the copy cached here: without it a phone used on
        // its own could wait for that answer for good and never upload.
        listener = doc(user.uid).addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
            if (error != null) {
                _state.update { it.copy(error = "Can't reach the cloud right now. Changes will sync later.") }
                ready = true
                return@addSnapshotListener
            }
            if (snapshot != null) {
                _state.update { it.copy(devices = readDevices(snapshot)) }
                scope.launch { onRemote(user.uid, snapshot) }
            }
        }
        touchDevice(force = true)
    }

    private suspend fun onRemote(uid: String, snapshot: DocumentSnapshot) = lock.withLock {
        if (snapshot.metadata.hasPendingWrites()) return@withLock   // our own save, not on the server yet
        // Only trust what the server says. A copy from this phone's cache can look empty just
        // because this phone has never downloaded it, and must never be taken to mean "no progress online".
        if (snapshot.metadata.isFromCache) return@withLock
        val firstSyncForAccount = syncedUid != uid

        if (!snapshot.exists() || snapshot.getString("code") == null) {
            // The server confirms the account has no progress yet: this phone's progress becomes the cloud copy
            ready = true
            syncedUid = uid
            scope.launch {
                rewardManager.signedIn()
                upload(force = true)
            }
            return@withLock
        }
        val savedAt = snapshot.getLong("updatedAt") ?: 0L
        val writer = snapshot.getString("device")
        val fromThisPhone = writer == deviceId
        // The server holds this phone's latest save: it's safely in the account
        if (fromThisPhone && savedAt == lastSyncedAt) {
            confirmedAt = savedAt
            if (localChangedAt == 0L) unsavedSince = 0L
        }
        // Nothing new either way: no need to unpack the copy (but it's compared once per session, in case
        // the account missed saves from here)
        if (!firstSyncForAccount && savedAt == lastSyncedAt && localChangedAt == 0L && comparedThisSession) {
            ready = true
            publish()
            return@withLock
        }
        val code = snapshot.getString("code") ?: return@withLock
        val cloud = runCatching { transfer.read(code) }.getOrElse {
            _state.update { s -> s.copy(error = it.message) }
            ready = true
            return@withLock
        }
        val phone = transfer.summary()
        val account = ProgressSummary.of(cloud)
        val action = SyncRules.decide(firstSyncForAccount, fromThisPhone, savedAt, lastSyncedAt, localChangedAt, phone, account)
        comparedThisSession = true
        if (action != SyncAction.ASK && pending != null) {
            pending = null
            _state.update { it.copy(conflict = null) }
        }
        when (action) {
            SyncAction.NOTHING -> Unit
            SyncAction.UPLOAD -> scope.launch { upload(force = true) }
            SyncAction.APPLY -> {
                // Backed up first: always when signing in or when there are unsaved changes here, otherwise now and then
                if (firstSyncForAccount || localChangedAt > 0L ||
                    (backups().firstOrNull()?.savedAt ?: 0L) < System.currentTimeMillis() - BACKUP_EVERY
                ) backUpThisPhone()
                applyRemote(cloud, savedAt)
                if (firstSyncForAccount) {
                    syncedUid = uid
                    // Once the account's progress has settled in, so the bonus is saved on top of it
                    // (paid only if this account hasn't had it before)
                    scope.launch {
                        delay(3_000)
                        rewardManager.signedIn()
                    }
                }
            }
            SyncAction.ASK -> {
                pending = Triple(code, cloud, savedAt)
                val by = readDevices(snapshot).firstOrNull { it.id == writer }?.name ?: "another phone"
                _state.update { it.copy(conflict = SyncConflict(phone, account, savedAt, by)) }
            }
        }
        ready = true
        publish()
    }

    /** Settles a [SyncConflict] with this phone's progress: it goes to the account, and the account's copy is kept as a backup here. */
    fun keepThisPhone() {
        val (code, _, _) = pending ?: return
        val uid = auth.currentUser?.uid ?: return
        scope.launch {
            val first = lock.withLock {
                saveBackup(code)
                pending = null
                val signingIn = syncedUid != uid
                syncedUid = uid
                // Chosen over the account's copy: the newest change, so an answer arriving before the upload doesn't ask again
                localChangedAt = System.currentTimeMillis()
                ready = true
                _state.update { it.copy(conflict = null) }
                signingIn
            }
            upload(force = true)
            if (first) rewardManager.signedIn()
        }
    }

    /** Settles a [SyncConflict] with the account's progress: this phone's is backed up, then replaced. */
    fun useAccount() {
        val (_, cloud, savedAt) = pending ?: return
        val uid = auth.currentUser?.uid ?: return
        scope.launch {
            lock.withLock {
                backUpThisPhone()
                applyRemote(cloud, savedAt)
                val first = syncedUid != uid
                syncedUid = uid
                pending = null
                ready = true
                _state.update { it.copy(conflict = null) }
                if (first) scope.launch {
                    delay(3_000)
                    rewardManager.signedIn()
                }
            }
        }
    }

    private suspend fun applyRemote(cloud: TransferPayload, savedAt: Long) {
        applyingRemote = true
        try {
            transfer.load(cloud)
            lastSyncedAt = savedAt
            localChangedAt = 0L
            unsavedSince = 0L
            _state.update { it.copy(error = null) }
            publish()
        } catch (e: Exception) {
            _state.update { it.copy(error = "Couldn't load your cloud progress: ${e.message}") }
        } finally {
            // Room reports the load's own changes a moment later; don't send them back up
            scope.launch { delay(2_000); applyingRemote = false }
        }
    }

    private fun onLocalChange() {
        if (applyingRemote || auth.currentUser == null) return
        val now = System.currentTimeMillis()
        // Before the account has answered, a change here (often the app tidying up as it opens) is kept,
        // but marked as just after the copy this phone last matched: it mustn't count as newer than
        // another phone's save that may be waiting.
        localChangedAt = if (ready) now else maxOf(localChangedAt, lastSyncedAt + 1)
        if (unsavedSince == 0L) unsavedSince = now
        publish()
        changes.tryEmit(Unit)
    }

    private suspend fun upload(force: Boolean = false) {
        val user = auth.currentUser ?: return
        if (pending != null) return   // waiting for the user to choose which progress to keep
        if (!force && (!ready || localChangedAt == 0L)) return
        _state.update { it.copy(syncing = true, error = null) }
        val now = System.currentTimeMillis()
        val syncedBefore = lastSyncedAt
        val changedBefore = localChangedAt
        val result = runCatching {
            val info = mapOf("name" to deviceName(), "lastSeen" to now, "app" to appVersionName(), "savedAt" to now)
            val data = mapOf(
                "code" to transfer.createCode(appVersion()), "updatedAt" to now, "device" to deviceId,
                "devices" to mapOf(deviceId to info)
            )
            // Saved straight away on the phone; Firebase sends it when there's internet.
            // Merged, so the list of phones in the same document stays.
            val write = doc(user.uid).set(data, SetOptions.merge())
            // Noted before the server answers, so the echo of this save isn't taken for another phone's
            lastSyncedAt = now
            localChangedAt = 0L
            withTimeoutOrNull(15_000) { write.await() }
        }
        when {
            result.isFailure -> {
                // Not saved: the changes keep waiting (never claiming to be newer than they are) and go again soon
                lastSyncedAt = syncedBefore
                localChangedAt = if (changedBefore > 0L) changedBefore else syncedBefore + 1
                _state.update { it.copy(syncing = false, error = "Couldn't save to your account: ${result.exceptionOrNull()?.message}. Trying again in a moment.") }
                retrySoon()
            }
            result.getOrNull() == null ->
                _state.update { it.copy(syncing = false, error = "Saved on this phone; it'll reach your account when you're online.") }
            else -> {
                confirmedAt = now
                if (localChangedAt == 0L) unsavedSince = 0L
                _state.update { it.copy(syncing = false, error = null) }
            }
        }
        publish()
    }

    private fun retrySoon() {
        if (retryJob?.isActive == true) return
        retryJob = scope.launch {
            delay(RETRY_AFTER)
            upload()
        }
    }

    /** Puts the save times in [state]. */
    private fun publish() {
        _state.update {
            it.copy(
                lastSynced = lastSyncedAt.takeIf { t -> t > 0 },
                confirmedAt = confirmedAt.takeIf { t -> t > 0 },
                unsavedSince = unsavedSince.takeIf { t -> t > 0 }
            )
        }
    }

    private fun appVersion(): Int = runCatching {
        androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0)).toInt()
    }.getOrDefault(0)

    companion object {
        private const val KEY_DEVICE = "device_id"
        private const val KEY_LAST_SYNCED = "last_synced_at"
        private const val KEY_LOCAL_CHANGED = "local_changed_at"
        private const val KEY_SYNCED_UID = "synced_uid"
        private const val KEY_CONFIRMED = "confirmed_at"
        private const val KEY_UNSAVED_SINCE = "unsaved_since"
        private const val MAX_BACKUPS = 10
        private const val BACKUP_EVERY = 12 * 60 * 60_000L
        private const val RETRY_AFTER = 2 * 60_000L

        /** Everything a transfer code carries. */
        private val SYNCED_TABLES = arrayOf(
            "user", "tasks", "habits", "habit_completions", "streak_days", "location_zones", "day_progress",
            "journal_entries", "savings_entries", "xp_log", "challenge", "reward_items", "focus_sessions", "notes", "reward_claims", "day_skips",
            "areas", "checklist_items"
        )
    }
}
