package app.novavpn.ui.about

import androidx.annotation.StringRes
import com.example.R

/**
 * Curated per-version "What's New" notes displayed once after an update and
 * permanently inside Settings → About. Only items verified DONE in the release
 * are listed here.
 */
object WhatsNew {
    private val notesByVersion: Map<String, List<Int>> = mapOf(
        "2.0.41" to listOf(
            R.string.whats_new_2_0_41_1,
            R.string.whats_new_2_0_41_2,
            R.string.whats_new_2_0_41_3,
            R.string.whats_new_2_0_41_4,
            R.string.whats_new_2_0_41_5
        )
    )

    @StringRes
    fun notesForVersion(versionName: String): List<Int> =
        notesByVersion[versionName].orEmpty()

    fun shouldShowPopup(currentVersionName: String, lastSeenVersionName: String): Boolean {
        if (currentVersionName.isBlank()) return false
        if (notesForVersion(currentVersionName).isEmpty()) return false
        return lastSeenVersionName != currentVersionName
    }
}
