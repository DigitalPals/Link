package io.github.sparkcyf.voicesipagent.pjsua2

import org.junit.Assert.assertThrows
import org.junit.Test

class OpusTest {
    @Test fun requiresOpusWithTheRfc7587RtpClockAheadOfG711() {
        PjsuaLib.checkOpusFirst(listOf("OPUS/48000/2", "PCMU/8000/1", "PCMA/8000/1"))
        for (codecs in listOf(
            emptyList(), listOf("opus/16000/1"), listOf("PCMU/8000/1"),
            listOf("PCMA/8000/1", "opus/48000/2"),
        )) {
            assertThrows(IllegalStateException::class.java) { PjsuaLib.checkOpusFirst(codecs) }
        }
    }
}
