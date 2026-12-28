package app.novavpn.data.log

import androidx.core.content.FileProvider
import com.example.R

/**
 * Dedicated FileProvider for sharing exported log/diagnostic text files from cacheDir/logs/.
 * Kept separate from NovaUpdateFileProvider so update and log sharing scopes stay isolated.
 */
class NovaLogFileProvider : FileProvider(R.xml.log_paths)
