package app.auloud.player.library

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import app.auloud.player.BuildConfig
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressRepository
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.WatchFolderStore
import app.auloud.player.tts.PrefsTtsStore
import app.auloud.player.tts.bookVoiceVersionOf

/**
 * WP5: hand-written factory (no DI framework in Slice 1). Reuses the
 * activity-owned repository graph (IN8: shared with the import driver)
 * and wires the WP3 permission launcher into the ViewModel's retry
 * action.
 */
class LibraryFactory(
    private val appContext: Context,
    private val storage: BundleStorage,
    private val watchFolderStore: WatchFolderStore,
    private val libraryRepository: LibraryRepository,
    private val progressRepository: ProgressRepository,
    private val isPermissionGranted: () -> Boolean,
    private val requestPermission: () -> Unit
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return LibraryViewModel(
            storage = storage,
            watchFolderStore = watchFolderStore,
            libraryRepository = libraryRepository,
            progressRepository = progressRepository,
            isPermissionGranted = isPermissionGranted,
            requestPermission = requestPermission,
            // RN9: render job progress for the library chips
            // (`render-job.json` per book; best effort, never throws).
            renderJobReader = { bundleDir ->
                readRenderJobProgress(bundleDir)
            },
            validationStamps = PrefsValidationStamps.fromContext(appContext, BuildConfig.VERSION_CODE),
            // VS5: stale chapter counts for the library chips
            // (`StaleBookScan` per book; best effort, never throws).
            staleReader = { manifest, bundleDir ->
                readStaleCount(
                    manifest = manifest,
                    bundleDir = bundleDir,
                    readText = storage::readText,
                    globals = PrefsTtsStore.fromContext(appContext),
                    versionOf = bookVoiceVersionOf(appContext)
                )
            }
        ) as T
    }
}
