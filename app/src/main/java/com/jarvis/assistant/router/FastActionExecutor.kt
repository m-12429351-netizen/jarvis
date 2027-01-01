package com.jarvis.assistant.router

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import com.jarvis.assistant.R
import com.jarvis.assistant.Settings
import com.jarvis.assistant.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.agent.SensitiveActions
import com.jarvis.assistant.ai.AiMode
import com.jarvis.assistant.apps.AppAction
import com.jarvis.assistant.apps.ScreenItem
import com.jarvis.assistant.apps.YouTubeAction
import com.jarvis.assistant.contacts.ContactEntry
import com.jarvis.assistant.contacts.ContactMatcher
import com.jarvis.assistant.contacts.ContactResolver
import com.jarvis.assistant.contacts.PermissionActivity
import com.jarvis.assistant.contacts.PhoneNumber
import com.jarvis.assistant.memory.MemoryStore
import com.jarvis.assistant.memory.SensitiveFilter
import com.jarvis.assistant.persona.ReplyLanguage
import com.jarvis.assistant.runtime.EmbeddedRuntime
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import android.provider.Settings as AndroidSettings

/**
 * Runs [FastCommand]s with direct Android APIs: intents, AudioManager, the camera flash, media keys and the
 * accessibility service. No language model is involved. Each action reports what actually happened, and checks the
 * result where Android lets it (app in front, volume level, torch state, music playing) before saying it worked.
 *
 * Call [execute] from a worker thread: some actions wait briefly to verify the outcome.
 */
