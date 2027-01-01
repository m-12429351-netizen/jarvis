package com.jarvis.assistant.voice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechModelZhTest {
    @Test
    fun chineseModelIsMissingUntilAllKeptFilesExist() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val dir = SpeechModelZh.dir(context)
        dir.deleteRecursively()
        assertFalse(SpeechModelZh.isInstalled(context))
        dir.mkdirs()
        SpeechModelZh.KEEP_FILES.forEach { File(dir, it).writeText("x") }
        assertTrue(SpeechModelZh.isInstalled(context))
    }

    @Test
    fun keepsOnlyTheInt8BilingualModelFiles() {
        assertTrue(SpeechModelZh.URL.contains("streaming-zipformer-bilingual-zh-en-2023-02-20"))
        assertTrue(SpeechModelZh.KEEP_FILES.contains("tokens.txt"))
        assertTrue(SpeechModelZh.KEEP_FILES.any { it.endsWith(".int8.onnx") })
        assertFalse(SpeechModelZh.KEEP_FILES.any { it.endsWith("avg-1.onnx") && !it.endsWith(".int8.onnx") })
    }
}
