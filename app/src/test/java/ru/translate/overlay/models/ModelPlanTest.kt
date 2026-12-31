package ru.translate.overlay.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.translate.overlay.core.ChunkSize
import ru.translate.overlay.core.DenoiseMode
import ru.translate.overlay.core.MtBackend
import ru.translate.overlay.core.Profile
import ru.translate.overlay.core.SourceLang
import ru.translate.overlay.core.Voice

class ModelPlanTest {
    private val plan = ModelPlan(
        SourceLang.EN, Profile.SYNC, ChunkSize.ACCURATE, MtBackend.OPUS_MT,
        speakerLabels = true, tts = true, voice = Voice.IRINA,
        denoise = DenoiseMode.GTCRN, punctuation = true,
    )

    @Test
    fun streamingEnglishIncludesPiperAndOmitsUnusedProcessing() {
        assertEquals(
            listOf(
                "stream-zh-en-punct-960.encoder", "stream-zh-en-punct-960.decoder",
                "stream-zh-en-punct-960.joiner", "stream-zh-en-punct-960.tokens",
                "speaker_campplus_zh_en", "piper-ru-irina.model",
                "piper-ru-irina.tokens", "espeak-ng-data",
            ),
            plan.baseKeys,
        )
        assertEquals(5, plan.opusCandidates.single().size)
        assertTrue(plan.opusCandidates.single().all { it.startsWith("opus-mt-en-ru.") })
        assertEquals(369, plan.approxMb)
        assertFalse(plan.needsMlKit)
    }

    @Test
    fun whisperWithMlKitUsesNoOpusOrDisabledVoice() {
        val light = plan.copy(
            profile = Profile.LIGHT, backend = MtBackend.ML_KIT, tts = false,
            speakerLabels = false,
        )
        assertEquals(
            listOf(
                "silero_vad", "whisper-tiny.encoder", "whisper-tiny.decoder",
                "whisper-tiny.tokens", "gtcrn", "punct_model",
            ),
            light.baseKeys,
        )
        assertTrue(light.needsMlKit)
        assertTrue(light.opusCandidates.isEmpty())
    }

    @Test
    fun russianNeedsNoTranslationAndSystemVoiceNeedsNoDownload() {
        for (engine in MtBackend.entries) {
            val ru = plan.copy(
                lang = SourceLang.RU, backend = engine, voice = Voice.SYSTEM, speakerLabels = false,
            )
            assertFalse(ru.needsMlKit)
            assertTrue(ru.opusCandidates.isEmpty())
            assertEquals(4, ru.baseKeys.size)
            assertTrue(ru.baseKeys.all { it.startsWith("stream-multi.") })
            assertEquals(339, ru.approxMb)
        }
    }

    @Test
    fun chineseSupportsBothDirectAndPivotChains() {
        val zh = plan.copy(lang = SourceLang.ZH, chunk = ChunkSize.FAST)
        assertTrue("stream-zh-en-punct.encoder" in zh.baseKeys)
        assertEquals(2, zh.opusCandidates.size)
        assertTrue("opus-mt-zh-ru.encoder" in zh.opusCandidates.first())
        val pivot = zh.opusCandidates.last()
        assertEquals(10, pivot.distinct().size)
        assertTrue("opus-mt-zh-en.encoder" in pivot)
        assertTrue("opus-mt-en-ru.decoder" in pivot)
    }

    @Test
    fun tinyEnglishKeepsTranslationWithoutExternalRecognizer() {
        val small=plan.copy(profile=Profile.TINY_ASR, speakerLabels=false, tts=false)
        assertTrue(small.tiny)
        assertTrue(small.baseKeys.isEmpty())
        assertEquals(5, small.opusCandidates.single().size)
        assertEquals(144, small.approxMb)
    }

    @Test
    fun tinyRussianCanRunWithNoAdditionalModels() {
        val small=plan.copy(profile=Profile.TINY_ASR, lang=SourceLang.RU, speakerLabels=false, tts=false)
        assertTrue(small.tiny)
        assertTrue(small.baseKeys.isEmpty())
        assertTrue(small.opusCandidates.isEmpty())
        assertEquals(0, small.approxMb)
        assertFalse(small.needsMlKit)
    }

    @Test
    fun unsupportedTinyLanguageReturnsToStreaming() {
        for (lang in listOf(SourceLang.JA, SourceLang.ZH)) {
            assertEquals(Profile.SYNC, Profile.TINY_ASR.forLanguage(lang))
            assertFalse(plan.copy(profile=Profile.TINY_ASR,lang=lang).tiny)
        }
    }

    @Test
    fun japaneseOfflineHasNoEnglishPunctuationModel() {
        val ja = plan.copy(lang = SourceLang.JA, profile = Profile.ACCURATE, voice = Voice.DMITRI)
        assertTrue("whisper-small.encoder" in ja.baseKeys)
        assertTrue("piper-ru-dmitri.tokens" in ja.baseKeys)
        assertFalse("punct_model" in ja.baseKeys)
        assertTrue("opus-mt-ja-ru.source_spm" in ja.opusCandidates.single())
    }
}
