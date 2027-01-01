package com.jarvis.assistant.router

import com.jarvis.assistant.ai.AiMode

/**
 * Phase 4: Chinese quick commands, understood in milliseconds without a language model.
 * Only complete, anchored Chinese phrases match. Anything longer or ambiguous returns null
 * and goes to the local/cloud model, so natural sentences are never cut short.
 */
object ChineseFastCommands {
    fun isChinese(text: String): Boolean = text.any { it in '\u4e00'..'\u9fff' }

    private val MULTI = Regex("然后|并且|顺便|接着|还有|再帮我|再打开|帮我发|帮我打")

    private val OPEN = Regex("""^(?:请|帮我|麻烦|请帮我)*(?:打开|开启|启动|运行|进入)(?:一下)?(.{1,14}?)(?:应用|app)?$""")
    private val OPEN_APP_BLOCKED = setOf("它", "这个", "那个", "设置", "蓝牙设置", "wifi设置", "无线网设置", "热点设置")
    private val SCREENSHOT = Regex("""^(?:帮我|请)?(?:截屏|截图|截个屏|截一张屏)$""")
    private val LOCK = Regex("""^(?:帮我|请)?(?:锁屏|锁定屏幕|锁上屏幕|关闭屏幕)$""")
    private val PRESS = listOf(
        Regex("""^(?:帮我|请)?(?:返回|后退|返回上一页|回到上一页)$""") to "back",
        Regex("""^(?:帮我|请)?(?:回到桌面|回桌面|返回桌面|回到主页|回主页|主屏幕|按主页键)$""") to "home",
        Regex("""^(?:帮我|请)?(?:最近任务|多任务|多任务界面|打开最近任务|打开多任务)$""") to "recents",
        Regex("""^(?:帮我|请)?(?:打开通知栏|下拉通知栏|查看通知|打开通知|通知栏)$""") to "notifications",
        Regex("""^(?:帮我|请)?(?:打开快捷设置|打开控制中心|下拉快捷设置|控制中心)$""") to "quick_settings",
    )
    private val SCROLL_UP = Regex("""^(?:帮我|请)?(?:向上|往上|上)滑(?:动)?$|^(?:帮我|请)?向上滚动$|^(?:帮我|请)?向上翻页$""")
    private val SCROLL_DOWN = Regex("""^(?:帮我|请)?(?:向下|往下|下)滑(?:动)?$|^(?:帮我|请)?向下滚动$|^(?:帮我|请)?向下翻页$""")
    private val SCROLL_LEFT = Regex("""^(?:帮我|请)?(?:向左|往左|左)滑(?:动)?$""")
    private val SCROLL_RIGHT = Regex("""^(?:帮我|请)?(?:向右|往右|右)滑(?:动)?$""")

    private val VOLUME_SET = Regex("""^(?:把)?音量(?:调成|调到|调至|调整到|设置为|设为|到)?(\d{1,3})(?:%|百分之)?$""")
    private val VOLUME_SET_2 = Regex("""^(?:把)?音量调到百分之(\d{1,3})$""")
    private val VOLUME_UP = Regex("""^(?:把)?音量(?:调大|调高|增大|加大|大一点|大点|大声一点)$|^(?:调大|增大|加大|提高|大一点|大声一点)(?:音量|声音)?$|^大声一点$""")
    private val VOLUME_DOWN = Regex("""^(?:把)?音量(?:调小|调低|减小|小一点|小点|小声一点)$|^(?:调小|减小|降低|小一点|小声一点)(?:音量|声音)?$|^小声一点$""")

    private val FLASH_ON = Regex("""^(?:帮我|请)?(?:打开|开启|开)(?:手电筒|闪光灯|电筒)$""")
    private val FLASH_OFF = Regex("""^(?:帮我|请)?(?:关闭|关掉|关)(?:手电筒|闪光灯|电筒)$""")
    private val FLASH_TOGGLE = Regex("""^(?:手电筒|闪光灯|电筒)$""")

