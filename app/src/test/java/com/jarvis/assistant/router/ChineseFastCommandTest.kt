package com.jarvis.assistant.router

import com.jarvis.assistant.ai.AiMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4: Chinese quick commands run without a model; sentences still go to the model. */
class ChineseFastCommandTest {
    private fun p(text: String): FastCommand? = FastCommandRouter.parse(text)

    @Test fun opensAppsAndSettings() {
        assertEquals(FastCommand.OpenApp("微信"), p("打开微信"))
        assertEquals(FastCommand.OpenApp("qq 音乐"), p("打开 QQ 音乐。"))
        assertEquals(FastCommand.OpenSettings(""), p("打开设置"))
        assertEquals(FastCommand.OpenSettings("wifi"), p("打开无线网设置"))
        assertEquals(FastCommand.OpenSettings("bluetooth", toggleRequested = true), p("关闭蓝牙"))
        assertEquals(FastCommand.OpenCamera, p("打开相机"))
    }

    @Test fun systemControls() {
        assertEquals(FastCommand.Flashlight(true), p("打开手电筒"))
        assertEquals(FastCommand.Flashlight(false), p("关闭手电筒"))
        assertEquals(FastCommand.Flashlight(null), p("手电筒"))
        assertEquals(FastCommand.Screenshot, p("截屏"))
        assertEquals(FastCommand.LockScreen, p("锁屏"))
        assertEquals(FastCommand.Press("back"), p("返回"))
        assertEquals(FastCommand.Press("home"), p("回到桌面"))
        assertEquals(FastCommand.Press("recents"), p("最近任务"))
        assertEquals(FastCommand.Press("notifications"), p("打开通知栏"))
        assertEquals(FastCommand.Press("quick_settings"), p("打开快捷设置"))
        assertEquals(FastCommand.Scroll("down"), p("向下滚动"))
        assertEquals(FastCommand.Scroll("up"), p("上滑"))
    }

    @Test fun volumeAndMedia() {
        assertEquals(FastCommand.Volume(VolumeChange.SET, 50), p("音量调到50"))
        assertEquals(FastCommand.Volume(VolumeChange.SET, 100), p("把音量调到100%"))
        assertEquals(FastCommand.Volume(VolumeChange.MUTE), p("静音"))
        assertEquals(FastCommand.Volume(VolumeChange.UNMUTE), p("取消静音"))
        assertEquals(FastCommand.Volume(VolumeChange.UP), p("调大音量"))
        assertEquals(FastCommand.Volume(VolumeChange.DOWN), p("音量小一点"))
        assertEquals(FastCommand.Media(MediaAction.PLAY), p("播放音乐"))
        assertEquals(FastCommand.Media(MediaAction.PAUSE), p("暂停音乐"))
        assertEquals(FastCommand.Media(MediaAction.NEXT), p("下一首"))
        assertEquals(FastCommand.Media(MediaAction.PREVIOUS), p("上一首"))
    }

    @Test fun questionsAndTimers() {
        assertEquals(FastCommand.Ask(QueryKind.TIME), p("现在几点了"))
        assertEquals(FastCommand.Ask(QueryKind.DATE), p("今天星期几"))
        assertEquals(FastCommand.Ask(QueryKind.BATTERY), p("电量多少"))
        assertEquals(FastCommand.SetTimer(600), p("设置10分钟计时器"))
        assertEquals(FastCommand.SetTimer(300), p("定时5分钟"))
        assertEquals(FastCommand.SetAlarm(7, 30), p("定个早上7点30分的闹钟"))
        assertEquals(FastCommand.SetAlarm(20, 0), p("设置晚上8点闹钟"))
    }

    @Test fun callingAndMessagingSafety() {
        assertEquals(FastCommand.Dial("10086"), p("拨打10086"))
        assertEquals(FastCommand.CallContact("妈妈"), p("给妈妈打电话"))
        assertEquals(FastCommand.CallContact("张三"), p("打电话给张三"))
        // Dangerous screen buttons still go through the confirmation gate in FastActionExecutor.
        assertEquals(FastCommand.TapText("发送"), p("点击发送"))
        assertEquals(FastCommand.TypeText("你好"), p("输入你好"))
    }

    @Test fun searchAndYouTube() {
        assertEquals(FastCommand.WebSearch("天气", "google"), p("搜索天气"))
        assertEquals(FastCommand.WebSearch("周杰伦", "youtube"), p("在YouTube搜索周杰伦"))
        assertEquals(FastCommand.PlayYouTube("周杰伦"), p("在YouTube上播放周杰伦"))
    }

    @Test fun modesAndRuntime() {
        assertEquals(FastCommand.SetMode(AiMode.OFFLINE), p("离线模式"))
        assertEquals(FastCommand.SetMode(AiMode.ONLINE), p("切换到在线模式"))
        assertEquals(FastCommand.SetMode(AiMode.AUTO), p("自动模式"))
        assertEquals(FastCommand.RuntimeControl(RuntimeAction.DOWNLOAD), p("下载离线模型"))
        assertEquals(FastCommand.RuntimeControl(RuntimeAction.STATUS), p("本地模型状态"))
    }

    @Test fun naturalSentencesAreNotQuickCommands() {
        assertNull(p("打开微信然后给妈妈发消息"))
        assertNull(p("帮我看看今天有什么安排"))
        assertNull(p("我有点累想听点音乐放松一下"))
        assertNull(p("设置"))
    }

    @Test fun chineseLanguageSwitchStillWorks() {
        assertEquals(FastCommand.SetLanguage("zh"), p("中文模式"))
    }
}
