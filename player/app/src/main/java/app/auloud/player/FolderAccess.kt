package app.auloud.player

import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import app.auloud.player.storage.BooksRootResolver
import app.auloud.player.storage.DefaultFolderEnsurer
import app.auloud.player.storage.PrefsWatchFolderStore
import app.auloud.player.storage.StoragePermissions
import app.auloud.player.storage.WatchFolder
import app.auloud.player.storage.WatchFolderGrants
import app.auloud.player.storage.WatchFolderIntents
import app.auloud.player.storage.WatchFolderStore
import app.auloud.player.storage.WatchFolders
import java.io.File

/**
 * Folder and storage-permission handling moved out of [MainActivity]. Built
 * during the activity's field initialisation (the result launchers must be
 * registered before STARTED), so everything that needs the application
 * context stays lazy. The activity's ViewModel does not exist yet at that
 * point, so it is reached only through the [notice], [rescan] and
 * [onPermissionResult] callbacks.
 */
class FolderAccess(
    private val activity: ComponentActivity,
    private val notice: (dir: String, reason: String) -> Unit,
    private val rescan: () -> Unit,
    private val onPermissionResult: (Boolean) -> Unit
) {

    // WP3/WP5 refinement: persisted watch-folder list. Default entry is the
    // auto-created shared-internal `/Auloud`; the legacy single
    // `books_folder` value migrates on first read.
    val watchFolderStore: WatchFolderStore by lazy {
        PrefsWatchFolderStore.fromContext(activity.applicationContext)
    }

    // Hoisted watch-folder list for Settings: owned here so picker
    // results, removals and startup pruning can refresh it directly (a local
    // `remember` inside setContent would go stale until Settings reopened).
    val folderState = mutableStateOf<List<WatchFolder>>(emptyList())

    // WP3/WP5 refinement: READ + WRITE together below API 30 (shared-internal
    // `/Auloud` needs WRITE; none from API 30, D-214). WP5 forwards the result
    // to the LibraryViewModel so the no-permission state can retry it.
    private val storagePermissions = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        onStoragePermissionResult(StoragePermissions.allGranted(Build.VERSION.SDK_INT) {
            grants[it] == true || activity.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        })
    }

    // WP3/WP5 refinement: system folder picker for watch folders (SD card
    // included). A persistable grant is taken FIRST and the folder is stored
    // only when the grant succeeds, so no broken entries can persist; the
    // store then refreshes the hoisted Settings state and triggers a rescan.
    // Cancel / missing-picker / no-URI outcomes surface as library notices,
    // never just a log line.
    //
    // DEVICE-TEST (user on the Tab E): pick internal `Auloud/`, the SD-card
    // `Auloud/`, and a nested folder; abandon the picker; reboot and confirm
    // the folders still list without re-picking.
    private val folderPicker = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            Log.i(TAG, "folder picker cancelled")
            notice("Book folders", "No folder was added.")
            return@registerForActivityResult
        }
        val uri: Uri = result.data?.data ?: run {
            Log.w(TAG, "folder picker returned no URI")
            notice("Book folders", "The picked folder returned no location \u2014 nothing was added.")
            return@registerForActivityResult
        }
        onFolderPicked(uri)
    }

    /** Startup sequence for folders and permission (after the stale scratch sweep). */
    fun onCreate() {
        ensureDefaultFolder()
        pruneLostGrants()
        noticeLegacySharedFolder()
        refreshFolderState()
        requestPermissionIfNeeded()
    }

    fun refreshFolderState() {
        try {
            folderState.value = watchFolderStore.getWatchFolders()
        } catch (e: Exception) {
            Log.w(TAG, "watch folders unreadable: ${e.message}")
        }
    }

    /** Shared by the launch request and the library retry button. */
    private fun onStoragePermissionResult(granted: Boolean) {
        Log.i(TAG, "storage granted=$granted")
        if (granted) {
            ensureDefaultFolder()
        }
        onPermissionResult(granted)
    }

    fun isPermissionGranted(): Boolean =
        StoragePermissions.allGranted(Build.VERSION.SDK_INT) { permission ->
            activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }

    /** Library retry action. */
    fun requestPermission() {
        // Nothing pending (granted in Settings since the last prompt): a
        // launch would not call back, so report the grant directly.
        if (!isPermissionGranted()) {
            storagePermissions.launch(StoragePermissions.required(Build.VERSION.SDK_INT))
        } else {
            onStoragePermissionResult(true)
        }
    }

    private fun requestPermissionIfNeeded() {
        val prefs = activity.getPreferences(Activity.MODE_PRIVATE)
        val key = "askedForNotifications"
        val permissions = StoragePermissions.toRequest(Build.VERSION.SDK_INT, prefs.getBoolean(key, false))
        if (permissions.any { activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            storagePermissions.launch(permissions)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                prefs.edit().putBoolean(key, true).apply()
            }
        }
    }

    /**
     * Auto-creates the shared-internal `/Auloud` default. A failed creation
     * surfaces in the library error list (existing notices channel), never
     * just a log line and never a crash.
     */
    private fun ensureDefaultFolder() {
        val defaultPath = try {
            BooksRootResolver.defaultBooksRoot(activity.applicationContext)
        } catch (e: Exception) {
            Log.w(TAG, "default books root unavailable: ${e.message}")
            notice("Book folders", "The default books folder is unavailable: ${e.message}")
            return
        }
        val dir = File(defaultPath)
        val result = DefaultFolderEnsurer.ensure(
            exists = try {
                dir.exists()
            } catch (e: Exception) {
                false
            },
            mkdirs = { dir.mkdirs() },
            pathForMessage = defaultPath
        )
        if (result.isFailure) {
            val message = result.exceptionOrNull()?.message ?: "could not create books folder"
            Log.w(TAG, "default folder unavailable: $message")
            notice(
                WatchFolders.displayPath(defaultPath),
                "$defaultPath: $message \u2014 check storage permission and free space."
            )
        }
    }

    /**
     * Startup reconciliation: drops picked trees whose persistable grant is
     * gone (reboot/revocation survival). The drop is surfaced as a library
     * notice naming each folder, never silent, so the user knows to
     * re-add it in Settings.
     */
    private fun pruneLostGrants() {
        val granted = try {
            activity.contentResolver.persistedUriPermissions.map { it.uri.toString() }.toSet()
        } catch (e: Exception) {
            Log.w(TAG, "persisted grants unreadable: ${e.message}")
            return
        }
        val folders = try {
            watchFolderStore.getWatchFolders()
        } catch (e: Exception) {
            Log.w(TAG, "watch folders unreadable: ${e.message}")
            return
        }
        val pruned = WatchFolderGrants.prune(folders, granted)
        if (pruned.dropped.isEmpty()) return
        try {
            watchFolderStore.setWatchFolders(pruned.kept)
        } catch (e: Exception) {
            Log.w(TAG, "pruned folders not saved: ${e.message}")
        }
        for (dropped in pruned.dropped) {
            val label = WatchFolders.displayName(dropped)
            Log.i(TAG, "dropped folder without persisted grant: $label")
            notice(
                label,
                "$label: folder permission was lost \u2014 please re-add it in Settings."
            )
        }
    }

    /**
     * FU3 (#32): a saved pre-API-30 shared /Auloud cannot be read from API 30
     * on, so say once per launch that the user must add it again in Settings.
     */
    private fun noticeLegacySharedFolder() {
        val folders = try {
            watchFolderStore.getWatchFolders()
        } catch (e: Exception) {
            Log.w(TAG, "watch folders unreadable: ${e.message}")
            return
        }
        val appDefault = BooksRootResolver.defaultBooksRoot(activity.applicationContext)
        val sharedRoot = try {
            Environment.getExternalStorageDirectory()?.absolutePath
        } catch (e: Exception) {
            null
        }
        val legacy = folders.any {
            BooksRootResolver.legacySharedFolderNeedsPick(
                Build.VERSION.SDK_INT, it, appDefault, sharedRoot
            )
        }
        if (legacy) {
            notice(
                "Book folders",
                "Your Auloud folder moved on Android 11+. Add it again in Settings (Add folder) to keep your books."
            )
        }
    }

    fun launchFolderPicker() {
        try {
            folderPicker.launch(WatchFolderIntents.newIntent())
        } catch (e: Exception) {
            Log.w(TAG, "folder picker unavailable: ${e.message}")
            notice("Book folders", "The folder picker is unavailable on this device.")
        }
    }

    /**
     * Persists the picked folder ONLY after `takePersistableUriPermission`
     * succeeds: a failed grant surfaces a notice and stores nothing, so no
     * broken entries can accumulate. The hoisted Settings state refreshes
     * right after the store write (a later rescan cannot change the list),
     * then rescan imports from the new folder.
     */
    private fun onFolderPicked(uri: Uri) {
        try {
            activity.contentResolver.takePersistableUriPermission(
                uri, WatchFolderIntents.persistFlags()
            )
        } catch (e: Exception) {
            Log.w(TAG, "persistable grant failed for $uri: ${e.message}")
            notice(
                "Book folders",
                "Could not keep access to the picked folder \u2014 it was not added."
            )
            return
        }
        try {
            watchFolderStore.addFolder(WatchFolder.TreeUri(uri.toString()))
        } catch (e: Exception) {
            Log.w(TAG, "watch folder not saved: ${e.message}")
            notice("Book folders", "The picked folder could not be saved \u2014 it was not added.")
            return
        }
        refreshFolderState()
        rescan()
    }

    /**
     * Removes a watch folder and releases its persistable grant (tree URIs
     * only; file paths hold no grant). Grant release is best-effort (an
     * already-released grant throws and is fine), then the store, the
     * hoisted state and a rescan follow.
     */
    fun removeWatchFolder(folder: WatchFolder) {
        if (folder is WatchFolder.TreeUri) {
            try {
                activity.contentResolver.releasePersistableUriPermission(
                    Uri.parse(folder.uriString), WatchFolderIntents.persistFlags()
                )
            } catch (e: SecurityException) {
                Log.i(TAG, "grant already released for ${WatchFolders.displayName(folder)}")
            } catch (e: Exception) {
                Log.w(TAG, "grant release failed: ${e.message}")
            }
        }
        try {
            watchFolderStore.removeFolder(folder)
        } catch (e: Exception) {
            Log.w(TAG, "remove folder failed: ${e.message}")
            notice("Book folders", "The folder could not be removed \u2014 please retry.")
            return
        }
        refreshFolderState()
        rescan()
    }

    private companion object {
        const val TAG = "AuloudMain"
    }
}
