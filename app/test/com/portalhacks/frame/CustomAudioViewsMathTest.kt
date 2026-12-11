package com.portalhacks.frame

import org.junit.Assert.assertEquals
import org.junit.Test

class CustomAudioViewsMathTest {

    @Test
    fun rotaryDialVolumeToAngleDegCovers270DegreeSweep() {
        assertEquals(-135f, RotaryVolumeDialView.volumeToAngleDeg(0), 0.01f)
        assertEquals(0f, RotaryVolumeDialView.volumeToAngleDeg(50), 0.01f)
        assertEquals(135f, RotaryVolumeDialView.volumeToAngleDeg(100), 0.01f)
        // Clamping beyond bounds
        assertEquals(-135f, RotaryVolumeDialView.volumeToAngleDeg(-20), 0.01f)
        assertEquals(135f, RotaryVolumeDialView.volumeToAngleDeg(140), 0.01f)
    }

    @Test
    fun rotaryDialPointToVolumeMapsCardinalAndDeadZoneAnglesSafely() {
        // 12 o'clock: dx=0, dy=-100 -> 50%
        assertEquals(50, RotaryVolumeDialView.pointToVolume(0f, -100f))
        // 9 o'clock: dx=-100, dy=0 (-90 deg) -> ~17%
        assertEquals(17, RotaryVolumeDialView.pointToVolume(-100f, 0f))
        // 3 o'clock: dx=+100, dy=0 (+90 deg) -> ~83%
        assertEquals(83, RotaryVolumeDialView.pointToVolume(100f, 0f))
        // 7:30 (-135 deg): dx=-100, dy=+100 -> 0%
        assertEquals(0, RotaryVolumeDialView.pointToVolume(-100f, 100f))
        // 4:30 (+135 deg): dx=+100, dy=+100 -> 100%
        assertEquals(100, RotaryVolumeDialView.pointToVolume(100f, 100f))
        // Overshoot past 7:30 into left side of bottom dead-zone stays 0% (no wrap-around to 100%)
        assertEquals(0, RotaryVolumeDialView.pointToVolume(-20f, 100f))
        // Overshoot past 4:30 into right side of bottom dead-zone stays 100% (no wrap-around to 0%)
        assertEquals(100, RotaryVolumeDialView.pointToVolume(20f, 100f))
    }

    @Test
    fun rotaryDialThumbPointRidesExactArcRadius() {
        // At 50% (12 o'clock), thumb must sit directly at (cx, cy - arcR)
        val (x50, y50) = RotaryVolumeDialView.thumbPointForVolume(cx = 200f, cy = 200f, arcR = 100f, volume = 50)
        assertEquals(200f, x50, 0.01f)
        assertEquals(100f, y50, 0.01f)
    }

    @Test
    fun waveVolumeBarFractionToPercentBoundsCorrectly() {
        assertEquals(0, WaveVolumeBarView.fractionToPercent(-0.5f))
        assertEquals(0, WaveVolumeBarView.fractionToPercent(0f))
        assertEquals(33, WaveVolumeBarView.fractionToPercent(0.334f))
        assertEquals(100, WaveVolumeBarView.fractionToPercent(1.0f))
        assertEquals(100, WaveVolumeBarView.fractionToPercent(2.0f))
    }

    @Test
    fun squigglySeekBarFractionAndDurationFormattingWorkAtEdges() {
        assertEquals(0, SquigglySeekBarView.fractionToSeconds(0.5f, durationSec = 0))
        assertEquals(0, SquigglySeekBarView.fractionToSeconds(-0.3f, durationSec = 200))
        assertEquals(90, SquigglySeekBarView.fractionToSeconds(0.5f, durationSec = 180))
        assertEquals(180, SquigglySeekBarView.fractionToSeconds(1.4f, durationSec = 180))

        assertEquals("0:00", SquigglySeekBarView.formatMmSs(-10))
        assertEquals("0:00", SquigglySeekBarView.formatMmSs(0))
        assertEquals("0:09", SquigglySeekBarView.formatMmSs(9))
        assertEquals("3:45", SquigglySeekBarView.formatMmSs(225))
        assertEquals("1:02:05", SquigglySeekBarView.formatMmSs(3725))
    }

    @Test
    fun rotaryDialLabelAdaptsToActivePlaybackSource() {
        assertEquals("SONOS DIAL", RotaryVolumeDialView.formatDialLabel(MediaMonitor.PlaybackOrigin.SONOS))
        assertEquals("MA VOLUME", RotaryVolumeDialView.formatDialLabel(MediaMonitor.PlaybackOrigin.SENDSPIN))
        assertEquals("AIRPLAY VOL", RotaryVolumeDialView.formatDialLabel(MediaMonitor.PlaybackOrigin.AIRPLAY))
        assertEquals("SPOTIFY VOL", RotaryVolumeDialView.formatDialLabel(MediaMonitor.PlaybackOrigin.SPOTIFY))
        assertEquals("PORTAL VOL", RotaryVolumeDialView.formatDialLabel(MediaMonitor.PlaybackOrigin.OTHER))
    }
}
