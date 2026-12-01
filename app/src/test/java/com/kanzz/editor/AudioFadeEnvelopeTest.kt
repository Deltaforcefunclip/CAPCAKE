package com.kanzz.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioFadeEnvelopeTest {
    @Test fun fadeInRampsFromSilenceToFullGain() {
        assertEquals(0f, AudioFadeEnvelope.gain(0, 4_000, 1_000, 0), 0.0001f)
        assertEquals(0.5f, AudioFadeEnvelope.gain(500, 4_000, 1_000, 0), 0.0001f)
        assertEquals(1f, AudioFadeEnvelope.gain(1_000, 4_000, 1_000, 0), 0.0001f)
    }

    @Test fun fadeOutRampsDownAtTheEnd() {
        assertEquals(1f, AudioFadeEnvelope.gain(3_000, 4_000, 0, 1_000), 0.0001f)
        assertEquals(0.5f, AudioFadeEnvelope.gain(3_500, 4_000, 0, 1_000), 0.0001f)
        assertEquals(0f, AudioFadeEnvelope.gain(4_000, 4_000, 0, 1_000), 0.0001f)
    }

    @Test fun simultaneousFadesUseTheLowerEnvelope() {
        assertEquals(0.25f, AudioFadeEnvelope.gain(250, 1_000, 500, 500), 0.0001f)
        assertEquals(0.25f, AudioFadeEnvelope.gain(750, 1_000, 500, 500), 0.0001f)
    }

    @Test fun fadeDurationsAreClampedToClipLength() {
        assertEquals(0f, AudioFadeEnvelope.gain(0, 1_000, 5_000, 0), 0.0001f)
        assertEquals(0f, AudioFadeEnvelope.gain(1_000, 1_000, 0, 5_000), 0.0001f)
    }
}
