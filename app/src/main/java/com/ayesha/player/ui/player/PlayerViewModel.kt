package com.ayesha.player.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ayesha.player.core.theme.PlayerControlsStyle
import com.ayesha.player.data.library.LibraryRepository
import com.ayesha.player.data.media.ThumbnailRepository
import com.ayesha.player.data.prefs.AppearancePreferences
import com.ayesha.player.data.prefs.PlaybackPreferences
import com.ayesha.player.data.prefs.PlaybackSettings
import com.ayesha.player.data.prefs.SeekAnimation
import com.ayesha.player.playback.PlayerController
import com.ayesha.player.ui.navigation.Route
import dagger.hilt.android.lifecycle.HiltViewModel
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import androidx.compose.ui.graphics.ImageBitmap
import javax.inject.Inject

/**
 * Thin screen adapter over the app-scoped [PlayerController]. Activity-scoped: the player is an
 * overlay, not a navigation destination, and each open passes its arguments to [start].
 */
@HiltViewModel
class PlayerViewModel @Inject constructor(
    val controller: PlayerController,
    private val library: LibraryRepository,
    private val vault: com.ayesha.player.data.vault.VaultRepository,
    private val prefs: PlaybackPreferences,
    appearance: AppearancePreferences,
    private val thumbnails: ThumbnailRepository,
) : ViewModel() {

    /** What the current player screen was opened with. */
    lateinit var args: Route.Player
        private set
    val state = controller.state
    val engine = controller.engine

    val subtitleStyle: StateFlow<SubtitleStyle> = prefs.settings.map { SubtitleStyle.from(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, SubtitleStyle.from(prefs.settings.value))

    val controlsStyle: StateFlow<PlayerControlsStyle> = appearance.settings.map { it?.controlsStyle ?: PlayerControlsStyle.Tint }
        .stateIn(viewModelScope, SharingStarted.Eagerly, appearance.settings.value?.controlsStyle ?: PlayerControlsStyle.Tint)

    /** How double-tap seeking looks and feels; changes only when the user picks another. */
    val seekFeel: StateFlow<SeekFeel> = prefs.settings.map { SeekFeel.from(it) }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, SeekFeel.from(prefs.settings.value))

    fun setSeekAnimation(animation: SeekAnimation) = prefs.setSeekAnimation(animation)
    fun setSeekHaptics(on: Boolean) = prefs.setSeekHaptics(on)

    /** Starts playback for one open of the player (called once per player screen). */
    fun start(route: Route.Player) {
        args = route
        open(route.path, route.name, route.resumeMs)
    }

    /** "Retry" on the error screen: reopen the current video from where it was. */
    fun retry() {
        val s = state.value
        open(s.currentPath ?: args.path, s.title.ifEmpty { args.name }, s.positionMs.takeIf { it > 0 })
    }

    private fun open(path: String, name: String, resumeMs: Long?) {
        val playlist = when (val folder = args.folderPath) {
            null -> emptyList()
            Route.VAULT_PLAYLIST -> vault.videos.value
            else -> library.folder(folder)?.videos.orEmpty()
        }
        val index = playlist.indexOfFirst { it.path == path }
        controller.init(path, name, resumeMs, if (index >= 0) playlist else emptyList(), index)
    }

    /**
     * The loading poster, decoded like the list thumbnails (off the main thread, kept in memory).
     * The image loader it used before was set up on first use, which landed in the open animation.
     */
    suspend fun poster(path: String): ImageBitmap? = thumbnails.loadBitmap(path, POSTER_PX, POSTER_PX)

    /** The poster if it's already decoded: no I/O, so the first frame can have it. */
    fun peekPoster(path: String): ImageBitmap? = thumbnails.peekBitmap(path, POSTER_PX, POSTER_PX)

    // ── Subtitle appearance (persisted) ──────────────────────────────────────
    fun adjustSubtitleFont(delta: Float) =
        prefs.setSubtitleFontSize((subtitleStyle.value.fontSize + delta).coerceIn(SubtitleStyle.MIN_FONT, SubtitleStyle.MAX_FONT))
    fun setSubtitleColor(i: Int) = prefs.setSubtitleColorIndex(i)
    fun setSubtitleBackground(on: Boolean) = prefs.setSubtitleBackground(on)
    fun setSubtitleBgColor(i: Int) = prefs.setSubtitleBgColorIndex(i)
    fun setSubtitleFont(i: Int) = prefs.setSubtitleFontIndex(i)
    fun setSubtitleOffset(xDp: Float, yDp: Float) = prefs.setSubtitlePosition(xDp, yDp)
}

/** Double-tap seeking: which animation, and whether each jump vibrates. */
@Immutable
data class SeekFeel(val animation: SeekAnimation = SeekAnimation.Glow, val haptics: Boolean = true) {
    companion object {
        fun from(p: PlaybackSettings?) = if (p == null) SeekFeel() else SeekFeel(p.seekAnimation, p.seekHaptics)
    }
}

/** Asked of the thumbnail decoder for the poster: larger than any cached thumbnail, so it comes at full size. */
private const val POSTER_PX = 1080