    private val PLAY_MEDIA = Regex("""^(?:帮我|请)?(?:播放|继续播放|开始播放)(?:音乐|歌曲|歌|音频)?$""")
    private val PAUSE_MEDIA = Regex("""^(?:帮我|请)?(?:暂停|停止播放|暂停播放)(?:音乐|歌曲|播放)?$""")
    private val NEXT_MEDIA = Regex("""^(?:帮我|请)?(?:下一首|下首|下一曲|切歌|换一首)$""")
    private val PREV_MEDIA = Regex("""^(?:帮我|请)?(?:上一首|上首|上一曲)$""")

    private val TIME = Regex("""^(?:现在几点(?:了|钟)?|几点了|现在时间|现在是什么时间|什么时间了|报时)$""")
    private val DATE = Regex("""^(?:今天几号|今天日期|今天几月几号|今天星期几|今天周几|今天礼拜几|现在日期|今天是什么日期)$""")
    private val BATTERY = Regex("""^(?:电量(?:多少|还有多少)?|电池电量(?:多少)?|还有多少电|电池剩多少|剩余电量)$""")

    private val DURATION = Regex("""(\d+)\s*(秒钟|秒|分钟|分|小时|钟头)""")
    private val TIMER_WORD = Regex("""定时器|计时器|倒计时|定时|计时""")
    private val ALARM_WORD = Regex("""闹钟|叫醒我|叫我起床""")
    private val CHINESE_CLOCK = Regex("""(?:(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|夜里))?(\d{1,2})(?:点|时|:|：)(?:(\d{1,2})分?)?(?:钟)?(?:的?闹钟)?$""")

    private val DIAL = Regex("""^(?:帮我|请)?(?:拨打|打给|呼叫|拨号)(?:电话)?(\+?[\d\s-]{5,18})$""")
    private val CALL_A = Regex("""^(?:帮我|请)?(?:打电话给|打给|呼叫|联系)(.{1,12})$""")
    private val CALL_B = Regex("""^(?:帮我|请)?给(.{1,12}?)打个?电话$""")
    private val CALL_NOT_NAME = setOf("我", "他", "她", "它", "你们", "大家", "电话")

    private val CAMERA = Regex("""^(?:帮我|请)?(?:打开|开启|启动)?相机(?:应用)?$""")

    private val SETTINGS = listOf(
        "无线网" to "wifi", "wlan" to "wifi", "wifi" to "wifi", "wi fi" to "wifi",
        "蓝牙" to "bluetooth", "电池" to "battery", "显示" to "display", "亮度" to "display",
        "声音" to "sound", "位置" to "location", "gps" to "location", "定位" to "location",
        "飞行模式" to "airplane", "热点" to "hotspot", "移动数据" to "data", "流量" to "data",
        "应用" to "apps", "存储" to "storage", "无障碍" to "accessibility", "开发者" to "developer",
        "日期" to "date", "语言" to "language", "通知" to "notification",
    )
    private val SETTINGS_OPEN = Regex("""^(?:请|帮我)?(?:打开|进入)(?:一下)?(.{1,10}?)(?:设置|设置页|设置界面)$""")
    private val SETTINGS_TOGGLE = Regex("""^(?:请|帮我)?(?:打开|开启|关闭|关掉|关)(无线网|wifi|wi fi|wlan|蓝牙|飞行模式|定位|gps|热点|移动数据)$""")

    private val TYPE = Regex("""^(?:帮我|请)?(?:输入|打字|键入)(.{1,200})$""")
    private val TAP = Regex("""^(?:帮我|请)?(?:点击|点一下|点|按)(.{1,20}?)(?:按钮|选项)?$""")
    private val TAP_GENERIC = setOf("它", "这个", "那个", "这里", "那里", "屏幕")

    private val SEARCH_PREFIX = Regex("""^(?:帮我|请)?(?:用谷歌|用google|谷歌|google)?(?:搜索|搜一下|查找|查一下)(.+)$""")
    private val SEARCH_YT = Regex("""^(?:在)?(?:youtube|油管)(?:上)?(?:搜索|搜)(.+)$""")
    private val YT_PLAY = Regex("""^(?:在)?(?:youtube|油管)(?:上)?(?:播放|放)(.+)$""")