class FastActionExecutor(
    context: Context,
    private val settings: Settings,
    private val memory: () -> MemoryStore?,
) {
    /**
     * [handled] false means "not something I can do directly": the caller should hand the request to the model.
     * [app] and [how] tell which app was opened and how it was matched.
     */
    data class Result(
        val handled: Boolean,
        val success: Boolean,
        val message: String,
        val app: AppEntry? = null,
        val how: String = "",
        /** True when the action cannot be taken back (a call was placed). */
        val irreversible: Boolean = false,
    )

    private val app = context.applicationContext
    private val a11y get() = JarvisAccessibilityService.instance

    /** True when Jarvis listens and speaks Simplified Chinese. */
    private val chinese get() = ReplyLanguage.isChinese(settings.speechLanguage)

    /** The English reply, or its Chinese version in Chinese mode. */
    private fun t(en: String, zh: String): String = if (chinese) zh else en

    @Volatile private var appCache: Pair<Long, List<AppEntry>>? = null

    @Volatile private var torchOn = false
    @Volatile private var torchWatching = false
    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            torchOn = enabled
        }
    }

    private val resolver by lazy { ContactResolver(app) }

    /**
     * [asker] speaks a question and returns what the user answers (null if nothing). It is used for "which one?" and
     * "call her?" questions. Without it, actions that need an answer do nothing risky.
     */
    fun execute(cmd: FastCommand, asker: ((String) -> String?)? = null): Result = execute(cmd, {}, { true }, asker)

    fun execute(cmd: FastCommand, recordStep: (String) -> Unit, canAct: () -> Boolean = { true }, asker: ((String) -> String?)?): Result = try {
        if (!canAct()) Result(true, false, t("Task stopped.", "任务已停止。")) else run(cmd, recordStep, canAct, asker)
    } catch (e: SecurityException) {
        Log.w(TAG, "${cmd.javaClass.simpleName} not permitted", e)
        Result(true, false, t("Android didn't allow that.", "Android 不允许这个操作。"))
    } catch (e: Exception) {
        Log.w(TAG, "${cmd.javaClass.simpleName} failed", e)
        Result(true, false, t("Sorry, that didn't work.", "抱歉，这个操作没有成功。"))
    }

    private fun run(cmd: FastCommand, recordStep: (String) -> Unit, canAct: () -> Boolean, asker: ((String) -> String?)?): Result = when (cmd) {
        is FastCommand.OpenApp -> openApp(cmd.query, canAct, asker)
        is FastCommand.OpenInstalledApp -> {
            val entry = installedApps().firstOrNull { it.packageName == cmd.packageName }
            if (entry == null) Result(true, false, app.getString(R.string.routine_app_missing))
            else launchApp(entry, "package", canAct, requireForeground = true)
        }
        is FastCommand.Press -> press(cmd.key)
        is FastCommand.Scroll -> withPhoneControl { svc ->
            val msg = svc.scroll(null, cmd.direction)
            val failed = msg.contains("failed")
            val dir = when (cmd.direction) {
                "up" -> t("up", "向上")
                "left" -> t("left", "向左")
                "right" -> t("right", "向右")
                else -> t("down", "向下")
            }
            Result(true, !failed, if (failed) t("I couldn't scroll.", "我无法滚动。") else t("Scrolled ${cmd.direction}.", "已${dir}滚动。"))
        }
        is FastCommand.Volume -> volume(cmd)
        is FastCommand.Flashlight -> flashlight(cmd)
        is FastCommand.Media -> media(cmd.action)
        is FastCommand.WebSearch -> webSearch(cmd)
        is FastCommand.Guide -> {
            if (cmd.topic == null) Result(true, true, app.getString(R.string.guide_topics))
            else withPhoneControl { svc ->
                val target = if (cmd.topic != GuideTopic.NOTIFICATIONS) null else {
                    val apps = installedApps()
                    if (cmd.appName == "this app") {
                        val foreground = svc.rootInActiveWindow?.packageName?.toString()
                        val home = app.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                            PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
                        apps.singleOrNull { it.packageName == foreground && it.packageName != home }
                    }
                    else apps.singleOrNull { Lexicon.normalize(it.label) == cmd.appName }
                }
                if (cmd.topic == GuideTopic.NOTIFICATIONS && target == null) Result(true, false, app.getString(R.string.guide_name_app))
                else {
                    val outcome = com.jarvis.assistant.accessibility.SettingsGuide(svc).run(cmd.topic, target?.packageName, canAct)
                    Result(true, outcome == R.string.guide_changed, app.getString(outcome))
                }
            }
        }
        is FastCommand.OpenSettings -> openSettings(cmd)
        FastCommand.OpenCamera -> {
            val ok = startIntent(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            Result(true, ok, if (ok) t("Opening the camera.", "正在打开相机。") else t("I couldn't open the camera.", "我无法打开相机。"))
        }
        is FastCommand.SetAlarm -> setAlarm(cmd)
        is FastCommand.SetTimer -> setTimer(cmd)
        is FastCommand.Dial -> {
            val ok = startIntent(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(cmd.number))))
            Result(true, ok, if (ok) t("The dialer is open with that number. Tap call to place it.", "拨号界面已打开并填好号码。点击拨打即可。") else t("I couldn't open the dialer.", "我无法打开拨号界面。"))
        }
        is FastCommand.CallContact -> callContact(cmd.name, canAct, asker)
        is FastCommand.PlayYouTube -> if (settings.aiMode == AiMode.OFFLINE) Result(true, false, t("YouTube search requires an online mode.", "YouTube 搜索需要在线模式。")) else playYouTube(cmd.query, recordStep, canAct)
        is FastCommand.TapText -> withPhoneControl { svc ->
            val msg = svc.tapByText(cmd.text, canAct)
            val ok = msg.startsWith("Tapped")
            val said = when {
                !chinese -> msg
                ok -> "已点击。"
                msg == "Choose the control on your phone." -> "请在手机上选择要点击的控件。"
                msg == SensitiveActions.MANUAL -> "请检查屏幕并亲自完成这个操作。"
                msg == "Task stopped." -> "任务已停止。"
                else -> "我没能完成这个点击。"
            }
            Result(true, ok, said, irreversible = msg == "Tapped by you.")
        }
        is FastCommand.TypeText -> withPhoneControl { svc ->
            val msg = try { svc.typeText(null, cmd.text, false) } catch (e: IllegalStateException) { e.message ?: "No text field is focused." }
            val ok = msg.startsWith("Typed")
            val said = when {
                ok -> t("Typed it.", "已输入。")
                msg.contains("No text field") -> t(msg, "没有已聚焦的输入框。请先点击输入框。")
                else -> t(msg, "我无法在这个控件中输入文字。")
            }
            Result(true, ok, said)
        }
        FastCommand.Screenshot -> withPhoneControl { svc ->
            val msg = svc.pressKey("screenshot")
            Result(true, msg.startsWith("Pressed"), if (msg.startsWith("Pressed")) t("Taking a screenshot.", "正在截屏。") else t("I couldn't take a screenshot.", "我无法截屏。"))
        }
        FastCommand.LockScreen -> withPhoneControl { svc ->
            val msg = svc.pressKey("lock")
            Result(true, msg.startsWith("Pressed"), if (msg.startsWith("Pressed")) t("Locking the screen.", "正在锁定屏幕。") else t("I couldn't lock the screen.", "我无法锁定屏幕。"))
        }
        is FastCommand.Ask -> ask(cmd.kind)
        is FastCommand.SetMode -> setMode(cmd.mode)
        is FastCommand.SetLanguage -> setLanguage(cmd.lang)
        is FastCommand.RuntimeControl -> runtimeControl(cmd.action)
    }

    // ---- Apps ----

    /** Launchable apps, cached for a short time so repeated commands are instant. */
    fun installedApps(): List<AppEntry> {
        val now = SystemClock.elapsedRealtime()
        appCache?.let { if (now - it.first < APP_CACHE_MS) return it.second }
        val pm = app.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
            .map { AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.activityInfo.name) }
            .distinctBy { it.packageName }
        appCache = now to list
        return list
    }

    private fun openApp(query: String, canAct: () -> Boolean, asker: ((String) -> String?)?): Result {
        val m = AppMatcher.match(query, installedApps()) { phrase -> runCatching { memory()?.appAlias(phrase) }.getOrNull() }
        val entry = m.app
        if (entry == null) {
            if (m.ambiguous.isNotEmpty()) {
                return Result(true, false, if (chinese) "你说的是哪一个：${m.ambiguous.joinToString(" 还是 ") { it.label }}？请说完整名称。"
                    else "Which one: ${m.ambiguous.joinToString(" or ") { it.label }}? Please say the full name.")
            }
            m.notInstalled?.let { return Result(true, false, t("${it.replaceFirstChar { c -> c.uppercase() }} isn't installed on this phone.", "这部手机没有安装 $it。")) }
            return Result(false, false, "")
        }
        // A match that only "sounds like" the name is confirmed first. A yes teaches Jarvis the name for next time.
        if (m.how == "sound" && asker != null) {
            val answer = asker(t("Did you mean ${entry.label}?", "你指的是 ${entry.label} 吗？"))
            if (!SensitiveActions.isYes(answer)) return Result(true, true, t("Okay, I won't open it.", "好的，不打开。"))
            if (!canAct()) return Result(true, false, t("Task stopped.", "任务已停止。"))
            learnAlias(query, entry)
        }
        return launchApp(entry, m.how, canAct)
    }

    private fun launchApp(entry: AppEntry, how: String, canAct: () -> Boolean, requireForeground: Boolean = false): Result {
        val svc = a11y
        if (!canAct()) return Result(true, false, t("Task stopped.", "任务已停止。"))
        val started = if (svc != null) svc.openPackage(entry.packageName, entry.activity) else startLaunchIntent(entry.packageName)
        if (!started) return Result(true, false, t("I couldn't open ${entry.label}.", "我无法打开 ${entry.label}。"), entry, how)
        if (svc == null) {
            return Result(true, false, t("I tried to open ${entry.label}. Turn on phone control in Jarvis so I can open apps reliably.",
                "我尝试打开 ${entry.label}。请在 Jarvis 中开启手机控制，这样我才能稳定地打开应用。"), entry, how)
        }
        val shown = svc.waitForForeground(entry.packageName, FOREGROUND_WAIT_MS)
        val msg = if (shown) t("Opened ${entry.label}.", "已打开 ${entry.label}。")
            else t("I asked Android to open ${entry.label}, but I couldn't confirm it came to the front.", "我已请 Android 打开 ${entry.label}，但无法确认它已显示在前台。")
        return Result(true, shown || !requireForeground, msg, entry, how)
    }

    private fun startLaunchIntent(pkg: String): Boolean {
        val intent = app.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return startIntent(intent)
    }

    // ---- Navigation and screen ----

    private fun press(key: String): Result = withPhoneControl { svc ->
        val msg = svc.pressKey(key)
        val ok = msg.startsWith("Pressed")
        val say = when (key) {
            "back" -> t("Going back.", "正在返回。")
            "home" -> t("Home.", "回到主屏幕。")
            "recents" -> t("Recent apps.", "最近任务。")
            "notifications" -> t("Notifications.", "正在打开通知栏。")
            "quick_settings" -> t("Quick settings.", "正在打开快捷设置。")
            else -> t("Done.", "完成。")
        }
        Result(true, ok, if (ok) say else t("I couldn't do that.", "我无法执行这个操作。"))
    }

    private inline fun withPhoneControl(block: (JarvisAccessibilityService) -> Result): Result {
        val svc = a11y ?: return Result(true, false, t("Please turn on phone control in the Jarvis app first.", "请先在 Jarvis 应用中开启手机控制。"))
        return block(svc)
    }

    // ---- Sound, flashlight, media ----

    private fun volume(cmd: FastCommand.Volume): Result {
        val am = app.getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        when (cmd.change) {
            VolumeChange.UP -> am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            VolumeChange.DOWN -> am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            VolumeChange.MUTE -> am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            VolumeChange.UNMUTE -> am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            VolumeChange.SET -> {
                val level = ((cmd.percent ?: 50) * max / 100f).roundToInt().coerceIn(0, max)
                am.setStreamVolume(stream, level, AudioManager.FLAG_SHOW_UI)
                if (am.getStreamVolume(stream) != level) return Result(true, false, app.getString(R.string.routine_volume_failed))
            }
        }
        val percent = (am.getStreamVolume(stream) * 100f / max).roundToInt()
        return Result(true, true, if (am.isStreamMute(stream)) t("Muted.", "已静音。") else t("Volume is $percent percent.", "音量是 $percent%。"))
    }

    private fun flashlight(cmd: FastCommand.Flashlight): Result {
        val cm = app.getSystemService(CameraManager::class.java)
        val cameraId = cm.cameraIdList.firstOrNull { id ->
            val c = cm.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return Result(true, false, t("This phone has no flashlight I can use.", "这部手机没有可用的手电筒。"))
        if (!torchWatching) {
            cm.registerTorchCallback(torchCallback, Handler(Looper.getMainLooper()))
            torchWatching = true
            Thread.sleep(200) // the callback reports the current state shortly after registering
        }
        val want = cmd.on ?: !torchOn
        cm.setTorchMode(cameraId, want)
        waitUntil(800) { torchOn == want }
        return if (torchOn == want) Result(true, true, if (want) t("Flashlight on.", "手电筒已打开。") else t("Flashlight off.", "手电筒已关闭。"))
        else Result(true, false, t("I couldn't turn the flashlight ${if (want) "on" else "off"}.", if (want) "我无法打开手电筒。" else "我无法关闭手电筒。"))
    }

    private fun media(action: MediaAction): Result {
        val am = app.getSystemService(AudioManager::class.java)
        val playing = am.isMusicActive
        if (!playing && action != MediaAction.PLAY) {
            return Result(true, action == MediaAction.PAUSE, t("Nothing is playing right now.", "现在没有正在播放的媒体。"))
        }
        val code = when (action) {
            MediaAction.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            MediaAction.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            MediaAction.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaAction.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return when (action) {
            MediaAction.PAUSE ->
                if (waitUntil(900) { !am.isMusicActive }) Result(true, true, t("Paused.", "已暂停。"))
                else Result(true, false, t("I sent pause, but music is still playing.", "已发送暂停指令，但音乐仍在播放。"))
            MediaAction.PLAY ->
                if (playing || waitUntil(1500) { am.isMusicActive }) Result(true, true, t("Playing.", "正在播放。"))
                else Result(true, false, t("I sent play, but nothing started. Open your music app first.", "已发送播放指令，但没有开始播放。请先打开音乐应用。"))
            MediaAction.NEXT -> Result(true, true, t("Next track.", "下一首。"))
            MediaAction.PREVIOUS -> Result(true, true, t("Previous track.", "上一首。"))
        }
    }

    private fun waitUntil(ms: Long, condition: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (true) {
            if (condition()) return true
            if (SystemClock.elapsedRealtime() >= end) return false
            Thread.sleep(60)
        }
    }

    // ---- Search, settings, clock ----

    private fun webSearch(cmd: FastCommand.WebSearch): Result {
        if (settings.aiMode == AiMode.OFFLINE) return Result(true, false, t("Web search requires an online mode.", "网页搜索需要在线模式。"))
        val q = URLEncoder.encode(cmd.query, "UTF-8")
        val youtube = cmd.site == "youtube"
        val url = if (youtube) "https://www.youtube.com/results?search_query=$q" else "https://www.google.com/search?q=$q"
        val ok = startIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        val where = if (youtube) "YouTube" else "Google"
        return Result(true, ok, if (ok) t("Searching $where for ${cmd.query}.", "正在 $where 上搜索 ${cmd.query}。") else t("I couldn't start the search.", "我无法开始搜索。"))
    }

    private fun openSettings(cmd: FastCommand.OpenSettings): Result {
        val action = when (cmd.page) {
            "wifi" -> AndroidSettings.ACTION_WIFI_SETTINGS
            "bluetooth" -> AndroidSettings.ACTION_BLUETOOTH_SETTINGS
            "battery" -> AndroidSettings.ACTION_BATTERY_SAVER_SETTINGS
            "display" -> AndroidSettings.ACTION_DISPLAY_SETTINGS
            "sound" -> AndroidSettings.ACTION_SOUND_SETTINGS
            "location" -> AndroidSettings.ACTION_LOCATION_SOURCE_SETTINGS
            "airplane" -> AndroidSettings.ACTION_AIRPLANE_MODE_SETTINGS
            "hotspot", "data" -> AndroidSettings.ACTION_WIRELESS_SETTINGS
            "apps" -> AndroidSettings.ACTION_APPLICATION_SETTINGS
            "storage" -> AndroidSettings.ACTION_INTERNAL_STORAGE_SETTINGS
            "accessibility" -> AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS
            "developer" -> AndroidSettings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            "date" -> AndroidSettings.ACTION_DATE_SETTINGS
            "language" -> AndroidSettings.ACTION_LOCALE_SETTINGS
            "notification" -> "android.settings.ALL_APPS_NOTIFICATION_SETTINGS"
            else -> AndroidSettings.ACTION_SETTINGS
        }
        val ok = startIntent(Intent(action)) || startIntent(Intent(AndroidSettings.ACTION_SETTINGS))
        val name = cmd.page.replaceFirstChar { it.uppercase() }
        val zhName = when (cmd.page) {
            "wifi" -> "WLAN"
            "bluetooth" -> "蓝牙"
            "battery" -> "电池"
            "display" -> "显示"
            "sound" -> "声音"
            "location" -> "位置信息"
            "airplane" -> "飞行模式"
            "hotspot", "data" -> "无线和网络"
            "apps" -> "应用"
            "storage" -> "存储"
            "accessibility" -> "无障碍"
            "developer" -> "开发者选项"
            "date" -> "日期与时间"
            "language" -> "语言"
            "notification" -> "通知"
            else -> "设置"
        }
        return when {
            !ok -> Result(true, false, t("I couldn't open settings.", "我无法打开设置。"))
            cmd.toggleRequested -> Result(true, true, t("Android doesn't let apps switch $name directly, so I opened its settings.",
                "Android 不允许应用直接切换${zhName}，所以我打开了它的设置。"))
            else -> Result(true, true, t("Opening $name settings.", "正在打开${zhName}设置。"))
        }
    }

    private fun setAlarm(cmd: FastCommand.SetAlarm): Result {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, cmd.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, cmd.minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val ok = startIntent(intent)
        val h12 = if (cmd.hour % 12 == 0) 12 else cmd.hour % 12
        val label = if (chinese) "%s %d:%02d".format(if (cmd.hour < 12) "上午" else "下午", h12, cmd.minute)
            else "%d:%02d %s".format(Locale.US, h12, cmd.minute, if (cmd.hour < 12) "AM" else "PM")
        return Result(true, ok, if (ok) t("I've asked your clock app to set an alarm for $label.", "我已让时钟应用设置 $label 的闹钟。")
            else t("I couldn't find a clock app to set the alarm.", "我找不到可用来设置闹钟的时钟应用。"))
    }

    private fun setTimer(cmd: FastCommand.SetTimer): Result {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, cmd.seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val ok = startIntent(intent)
        val minutes = cmd.seconds / 60
        val label = if (chinese) when {
            cmd.seconds % 3600 == 0 -> "${cmd.seconds / 3600} 小时"
            minutes > 0 && cmd.seconds % 60 == 0 -> "$minutes 分钟"
            else -> "${cmd.seconds} 秒"
        } else when {
            cmd.seconds % 3600 == 0 -> "${cmd.seconds / 3600} hour"
            minutes > 0 && cmd.seconds % 60 == 0 -> "$minutes minute"
            else -> "${cmd.seconds} second"
        }
        return Result(true, ok, if (ok) t("I've asked your clock app to start a $label timer.", "我已让时钟应用开始计时：$label。")
            else t("I couldn't find a clock app to start the timer.", "我找不到可用来启动计时的时钟应用。"))
    }

    // ---- Actions inside other apps ----

    /**
     * Searches YouTube in the YouTube app, taps the first real video result and checks whether sound starts. It reports
     * what it could confirm: a result picked, and audio playing. YouTube may show an ad first, ask to sign in, or change
     * its screens; in those cases the answer says so instead of claiming playback.
     */
    private fun playYouTube(rawQuery: String, recordStep: (String) -> Unit, canAct: () -> Boolean): Result {
        val query = YouTubeAction.cleanQuery(rawQuery)
        val svc = a11y ?: return Result(true, false, t("Please turn on phone control in the Jarvis app first.", "请先在 Jarvis 应用中开启手机控制。"))
        val installed = installedApps().any { it.packageName == YouTubeAction.packageName }
        if (!installed) {
            val url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(query, "UTF-8")
            val ok = startIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            return Result(true, ok, if (ok) t("YouTube isn't installed, so I searched for $query in the browser. I can't start playback there.",
                "这部手机没有安装 YouTube，所以我在浏览器中搜索了 $query。在浏览器中我无法开始播放。")
                else t("I couldn't open YouTube.", "我无法打开 YouTube。"))
        }
        val search = Intent(Intent.ACTION_SEARCH).setPackage(YouTubeAction.packageName).putExtra(android.app.SearchManager.QUERY, query)
        if (!svc.launch(search)) return Result(true, false, t("I couldn't open YouTube's search.", "我无法打开 YouTube 的搜索。"))
        recordStep("Requested a search in YouTube.")
        if (!svc.waitForForeground(YouTubeAction.packageName, 6_000)) {
            return Result(true, false, t("I asked YouTube to search for $query, but I couldn't confirm that it opened.",
                "我已让 YouTube 搜索 $query，但无法确认它已打开。"))
        }
        recordStep("Opened YouTube.")
        val pick = waitForResult(svc, YouTubeAction, 8_000)
            ?: return Result(true, false, t("YouTube is showing results for $query, but I couldn't pick a video myself. It's on the screen.",
                "YouTube 已显示 $query 的搜索结果，但我无法自己选中视频。结果就在屏幕上。"))
        recordStep("Found a video in the search results.")
        if (!canAct()) return Result(true, false, t("Task stopped.", "任务已停止。"))
        val tapped = svc.tapVideoResult(pick.first, pick.second)
        if (!tapped.startsWith("Tapped")) return Result(true, false, t("I found a video but couldn't tap it.", "我找到了视频，但无法点击它。"))
        val am = app.getSystemService(AudioManager::class.java)
        recordStep("Tapped the video.")
        val title = pick.second
        return if (waitUntil(9_000) { am.isMusicActive }) Result(true, true, t("Playing $title.", "正在播放 $title。"))
        else Result(true, false, t("I opened $title, but I can't confirm that it's playing. It may be loading or showing an ad.",
            "我已打开 $title，但无法确认它是否正在播放。它可能还在加载或正在播放广告。"))
    }

    /** Reads the screen every half second until [action] finds a result to tap. Returns the element id and a title. */
    private fun waitForResult(svc: JarvisAccessibilityService, action: AppAction, timeoutMs: Long): Pair<Int, String>? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val shot = svc.readScreen(150)
            if (shot.foregroundPackage == action.packageName) {
                val items = shot.elements.map { (id, node) ->
                    ScreenItem(id, (node.contentDescription ?: node.text)?.toString().orEmpty(), node.isClickable)
                }
                action.pickResult(items)?.let { return it.id to action.titleOf(it) }
            }
            Thread.sleep(500)
        }
        return null
    }

    // ---- Calling ----

    private fun askForPermissions() {
        startIntent(PermissionActivity.intent(app))
    }

    private fun callContact(name: String, canAct: () -> Boolean, asker: ((String) -> String?)?): Result {
        if (!resolver.hasContactsPermission()) {
            askForPermissions()
            return Result(true, false, t("I need permission to read your contacts before I can call $name. I've opened the permission screen.",
                "我需要读取联系人的权限才能给 $name 打电话。我已打开权限页面。"))
        }
        val match = ContactMatcher.find(name, resolver.contacts())
        val contact: ContactEntry = when {
            match.matches.isEmpty() -> return Result(true, false, t("I couldn't find anyone called $name in your contacts.", "在你的联系人中找不到叫 $name 的人。"))
            match.ambiguous -> {
                val options = match.matches.joinToString(t(" or ", " 还是 ")) { it.name }
                if (asker == null) return Result(true, false, t("$name matches $options. Please say the full name.", "$name 对应多个联系人：$options。请说完整姓名。"))
                val answer = asker(t("Which one: $options?", "是哪一位：$options？"))
                ContactMatcher.pick(answer.orEmpty(), match.matches)
                    ?: return Result(true, false, t("I'm not sure which one you meant, so I haven't called anyone.", "我不确定你指的是哪一位，所以还没有拨打电话。"))
            }
            else -> match.matches.single()
        }
        val number = ContactMatcher.bestNumber(contact) ?: return Result(true, false, t("${contact.name} has no phone number saved.", "${contact.name} 没有保存电话号码。"))

        // A call is never placed on a guess: sound-alike matches are always confirmed, and so is everything else unless
        // the user turned confirmations off. Without a way to ask, the dialer is opened instead of calling.
        val weak = match.how in setOf("fuzzy", "sound", "prefix")
        if (settings.confirmSensitive || weak) {
            if (asker == null) return dialInstead(contact, number)
            val answer = asker(t("Call ${ContactMatcher.describe(contact, number)} at ${number.number}?", "要给 ${contact.name}（${number.number}）打电话吗？"))
            if (!SensitiveActions.isYes(answer)) return Result(true, true, t("Okay, I won't call.", "好的，不拨打。"))
        }
        if (!canAct()) return Result(true, false, t("Task stopped.", "任务已停止。"))
        return placeCall(contact, number)
    }

    private fun uriFor(n: PhoneNumber) = Uri.parse("tel:" + Uri.encode(n.number.filter { it.isDigit() || it == '+' }))

    private fun dialInstead(contact: ContactEntry, number: PhoneNumber): Result {
        val ok = startIntent(Intent(Intent.ACTION_DIAL, uriFor(number)))
        return Result(true, ok, if (ok) t("I opened the dialer with ${contact.name}'s number. Tap call to place it.", "我已打开拨号界面并填好 ${contact.name} 的号码。点击拨打即可。")
            else t("I couldn't open the dialer.", "我无法打开拨号界面。"))
    }

    // CALL_PHONE is checked through ContactResolver.hasCallPermission() just below; lint cannot see through that.
    @SuppressLint("MissingPermission")
    private fun placeCall(contact: ContactEntry, number: PhoneNumber): Result {
        if (!resolver.hasCallPermission()) {
            askForPermissions()
            val r = dialInstead(contact, number)
            return r.copy(message = if (r.success) t("I'm not allowed to place calls yet, so I opened the dialer with ${contact.name}'s number. Tap call.",
                "我还没有拨打电话的权限，所以已打开拨号界面并填好 ${contact.name} 的号码。点击拨打即可。") else r.message)
        }
        if (!startIntent(Intent(Intent.ACTION_CALL, uriFor(number)))) return Result(true, false, t("I couldn't start the call to ${contact.name}.", "我无法拨打 ${contact.name} 的电话。"))
        if (!resolver.hasPhoneStatePermission()) {
            return Result(true, true, t("I've asked Android to call ${contact.name}. I can't confirm that it connected.",
                "我已请 Android 拨打 ${contact.name} 的电话。我无法确认是否已接通。"), irreversible = true)
        }
        return if (waitUntil(7_000) { resolver.inCall() }) Result(true, true, t("Calling ${contact.name}.", "正在拨打 ${contact.name} 的电话。"), irreversible = true)
        else Result(true, false, t("I asked Android to call ${contact.name}, but the call didn't start.", "我已请 Android 拨打 ${contact.name} 的电话，但没有拨出。"), irreversible = true)
    }

    // ---- Things Jarvis can answer itself ----

    private fun ask(kind: QueryKind): Result = when (kind) {
        QueryKind.TIME -> Result(true, true, if (chinese) "现在是 ${SimpleDateFormat("HH:mm", Locale.CHINA).format(Date())}。"
            else "It's ${SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())}.")
        QueryKind.DATE -> Result(true, true, if (chinese) "今天是 ${SimpleDateFormat("yyyy年M月d日 EEEE", Locale.SIMPLIFIED_CHINESE).format(Date())}。"
            else "Today is ${SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())}.")
        QueryKind.BATTERY -> {
            val bm = app.getSystemService(BatteryManager::class.java)
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            Result(true, true, t("Battery is at $level percent${if (bm.isCharging) " and charging" else ""}.",
                "电量 ${level}%${if (bm.isCharging) "，正在充电" else ""}。"))
        }
    }

    private fun setMode(mode: AiMode): Result {
        settings.aiMode = mode
        val msg = when (mode) {
            AiMode.AUTO -> t("Automatic mode. I'll pick the local or cloud model for each request.", "自动模式。我会为每个请求选择本地或云端模型。")
            AiMode.ONLINE -> t("Online mode. I'll prefer your cloud models.", "在线模式。我会优先使用你的云端模型。")
            AiMode.OFFLINE -> t("Offline mode. Only the local model will answer.", "离线模式。只会由本地模型回答。")
        }
        return Result(true, true, msg)
    }

    private fun runtimeControl(action: RuntimeAction): Result {
        val rt = EmbeddedRuntime.get(app)
        if (!rt.isSupported()) return Result(true, false, t("This build doesn't include the on-device model runtime.", "此版本未包含设备端运行环境。"))
        val s = rt.status
        return when (action) {
            RuntimeAction.DOWNLOAD -> when {
                rt.hasModel() -> Result(true, true, t("The on-device model is already installed.", "设备端模型已经安装。"))
                s.phase == EmbeddedRuntime.Phase.DOWNLOADING -> Result(true, true, t("It's already downloading${if (s.percent >= 0) ", ${s.percent} percent done" else ""}.",
                    "它已经在下载${if (s.percent >= 0) "，已完成 ${s.percent}%" else ""}。"))
                else -> {
                    rt.startDownloadIfNeeded(allowMobileData = true) // the user asked for it explicitly
                    Result(true, true, t("Starting the download of the on-device model, about 1 gigabyte. I'll tell you when it's ready.",
                        "开始下载设备端模型，大约 1 GB。准备好后我会告诉你。"))
                }
            }
            RuntimeAction.STATUS -> Result(true, true, when (s.phase) {
                EmbeddedRuntime.Phase.RUNNING -> t("The on-device model is running.", "设备端模型正在运行。")
                EmbeddedRuntime.Phase.STARTING -> t("The on-device model is starting.", "设备端模型正在启动。")
                EmbeddedRuntime.Phase.DOWNLOADING -> t("The on-device model is downloading${if (s.percent >= 0) ", ${s.percent} percent" else ""}.",
                    "设备端模型正在下载${if (s.percent >= 0) "，已完成 ${s.percent}%" else ""}。")
                EmbeddedRuntime.Phase.NO_MODEL -> t("The on-device model isn't downloaded yet. Say download the offline model.", "设备端模型还没有下载。说“下载离线模型”即可下载。")
                EmbeddedRuntime.Phase.FAILED -> t("The on-device model has a problem. ${s.detail}", "设备端模型有问题。${s.detail}")
                EmbeddedRuntime.Phase.STOPPED -> t("The on-device model is installed and will start when needed.", "设备端模型已安装，需要时会启动。")
                EmbeddedRuntime.Phase.NO_BINARY -> t("This build doesn't include the on-device model runtime.", "此版本未包含设备端模型运行环境。")
            })
        }
    }

    private fun setLanguage(lang: String): Result {
        settings.speechLanguage = lang
        return when (lang) {
            "hi" -> Result(true, true, "Okay. I'll listen for Hindi and Hinglish with Google speech recognition, and answer in English.")
            "zh" -> Result(true, true, "好的，我现在用简体中文听和说。")
            else -> Result(true, true, "Okay. English with offline recognition.")
        }
    }

    // ---- Memory ----

    /** Carries out a memory request. Only called for sentences the user spoke. */
    fun handleMemory(intent: MemoryIntent): Result {
        val store = memory() ?: return Result(true, false, t("My memory isn't available right now.", "我的记忆功能现在不可用。"))
        val refusal = t(SensitiveFilter.REFUSAL, "这个内容看起来像密码或私人号码，我不会保存。")
        return when (intent) {
            is MemoryIntent.TeachApp -> teach(store, intent)
            is MemoryIntent.TeachPhrase -> {
                if (SensitiveFilter.isSensitive(intent.phrase) || SensitiveFilter.isSensitive(intent.meaning)) Result(true, false, refusal)
                else {
                    store.addPhraseCorrection(intent.phrase, intent.meaning)
                    Result(true, true, t("Got it. When I hear \"${intent.phrase}\", I'll understand \"${intent.meaning}\".",
                        "明白了。以后听到“${intent.phrase}”，我会理解为“${intent.meaning}”。"))
                }
            }
            is MemoryIntent.Remember -> {
                if (SensitiveFilter.isSensitive(intent.text)) return Result(true, false, refusal)
                val id = store.addFact(intent.text, intent.style)
                if (id >= 0) Result(true, true, t(if (intent.style) "Okay, I'll keep that in mind." else "Okay, I'll remember that.", "好的，我会记住。"))
                else Result(true, false, t("I couldn't save that.", "我无法保存这个内容。"))
            }
            is MemoryIntent.Forget -> {
                val n = store.forget(intent.what)
                if (n > 0) Result(true, true, t("Okay, I forgot $n ${if (n == 1) "thing" else "things"}.", "好的，我忘记了 $n 件事。"))
                else Result(true, true, t("I don't have anything saved about that.", "我没有保存过相关内容。"))
            }
            MemoryIntent.ListAll -> {
                val items = store.all()
                if (items.isEmpty()) Result(true, true, t("I haven't saved anything yet.", "我还没有保存任何内容。"))
                else Result(true, true, t("I remember ${items.size} ${if (items.size == 1) "thing" else "things"}. " +
                    "The latest: ${items.take(3).joinToString("; ") { it.title }}. Open Memories in Jarvis to see or change them.",
                    "我记得 ${items.size} 件事。最近的：${items.take(3).joinToString("；") { it.title }}。在 Jarvis 中打开“记忆”即可查看或修改。"))
            }
        }
    }

    private fun teach(store: MemoryStore, t: MemoryIntent.TeachApp): Result {
        val apps = installedApps()
        val target = AppMatcher.match(t.target, apps)
        val entry = target.app
        if (entry == null) {
            return if (target.ambiguous.isNotEmpty()) {
                Result(true, false, t("${t.target} matches ${target.ambiguous.joinToString(" and ") { it.label }}. Please say the full app name.",
                    "${t.target} 匹配 ${target.ambiguous.joinToString(" 和 ") { it.label }}。请说完整的应用名称。"))
            } else {
                Result(true, false, t("I couldn't find an app called ${t.target}, so I didn't save that.", "我找不到名为 ${t.target} 的应用，所以没有保存。"))
            }
        }
        val already = AppMatcher.match(t.phrase, apps) { runCatching { store.appAlias(it) }.getOrNull() }.app
        if (already?.packageName == entry.packageName) {
            return Result(true, true, t("I already understand \"${t.phrase}\" as ${entry.label}.", "我已经知道“${t.phrase}”是指 ${entry.label}。"))
        }
        store.addAlias(t.phrase, entry.packageName, entry.label)
        return Result(true, true, t("Got it. When you say \"${t.phrase}\", I'll open ${entry.label}.", "明白了。以后你说“${t.phrase}”，我会打开 ${entry.label}。"))
    }

    /** Saves "[phrase] -> [entry]" after the user repeated a failed command with the right name. */
    fun learnAlias(phrase: String, entry: AppEntry) {
        runCatching { memory()?.addAlias(phrase, entry.packageName, entry.label) }
    }

    // ---- helpers ----

    private fun startIntent(intent: Intent): Boolean {
        a11y?.let { return it.launch(intent) }
        return try {
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    companion object {
        private const val TAG = "FastAction"
        private const val APP_CACHE_MS = 30_000L
        private const val FOREGROUND_WAIT_MS = 3_000L
    }
}
