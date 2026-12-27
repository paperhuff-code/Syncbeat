package com.syncbeat.app.shizuku

data class TargetApp(
    val displayName: String,
    val packageName: String,
)

object TargetApps {
    const val SELF_PACKAGE = "com.syncbeat.app"
    const val SPOTIFY_PACKAGE = "com.spotify.music"
    const val YOUTUBE_MUSIC_PACKAGE = "com.google.android.apps.youtube.music"

    val defaults: List<TargetApp> = listOf(
        TargetApp(displayName = "Spotify", packageName = SPOTIFY_PACKAGE),
        TargetApp(displayName = "YouTube Music", packageName = YOUTUBE_MUSIC_PACKAGE),
    )

    val DEFAULT_PACKAGES: Set<String> = defaults.map { it.packageName }.toSet()

    fun defaultDisplayName(packageName: String): String? =
        defaults.firstOrNull { it.packageName == packageName }?.displayName
}