    private val MODES = mapOf(
        "离线模式" to AiMode.OFFLINE, "切换到离线模式" to AiMode.OFFLINE, "切到离线模式" to AiMode.OFFLINE,
        "在线模式" to AiMode.ONLINE, "切换到在线模式" to AiMode.ONLINE, "切到在线模式" to AiMode.ONLINE,
        "自动模式" to AiMode.AUTO, "自动" to AiMode.AUTO, "切换自动模式" to AiMode.AUTO,
    )
    private val RUNTIME_DOWNLOAD = Regex("""^(?:帮我|请)?(?:下载|安装)(?:离线|本地|设备端)(?:大)?模型$""")
    private val RUNTIME_STATUS = Regex("""^(?:离线|本地|设备端)(?:大)?模型(?:状态|运行状态|在运行吗|在运行|好了吗|准备好)?$""")

    /** Returns a command for a complete Chinese phrase, otherwise null (the caller sends it to the model). */
    fun parse(raw: String): FastCommand? {
        val t = raw.trim().trimEnd('。', '！', '？', '!', '?', '，', ',')
        if (t.isEmpty()) return null
        // A two-step request or a sentence is not a quick command.
        if (MULTI.containsMatchIn(t)) return null

        MODES[t]?.let { return FastCommand.SetMode(it) }
        if (RUNTIME_DOWNLOAD.matches(t)) return FastCommand.RuntimeControl(RuntimeAction.DOWNLOAD)
        if (RUNTIME_STATUS.matches(t)) return FastCommand.RuntimeControl(RuntimeAction.STATUS)
        if (SCREENSHOT.matches(t)) return FastCommand.Screenshot
        if (LOCK.matches(t)) return FastCommand.LockScreen
        for ((regex, key) in PRESS) if (regex.matches(t)) return FastCommand.Press(key)
        if (SCROLL_UP.matches(t)) return FastCommand.Scroll("up")
        if (SCROLL_DOWN.matches(t)) return FastCommand.Scroll("down")
        if (SCROLL_LEFT.matches(t)) return FastCommand.Scroll("left")
        if (SCROLL_RIGHT.matches(t)) return FastCommand.Scroll("right")

        if (t == "静音" || t == "静音模式" || t == "手机静音" || t == "关闭声音" || t == "关掉声音") return FastCommand.Volume(VolumeChange.MUTE)
        if (t == "取消静音" || t == "恢复声音" || t == "打开声音") return FastCommand.Volume(VolumeChange.UNMUTE)
        (VOLUME_SET.matchEntire(t) ?: VOLUME_SET_2.matchEntire(t))?.let { m ->
            return FastCommand.Volume(VolumeChange.SET, m.groupValues[1].toInt().coerceIn(0, 100))
        }
        if (VOLUME_UP.matches(t)) return FastCommand.Volume(VolumeChange.UP)
        if (VOLUME_DOWN.matches(t)) return FastCommand.Volume(VolumeChange.DOWN)

        if (FLASH_ON.matches(t)) return FastCommand.Flashlight(true)
        if (FLASH_OFF.matches(t)) return FastCommand.Flashlight(false)
        if (FLASH_TOGGLE.matches(t)) return FastCommand.Flashlight(null)

        if (PLAY_MEDIA.matches(t)) return FastCommand.Media(MediaAction.PLAY)
        if (PAUSE_MEDIA.matches(t)) return FastCommand.Media(MediaAction.PAUSE)
        if (NEXT_MEDIA.matches(t)) return FastCommand.Media(MediaAction.NEXT)
        if (PREV_MEDIA.matches(t)) return FastCommand.Media(MediaAction.PREVIOUS)

        if (TIME.matches(t)) return FastCommand.Ask(QueryKind.TIME)
        if (DATE.matches(t)) return FastCommand.Ask(QueryKind.DATE)
        if (BATTERY.matches(t)) return FastCommand.Ask(QueryKind.BATTERY)

        if (TIMER_WORD.containsMatchIn(t)) {
            durationSeconds(t)?.let { return FastCommand.SetTimer(it) }
        }
        if (ALARM_WORD.containsMatchIn(t)) {
            CHINESE_CLOCK.find(t)?.let { m ->
                var hour = m.groupValues[2].toIntOrNull() ?: return@let
                val minute = m.groupValues[3].toIntOrNull() ?: 0
                if (minute !in 0..59 || hour !in 0..23) return@let
                val period = m.groupValues[1]
                if (hour <= 12) {
                    when (period) {
                        "凌晨" -> if (hour == 12) hour = 0
                        "下午", "傍晚", "晚上", "夜里" -> if (hour < 12) hour += 12
                    }
                }
                return FastCommand.SetAlarm(hour, minute)
            }
        }

        DIAL.matchEntire(t)?.let { m ->
            val number = m.groupValues[1].filter { it.isDigit() || it == '+' }
            if (number.count { it.isDigit() } >= 5) return FastCommand.Dial(number)
        }
        (CALL_A.matchEntire(t) ?: CALL_B.matchEntire(t))?.let { m ->
            val name = m.groupValues[1].trim()
            if (name.isNotEmpty() && name !in CALL_NOT_NAME && name.none { it.isDigit() }) {
                return FastCommand.CallContact(name)
            }
        }

        if (CAMERA.matches(t)) return FastCommand.OpenCamera

        // Settings pages and direct toggles (Android only lets apps open the page).
        SETTINGS_TOGGLE.matchEntire(t)?.let { m ->
            val word = m.groupValues[1]
            val page = SETTINGS.firstOrNull { (k, _) -> word == k || word.contains(k) }?.second
            if (page != null) return FastCommand.OpenSettings(page, toggleRequested = true)
        }
        SETTINGS_OPEN.matchEntire(t)?.let { m ->
            val word = m.groupValues[1].lowercase()
            val page = SETTINGS.firstOrNull { (k, _) -> word.contains(k) }?.second
            if (page != null) return FastCommand.OpenSettings(page)
            if (word == "系统" || word == "手机") return FastCommand.OpenSettings("")
        }
        if (t == "打开设置" || t == "打开系统设置" || t == "进入设置") return FastCommand.OpenSettings("")
        if (t == "设置") {
            // Bare "设置" is ambiguous with "set ..." and could be noise; leave it to the model.
            return null
        }

        SEARCH_YT.matchEntire(t)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotEmpty() && q.length <= 60) return FastCommand.WebSearch(q, "youtube")
        }
        YT_PLAY.matchEntire(t)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotEmpty() && q.length <= 60) return FastCommand.PlayYouTube(q)
        }
        SEARCH_PREFIX.matchEntire(t)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotEmpty() && q.length <= 60 && !q.endsWith("设置") && !q.startsWith("设")) {
                return FastCommand.WebSearch(q, "google")
            }
        }

        TYPE.matchEntire(t)?.let { m ->
            val text = m.groupValues[1].trim()
            if (text.isNotEmpty()) return FastCommand.TypeText(text)
        }
        TAP.matchEntire(t)?.let { m ->
            val label = m.groupValues[1].trim()
            if (label.isNotEmpty() && label !in TAP_GENERIC) return FastCommand.TapText(label)
        }

        OPEN.matchEntire(t)?.let { m ->
            val target = m.groupValues[1].trim()
            if (target.isNotEmpty() && target !in OPEN_APP_BLOCKED && target.length <= 14) {
                return FastCommand.OpenApp(target)
            }
        }
        return null
    }

    private fun durationSeconds(t: String): Int? {
        var total = 0L
        var found = false
        for (m in DURATION.findAll(t)) {
            val n = m.groupValues[1].toLongOrNull() ?: continue
            found = true
            total += n * when (m.groupValues[2]) {
                "秒", "秒钟" -> 1
                "分钟", "分" -> 60
                else -> 3600
            }
        }
        if (!found) return null
        return total.coerceIn(1L, 24L * 3600).toInt()
    }
}
