package com.portalhacks.frame.airplay

/**
 * Callback interface for audio-only AirPlay receiver events emitted from native JNI
 * (or test fakes).
 */
interface AirPlayListener {
    fun onConnectionState(connected: Boolean, senderName: String?)
    fun onPlaybackState(isPlaying: Boolean)
    fun onMetadata(
        title: String?,
        artist: String?,
        album: String?,
        durationMs: Long,
        positionMs: Long,
    )
    fun onArtwork(bytes: ByteArray?, mimeType: String?)
    fun onVolumeChanged(volume01: Float)

    /**
     * Decoded audio frame from native UxPlay core.
     * `codecType`: `0` = 16-bit stereo 44.1 kHz PCM (ALAC decoded in C),
     * `4` = AAC-LC, `8` = AAC-ELD.
     */
    fun onAudioFrame(data: ByteArray, codecType: Int) {}

    /** Sender paused or seeked (RTSP FLUSH): discard buffered audio immediately. */
    fun onAudioFlush() {}

    /** Sender DACP remote-control credentials for sending playpause / nextitem / previtem. */
    fun onDacpInfo(dacpId: String, activeRemote: String) {}
}
