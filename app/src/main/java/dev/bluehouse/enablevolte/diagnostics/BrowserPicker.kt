package dev.bluehouse.enablevolte.diagnostics

/** Chooses the browser package that opens the GitHub issue form (pure, no Android types). */
object BrowserPicker {
    private const val GITHUB_APP = "com.github.android"

    /** The system resolver/chooser, reported as the default when the user has not picked a browser. */
    private const val RESOLVER = "android"

    fun pick(
        defaultPackage: String?,
        candidates: List<String>,
    ): String? =
        if (defaultPackage != null && defaultPackage != RESOLVER && defaultPackage != GITHUB_APP) {
            defaultPackage
        } else {
            candidates.firstOrNull { it != GITHUB_APP && it != RESOLVER }
        }
}
