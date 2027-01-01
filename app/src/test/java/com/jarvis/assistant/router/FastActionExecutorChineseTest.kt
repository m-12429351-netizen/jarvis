package com.jarvis.assistant.router

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.Settings
import com.jarvis.assistant.ai.AiMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** In Chinese mode, quick commands must answer in Chinese. English mode stays unchanged. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FastActionExecutorChineseTest {

    private lateinit var context: Context
    private lateinit var settings: Settings
    private lateinit var actions: FastActionExecutor

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().clear().commit()
        settings = Settings(context)
        actions = FastActionExecutor(context, settings) { null }
    }

    @Test fun modeSwitchesAnswerInChinese() {
        settings.speechLanguage = "zh"
        assertEquals("自动模式。我会为每个请求选择本地或云端模型。", actions.execute(FastCommand.SetMode(AiMode.AUTO)).message)
        assertEquals("在线模式。我会优先使用你的云端模型。", actions.execute(FastCommand.SetMode(AiMode.ONLINE)).message)
        assertEquals("离线模式。只会由本地模型回答。", actions.execute(FastCommand.SetMode(AiMode.OFFLINE)).message)
    }

    @Test fun timeDateAndBatteryAnswerInChinese() {
        settings.speechLanguage = "zh"
        val time = actions.execute(FastCommand.Ask(QueryKind.TIME)).message
        assertTrue("time should be Chinese: $time", Regex("""^现在是 \d{2}:\d{2}。$""").matches(time))
        val date = actions.execute(FastCommand.Ask(QueryKind.DATE)).message
        assertTrue("date should be Chinese: $date", date.startsWith("今天是 ") && date.contains("年") && date.endsWith("。"))
        val battery = actions.execute(FastCommand.Ask(QueryKind.BATTERY)).message
        assertTrue("battery should be Chinese: $battery", Regex("""^电量 -?\d+%(，正在充电)?。$""").matches(battery))
    }

    @Test fun phoneCommandsAnswerInChinese() {
        settings.speechLanguage = "zh"
        assertEquals("请先在 Jarvis 应用中开启手机控制。", actions.execute(FastCommand.Press("back")).message)
        assertEquals("请先在 Jarvis 应用中开启手机控制。", actions.execute(FastCommand.TapText("send")).message)
        assertEquals("现在没有正在播放的媒体。", actions.execute(FastCommand.Media(MediaAction.NEXT)).message)
        assertEquals("任务已停止。", actions.execute(FastCommand.Press("home"), recordStep = {}, canAct = { false }, asker = null).message)
    }

    @Test fun timersAlarmsAndSettingsAnswerInChinese() {
        settings.speechLanguage = "zh"
        assertEquals("我已让时钟应用开始计时：5 分钟。", actions.execute(FastCommand.SetTimer(300)).message)
        assertEquals("我已让时钟应用设置 上午 7:00 的闹钟。", actions.execute(FastCommand.SetAlarm(7, 0)).message)
        val wifi = actions.execute(FastCommand.OpenSettings("wifi")).message
        assertTrue("settings should be Chinese: $wifi", wifi == "正在打开WLAN设置。" || wifi == "我无法打开设置。")
        val toggle = actions.execute(FastCommand.OpenSettings("wifi", toggleRequested = true)).message
        assertTrue("toggle should be Chinese: $toggle", toggle.contains("Android 不允许应用直接切换WLAN"))
    }

    @Test fun offlineModeLimitsAnswerInChinese() {
        settings.speechLanguage = "zh"
        settings.aiMode = AiMode.OFFLINE
        assertEquals("网页搜索需要在线模式。", actions.execute(FastCommand.WebSearch("cats", "google")).message)
        assertEquals("YouTube 搜索需要在线模式。", actions.execute(FastCommand.PlayYouTube("cats")).message)
    }

    @Test fun memoryAndErrorsAnswerInChinese() {
        settings.speechLanguage = "zh"
        assertEquals("我的记忆功能现在不可用。",
            actions.handleMemory(MemoryIntent.Remember("my brother is called Sam", false)).message)
        assertEquals("抱歉，这个操作没有成功。",
            actions.execute(FastCommand.Press("recents"), recordStep = {}, canAct = { throw RuntimeException("boom") }, asker = null).message)
    }

    @Test fun englishModeAnswersStayEnglish() {
        settings.speechLanguage = "en"
        assertEquals("Online mode. I'll prefer your cloud models.", actions.execute(FastCommand.SetMode(AiMode.ONLINE)).message)
        assertTrue(actions.execute(FastCommand.Ask(QueryKind.TIME)).message.startsWith("It's "))
        assertEquals("Please turn on phone control in the Jarvis app first.", actions.execute(FastCommand.Press("back")).message)
        assertEquals("Task stopped.", actions.execute(FastCommand.Press("home"), recordStep = {}, canAct = { false }, asker = null).message)
        assertEquals("My memory isn't available right now.",
            actions.handleMemory(MemoryIntent.Remember("anything", false)).message)
    }
}
