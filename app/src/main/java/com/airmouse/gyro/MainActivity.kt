package com.airmouse.gyro

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.app.Dialog
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.ListPopupWindow
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity(), HidInput.Listener, NetInput.Listener {

    companion object {
        private const val REQ_BT = 1001
        private const val REQ_AUDIO = 1002
        private const val KEY_UI_ENABLED = "uiEnabled"
        private const val KEY_UI_GYRO = "uiGyro"
        private const val KEY_UI_GYRO_SUSPENDED = "uiGyroSuspended"

        /** 陀螺仪按钮的三态 */
        const val GYRO_OFF = 0      // 不动光标（触摸板仍可用）
        const val GYRO_RATE = 1     // 相对：手腕角速度积分
        const val GYRO_RAY = 2      // 绝对：手机当激光笔指向屏幕
    }

    // 状态点的颜色：走资源，深浅色各一套（原来写死 ARGB，浅色下会看不清）
    private val COLOR_OK get() = ContextCompat.getColor(this, R.color.ok)
    private val COLOR_WARN get() = ContextCompat.getColor(this, R.color.danger)
    private val COLOR_MID get() = ContextCompat.getColor(this, R.color.accent)
    private val COLOR_IDLE get() = ContextCompat.getColor(this, R.color.text_dim)

    private val main = Handler(Looper.getMainLooper())

    private lateinit var prefs: Prefs
    private lateinit var hid: HidInput
    private lateinit var net: NetInput
    private lateinit var gyro: GyroEngine
    private lateinit var ray: RayEngine

    /** 陀螺仪按钮的三种状态 */
    private var gyroMode = GYRO_OFF
    // 重建前最后一次的非关模式：onPause 会把 gyroMode 清零，保存状态时得靠它兜底
    private var lastNonOffGyro = GYRO_OFF
    // 横屏期间被「临时收起来」的模式：转回竖屏时用它恢复
    private var gyroSuspendedByLandscape = GYRO_OFF
    // onPause 会把陀螺仪停掉，停之前先留个快照给 onSaveInstanceState（它比 onPause 晚）
    private var gyroModeAtPause = GYRO_OFF

    /**
     * 总开关：false = 完全不接管电脑（蓝牙断开、网络停止、输入丢弃）。
     * 每次打开 App 默认是 false —— 免得随手开着就去用真鼠标，两个指针互相抢。
     */
    private var enabled = false

    private var mode = Prefs.MODE_BT
    private val sink: InputSink get() = if (mode == Prefs.MODE_BT) hid else net

    private lateinit var statusDot: View
    private lateinit var statusBox: View
    private var netState = NetInput.State.IDLE
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var btnModeMenu: MaterialButton
    private lateinit var btnGyroMenu: MaterialButton
    private lateinit var switchEnable: SwitchCompat
    private lateinit var btnCalib: TextView
    private lateinit var touchpadFrame: View
    private lateinit var rowButtons: View
    private lateinit var rowSens: View
    private lateinit var touchpad: TouchpadView
    private lateinit var scrollStrip: ScrollStrip
    private lateinit var keyboard: KeyboardPanelView
    private lateinit var kbScrim: View
    /** 关总开关时记下当时开着的陀螺仪模式，等下次连上电脑再恢复；用户在菜单里手动改过就作废 */
    private var gyroRestorePending = GYRO_OFF

    /** 「两端协议不配套」只弹一次，免得每次重连都来一遍 */
    private var protoWarned = false
    private lateinit var seekSens: SeekBar
    private lateinit var tvSens: TextView
    private lateinit var hintText: TextView

    // 手柄模式：盖在最上面的那一层（自己画的手柄 + 右上角退出）
    private lateinit var padLayer: android.widget.FrameLayout
    private lateinit var padView: GamepadView
    private lateinit var padExit: View
    private lateinit var padEdit: android.widget.ImageView
    private lateinit var padReset: View
    private lateinit var padMenuToggle: android.widget.ImageView
    private lateinit var padMenuPanel: android.widget.LinearLayout
    private lateinit var padSizeBar: View
    private lateinit var padSizeSeek: SeekBar
    private lateinit var padSizeLabel: android.widget.TextView
    private var syncingSize = false

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppearance()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        applyWindowInsets()

        prefs = Prefs(this)
        mode = prefs.mode
        Diag.logEnv(this, versionLabelFull())

        statusDot = findViewById(R.id.statusDot)
        statusBox = findViewById(R.id.statusBox)
        statusTitle = findViewById(R.id.statusTitle)
        statusSub = findViewById(R.id.statusSub)
        btnModeMenu = findViewById(R.id.btnModeMenu)
        btnGyroMenu = findViewById(R.id.btnGyroMenu)
        switchEnable = findViewById(R.id.switchEnable)
        btnCalib = findViewById(R.id.btnCalib)
        touchpadFrame = findViewById(R.id.touchpadFrame)
        rowButtons = findViewById(R.id.rowButtons)
        rowSens = findViewById(R.id.rowSens)
        touchpad = findViewById(R.id.touchpad)
        scrollStrip = findViewById(R.id.scrollStrip)
        keyboard = findViewById(R.id.keyboard)
        seekSens = findViewById(R.id.seekSens)
        tvSens = findViewById(R.id.tvSens)
        hintText = findViewById(R.id.hint)
        padLayer = findViewById(R.id.padLayer)
        padView = findViewById(R.id.padView)
        padExit = findViewById(R.id.padExit)

        // 手柄层的每一次状态变化都整帧发出去（GamepadView 已经做过去重，只在不重复变化时回调）
        padView.listener = GamepadView.Listener { buttons, lx, ly, rx, ry, lt, rt ->
            if (enabled && mode == Prefs.MODE_PAD) {
                net.sendPad(buttons, lx, ly, rx, ry, lt, rt)
                if (padView.debugEmit) Diag.log("PAD", "listener 发出 lx=$lx ly=$ly")
            } else if (padView.debugEmit) {
                Diag.warn("PAD", "listener 被拦下：enabled=$enabled mode=$mode")
            }
        }
        padView.onStickClick = { main.post { pulseVibe() } }
        padView.onButtonPress = { main.post { pulseVibe() } }
        padView.onAnyTouch = { main.post { collapsePadMenu() } }
        padView.setClickDelay(prefs.padClickMs)
        padExit.setOnClickListener {
            collapsePadMenu()
            Diag.log("PAD", "点到「退出」")
            exitPadMode()
        }

        // 布局：进入编辑态以后可以拖动摆放；点中某个按键，底部出现滑条调大小；存进 Prefs 下次直接用
        padEdit = findViewById(R.id.padEdit)
        padReset = findViewById(R.id.padReset)
        padSizeBar = findViewById(R.id.padSizeBar)
        padSizeSeek = findViewById(R.id.padSizeSeek)
        padSizeLabel = findViewById(R.id.padSizeLabel)
        padView.importLayout(prefs.padLayout)
        padView.onLayoutChanged = { s -> prefs.padLayout = s }
        padEdit.setOnClickListener {
            collapsePadMenu()
            setPadEditMode(!padView.editMode)
        }
        // 顶部胶囊：平时只露一个「⋯」，点一下才展开 布局 / 设置 / 退出
        padMenuPanel = findViewById(R.id.padMenuPanel)
        padMenuToggle = findViewById(R.id.padMenuToggle)
        padMenuToggle.setOnClickListener { togglePadMenu(padMenuPanel.visibility != View.VISIBLE) }
        findViewById<View>(R.id.padSettings).setOnClickListener {
            collapsePadMenu()
            if (padView.editMode) setPadEditMode(false)
            showSettings()
        }
        padReset.setOnClickListener {
            collapsePadMenu()
            padView.resetLayout()
            padSizeBar.visibility = View.GONE
            toast("已恢复默认布局")
        }
        // 调试用：--ez padmenu true 直接把顶部胶囊展开（HyperOS 拦注入点击）
        if (intent?.getBooleanExtra("padmenu", false) == true) {
            main.postDelayed({ togglePadMenu(true) }, 1500)
        }

        // 点中某个控件 → 显示滑条并把当前倍数摆上去；点空白 → 收起来
        padView.onSelectionChanged = { scale ->
            main.post {
                if (scale <= 0f) {
                    padSizeBar.visibility = View.GONE
                } else {
                    // 现读一次倍数：这个 post 是异步的，排队期间用户可能已经把滑条拖走了
                    val s = padView.selectedScale()
                    padSizeBar.visibility = View.VISIBLE
                    syncingSize = true
                    padSizeSeek.progress = scaleToProgress(s)
                    padSizeLabel.text = "大小 " + fmtScale(s)
                    syncingSize = false
                }
            }
        }
        padSizeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                // 只有用户自己拖才算：回填进度时也会进这里，不挡住会把自己越拖越大
                if (!fromUser || syncingSize) return
                val s = progressToScale(progress)
                padView.setSelectedScale(s)
                padSizeLabel.text = "大小 " + fmtScale(s)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}

            override fun onStopTrackingTouch(sb: SeekBar?) {
                prefs.padLayout = padView.exportLayout()
            }
        })

        hid = HidInput(this)
        hid.listener = this
        net = NetInput()
        net.listener = this
        net.host = prefs.host
        net.port = prefs.port
        try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            net.appVersion = pi.versionName ?: ""
            net.appCode = pi.longVersionCode
        } catch (_: Exception) {
        }
        // 电脑端连上后会报自己的版本和协议号：协议对不上就提醒一次，
        // 避免「两端都以为在正常工作、其实指令对不上」的静默失败。
        net.onServerInfo = { server, proto ->
            main.post {
                if (proto != NetInput.PROTO && !protoWarned) {
                    protoWarned = true
                    showSheet(
                        "两端版本不配套",
                        "手机端协议 ${NetInput.PROTO}，电脑端（$server）协议 $proto。\n" +
                            "请把手机 App 和电脑端安装包都更新到最新版本，否则部分操作会没反应。",
                        ok = "知道了",
                        cancel = null
                    )
                }
            }
        }

        // 手柄震动：电脑端读到虚拟手柄的震动包之后转下来，这里震一下手机，手柄层也跟着亮一下
        net.onVibration = { large, small ->
            main.post {
                vibratePad(large, small)
                padView.pulse()
            }
        }

        // 音频通道的状态只进诊断日志：它是后台线程回调，不往界面上弹，免得刷屏打扰
        AudioLink.onState = { what, text -> Diag.log("AUDIO", what + " " + text) }

        gyro = GyroEngine(this)
        gyro.listener = object : GyroEngine.Listener {
            override fun onMove(dx: Int, dy: Int) {
                sink.mouseMove(dx, dy)
            }
        }

        ray = RayEngine(this)
        ray.listener = object : RayEngine.Listener {
            override fun onPoint(u: Float, v: Float) {
                sink.pointerAbs(u, v)
            }
        }
        ray.debugLogging = intent?.getBooleanExtra("raylog", false) == true

        bindUi()
        paintGyroMenu()
        requestBluetoothPermissions()
        applyMode()
        applyDebugConfig(intent)
        // 调试用：--ez padtest true 免手点跑一遍手柄报文（HyperOS 拦 adb 注入点击，靠它验链路）
        // 顺序：按 A → A 不放 + 左摇杆右上 + 左扳机踩一半 → 全部松手
        if (intent?.getBooleanExtra("padtest", false) == true) {
            main.postDelayed({
                net.sendPad(GamepadView.BTN_A, 0, 0, 0, 0, 0, 0)
                main.postDelayed({
                    net.sendPad(GamepadView.BTN_A, 20000, -10000, 0, 0, 180, 0)
                }, 700)
                main.postDelayed({ net.sendPad(0, 0, 0, 0, 0, 0, 0) }, 1500)
            }, 3000)
        }
        checkUpdateOnLaunch()

        // 调试用：--ez padsim true 用合成 MotionEvent 走一遍「左摇杆跟手」：
        // 在摇杆位置按下 → 一路往左上拖到远超半径 → 停一会儿（留时间截图/读 xslots）→ 松手。
        // HyperOS 拦 adb 注入触摸，只能靠应用内自己派事件来验这段逻辑。
        if (intent?.getBooleanExtra("padsim", false) == true) {
            main.postDelayed({ simulateStickDrag() }, 2500)
        }
        // 调试用：--ez padsim2 true 合成一次「右半屏触摸板」滑动，验这块区域真的吃得住
        if (intent?.getBooleanExtra("padsim2", false) == true) {
            main.postDelayed({ simulatePadDrag() }, 2500)
        }
        // 调试用：--ez dpadsim true 按住十字键的右臂，验整块十字的命中判定和高亮
        if (intent?.getBooleanExtra("dpadsim", false) == true) {
            main.postDelayed({ simulateDpadRight() }, 2500)
        }
        // 调试用：--ei appearance 0|1|2 直接定外观（0 跟随系统 / 1 浅色 / 2 深色），
        // 用来验手柄层的浅色配色
        val dbgApp = intent?.getIntExtra("appearance", -1) ?: -1
        if (dbgApp in 0..2) prefs.appearance = dbgApp

        // 调试用：--ei clickms 300 / --ei vibems 150 直接改这两个参数（省得点设置）
        val dbgClick = intent?.getIntExtra("clickms", 0) ?: 0
        if (dbgClick > 0) { prefs.padClickMs = dbgClick; padView.setClickDelay(dbgClick) }
        val dbgVibe = intent?.getIntExtra("vibems", 0) ?: 0
        if (dbgVibe > 0) prefs.padHapticMs = dbgVibe
        val dbgStrength = intent?.getIntExtra("strength", 0) ?: 0
        if (dbgStrength > 0) prefs.padVibeStrength = dbgStrength.coerceIn(1, 255)
        // 调试用：--ez doreset true 跑一遍「全部重置」，省得手点
        if (intent?.getBooleanExtra("doreset", false) == true) main.postDelayed({ doReset() }, 1200)
        // 调试用：--ez vibepreview true 用当前参数震一下（等同设置里换档）
        if (intent?.getBooleanExtra("vibepreview", false) == true) main.postDelayed({ pulseVibe() }, 2500)

        // 调试用：--ez clicksim true 按住左摇杆不动，验「500ms 不动 = L3」这条路；
        // --es clicksim R 按右半屏（验 R3）
        val clickStr = intent?.getStringExtra("clicksim")
        val clickFlag = intent?.getBooleanExtra("clicksim", false) == true
        if (clickFlag || clickStr != null) {
            main.postDelayed({ simulateStickHold(right = clickStr.equals("R", true)) }, 2500)
        }
        // 调试用：--ez dumplayout true 把当前手柄布局打到 logcat（用来把手上调好的布局固化成默认值）
        if (intent?.getBooleanExtra("dumplayout", false) == true) {
            main.postDelayed({
                Diag.log("PAD", "layout=" + padView.exportLayout())
                Diag.log("PAD", "layoutview w=" + padView.width + " h=" + padView.height)
            }, 2400)
        }
        // 调试用：--ez gridsim true 进编辑态后把 A 键拖一段，验吸附是否真的落在网格交叉点
        if (intent?.getBooleanExtra("gridsim", false) == true) {
            main.postDelayed({ simulateGridDrag() }, 1800)
        }
        // 调试用：--es trigsim LT|RT 按住对应扳机，验这条通路（含视觉填充）
        intent?.getStringExtra("trigsim")?.let { label ->
            main.postDelayed({ simulateTrigger(label) }, 2500)
        }

        // 调试用：--ez layoutedit true 直接进布局编辑态（HyperOS 点不了「布局」按钮，靠它看效果）
        if (intent?.getBooleanExtra("layoutedit", false) == true) {
            main.postDelayed({ if (mode == Prefs.MODE_PAD) setPadEditMode(true) }, 900)
        }
        // 调试用：--ez layoutreset true 清掉自定义布局，回到出厂位置
        if (intent?.getBooleanExtra("layoutreset", false) == true) {
            main.postDelayed({ padView.resetLayout() }, 900)
        }
        // 调试用：--es layoutpick A [--ez layoutgrow true] 模拟「点中 A 键」并把滑条拖到 1.6×，
        // 用来验证滑条那条链路（HyperOS 拦 adb 注入点击，点不了真控件）
        val pickKey = intent?.getStringExtra("layoutpick")
        if (!pickKey.isNullOrEmpty()) {
            main.postDelayed({
                if (mode == Prefs.MODE_PAD) {
                    setPadEditMode(true)
                    padView.selectForEdit(pickKey)
                    if (intent.getBooleanExtra("layoutgrow", false)) {
                        padView.setSelectedScale(1.6f)
                        padSizeSeek.progress = scaleToProgress(1.6f)
                        padSizeLabel.text = "大小 " + fmtScale(1.6f)
                        prefs.padLayout = padView.exportLayout()
                    }
                }
            }, 1200)
        }

        // 调试用：--ez layouttest true 走一遍「导出 → 改 → 导入 → 再导出 → 存盘」，
        // 验证布局存档这条链路（左摇杆右移 6%、A 键放大 1.3 倍），结果打到 logcat
        if (intent?.getBooleanExtra("layouttest", false) == true) {
            main.postDelayed({
                val t = padView.exportLayout().split(';').joinToString(";") { part ->
                    val i = part.indexOf(':')
                    if (i <= 0) part else {
                        val key = part.substring(0, i)
                        val n = part.substring(i + 1).split(',').map { it.toFloat() }.toMutableList()
                        when (key) {
                            "LS" -> n[0] += 0.06f
                            "A" -> { n[2] *= 1.3f; n[3] *= 1.3f }
                        }
                        key + ":" + n.joinToString(",")
                    }
                }
                padView.importLayout(t)
                prefs.padLayout = padView.exportLayout()
                android.util.Log.i("AirMousePad", "layout=" + padView.exportLayout())
            }, 900)
        }

        // 调试用：adb 里 am start ... --ez gyro true --ez gyrolog true 可免点击开启陀螺仪并打点
        gyro.debugLogging = intent?.getBooleanExtra("gyrolog", false) == true
        if (intent?.getBooleanExtra("gyro", false) == true) {
            main.postDelayed({ if (gyroMode == GYRO_OFF) setGyroMode(GYRO_RATE) }, 400)
        }
        // 调试用：--ei gyromode 2 直接进射线模式（0 关 / 1 相对 / 2 射线）
        val gmExtra = intent?.getIntExtra("gyromode", -1) ?: -1
        if (gmExtra in 0..2) main.postDelayed({ setGyroMode(gmExtra) }, 400)
        applyCornerExtras(intent)
        // 调试用：--ez autotext true --es imetext "文字" 直接走一遍「输入法→电脑」的链路
        val autoText = intent?.getStringExtra("imetext")
        if (intent?.getBooleanExtra("autotext", false) == true && !autoText.isNullOrEmpty()) {
            main.postDelayed({ sendComposedText(autoText) }, 1200)
        }
        // 调试用：--ez keyboard true 直接展开键盘面板；--ez imemode true 直接切到输入法页
        if (intent?.getBooleanExtra("keyboard", false) == true) {
            val iem = intent?.getBooleanExtra("imemode", false) == true
            main.postDelayed({
                if (iem) keyboard.imeMode = true
                showKeyboardPanel()
                updateGyroForKeyboard(true)
            }, 500)
        }
        // 调试用：--ez imedlg true 直接弹出输入法对话框
        if (intent?.getBooleanExtra("imedlg", false) == true) {
            main.postDelayed({ showImeDialog() }, 900)
        }
        // 调试用：--ez diag true 直接打开诊断日志抽屉
        // 调试用：--ez reset true 直接执行一次「全部重置」（不弹确认框）
        if (intent?.getBooleanExtra("reset", false) == true) {
            main.postDelayed({ doReset() }, 900)
        }
        if (intent?.getBooleanExtra("updatecheck", false) == true) {
            main.postDelayed({ showSettings(); main.postDelayed({ checkUpdateForDebug() }, 700) }, 500)
        }
        // 调试用：--ez apkdl true 直接走一遍「应用内下载 → 安装器」（不发版也能测下载面板）
        if (intent?.getBooleanExtra("apkdl", false) == true) {
            val u = intent?.getStringExtra("apkurl")
                ?: "https://cdn.jsdelivr.net/gh/Tang-Yongqiang/AirMouse@main/releases/v2.33/AirMouse-2.33.apk"
            val vm = intent?.getStringExtra("apkver") ?: "2.34-测试"
            main.postDelayed({
                startApkDownload(Updater.Info(9999, vm, u, null, null))
            }, 900)
        }
        // 调试用：--ez apkinstall true 直接拿已下载的 APK 走一遍「拉起系统安装器」
        if (intent?.getBooleanExtra("apkinstall", false) == true) {
            main.postDelayed({
                val f = Downloader.latestApk(this)
                if (f == null) toast("还没有下载好的 APK") else {
                    toast("尝试安装 " + f.name)
                    Updater.installApk(this, f)?.let { why -> toast("打不开安装器：" + why) }
                }
            }, 900)
        }
        if (intent?.getBooleanExtra("settings", false) == true) {
            main.postDelayed({ showSettings() }, 600)
        }
        if (intent?.getBooleanExtra("diag", false) == true) {
            main.postDelayed({ showDiag() }, 900)
        }
        // 调试用：--ez diagsave true 直接把日志存到「下载」（验证写入权限/路径）
        if (intent?.getBooleanExtra("diagsave", false) == true) {
            main.postDelayed({ toast(Diag.saveToDownloads(this, Diag.dump())) }, 1200)
        }
        // 调试用：--ei flushms 16 改蓝牙报告的发送间隔（默认 8ms≈125Hz），验证链路能承载多少 Hz
        val flushMs = intent?.getIntExtra("flushms", 0) ?: 0
        if (flushMs > 0) {
            HidInput.flushMs = flushMs.toLong()
            Log.i("AirMouse", "flushMs -> $flushMs")
        }
        // 调试用：--ez autodrag true 让 App 自己按 120Hz 喂合成位移（画小圈，净位移为零），
        // 这样不用手指也能测「手机 → 电脑」这条链路到底跟不跟手。
        if (intent?.getBooleanExtra("autodrag", false) == true) {
            val dragMs = intent?.getIntExtra("dragms", 3000) ?: 3000
            val startDelay = intent?.getIntExtra("dragdelay", 2000) ?: 2000
            main.postDelayed({ startSyntheticDrag(dragMs) }, startDelay.toLong())
        }
        // 调试用：--ez enable true 直接打开总开关（省得手指点；MIUI 上 adb input 会被丢掉）
        if (intent?.getBooleanExtra("enable", false) == true) {
            main.postDelayed({ setEnabled(true, false) }, 300)
        }
        // 调试用：--ez retake true 等于「点一下状态栏」——被另一台手机接管后抢回主控权
        // （HyperOS 会拦 adb 注入的点击，所以这条只能靠调试开关走）
        if (intent?.getBooleanExtra("retake", false) == true) {
            main.postDelayed({ net.retryNow() }, 600)
        }
        // 调试用：--ez micprio false 关掉「开麦时暂停电脑声音」，用来回放/测回音
        if (intent?.hasExtra("micprio") == true) {
            val on = intent.getBooleanExtra("micprio", true)
            prefs.audioMicPriority = on
            AudioLink.micPriority = on
            Diag.log("AUDIO", "调试：开麦暂停外放=$on")
        }
        // 调试用：--ez mic true / --ez media true 直接开音频（HyperOS 拦 adb 点击，点不到设置里的行）
        if (intent?.getBooleanExtra("mic", false) == true) {
            main.postDelayed({ toggleMic() }, 1500)
        }
        if (intent?.getBooleanExtra("media", false) == true) {
            main.postDelayed({ toggleMedia() }, 1500)
        }
        // 调试用：--ez padexit true 等于点手柄层右上角的「退出」（点了没反应时用来定位）
        if (intent?.getBooleanExtra("padexit", false) == true) {
            main.postDelayed({ exitPadMode() }, 1500)
        }
        // 调试用：--ez nobtauto true 不做「自动连回上次电脑」，用来观察 HID 就绪但未连接时的界面
        if (intent?.getBooleanExtra("nobtauto", false) == true) {
            autoConnectTried = true
        }
        // 调试用：--ez pick true 直接弹出蓝牙设备列表（MIUI 上 adb input tap 会被丢掉，点不开）
        if (intent?.getBooleanExtra("pick", false) == true) {
            main.postDelayed({ pickDevice() }, 1200)
        }

        // 切主题/横竖屏会重建 Activity：把停用前开着的东西接回来（冷启动 savedInstanceState 为 null，仍是默认停用）
        if (savedInstanceState != null) {
            val wasGyro = savedInstanceState.getInt(KEY_UI_GYRO, GYRO_OFF)
            val wasSuspended = savedInstanceState.getInt(KEY_UI_GYRO_SUSPENDED, GYRO_OFF)
            if (isLandscape()) {
                // 转进横屏：把竖屏里的模式记成「横屏暂存」，横屏期间一律不开
                gyroSuspendedByLandscape = when {
                    wasSuspended != GYRO_OFF -> wasSuspended
                    wasGyro != GYRO_OFF -> wasGyro
                    else -> gyroSuspendedByLandscape
                }
                gyroRestorePending = GYRO_OFF
            } else {
                // 转回竖屏：横屏暂存的模式优先，其次才是重建前那个
                val pending = if (wasSuspended != GYRO_OFF) wasSuspended else wasGyro
                if (wasSuspended != GYRO_OFF) gyroSuspendedByLandscape = GYRO_OFF
                if (pending != GYRO_OFF) gyroRestorePending = pending
            }
            if (savedInstanceState.getBoolean(KEY_UI_ENABLED, false)) {
                setEnabled(true, false)   // announce=false：重建不该再弹「已启用」
            }
        }
        // 横屏只有「关」：进横屏就把陀螺仪收掉（模式已记进 gyroSuspendedByLandscape）
        if (isLandscape()) {
            gyroRestorePending = GYRO_OFF
            if (gyroMode != GYRO_OFF) setGyroMode(GYRO_OFF)
            paintGyroMenu()
        }
    }

    /** 合成一段「向右匀速 200px」的位移喂给输入通道：不碰触摸屏也能量链路。 */
    private fun startSyntheticDrag(durationMs: Int) {
        Log.i("AirMouse", "autodrag start ${durationMs}ms expect=+200px sink=${sink.label} mode=$mode")
        Log.i("AirMouse", "hid before: ${hid.debugState()}")
        val t = Thread {
            val step = 10L
            val gain = 2 // 每 10ms 右移 2px → 共 100 步 200px
            var elapsed = 0L
            while (elapsed < durationMs) {
                sink.mouseMove(gain, 0)
                try {
                    Thread.sleep(step)
                } catch (e: InterruptedException) {
                    break
                }
                elapsed += step
            }
            Log.i("AirMouse", "autodrag done, hid: ${hid.debugState()}")
            hid.debugNudge()
        }
        t.isDaemon = true
        t.start()
    }

    private fun applyWindowInsets() {
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            if (enabled && mode == Prefs.MODE_PAD) {
                // 手柄模式要铺满整块屏：刘海那侧的 inset 也不让，否则边上留一条底色（白边）
                v.setPadding(0, 0, 0, 0)
            } else {
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            }
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun bindUi() {
        btnModeMenu.setOnClickListener { showModeMenu() }
        btnGyroMenu.setOnClickListener { showGyroMenu() }

        // 状态区域点击：失败/异常时重连，否则按模式给出该模式该做的事。
        // 注意：listener 要同时挂到标题/副标题上 —— 有些 ROM 里子 TextView 自己吃掉点击，
        // 只挂在 statusBox 上会出现「点了完全没反应」（实测 ColorOS 就是）。
        val onStatusTap = View.OnClickListener {
            if (enabled && mode != Prefs.MODE_BT && (netState == NetInput.State.FAILED ||
                    netState == NetInput.State.ERROR || netState == NetInput.State.KICKED)) {
                // 被另一台手机接管时，这一下就是「抢回来」：retryNow() 会先清掉被接管标志再重连
                val kicked = netState == NetInput.State.KICKED
                net.retryNow()
                toast(if (kicked) "正在重新接管…" else "正在重新连接…")
                return@OnClickListener
            }
            when (mode) {
                Prefs.MODE_BT -> pickDevice()
                Prefs.MODE_USB -> toast("USB 模式：插上数据线就行；识别不到就检查手机的「USB 调试」是否打开")
                else -> showNetSettings()
            }
        }
        statusBox.setOnClickListener(onStatusTap)
        statusTitle.setOnClickListener(onStatusTap)
        statusSub.setOnClickListener(onStatusTap)
        statusDot.setOnClickListener(onStatusTap)

        switchEnable.setOnCheckedChangeListener { _, checked ->
            if (checked != enabled) setEnabled(checked, true)
        }

        findViewById<MaterialButton>(R.id.btnSettings).setOnClickListener { showSettings() }

        touchpad.listener = object : TouchpadView.Listener {
            override fun onMove(dx: Int, dy: Int) {
                if (!enabled) { nudgeEnableHint(); return }
                sink.mouseMove(dx, dy)
            }

            override fun onButton(button: Int, down: Boolean) {
                if (!enabled) { nudgeEnableHint(); return }
                sink.mouseButton(button, down)
            }

            override fun onWheel(notches: Int) {
                if (!enabled) { nudgeEnableHint(); return }
                sink.wheel(notches)
            }

            override fun onBlockedTouch() = nudgeEnableHint()
        }

        scrollStrip.listener = object : ScrollStrip.Listener {
            override fun onWheel(notches: Int) {
                if (!enabled) { nudgeEnableHint(); return }
                sink.wheel(notches)
            }
        }

        keyboard.listener = object : KeyboardPanelView.Listener {
            override fun onKey(hidKey: Int, mods: Int) {
                if (!enabled) { nudgeEnableHint(); return }
                sink.keyPress(hidKey, mods)
            }

            override fun onImeRequest() = showImeDialog()
            override fun onTypingModeChanged(ime: Boolean) {
                prefs.typingMode = if (ime) Prefs.TYPE_IME else Prefs.TYPE_KEYS
                toast(if (ime) "手机输入法模式：打好再整段发" else "直通键码模式：一个键一个按键")
            }

            override fun onClose() {
                hideKeyboardPanel()
                updateGyroForKeyboard(false)
            }
        }
        // 2.11：默认改成手机输入法。老安装里存的还是「直通键码」，升级后纠正一次就够，之后尊重用户选择
        if (!prefs.imeDefaultApplied) {
            prefs.typingMode = Prefs.TYPE_IME
            prefs.imeDefaultApplied = true
        }
        keyboard.imeMode = prefs.typingMode == Prefs.TYPE_IME
        kbScrim = findViewById(R.id.kbScrim)
        // 点面板以外的暗色区域就收起键盘（直通键码模式尤其需要：那时没有抽屉的遮罩帮忙接这一下）
        kbScrim.setOnClickListener {
            hideKeyboardPanel()
            updateGyroForKeyboard(false)
        }
        findViewById<MaterialButton>(R.id.btnKeyboard).setOnClickListener {
            if (!enabled) { nudgeEnableHint(); return@setOnClickListener }
            if (keyboard.isShown) hideKeyboardPanel() else showKeyboardPanel()
            updateGyroForKeyboard(keyboard.isShown)
            // 默认就是手机输入法：面板一露头就把输入法叫起来，省得再点一次（切到直通键码后不会弹）
            if (keyboard.isShown && keyboard.imeMode) {
                keyboard.postDelayed({ if (keyboard.isShown) showImeDialog() }, 160)
            }
        }

        bindHoldButton(findViewById(R.id.btnLeft), InputSink.BTN_LEFT)
        bindHoldButton(findViewById(R.id.btnRight), InputSink.BTN_RIGHT)
        bindHoldButton(findViewById(R.id.btnMiddle), InputSink.BTN_MIDDLE)

        // 单击 = 立刻对准中心（最常用）；长按 = 打开校准菜单（含两点校准）
        btnCalib.setOnClickListener {
            if (gyroMode == GYRO_RAY) {
                ray.recenter()
                toast("已对准：手机现在指的方向就是屏幕中心（长按「校准」可做两点校准）")
            } else {
                gyro.recalibrate()
                toast("已重新校准，保持手机静止一下")
            }
        }
        btnCalib.setOnLongClickListener {
            if (gyroMode == GYRO_RAY) {
                showRayCalibration()
                true
            } else {
                false
            }
        }

        val p = ((prefs.sensitivity - 0.2f) / 2.3f * 200f).toInt().coerceIn(0, 200)
        seekSens.progress = p
        paintSensLabel()
        seekSens.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val v = sensValue()
                gyro.sensitivity = v
                ray.spanDeg = spanFromSlider()
                paintSensLabel()
                if (fromUser) prefs.sensitivity = v
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // 点「灵敏度」三个字 = 回到默认（1.00× / ±33°），懒得拖动时用
        findViewById<TextView>(R.id.tvSensLabel).setOnClickListener {
            if (!enabled) { nudgeEnableHint(); return@setOnClickListener }
            seekSens.progress = 70
            prefs.sensitivity = sensValue()
            gyro.sensitivity = sensValue()
            ray.spanDeg = spanFromSlider()
            paintSensLabel()
            toast("灵敏度已回到默认")
        }
        // 停用时滑杆是 disabled，摸上去什么都不会发生；靠这一行接住点击给提示
        rowSens.isClickable = true
        rowSens.setOnClickListener { if (!enabled) nudgeEnableHint() }

        applyFlingSetting()
    }

    /** 滚轮惯性档位 → 触摸板的衰减系数（0.92 约等于「拨一下滑 200px」） */
    private fun applyFlingSetting() {
        val level = prefs.flingLevel
        touchpad.flingEnabled = level != Prefs.FLING_OFF
        touchpad.flingDecay = when (level) {
            Prefs.FLING_WEAK -> 0.86f
            Prefs.FLING_STRONG -> 0.95f
            else -> 0.92f
        }
    }

    private fun sensValue(): Float = 0.2f + seekSens.progress / 200f * 2.3f

    /** 射线模式下滑杆换成「半角」：滑得越多，覆盖同样屏幕需要转的角度越小（越灵敏）。 */
    private fun spanFromSlider(): Float = 45f - seekSens.progress / 200f * 35f

    /** 屏幕宽高比（长边/短边），射线模式里用来把水平角度换算成竖直方向的比例 */
    private fun screenAspect(): Float {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.coerceAtLeast(1)
        val h = dm.heightPixels.coerceAtLeast(1)
        return maxOf(w, h).toFloat() / minOf(w, h)
    }

    private fun paintSensLabel() {
        tvSens.text = if (gyroMode == GYRO_RAY) {
            if (ray.cornerCalibrated) "两点 ✓"
            else String.format(java.util.Locale.US, "±%.0f°", spanFromSlider())
        } else {
            String.format(java.util.Locale.US, "%.1fx", sensValue())
        }
    }

    /**
     * 通用底部抽屉弹窗：所有提示 / 表单都走这里，和「设置」「使用说明」同一套外观。
     * content 用来塞输入框、选项列表这类自定义内容；message 是纯文本说明，二选一即可。
     */
    private fun showSheet(
        title: String,
        message: String? = null,
        content: View? = null,
        ok: String = "确定",
        cancel: String? = "取消",
        extra: Pair<String, () -> Unit>? = null,
        onShown: ((BottomSheetDialog) -> Unit)? = null,
        okBefore: (() -> Boolean)? = null,
        onOk: (() -> Unit)? = null
    ): BottomSheetDialog {
        val sheet = BottomSheetDialog(this)
        val v = layoutInflater.inflate(R.layout.sheet_dialog, null)
        v.findViewById<TextView>(R.id.dlgTitle).text = title

        val msgView = v.findViewById<TextView>(R.id.dlgMessage)
        if (message != null) {
            msgView.text = message
            msgView.visibility = View.VISIBLE
        }
        if (content != null) {
            v.findViewById<FrameLayout>(R.id.dlgContent)
                .addView(content, FrameLayout.LayoutParams(-1, -2))
            v.findViewById<View>(R.id.dlgScroll).visibility = View.VISIBLE
        }

        val okBtn = v.findViewById<Button>(R.id.dlgOk)
        okBtn.text = ok
        okBtn.setOnClickListener {
            // okBefore 返回 false 就什么都不做（弹窗不关、也不触发 onOk），用来做「内容为空就别发」这类校验
            if (okBefore != null && !okBefore()) return@setOnClickListener
            sheet.dismiss()
            onOk?.invoke()
        }
        val cancelBtn = v.findViewById<Button>(R.id.dlgCancel)
        if (cancel == null) {
            cancelBtn.visibility = View.GONE
        } else {
            cancelBtn.text = cancel
            cancelBtn.setOnClickListener { sheet.dismiss() }
        }
        val extraBtn = v.findViewById<Button>(R.id.dlgExtra)
        if (extra != null) {
            extraBtn.text = extra.first
            extraBtn.visibility = View.VISIBLE
            extraBtn.setOnClickListener {
                sheet.dismiss()
                extra.second()
            }
        }

        sheet.setContentView(v)
        sheet.setOnShowListener {
            val bottom: View? = sheet.findViewById(com.google.android.material.R.id.design_bottom_sheet)
            if (bottom != null) {
                bottom.setBackgroundColor(Color.TRANSPARENT)
                val beh: BottomSheetBehavior<View> = BottomSheetBehavior.from(bottom)
                beh.state = BottomSheetBehavior.STATE_EXPANDED
                beh.skipCollapsed = true
            }
            onShown?.invoke(sheet)
        }
        sheet.show()
        return sheet
    }

    /** 抽屉里的可点选项行（射线校准、设备列表用它） */
    private fun optionRow(text: String, onClick: () -> Unit): TextView {
        val pad = (14 * resources.displayMetrics.density).toInt()
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 15f
        tv.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        tv.setPadding(pad, pad, pad, pad)
        tv.background = ContextCompat.getDrawable(this, R.drawable.bg_key)
        tv.isClickable = true
        tv.setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.bottomMargin = (6 * resources.displayMetrics.density).toInt()
        tv.layoutParams = lp
        return tv
    }

    /** 射线模式的校准入口：只对中心（快），或左上角+右下角两点校准（准） */
    private fun showRayCalibration() {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        lateinit var sheet: BottomSheetDialog
        fun option(label: String, action: () -> Unit) {
            col.addView(optionRow(label) { sheet.dismiss(); action() })
        }
        option("对准屏幕中心（指到屏幕中间按一下）") {
            ray.recenter()
            paintSensLabel()
            toast("已对准：现在手机前端指的方向就是屏幕中心")
        }
        option(if (ray.cornerCalibrated) "重新两点校准（左上角 + 右下角）" else "两点校准（左上角 + 右下角）") {
            startCornerCalibration()
        }
        if (ray.cornerCalibrated) {
            option("取消两点校准（回到只对中心）") {
                ray.clearCorners()
                paintSensLabel()
                toast("已取消两点校准，回到只对中心")
            }
        }
        sheet = showSheet("射线校准", content = col, ok = "关掉", cancel = null)
    }

    private fun startCornerCalibration() {
        askCorner("第一步：手机顶端指向显示器【左上角】，对准后点「采下左上角」") { tl ->
            askCorner("第二步：手机顶端指向显示器【右下角】，对准后点「采下右下角」") { br ->
                if (ray.applyCorners(tl[0], tl[1], br[0], br[1])) {
                    paintSensLabel()
                    toast("两点校准完成：现在射线指哪，光标就在哪")
                } else {
                    toast("两次指向太接近（手机没真的转过去），再来一次")
                }
            }
        }
    }

    private fun askCorner(message: String, onDone: (FloatArray) -> Unit) {
        showSheet(
            title = "两点校准",
            message = message,
            ok = "采下",
            onOk = {
                val p = ray.peekPoint()
                if (p == null) toast("还没收到姿态数据，等一下再点") else onDone(p)
            }
        )
    }

    private fun bindHoldButton(v: View, button: Int) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    if (enabled) sink.mouseButton(button, true) else nudgeEnableHint()
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    if (enabled) sink.mouseButton(button, false)
                    true
                }

                else -> false
            }
        }
    }

    // ---------------- 模式 ----------------

    private fun applyMode() {

        prefs.mode = mode
        paintModeButtons()
        applyPadUi()
        if (!enabled) {
            // 停用：彻底从电脑那边消失 —— 蓝牙断开连接、网络停掉
            net.stop()
            hid.suspendHost()
            paintEnabledUi()
            return
        }
        if (mode == Prefs.MODE_BT) {
            net.stop()
            hid.start()
            statusTitle.text = "蓝牙 HID"
            // 这里必须写清楚「下一步点哪里」。HID 注册成功的那次回调可能在开关打开之前就发过了，
            // 而 publish() 对「同样的状态+文案」会去重，所以别指望 READY 回调再来改这一行。
            statusSub.text = if (hid.isConnected) {
                "蓝牙 · 已连接"
            } else {
                "点这里选择电脑或配对新设备"
            }
            setDot(COLOR_MID)
        } else if (mode == Prefs.MODE_USB) {
            hid.close()
            net.stop()
            net.usbMode = true
            net.host = "127.0.0.1"
            net.hosts = emptyList()
            net.port = prefs.port
            net.start()
        } else {
            // WiFi 和手柄共用这条链路：手柄只是把界面换成虚拟手柄，传输照旧走局域网
            hid.close()
            net.stop()
            net.usbMode = false
            net.host = prefs.host
            net.hosts = splitHosts(prefs.host)
            net.port = prefs.port
            if (prefs.host.isBlank()) {
                statusTitle.text = if (mode == Prefs.MODE_PAD) "手柄模式" else "WiFi 模式"
                statusSub.text = "还没填电脑 IP，点这里设置"
                setDot(COLOR_WARN)
            } else {
                net.start()
            }
        }
        gyro.sensitivity = sensValue()
        // 音频跟着主链路走：换 IP、换模式、总开关变化都要重新对一遍
        if (Prefs.isNetwork(mode) && enabled) syncAudioLink()
        else {
            if (AudioLink.micRunning) AudioLink.setMic(false, this)
            if (AudioLink.mediaRunning) AudioLink.setMedia(false)
        }
        paintEnabledUi()
    }

    // ------------------------------------------------------------------ 音频
    // 麦克风 / 电脑声音走单独一条连接（端口 +1 = 47778），跟鼠标那条互不影响：
    // 开麦的时候鼠标照常用，掉线也各断各的。只有「已启用 + 网络类模式 + 用户开了开关」
    // 才连，其它情况一律断掉，绝不留后台录音。

    /** 设置抽屉开着的时候用它刷新那两个「开/关」 */
    private var repaintAudioSheet: (() -> Unit)? = null

    /** 用户点麦克风时先要权限，拿到之后回来接着开 */
    private var pendingMicEnable = false

    private fun syncAudioLink() {
        AudioLink.host = net.host
        AudioLink.port = net.port + 1
        AudioLink.micPriority = prefs.audioMicPriority
        val netMode = Prefs.isNetwork(mode)
        val wantMic = enabled && netMode && prefs.audioMic
        val wantMedia = enabled && netMode && prefs.audioMedia
        if (wantMic && !AudioLink.micRunning) {
            if (hasAudioPermission()) AudioLink.setMic(true, this) else requestAudioPermission()
        } else if (!wantMic && AudioLink.micRunning) {
            AudioLink.setMic(false, this)
        }
        if (wantMedia && !AudioLink.mediaRunning) AudioLink.setMedia(true)
        else if (!wantMedia && AudioLink.mediaRunning) AudioLink.setMedia(false)
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestAudioPermission() {
        pendingMicEnable = true
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
    }

    private fun toggleMic() {
        if (prefs.audioMic) {
            prefs.audioMic = false
            AudioLink.setMic(false, this)
            repaintAudioSheet?.invoke()
            toast("麦克风已关")
            return
        }
        if (!Prefs.isNetwork(mode)) {
            toast("麦克风要 WiFi / USB / 手柄模式才能用；蓝牙模式没有这条链路")
            return
        }
        if (!enabled) {
            toast("先把右上角开关打开")
            return
        }
        if (!hasAudioPermission()) {
            requestAudioPermission()
            return
        }
        prefs.audioMic = true
        syncAudioLink()
        repaintAudioSheet?.invoke()
        toast("麦克风已开：电脑里的输入设备选「CABLE Output」")
    }

    private fun toggleMedia() {
        if (prefs.audioMedia) {
            prefs.audioMedia = false
            AudioLink.setMedia(false)
            repaintAudioSheet?.invoke()
            toast("电脑声音已关")
            return
        }
        if (!Prefs.isNetwork(mode)) {
            toast("听电脑声音要 WiFi / USB / 手柄模式")
            return
        }
        if (!enabled) {
            toast("先把右上角开关打开")
            return
        }
        prefs.audioMedia = true
        syncAudioLink()
        repaintAudioSheet?.invoke()
        toast("开始听电脑声音（延迟约 0.1 秒）")
    }

    /**
     * 手柄层的显隐，顺带管横屏。
     *
     * 手柄必须横着玩，所以进手柄模式就把 Activity 锁成横屏、退出时交还给系统 ——
     * 不交还的话用户会卡在横屏里回不去（这个坑其它 App 上很多人都踩过）。
     * 注意这里只改「要不要显示」，真正的连接是 [applyMode] 里走 WiFi 那条分支建的。
     */
    /**
     * 手柄层现在该用浅色还是深色。
     * 跟「外观」保持一致：显式选了浅色/深色就照办，「跟随系统」看当前的夜间模式。
     */
    private fun padIsLight(): Boolean = when (prefs.appearance) {
        Prefs.APPEARANCE_LIGHT -> true
        Prefs.APPEARANCE_DARK -> false
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) !=
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun applyPadUi() {
        val on = enabled && mode == Prefs.MODE_PAD
        padLayer.visibility = if (on) View.VISIBLE else View.GONE
        // 手柄层盖住之后，底下那套鼠标界面就该歇着：一是别透出来看着脏，二是省一次整屏重绘
        findViewById<View>(R.id.content).visibility = if (on) View.GONE else View.VISIBLE

        // 手柄层的配色跟着「外观」走（深色 / 浅色），底色在代码里设，别写死在布局里
        val padLight = padIsLight()
        padView.light = padLight
        val padBg = if (padLight) 0xFFF1F4F8.toInt() else 0xFF12161C.toInt()
        padLayer.setBackgroundColor(padBg)
        // 上面那几个 chip 原来是写死的白字白底，浅色下会糊成一片，跟着一起换
        val chipBg = if (padLight) 0x1A000000 else 0x33FFFFFF
        val chipText = if (padLight) 0xE61A1A1A.toInt() else 0xCCFFFFFF.toInt()
        for (id in intArrayOf(R.id.padEdit, R.id.padExit, R.id.padReset, R.id.padSettings)) {
            val chip = findViewById<android.widget.ImageView>(id)
            chip.setBackgroundColor(chipBg)
            // 图标是白色矢量，浅色下要靠 tint 变深
            chip.setColorFilter(chipText)
        }

        // 手柄模式要真·全屏：隐藏状态栏/导航栏，并让内容铺到刘海下面。
        // 不这么做的话，系统栏和刘海那几条会留着窗口底色 —— 就是看到的白边。
        val ctl = WindowInsetsControllerCompat(window, window.decorView)
        if (on) {
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(padBg))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            ctl.hide(WindowInsetsCompat.Type.systemBars())
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            ctl.show(WindowInsetsCompat.Type.systemBars())
            window.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(ContextCompat.getColor(this, R.color.bg))
            )
        }

        val want = if (on) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (requestedOrientation != want) requestedOrientation = want
        // 让上面那个 inset 监听按新模式重算一遍 padding（进出整屏切换要靠它）
        ViewCompat.requestApplyInsets(findViewById(R.id.root))

        if (!on) {
            // 离开手柄层：把「按住的键」清掉。电脑端是按最后一次状态保持的，
            // 不清的话回到鼠标模式后电脑上会一直按着 A 不放。
            padView.reset()
            // 顺手退出布局编辑态（会回调一次 onLayoutChanged，把当前布局存下来）
            if (padView.editMode) setPadEditMode(false)
            // 顶部胶囊也收回去，下次进来是干净的
            collapsePadMenu()
        }
    }

    /**
     * 电脑端让手柄震一下。游戏给的只有两档强度（大马达/小马达），
     * 合并成一次震动：强度越大，震得越久越重。
     */
    /**
     * 进出「布局」编辑态。编辑态里手柄不再发报文，只负责让你把控件拖到顺手的位置：
     * 单指拖动、双指捏合缩放，点「完成」保存到 Prefs（GamepadView 会回调 onLayoutChanged）。
     */
    /**
     * 顶部胶囊：收起时只露一个「⋯」，点一下向右展开 布局 / 设置 / 退出。
     * 用 scaleX + alpha（pivotX=0 从左边长出来）做展开，不涉及布局重排，代价最小。
     */
    private fun togglePadMenu(open: Boolean) {
        if (!::padMenuPanel.isInitialized) return
        padMenuPanel.animate().cancel()
        padMenuToggle.animate().cancel()
        if (open) {
            padMenuPanel.visibility = View.VISIBLE
            padMenuPanel.pivotX = 0f
            padMenuPanel.alpha = 0f
            padMenuPanel.scaleX = 0.55f
            padMenuPanel.animate().alpha(1f).scaleX(1f).setDuration(180L)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            padMenuToggle.animate().rotation(90f).setDuration(180L).start()
        } else {
            padMenuPanel.animate().alpha(0f).scaleX(0.55f).setDuration(140L)
                .withEndAction { padMenuPanel.visibility = View.GONE }.start()
            padMenuToggle.animate().rotation(0f).setDuration(140L).start()
        }
    }

    private fun collapsePadMenu() {
        if (::padMenuPanel.isInitialized && padMenuPanel.visibility == View.VISIBLE) togglePadMenu(false)
    }

    private fun setPadEditMode(on: Boolean) {
        padView.setEditMode(on)
        padEdit.setImageResource(if (on) R.drawable.ic_pad_done else R.drawable.ic_pad_layout)
        padEdit.contentDescription = if (on) "完成布局" else "编辑布局"
        padReset.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) padSizeBar.visibility = View.GONE
    }

    /**
     * 调试用：合成一套触摸事件，验「左摇杆按哪儿算哪儿 + 推过头中心跟着走」。
     * 先在摇杆位置按下，再往左上拖出约 1.5 个半径，保持几秒（留时间截图 / 读 xslots 看是否拨到底），
     * 最后松手。HyperOS 不让 adb 注入触摸，只能由应用自己派事件。
     */
    private fun simulateStickDrag() {
        if (mode != Prefs.MODE_PAD || padView.width == 0) {
            Diag.warn("PAD", "padsim 跳过：mode=$mode width=" + padView.width)
            return
        }
        val w = padView.width.toFloat()
        val h = padView.height.toFloat()
        // 从摇杆的真实圆心开始（布局被改过、或被上次跟手挪走了都能对上）
        val info = padView.stickCenter().split(",")
        var sx = info.getOrNull(0)?.toFloatOrNull() ?: (w * 0.155f)
        var sy = info.getOrNull(1)?.toFloatOrNull() ?: (h * 0.32f)
        val sr = info.getOrNull(2)?.toFloatOrNull() ?: (h * 0.145f)
        // 那个「圆心」可能正压在十字键之类的按钮上（按钮优先命中），
        // 落到按钮上就换一块左半屏空地，保证测的是摇杆
        if (padView.hitsButton(sx, sy)) { sx = w * 0.42f; sy = h * 0.85f }
        val tx = sx - sr * 1.9f
        val ty = sy - sr * 1.9f
        val downAt = SystemClock.uptimeMillis()

        fun fire(action: Int, x: Float, y: Float, offsetMs: Long): Boolean {
            val ev = MotionEvent.obtain(downAt, downAt + offsetMs, action, x, y, 0)
            val handled = padView.dispatchTouchEvent(ev)
            ev.recycle()
            return handled
        }

        Diag.log("PAD", "padsim 开始：enabled=$enabled mode=$mode 网=" + net.isConnected +
                " listener=" + (padView.listener != null))
        padView.debugEmit = true
        net.debugSend = true
        val ok = fire(MotionEvent.ACTION_DOWN, sx, sy, 0)
        Diag.log("PAD", "padsim DOWN handled=" + ok)
        val steps = 12
        for (i in 1..steps) {
            val f = i / steps.toFloat()
            val delay = (i * 60).toLong()
            main.postDelayed({
                fire(MotionEvent.ACTION_MOVE, sx + (tx - sx) * f, sy + (ty - sy) * f, delay)
            }, delay)
        }
        main.postDelayed({
            Diag.log("PAD", String.format(java.util.Locale.US,
                "padsim 推到底：起点 (%.0f,%.0f) 终点 (%.0f,%.0f)", sx, sy, tx, ty))
        }, 800)
        main.postDelayed({
            fire(MotionEvent.ACTION_UP, tx, ty, 4200)
            padView.debugEmit = false
            net.debugSend = false
            Diag.log("PAD", "padsim 松手")
        }, 4200)
    }

    /**
     * 调试用：编辑态里把 A 键拖一段（偏一点、不落在网格上），松手后打日志 ——
     * 看 A 的中心是不是整数个网格步长，就知吸附有没有生效。
     */
    private fun simulateGridDrag() {
        if (mode != Prefs.MODE_PAD || padView.width == 0) {
            Diag.warn("PAD", "gridsim 跳过：mode=$mode")
            return
        }
        setPadEditMode(true)
        padView.debugEdit = true
        main.postDelayed({
            val info = padView.centerOf("A")
            if (info == "none") { Diag.warn("PAD", "gridsim 找不到 A"); return@postDelayed }
            val parts = info.split(",")
            val cx = parts[0].toFloat()
            val cy = parts[1].toFloat()
            val at = SystemClock.uptimeMillis()

            fun fire(action: Int, x: Float, y: Float, offsetMs: Long) {
                val ev = MotionEvent.obtain(at, at + offsetMs, action, x, y, 0)
                padView.dispatchTouchEvent(ev)
                ev.recycle()
            }

            fire(MotionEvent.ACTION_DOWN, cx, cy, 0)
            fire(MotionEvent.ACTION_MOVE, cx - 97f, cy + 63f, 300)
            fire(MotionEvent.ACTION_UP, cx - 97f, cy + 63f, 600)
            main.postDelayed({
                val step = padView.gridStepForDebug()
                val dump = padView.dumpCenters()
                // 顺手把「谁没落在交叉点上」算出来：坐标除以步长最接近的整数，差值>2px 就算偏
                val off = dump.split(';').mapNotNull { p ->
                    val i = p.indexOf(':')
                    if (i <= 0) return@mapNotNull null
                    val nums = p.substring(i + 1).split(',')
                    val x = nums[0].toFloatOrNull() ?: return@mapNotNull null
                    val y = nums[1].toFloatOrNull() ?: return@mapNotNull null
                    val ex = Math.abs(x - Math.round(x / step) * step)
                    val ey = Math.abs(y - Math.round(y / step) * step)
                    if (ex > 2f || ey > 2f) p.substring(0, i) + "(" + Math.round(ex) + "," + Math.round(ey) + ")" else null
                }
                Diag.log("PAD", "gridsim step=$step 全部=$dump 偏格=" + if (off.isEmpty()) "无" else off.joinToString(" "))
            }, 900)
        }, 900)
    }

    /**
     * 调试用：按住左/右扳机（--es trigsim LT|RT）——
     * 手指落在条的 1/4 高度处（扳机压到 75%），看电脑端 lt/rt 有没有跟着变。
     */
    private fun simulateTrigger(label: String) {
        if (mode != Prefs.MODE_PAD || padView.width == 0) {
            Diag.warn("PAD", "trigsim 跳过：mode=$mode width=" + padView.width)
            return
        }
        val w = padView.width.toFloat()
        val h = padView.height.toFloat()
        val trigW = minOf(w, h) * 0.075f
        val margin = resources.displayMetrics.density * 10f
        val x = if (label == "LT") margin + trigW / 2f else w - margin - trigW / 2f
        val y = h * 0.14f + h * 0.30f * 0.25f
        val at = SystemClock.uptimeMillis()

        fun fire(action: Int, offsetMs: Long) {
            val ev = MotionEvent.obtain(at, at + offsetMs, action, x, y, 0)
            padView.dispatchTouchEvent(ev)
            ev.recycle()
        }

        net.debugSend = true
        fire(MotionEvent.ACTION_DOWN, 0)
        Diag.log("PAD", String.format(java.util.Locale.US, "trigsim 按住 %s (%.0f,%.0f)", label, x, y))
        main.postDelayed({
            fire(MotionEvent.ACTION_UP, 2600)
            net.debugSend = false
            Diag.log("PAD", "trigsim 松手")
        }, 2600)
    }

    /**
     * 调试用：按住十字键的右臂一会儿 —— 4 个方向共用一块十字，命中按「相对中心的主方向」算，
     * 这里验的就是这条判定和那一段高亮。
     */
    private fun simulateDpadRight() {
        if (mode != Prefs.MODE_PAD || padView.width == 0) {
            Diag.warn("PAD", "dpadsim 跳过：mode=$mode width=" + padView.width)
            return
        }
        val w = padView.width.toFloat()
        val h = padView.height.toFloat()
        // 十字键中心在 (0.305w, 0.72h)，一条臂长 = 短边 × 0.062（和 GamepadView 里一致）
        val arm = minOf(w, h) * 0.062f
        val sx = w * 0.305f + arm
        val sy = h * 0.72f
        val at = SystemClock.uptimeMillis()

        fun fire(action: Int, offsetMs: Long) {
            val ev = MotionEvent.obtain(at, at + offsetMs, action, sx, sy, 0)
            padView.dispatchTouchEvent(ev)
            ev.recycle()
        }

        net.debugSend = true
        fire(MotionEvent.ACTION_DOWN, 0)
        Diag.log("PAD", String.format(java.util.Locale.US,
            "dpadsim 按住右臂 (%.0f,%.0f)", sx, sy))
        main.postDelayed({
            fire(MotionEvent.ACTION_UP, 2600)
            net.debugSend = false
            Diag.log("PAD", "dpadsim 松手")
        }, 2600)
    }

    /**
     * 调试用：合成一次「右半屏触摸板」滑动 —— 在板子中间按下、往右拖 1.2 个半径，
     * 看电脑端 rx 有没有变成正数（顺便确认这块大区域确实归触摸板，没被别的控件抢走）。
     */
    /**
     * 调试用：按住左摇杆不动 1.2 秒（--ez clicksim true）——
     * 手柄上没有单独 L3 键，靠「500ms 不动」当按下，这里验电脑端有没有收到 0x0040。
     */
    private fun simulateStickHold(right: Boolean = false) {
        if (mode != Prefs.MODE_PAD || padView.width == 0) {
            Diag.warn("PAD", "clicksim 跳过：mode=$mode width=" + padView.width)
            return
        }
        // 挑半屏一块空地按（摇杆区域就是整半屏，但按钮会先被命中）
        val cx = padView.width * (if (right) 0.90f else 0.42f)
        val cy = padView.height * 0.85f
        val downAt = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downAt, downAt, MotionEvent.ACTION_DOWN, cx, cy, 0)
        padView.dispatchTouchEvent(down)
        down.recycle()
        Diag.log("PAD", String.format(java.util.Locale.US, "clicksim 按住不动 (%.0f,%.0f)", cx, cy))
        main.postDelayed({
            val up = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, cx, cy, 0)
            padView.dispatchTouchEvent(up)
            up.recycle()
            Diag.log("PAD", "clicksim 松手")
        }, 3000)
    }

    private fun simulatePadDrag() {
        if (mode != Prefs.MODE_PAD || padView.width == 0) {
            Diag.warn("PAD", "padsim2 跳过：mode=$mode width=" + padView.width)
            return
        }
        val w = padView.width.toFloat()
        val h = padView.height.toFloat()
        val sx = w * 0.72f
        val sy = h * 0.74f
        val tx = sx + w * 0.10f
        val downAt = SystemClock.uptimeMillis()

        fun fire(action: Int, x: Float, y: Float, offsetMs: Long) {
            val ev = MotionEvent.obtain(downAt, downAt + offsetMs, action, x, y, 0)
            padView.dispatchTouchEvent(ev)
            ev.recycle()
        }

        padView.debugEmit = true
        net.debugSend = true
        fire(MotionEvent.ACTION_DOWN, sx, sy, 0)
        val steps = 8
        for (i in 1..steps) {
            val f = i / steps.toFloat()
            val delay = (i * 60).toLong()
            main.postDelayed({ fire(MotionEvent.ACTION_MOVE, sx + (tx - sx) * f, sy, delay) }, delay)
        }
        main.postDelayed({
            Diag.log("PAD", String.format(java.util.Locale.US,
                "padsim2 推到底：起点 (%.0f,%.0f) 终点 (%.0f,%.0f)", sx, sy, tx, sy))
        }, 700)
        main.postDelayed({
            fire(MotionEvent.ACTION_UP, tx, sy, 3600)
            padView.debugEmit = false
            net.debugSend = false
            Diag.log("PAD", "padsim2 松手")
        }, 3600)
    }

    // 滑条 0..100 ↔ 倍数 0.4..2.5（default = 1.00× 落在 29）
    private fun progressToScale(p: Int): Float =
        GamepadView.MIN_SCALE + p / 100f * (GamepadView.MAX_SCALE - GamepadView.MIN_SCALE)

    private fun scaleToProgress(s: Float): Int =
        ((s - GamepadView.MIN_SCALE) / (GamepadView.MAX_SCALE - GamepadView.MIN_SCALE) * 100f)
            .toInt().coerceIn(0, 100)

    private fun fmtScale(s: Float): String = String.format(java.util.Locale.US, "%.2f×", s)

    private fun vibratePad(large: Int, small: Int) {
        val amp = maxOf(large, small)
        val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        if (v == null) { Diag.log("PAD", "震动：拿不到 Vibrator 服务"); return }
        if (!v.hasVibrator()) { Diag.log("PAD", "震动：这台机器没有马达"); return }
        if (amp <= 0) {
            // 游戏把手柄震动关掉时电脑端会发一帧 0：这时要停，不然一直抖
            v.cancel()
            return
        }
        val ms = 30L + amp * 90L / 255L
        // 设置里的「震动强度」按比例缩放（255 = 原来的力度，不放大）
        val scale = prefs.padVibeStrength / 255f
        val strength = ((60 + amp * 195 / 255) * scale).toInt().coerceIn(1, 255)
        // 游戏是「先把马达设成某个力度、过一会儿再归零」，不是一发一发的点击。
        // 所以这里做成「按这个力度持续抖，直到收到 0」。中间留 60ms 缝，
        // 不然持续不断的震动在某些机型上会糊成一个长震、手感像坏了。
        val pattern = longArrayOf(0L, ms, 60L)
        val amps = intArrayOf(0, strength, 0)
        try {
            // 关键：不能落到「触摸震动」那一档。默认 usage 是 TOUCH，
            // 系统里「触感反馈」一关，这类震动会被静默丢弃（dumpsys 里
            // 记成 ignored_for_settings），表现就是「收到了但没震」。
            v.vibrate(VibrationEffect.createWaveform(pattern, amps, 0), gameAttrs())
        } catch (e: Exception) {
            // 有的机型震动器被系统占用会抛，这里吞掉：震不动不影响玩
            Diag.log("PAD", "震动失败：" + e)
        }
    }

    /** 手柄震动该走的「属性」：按游戏音效那一档算，不受「触摸震动」开关影响 */
    private fun gameAttrs(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_GAME)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /** 「按到了」的一下短震 —— 时长和开关都听设置，游戏震动不受影响 */
    private fun pulseVibe() {
        if (!prefs.padHaptic) return
        val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        if (v == null) { Diag.warn("PAD", "pulseVibe：拿不到 Vibrator"); return }
        if (!v.hasVibrator()) { Diag.warn("PAD", "pulseVibe：这台机器没有马达"); return }
        try {
            // 用 waveform 而不是 createOneShot：这台 HyperOS 上 createOneShot(ms, amp) 会被
            // 振动服务静默丢掉（不抛异常、dumpsys 里连记录都没有），waveform 那条路是好的
            val ms = prefs.padHapticMs.toLong()
            v.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0L, ms), intArrayOf(0, prefs.padVibeStrength), -1),
                gameAttrs()
            )
        } catch (e: Exception) {
            Diag.warn("PAD", "pulseVibe 失败：" + e)
        }
    }

    /**
     * 总开关。关闭时会把蓝牙 HID 连接断开、网络停掉，
     * 电脑上就看不到这只手机鼠标了 —— 不会再和真鼠标抢指针。
     */
    /**
     * 每次打开 App 自检一次更新：有新版本才弹，同一版本只弹一次。
     * 弹过的那版记进 prefs.updateSkipVersion，下次启动不再重复骚扰
     * （用户想手动查还是点设置里的「检查更新」）。
     */
    private fun checkUpdateOnLaunch() {
        main.postDelayed({
            Updater.checkOnLaunch(this) { r ->
                if (isFinishing || isDestroyed) return@checkOnLaunch
                val info = r.info ?: return@checkOnLaunch
                if (info.versionCode.toLong() <= currentVersionCode()) return@checkOnLaunch
                if (info.versionName == prefs.updateSkipVersion) return@checkOnLaunch
                prefs.updateSkipVersion = info.versionName
                Diag.log("UPD", "启动自检发现新版本 " + info.versionName)
                showSheet(
                    "发现新版本 " + info.versionName,
                    buildString {
                        append("你现在是 ").append(versionLabel()).append("\n\n")
                        append(updateNotesText(info))
                    },
                    ok = "去下载",
                    cancel = "以后再说",
                    onOk = { startApkDownload(info) }
                )
            }
        }, 1500)
    }

    /**
     * 更新说明 + （可选）电脑端版本要求。
     *
     * 如果用户当前版本和最新版之间隔了好几版，就把中间每一版的说明**按版本号顺序全部列出来**，
     * 而不是只给最新那一版 —— 用户升级时应该知道这段时间都改了什么。
     * 清单里没有 history（老清单）时退化成只显示最新一版。
     */
    private fun updateNotesText(info: Updater.Info): String {
        val cur = currentVersionCode()
        val newer = info.history
            .filter { it.versionCode > cur && it.notes.isNotBlank() }
            // 越新的版本越靠前（用户要求：先看到最新这一版改了什么）
            .sortedByDescending { it.versionCode }
        val body: String = if (newer.size >= 2) {
            newer.joinToString("\n\n") { v ->
                val name = v.versionName.ifBlank { v.versionCode.toString() }
                name + "\n" + v.notes.trim()
            }
        } else {
            info.notes?.trim().orEmpty()
        }
        val sb = StringBuilder(body)
        info.minServer?.let {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("这一版需要电脑端 ").append(it).append(" 或更高（电脑端可在「检查更新」里升级）")
        }
        // 万一这版没写说明，别弹出一片空白让用户以为坏了
        if (sb.isEmpty()) sb.append("这一版没有写更新说明，直接装就行。")
        return sb.toString()
    }

    /** 键盘面板是浮层：调用方只管说要开还是要关，遮罩和可见性一起管 */
    private fun showKeyboardPanel() {
        kbScrim.visibility = View.VISIBLE
        keyboard.show()
    }

    private fun hideKeyboardPanel() {
        kbScrim.visibility = View.GONE
        keyboard.hide()
    }

    private fun setEnabled(on: Boolean, announce: Boolean) {
        if (enabled == on) return
        enabled = on
        if (!on) {
            touchpad.stopFling()
            if (gyroMode != GYRO_OFF) {
                // 记住「停用前开着哪个」，重新启用并连上后自动恢复（用户抱怨过开关一关一开模式就回「关」）
                gyroRestorePending = gyroMode
                setGyroMode(GYRO_OFF)
            }
            if (keyboard.isShown) {
                hideKeyboardPanel()
                updateGyroForKeyboard(false)
            }
        }
        applyMode()
        if (announce) {
            toast(if (on) "已启用：手机开始控制电脑" else "已停用：电脑鼠标交还给真鼠标")
        }
        Log.i("AirMouse", "enabled -> $on mode=$mode")
        Diag.log("App", (if (on) "已启用" else "已停用") + " · 连接方式=" + modeName(mode))
    }

    private fun paintEnabledUi() {
        val accent = ContextCompat.getColor(this, R.color.accent)
        val accentSoft = ContextCompat.getColor(this, R.color.accent_soft)
        val soft = ContextCompat.getColor(this, R.color.stroke)

        if (switchEnable.isChecked != enabled) switchEnable.isChecked = enabled
        val on = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(accent, ContextCompat.getColor(this, R.color.switch_off))
        )
        val track = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(accentSoft, soft)
        )
        switchEnable.thumbTintList = on
        switchEnable.trackTintList = track

        // 停用时和「控鼠标」有关的东西一起暗下去：触摸板、左右中键+键盘、灵敏度
        val a = if (enabled) 1f else 0.35f
        touchpadFrame.alpha = a
        rowButtons.alpha = a
        rowSens.alpha = a
        touchpad.controlEnabled = enabled
        seekSens.isEnabled = enabled
        if (!enabled) {
            statusTitle.text = "已停用"
            statusSub.text = "打开右上角开关，手机才开始控电脑"
            setDot(COLOR_IDLE)
        }
    }

    /** 停用状态下用户去点触摸板/按键时，给一句提示（4 秒内只提示一次，免得刷屏） */
    private var lastEnableHintAt = 0L
    private fun nudgeEnableHint() {
        val now = SystemClock.uptimeMillis()
        if (now - lastEnableHintAt < 4000) return
        lastEnableHintAt = now
        toast("先把右上角的开关打开，手机才会接管电脑鼠标")
    }

    /** 「已连接 192.168.1.51:47777」→「WiFi · 192.168.1.51:47777」，一眼看出走的哪条链路 */
    private fun decorateSub(prefix: String, message: String): String =
        if (message.startsWith("已连接 ")) "$prefix · " + message.removePrefix("已连接 ") else message

    /**
     * 调试用：`am start ... --ei mode 1 --es host 192.168.1.51 --ei port 47777`
     * 直接把模式/电脑地址写进偏好，省得在手机上点一遍（release 包 run-as 进不去，改不了 xml）。
     */
    private fun applyDebugConfig(i: Intent?) {
        if (i == null) return
        var changed = false
        val h = i.getStringExtra("host")
        if (!h.isNullOrEmpty() && h != prefs.host) {
            prefs.host = h
            changed = true
        }
        val p = i.getIntExtra("port", 0)
        if (p > 0 && p != prefs.port) {
            prefs.port = p
            changed = true
        }
        val m = i.getIntExtra("mode", -1)
        if (m >= 0 && m != mode) {
            mode = m
            changed = true
        }
        if (changed) {
            Log.i("AirMouse", "debug config host=${prefs.host} port=${prefs.port} mode=$mode")
            applyMode()
        }
    }

    private fun paintModeButtons() {
        btnModeMenu.text = modeName(mode) + " ▾"
    }

    private fun modeName(m: Int) = when (m) {
        Prefs.MODE_WIFI -> "WiFi"
        Prefs.MODE_USB -> "USB"
        Prefs.MODE_PAD -> "手柄"
        else -> "蓝牙"
    }

    /** 连接方式下拉：贴着按钮弹出的列表（不是居中弹窗），选中的一行高亮 */
    private fun showModeMenu() {
        // 下拉里只放「模式」。蓝牙的配对/选电脑这类动作挪到状态栏点击里（点左上角那行提示）。
        val names = arrayOf("蓝牙 HID", "WiFi（填电脑 IP）", "USB（插线即用）", "手柄（横屏 · 虚拟 Xbox 手柄）")
        val values = intArrayOf(Prefs.MODE_BT, Prefs.MODE_WIFI, Prefs.MODE_USB, Prefs.MODE_PAD)
        val checked = values.indexOf(mode).coerceAtLeast(0)
        showDropDown(btnModeMenu, names, checked) { which ->
            if (mode != values[which]) {
                mode = values[which]
                // 换通道不带着上一次「恢复陀螺仪」的意图
                gyroRestorePending = GYRO_OFF
                applyMode()
            }
            if (values[which] == Prefs.MODE_WIFI || values[which] == Prefs.MODE_PAD) {
                // 选 WiFi / 手柄就当场把 IP 填了，省得再去设置里找
                if (prefs.host.isBlank()) {
                    main.postDelayed({ showNetSettings() }, 260)
                } else if (values[which] == Prefs.MODE_WIFI) {
                    toast("WiFi：连 " + prefs.host + " · " + prefs.port + "，连不上就点状态栏改")
                } else {
                    toast("手柄：连 " + prefs.host + " · " + prefs.port + "，打开开关后横屏玩")
                }
            }
        }
    }

    /**
     * 贴着 anchor 弹出的下拉列表（ListPopupWindow，不是 AlertDialog）。
     * 宽度跟按钮一致，选中行用 accent 描字 + 淡底 + ✓。
     */
    private fun showDropDown(anchor: View, items: Array<String>, checked: Int, onPick: (Int) -> Unit) {
        val accent = ContextCompat.getColor(this, R.color.accent)
        val primary = ContextCompat.getColor(this, R.color.text_primary)
        val soft = ContextCompat.getColor(this, R.color.accent_soft)
        val padH = (14 * resources.displayMetrics.density).toInt()
        val padV = (11 * resources.displayMetrics.density).toInt()

        val list = ListPopupWindow(this)
        list.anchorView = anchor
        list.isModal = true
        list.setBackgroundDrawable(ContextCompat.getDrawable(this, R.drawable.bg_popup))
        // 至少和按钮一样宽；太长（比如「WiFi（填电脑 IP）」）就撑到 240dp，别把字截成省略号。
        // 但右边靠墙的按钮（陀螺仪那个）得往左挪，否则弹窗会顶出屏幕。
        val density = resources.displayMetrics.density
        val margin = (8 * density).toInt()
        val desired = maxOf(anchor.width, (240 * density).toInt())
        val loc = IntArray(2)
        anchor.getLocationInWindow(loc)
        val screenW = resources.displayMetrics.widthPixels
        var width = desired
        var offset = 0
        val rightSpace = screenW - loc[0] - margin
        if (desired > rightSpace) {
            // 往左挪，让弹窗右边缘和按钮右边缘对齐；最多挪到屏幕左边留 8dp
            width = minOf(desired, maxOf(anchor.width, loc[0] + anchor.width - margin))
            offset = anchor.width - width
        }
        list.width = width
        list.horizontalOffset = offset
        list.height = ListPopupWindow.WRAP_CONTENT
        list.verticalOffset = (4 * density).toInt()
        list.setAdapter(object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val tv = TextView(this@MainActivity)
                tv.text = if (position == checked) "✓  " + items[position] else items[position]
                tv.textSize = 14f
                tv.maxLines = 1
                tv.ellipsize = android.text.TextUtils.TruncateAt.END
                tv.setTextColor(if (position == checked) accent else primary)
                tv.setBackgroundColor(if (position == checked) soft else android.graphics.Color.TRANSPARENT)
                tv.setPadding(padH, padV, padH, padV)
                return tv
            }
        })
        list.setOnItemClickListener { _, _, position, _ ->
            list.dismiss()
            onPick(position)
        }
        list.show()
    }

    // ---------------- 状态回调 ----------------

    override fun onHidState(state: HidInput.State, message: String) {
        runOnUiThread {
            if (mode != Prefs.MODE_BT) return@runOnUiThread
            if (!enabled) return@runOnUiThread
            statusTitle.text = when (state) {
                HidInput.State.CONNECTED -> "已连接"
                HidInput.State.READY -> "蓝牙 HID"
                HidInput.State.REGISTERING -> "正在准备…"
                HidInput.State.UNSUPPORTED -> "不支持 HID"
                HidInput.State.NO_PERMISSION -> "缺少权限"
                HidInput.State.BLUETOOTH_OFF -> "蓝牙未开启"
                HidInput.State.NO_BLUETOOTH -> "没有蓝牙"
                HidInput.State.ERROR -> "出错了"
                else -> "未连接"
            }
            // 蓝牙 HID 就绪但还没连上时，「HID 就绪」这四个字等于什么都没说
            // → 直接告诉用户下一步点哪里：点状态栏能选已配对的电脑，也能配新设备。
            statusSub.text = if (state == HidInput.State.READY) {
                "HID 就绪 · 点这里选择电脑或配对新设备"
            } else decorateSub("蓝牙", message)
            setDot(
                when (state) {
                    HidInput.State.CONNECTED -> COLOR_OK
                    HidInput.State.READY, HidInput.State.REGISTERING -> COLOR_MID
                    HidInput.State.ERROR, HidInput.State.UNSUPPORTED,
                    HidInput.State.NO_PERMISSION, HidInput.State.BLUETOOTH_OFF -> COLOR_WARN
                    else -> COLOR_IDLE
                }
            )
            if (state == HidInput.State.READY && enabled) autoConnectHidHost()
            syncGyroWithLink()
        }
    }

    override fun onNetState(state: NetInput.State, message: String) {
        runOnUiThread {
            netState = state
            if (mode == Prefs.MODE_BT) return@runOnUiThread
            if (!enabled) return@runOnUiThread
            statusTitle.text = when (state) {
                NetInput.State.CONNECTED -> "已连接"
                NetInput.State.CONNECTING ->
                    if (net.failedAttempts > 0 && net.maxAttempts > 0)
                        "正在重连 第 ${net.failedAttempts + 1}/${net.maxAttempts} 次…"
                    else "正在连接…"
                NetInput.State.FAILED -> "连接失败 · 点这里重连"
                NetInput.State.ERROR -> "连接异常 · 点这里重连"
                // 一台电脑只服务一台手机，后连的那台会顶掉先连的。被顶掉的这台停在这里等用户决定：
                // 点一下就去抢回来（另一台会收到同样的 bye，然后安静下来，不会来回抢）
                NetInput.State.KICKED -> "已被另一台手机接管 · 点这里重新接管"
                else -> "网络模式"
            }
            statusSub.text = decorateSub(net.transport, message)
            setDot(
                when (state) {
                    NetInput.State.CONNECTED -> COLOR_OK
                    NetInput.State.CONNECTING -> COLOR_MID
                    NetInput.State.FAILED -> COLOR_WARN
                    NetInput.State.ERROR -> COLOR_WARN
                    NetInput.State.KICKED -> COLOR_WARN
                    else -> COLOR_IDLE
                }
            )
            // 失败/异常/被接管时整块状态栏都能点，点了就重新连（不用去翻设置）
            statusBox.isClickable = state == NetInput.State.FAILED ||
                state == NetInput.State.ERROR || state == NetInput.State.KICKED
            // 手柄模式：一连上就先把「中立手柄」发过去，电脑端立刻插上虚拟手柄，
            // 不用等用户先按一个键游戏才认（不然进游戏时手柄列表是空的）
            if (state == NetInput.State.CONNECTED && mode == Prefs.MODE_PAD) {
                net.sendPad(0, 0, 0, 0, 0, 0, 0)
            }
            syncGyroWithLink()
        }
    }

    private fun setDot(color: Int) {
        statusDot.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
    }

    // ---------------- 陀螺仪 / 射线指向 ----------------

    /**
     * 陀螺仪下拉：关 / 相对 / 射线。射线是绝对定位（手机当激光笔），相对是老的手腕转动。
     * 没连上电脑时不给开 —— 陀螺仪的唯一用途是动光标，连着才有意义，否则白耗电还像坏了。
     */
    private fun showGyroMenu() {
        if (!enabled) { nudgeEnableHint(); return }
        if (!isLinked) {
            toast("先连上电脑：陀螺仪是用来动光标的，没连接开着也没用")
            return
        }
        if (isLandscape()) {
            // 横屏下只允许「关」：横过来是双手捧着用触摸板的姿势，再叠加陀螺仪既难瞄也难放
            toast("横屏下不启用陀螺仪：左手按键、右手拖触摸板就够，转回竖屏再开")
            return
        }
        val names = arrayOf("关", "相对（转手腕）", "射线（指哪打哪）")
        val values = intArrayOf(GYRO_OFF, GYRO_RATE, GYRO_RAY)
        val checked = values.indexOf(gyroMode).coerceAtLeast(0)
        showDropDown(btnGyroMenu, names, checked) { which ->
            // 手动选过就以手选为准，别在下次连上时又被「恢复」抢走
            gyroRestorePending = GYRO_OFF
            if (gyroMode != values[which]) setGyroMode(values[which], announce = true)
        }
    }

    /** 横屏时陀螺仪一律关闭：布局是「左手按键、右手触摸板」，陀螺仪没有落脚点 */
    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** 当前这条通道是否真的连上了电脑（蓝牙看 HID，WiFi/USB 看 socket） */
    private val isLinked: Boolean
        get() = if (mode == Prefs.MODE_BT) hid.isConnected else net.isConnected

    /** 连接状态变了：没连上就先把陀螺仪收起来，别让它空转；连上了把下拉恢复可点 */
    private fun syncGyroWithLink() {
        val linked = isLinked
        if (!linked && gyroMode != GYRO_OFF) {
            gyroBeforeKeyboard = GYRO_OFF
            setGyroMode(GYRO_OFF)
            toast("连接断了，陀螺仪已暂停")
        }
        // 开关重新打开、链路也连上了：把停用前那个模式接回去（只在「开着的时候被关掉」这一种情况下）
        if (linked && enabled && gyroMode == GYRO_OFF && gyroRestorePending != GYRO_OFF && !isLandscape()) {
            val want = gyroRestorePending
            gyroRestorePending = GYRO_OFF
            setGyroMode(want, announce = true)
        }
        paintGyroMenu()
    }

    private fun paintGyroMenu() {
        // 横屏只有「关」：按钮固定写关、压暗、校准胶囊也不出现
        if (isLandscape()) {
            btnGyroMenu.text = "陀螺仪 关 ▾"
            btnGyroMenu.alpha = 0.45f
            btnCalib.visibility = View.GONE
            return
        }
        btnGyroMenu.text = when (gyroMode) {
            GYRO_RATE -> "陀螺仪 相对 ▾"
            GYRO_RAY -> "陀螺仪 射线 ▾"
            else -> "陀螺仪 关 ▾"
        }
        // 没连上时把下拉压暗，暗示「现在点它没用」
        btnGyroMenu.alpha = if (enabled && isLinked) 1f else 0.45f
        // 校准只在陀螺仪开着时才有意义
        btnCalib.visibility = if (gyroMode == GYRO_OFF) View.GONE else View.VISIBLE
    }

    private fun setGyroMode(m: Int, announce: Boolean = false) {
        gyroMode = m
        if (m != GYRO_OFF) lastNonOffGyro = m
        // 只记住「被开启的模式」，关的时候不要覆盖，否则下次点开就不知道该开哪个了
        if (m != GYRO_OFF) prefs.gyroMode = m
        if (gyro.running) gyro.stop()
        if (ray.running) ray.stop()
        hid.setAbsolute(m == GYRO_RAY)
        applyPointerUi(m)

        when (m) {
            GYRO_RATE -> {
                if (!gyro.hasGyroscope) {
                    toast("这台手机没有陀螺仪")
                    gyroMode = GYRO_OFF
                    paintGyroMenu()
                    return
                }
                if (gyro.start()) {
                    if (announce) toast("相对模式：左右转手腕移动光标，静止会自动校准")
                }
            }
            GYRO_RAY -> {
                if (!ray.hasSensor) {
                    toast("这台手机没有姿态传感器")
                    gyroMode = GYRO_OFF
                    hid.setAbsolute(false)
                    applyPointerUi(GYRO_OFF)
                    paintGyroMenu()
                    return
                }
                ray.spanDeg = spanFromSlider()
                ray.aspect = screenAspect()
                if (ray.start()) {
                    if (announce) toast("射线模式：手机前端指向屏幕中心后点「校准」，然后转动它")
                } else {
                    toast("姿态传感器打不开")
                    gyroMode = GYRO_OFF
                    hid.setAbsolute(false)
                    applyPointerUi(GYRO_OFF)
                    paintGyroMenu()
                    return
                }
            }
            else -> {
                if (announce) toast("陀螺仪已关闭")
            }
        }
        paintGyroMenu()
        paintSensLabel()
    }

    /**
     * 按陀螺仪状态调整触摸板的行为：
     * - 相对模式：拖动 = 移动光标，滚轮只认双指 + 顶部竖条
     * - 射线模式：光标跟手机指向走，拖动腾出来做滚轮，竖条收起来（已经有整块触摸板能滚了）
     */
    private fun applyPointerUi(m: Int) {
        val rayMode = m == GYRO_RAY
        if (!rayMode) touchpad.stopFling()
        touchpad.moveEnabled = !rayMode
        touchpad.singleFingerScroll = rayMode
        scrollStrip.visibility = if (rayMode) View.GONE else View.VISIBLE
        hintText.text = if (rayMode) {
            "单指上下滑：滚轮 · 轻点：左键\n长按：按住左键拖动\n光标跟着手机指向走"
        } else {
            "拖动移动光标 · 轻点左键\n长按拖动 · 双指滚动\n上方滚轮条：一格一格细滚"
        }
    }

    /**
     * 键盘弹出时**不再**停陀螺仪/射线。
     *
     * 老逻辑是「免得打字时光标乱跑」，但实际用起来是：点一下电脑上的输入框 → 手机调出键盘 →
     * 陀螺仪被关掉 → 用户以为「鼠标死了」。打字时还要能瞄准本来就是刚需（比如点完搜索框再微调）。
     * 现在只记一下面板状态，模式不动；真要临时停，右上角开关或陀螺仪下拉一点就行。
     */
    private var gyroBeforeKeyboard = GYRO_OFF
    private var keyboardOpen = false
    private var autoConnectTried = false

    /** 蓝牙设备列表是否「显示全部」（默认只列电脑；耳机手表之类要手动展开） */
    private var showAllBtDevices = false

    private fun updateGyroForKeyboard(showing: Boolean) {
        keyboardOpen = showing
    }

    // ---------------- 蓝牙选设备 ----------------

    @SuppressLint("MissingPermission")
    private fun pickDevice() {
        val adapter = hid.bluetoothAdapter
        if (adapter == null) {
            toast("本机没有蓝牙模块")
            return
        }
        if (!adapter.isEnabled) {
            toast("蓝牙没开，先打开蓝牙")
            try {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (e: Exception) {
                toast("请手动打开蓝牙")
            }
            return
        }
        if (!hid.hasPermission()) {
            // 这里以前是「申请一下权限然后静默 return」—— 权限被拒过一次后系统不再弹窗，看着就是点了没反应
            toast("列出已配对的电脑需要「附近的设备」权限")
            try {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", packageName, null)
                    )
                )
            } catch (e: Exception) {
                requestBluetoothPermissions()
            }
            return
        }
        val bonded: List<BluetoothDevice> = try {
            adapter.bondedDevices?.toList() ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
        // 列表只留「电脑」：① 连接过的（历史记录，最近的排最前）② 蓝牙设备类为电脑的。
        // 耳机、手表、车机这些塞进来只会让人翻半天。真要是判断错了，底下还有「显示全部设备」。
        val history = prefs.btHistoryList()
        val computers = bonded.filter { d ->
            history.contains(d.address) || isComputerDevice(d)
        }.sortedWith(
            compareBy<BluetoothDevice> { d ->
                val i = history.indexOf(d.address)
                if (i >= 0) i else Int.MAX_VALUE
            }.thenBy { hid.safeName(it).lowercase() }
        )
        val hidden = (bonded.size - computers.size).coerceAtLeast(0)
        val shown = if (showAllBtDevices || computers.isEmpty()) bonded else computers

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        lateinit var sheet: BottomSheetDialog
        if (shown.isEmpty()) {
            col.addView(optionRow("还没配对过电脑，点下面「让电脑发现本机」") { sheet.dismiss() })
        }
        val others = hidden
        for (d in shown) {
            val name = hid.safeName(d)
            val recent = history.indexOf(d.address)
            val label = when {
                recent == 0 -> "最近用过：$name"
                recent > 0 -> "用过：$name"
                else -> "连接：$name"
            }
            col.addView(optionRow(label) {
                sheet.dismiss()
                prefs.rememberBt(d.address)
                hid.connect(d)
            })
        }
        if (others > 0 && !showAllBtDevices && computers.isNotEmpty()) {
            col.addView(optionRow("显示全部蓝牙设备（还有 $others 个）") {
                sheet.dismiss()
                showAllBtDevices = true
                pickDevice()
            })
        }
        col.addView(optionRow("让电脑发现本机（300 秒）") {
            sheet.dismiss()
            requestDiscoverable()
        })
        col.addView(optionRow("打开系统蓝牙设置") {
            sheet.dismiss()
            openBluetoothSettings()
        })
        sheet = showSheet("蓝牙 HID", content = col, ok = "关掉", cancel = null)
    }

    /** 蓝牙设备类 major class = 0x0100 表示「电脑」，用来把耳机手表过滤掉 */
    @SuppressLint("MissingPermission")
    private fun isComputerDevice(d: BluetoothDevice): Boolean = try {
        d.bluetoothClass?.majorDeviceClass == 0x0100
    } catch (e: SecurityException) {
        false
    }

    /**
     * HID 注册好之后，自动连回上次那台电脑：
     * 优先用记住的地址，其次找已配对的「电脑类」设备（major class = Computer）。
     */
    @SuppressLint("MissingPermission")
    private fun autoConnectHidHost() {
        if (autoConnectTried) return
        val adapter = hid.bluetoothAdapter ?: return
        if (!adapter.isEnabled || !hid.hasPermission()) return
        val bonded: List<BluetoothDevice> = try {
            adapter.bondedDevices?.toList() ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
        if (bonded.isEmpty()) return
        autoConnectTried = true
        val target = bonded.firstOrNull { it.address == prefs.lastAddress }
            ?: bonded.firstOrNull { d ->
                try {
                    d.bluetoothClass?.majorDeviceClass == 0x0100
                } catch (e: SecurityException) {
                    false
                }
            }
            ?: return
        prefs.rememberBt(target.address)
        hid.connect(target)
    }

    private fun requestDiscoverable() {
        try {
            val i = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            i.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
            startActivity(i)
            toast("在电脑上添加蓝牙设备，选 AirMouse")
        } catch (e: Exception) {
            toast("无法请求可发现状态，请到系统蓝牙设置里开启")
        }
    }

    private fun openBluetoothSettings() {
        try {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (e: Exception) {
            toast("打不开蓝牙设置")
        }
    }

    // ---------------- 对话框 ----------------

    private fun showTextDialog() = showImeDialog()

    /**
     * 手机输入法模式：先用系统输入法把字打出来（拼音/手写/表情都行），
     * 再一次性把成型的文字同步给电脑。
     */
    private fun showImeDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(0, 0, 0, 0)

        val tip = TextView(this)
        tip.text = if (mode == Prefs.MODE_BT) {
            "蓝牙 HID 只能送英文/数字/符号，中文要切到 WiFi 或 USB 模式。"
        } else {
            "网络模式：文字会直接注入电脑，中文、emoji 都行。"
        }
        tip.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        tip.textSize = 11f
        tip.setPadding(0, 0, 0, pad / 2)
        wrap.addView(tip)

        val input = EditText(this)
        input.hint = "在这里打字，打好后点「发送」"
        input.setSingleLine(false)
        input.minLines = 1
        input.maxLines = 6
        wrap.addView(input, LinearLayout.LayoutParams(-1, -2))

        var sent = false
        val sheet = showSheet(
            title = "手机输入法打字",
            content = wrap,
            ok = "发送",
            okBefore = {
                // 空内容不发：弹窗也留着，方便接着打字
                val t = input.text.toString().trim()
                if (t.isEmpty()) {
                    toast("还没输入内容，先打几个字再点发送")
                    false
                } else true
            },
            onOk = {
                sent = true
                sendComposedText(input.text.toString())
                // 发送 = 这一轮打字结束，收起面板回触摸板
                hideKeyboardPanel()
                updateGyroForKeyboard(false)
            },
            onShown = { s ->
                // 抽屉贴到窗口上之后再要软键盘才生效；光设 softInputMode 在部分 ROM 上不弹，补一次 showSoftInput
                input.requestFocus()
                s.window?.setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                )
                input.postDelayed({
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                }, 260)
            }
        )
        // 取消 / 点空白 / 返回键（没点「发送」）：**不收起面板**，回到「手机输入法」这一页 ——
        // 这页上就是那排 esc / tab / ⌫ / ⏎ 快捷键，还能顺手切回「直通键码」。
        // 只有点「发送」才算这一轮结束、回触摸板（见上面的 onOk）。
        sheet.setOnDismissListener {
            if (!sent) {
                keyboard.imeMode = true
                if (!keyboard.isShown) showKeyboardPanel()
            }
        }
        // 调试用：HyperOS 会拦 adb 注入点击（INJECT_EVENTS），这里用开关替人点一下
        //   --ez imedlg true --es imedlgact cancel  等价于点「取消」
        //   --ez imedlgact empty                    点「发送」但输入框是空的
        //   --ez imedlgact send                     先填一个 x 再点「发送」
        when (intent?.getStringExtra("imedlgact")) {
            "cancel" -> main.postDelayed({ sheet.dismiss() }, 1500)
            "empty" -> main.postDelayed({
                sheet.findViewById<android.widget.Button>(R.id.dlgOk)?.performClick()
            }, 1500)
            "send" -> main.postDelayed({
                input.setText("x")
                sheet.findViewById<android.widget.Button>(R.id.dlgOk)?.performClick()
            }, 1500)
        }
    }

    /** 把输入法打出来的一整段文字交给当前通道 */
    private fun sendComposedText(text: String) {
        android.util.Log.i("AirMouse", "sendComposedText mode=$mode len=${text.length}")
        val t = text.trimEnd('\n')
        if (t.isEmpty()) return
        if (mode == Prefs.MODE_BT) {
            if (!hid.isConnected) {
                toast("还没连上电脑，先点状态栏连一下")
                return
            }
            val bad = t.count { it.code > 126 }
            if (bad > 0) {
                toast("蓝牙只能送英文/数字，$bad 个字符会被跳过（切 WiFi 或 USB 模式可送中文）")
            }
        } else {
            if (!net.isConnected) {
                toast("还没连上电脑，点状态栏看看原因")
                return
            }
        }
        sink.typeText(t)
        val via = if (mode == Prefs.MODE_BT) "蓝牙" else "网络"
        Diag.log("App", "发送整段文字 " + t.length + " 字（" + via + "）")
    }

    private fun showNetSettings() {
        if (mode == Prefs.MODE_USB) {
            showUsbInfo()
            return
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(0, 0, 0, 0)

        val hostEdit = EditText(this)
        hostEdit.hint = "电脑 IP，例如 192.168.1.10"
        hostEdit.setText(prefs.host)
        wrap.addView(hostEdit, LinearLayout.LayoutParams(-1, -2))

        val portEdit = EditText(this)
        portEdit.hint = "端口"
        portEdit.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        portEdit.setText(prefs.port.toString())
        wrap.addView(portEdit, LinearLayout.LayoutParams(-1, -2))

        val tip = TextView(this)
        tip.text = "电脑上双击 AirMouseSetup.exe 装好接收端就行\n" +
            "可以只填一个，也可以把电脑窗口里那串地址整段粘进来 —— 会按顺序自动挨个试，连上哪个用哪个。\n" +
            "本机 IP：" + localIp()
        tip.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        tip.textSize = 11f
        tip.setPadding(0, pad / 2, 0, 0)
        wrap.addView(tip)

        showSheet(
            title = "WiFi 模式",
            content = wrap,
            ok = "连接",
            onOk = {
                prefs.host = hostEdit.text.toString().trim()
                val p = portEdit.text.toString().toIntOrNull() ?: NetInput.DEFAULT_PORT
                prefs.port = p
                net.stop()
                net.usbMode = false
                net.host = prefs.host
                net.hosts = splitHosts(prefs.host)
                net.port = p
                if (net.hosts.isEmpty()) {
                    toast("请填写电脑 IP")
                } else {
                    if (net.hosts.size > 1) toast("将按顺序试 ${net.hosts.size} 个地址")
                    net.start()
                }
            }
        )
    }

    /** USB 模式的说明弹窗：这个模式不需要 IP，需要的是数据线 + adb 授权 */
    private fun showUsbInfo() {
        val msg = "USB 模式只走数据线，不经过路由器：\n\n" +
            "1. 手机用数据线连电脑，打开「USB 调试」并允许这台电脑。\n" +
            "2. 电脑上双击 AirMouseSetup.exe，装完它就在托盘区/任务栏跑着（无需 Python）。\n" +
            "3. 手机这边只要插着线就会连上，状态显示「USB · 127.0.0.1:47777」。\n\n" +
            "连不上时：看电脑端日志有没有「USB 通道已就绪」；没有的话手动执行\n" +
            "adb reverse tcp:" + prefs.port + " tcp:" + prefs.port
        showSheet(
            title = "USB 模式",
            message = msg,
            ok = "知道了",
            cancel = null,
            extra = "重连一次" to {
                net.stop()
                net.usbMode = true
                net.host = "127.0.0.1"
                net.hosts = emptyList()
                net.port = prefs.port
                net.start()
            }
        )
    }

    /**
     * 设置：底部抽屉（2.6 起）。原来是一张系统 AlertDialog 长清单，
     * 七行灰底长句、操作提示全塞在标题里，看着像上世纪的东西。
     * 现在只留真正的全局偏好，其余全部搬到用得着的地方：
     *  · 电脑 IP   → 选 WiFi 时当场弹
     *  · 打字方式  → 键盘面板顶部两个 tab
     *  · 蓝牙配对  → 连接方式下拉里的「配对新电脑…」
     */
    private fun showSettings() {
        // 手柄模式锁横屏，底部抽屉铺满整块屏只能看到两行半 —— 所以手柄模式换个形态：
        // 居中的 420dp 圆角卡片；普通模式还是原来的底部抽屉。
        val padMode = mode == Prefs.MODE_PAD
        val sheet: Dialog = if (padMode) Dialog(this, R.style.PadCardDialog) else BottomSheetDialog(this)
        val v = layoutInflater.inflate(R.layout.sheet_settings, null)
        if (padMode) v.setBackgroundResource(R.drawable.bg_card_panel)
        // 手柄模式下只留跟手柄有关的：滚轮惯性（鼠标手势）、麦克风/电脑声音（鼠标那边在用）、
        // 使用说明/诊断/更新/重置都跟手柄无关，整组藏掉；只留「手柄」和「外观」
        if (padMode) {
            val hide = intArrayOf(
                R.id.headerInput, R.id.rowFling,
                R.id.headerAudio, R.id.rowAudioMic, R.id.rowAudioMedia, R.id.rowAudioPriority,
                R.id.rowHelp, R.id.rowDiag, R.id.rowUpdate, R.id.rowReset
            )
            for (id in hide) v.findViewById<View>(id).visibility = View.GONE
            v.findViewById<android.widget.TextView>(R.id.sheetTitle).text = "手柄设置"
        }
        if (padMode) {
            // 窗口铺满整屏、卡片自己靠右摆 —— 窗口位置从出现到消失都不再变化，
            // 动画只推卡片本身，就不会再出现「先落在中间、再飘到右边」。
            val dm = resources.displayMetrics
            val box = FrameLayout(this)
            val lp = FrameLayout.LayoutParams(
                (420 * dm.density).toInt(),
                (dm.heightPixels * 0.86f).toInt()
            )
            lp.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            lp.marginEnd = (24 * dm.density).toInt()
            box.addView(v, lp)
            // show 之前就先把它推到屏幕外面，避免第一帧在「最终位置」闪一下再滑回来
            v.translationX = dm.widthPixels.toFloat()
            sheet.setContentView(box)
        } else {
            sheet.setContentView(v)
        }
        // 窗口尺寸必须放 onShow 里设：Dialog.show() 会用主题里的 WRAP_CONTENT 再盖一次，
        // 在 show 之前设好的宽高会被冲掉（第一次就踩了，卡片被压成一根竖条）
        sheet.setOnShowListener {
            val w = sheet.window
            if (padMode && w != null) {
                // 全屏由主题（PadCardDialog）保证，这里不要再改窗口尺寸，
                // 否则 windows 会重新布局，卡片就被「拽」着走一下
                // 对话框窗口也要藏系统栏，否则状态栏会从手柄层上面冒出来压住「布局 / 退出」
                val ctl = WindowInsetsControllerCompat(w, w.decorView)
                ctl.hide(WindowInsetsCompat.Type.systemBars())
                ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                // 卡片从屏幕右侧外滑进来（只动卡片，窗口不动）
                v.post {
                    v.findViewById<androidx.core.widget.NestedScrollView>(R.id.sheetScroll)?.scrollTo(0, 0)
                    val from = if (v.width > 0) v.width.toFloat() else (420 * resources.displayMetrics.density)
                    v.translationX = from
                    v.animate().translationX(0f)
                        .setDuration(220)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
                }
            }
            if (sheet is BottomSheetDialog) {
                val bottom: View? = sheet.findViewById(com.google.android.material.R.id.design_bottom_sheet)
                if (bottom != null) {
                    bottom.setBackgroundColor(Color.TRANSPARENT)
                    val beh: BottomSheetBehavior<View> = BottomSheetBehavior.from(bottom)
                    beh.state = BottomSheetBehavior.STATE_EXPANDED
                    beh.skipCollapsed = true
                }
            }
        }

        // 关的时候统一走这个：卡片往右滑出去，滑完再 dismiss
        fun closeSheet() {
            if (!padMode) {
                sheet.dismiss()
                return
            }
            // 卡片往右滑出去，滑完再 dismiss
            val from = if (v.width > 0) v.width.toFloat() else (420 * resources.displayMetrics.density)
            v.animate().translationX(from)
                .setDuration(180)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .withEndAction { sheet.dismiss() }
                .start()
        }
        v.findViewById<View>(R.id.sheetClose).setOnClickListener { closeSheet() }
        // 返回键也走同一条路（不然返回是直接消失，和关闭按钮不一致）
        sheet.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                closeSheet()
                true
            } else {
                false
            }
        }

        // 滚轮惯性：四档分段，点到哪档就是哪档，不再「点一下换下一档」
        val chipIds = intArrayOf(R.id.chipFling0, R.id.chipFling1, R.id.chipFling2, R.id.chipFling3)
        val accent = ContextCompat.getColor(this, R.color.accent)
        val dim = ContextCompat.getColor(this, R.color.text_dim)
        fun paintChips() {
            val lvl = prefs.flingLevel.coerceIn(0, 3)
            chipIds.forEachIndexed { i, id ->
                val c = v.findViewById<TextView>(id)
                val on = i == lvl
                c.setBackgroundResource(if (on) R.drawable.bg_key_on else R.drawable.bg_key)
                c.setTextColor(if (on) accent else dim)
            }
        }
        chipIds.forEachIndexed { i, id ->
            v.findViewById<TextView>(id).setOnClickListener {
                if (prefs.flingLevel != i) {
                    prefs.flingLevel = i
                    applyFlingSetting()
                    paintChips()
                    toast("滚轮惯性：" + Prefs.FLING_NAMES[i] + flingHint(i))
                }
            }
        }
        paintChips()

        v.findViewById<View>(R.id.rowHelp).setOnClickListener {
            // 不关设置抽屉：说明叠在它上面，关掉说明自然回到设置
            showHelp()
        }

        v.findViewById<View>(R.id.rowDiag).setOnClickListener {
            showDiag()
        }

        val tvUpdate = v.findViewById<TextView>(R.id.tvUpdateSub)
        tvUpdate.text = "当前 " + versionLabel()
        v.findViewById<View>(R.id.rowUpdate).setOnClickListener {
            tvUpdate.text = "正在检查…"
            Updater.checkNow(this) { r ->
                if (isFinishing) return@checkNow
                val info = r.info
                if (info == null) {
                    tvUpdate.text = "当前 " + versionLabel()
                    toast("检查失败：" + (r.error ?: "网络不通"))
                } else if (info.versionCode.toLong() == currentVersionCode()) {
                    tvUpdate.text = "当前 " + versionLabel() + "（已是最新）"
                    toast("已是最新版本 " + info.versionName)
                } else if (info.versionCode.toLong() < currentVersionCode()) {
                    // 查到的比本机还旧：多半是 CDN 缓存没跟上（或本机是自己编的测试版）。
                    // 对用户来说这就是「没查到更新」，别把「线上最新是 1.0.7」这种看着像倒退的话抛给他。
                    tvUpdate.text = "当前 " + versionLabel() + "（已是最新）"
                    Diag.warn("UPD", "查到的 " + info.versionName + " 比本机旧，按「已是最新」处理")
                    toast("已是最新版本 " + versionLabel())
                } else {
                    tvUpdate.text = "当前 " + versionLabel()
                    showSheet(
                        "发现新版本 " + info.versionName,
                        buildString {
                            append("你现在是 ").append(versionLabel()).append("\n\n")
                            append(updateNotesText(info))
                        },
                        ok = "去下载",
                        cancel = "以后再说",
                        onOk = { startApkDownload(info) }
                    )
                }
            }
        }

        // 外观：跟随系统 / 浅色 / 深色。选了就立刻切（Activity 会重建，抽屉自然关掉）
        val tvAppearance = v.findViewById<TextView>(R.id.tvAppearance)
        fun paintAppearance() {
            tvAppearance.text = Prefs.APPEARANCE_NAMES[prefs.appearance.coerceIn(0, 2)]
        }
        paintAppearance()
        v.findViewById<View>(R.id.rowAppearance).setOnClickListener {
            // 点一下换下一档：跟随系统 -> 浅色 -> 深色 -> 跟随系统
            val next = (prefs.appearance + 1) % 3
            prefs.appearance = next
            if (mode == Prefs.MODE_PAD) {
                // 手柄模式里重建 Activity 会断一次手柄（电脑端会看到手柄拔插），
                // 所以这里就地换色；主题本身等下次启动再生效。
                applyPadUi()
                paintAppearance()
            } else {
                applyAppearance()
                // 只调 setDefaultNightMode 有时不会重建当前 Activity（实测 ColorOS 就不重建），
                // 手动 recreate 一次，立刻见效
                recreate()
            }
            toast("外观：" + Prefs.APPEARANCE_NAMES[next])
        }
        // 音频：麦克风 / 电脑声音。开着的时候点一下就是关，状态直接写在这两行右边
        val tvAudioMic = v.findViewById<TextView>(R.id.tvAudioMic)
        val tvAudioMedia = v.findViewById<TextView>(R.id.tvAudioMedia)
        val accentColor = ContextCompat.getColor(this, R.color.accent)
        val hintColor = ContextCompat.getColor(this, R.color.hint)
        fun paintAudio() {
            tvAudioMic.text = if (prefs.audioMic) "开" else "关"
            tvAudioMic.setTextColor(if (prefs.audioMic) accentColor else hintColor)
            tvAudioMedia.text = if (prefs.audioMedia) "开" else "关"
            tvAudioMedia.setTextColor(if (prefs.audioMedia) accentColor else hintColor)
        }
        paintAudio()
        repaintAudioSheet = { paintAudio() }
        sheet.setOnDismissListener { repaintAudioSheet = null }
        v.findViewById<View>(R.id.rowAudioMic).setOnClickListener {
            toggleMic()
            // 要权限的情况是异步的，这里先把界面刷一遍，回调回来还会再刷
            paintAudio()
        }
        v.findViewById<View>(R.id.rowAudioMedia).setOnClickListener {
            toggleMedia()
            paintAudio()
        }

        // 开麦时暂停电脑声音：默认开（否则对方听到回声）。关掉就是「边听边说」，建议配耳机
        val tvAudioPriority = v.findViewById<TextView>(R.id.tvAudioPriority)
        fun paintPriority() {
            tvAudioPriority.text = if (prefs.audioMicPriority) "开" else "关"
            tvAudioPriority.setTextColor(if (prefs.audioMicPriority) accentColor else hintColor)
        }
        paintPriority()
        v.findViewById<View>(R.id.rowAudioPriority).setOnClickListener {
            prefs.audioMicPriority = !prefs.audioMicPriority
            AudioLink.micPriority = prefs.audioMicPriority
            paintPriority()
            toast(if (prefs.audioMicPriority) "开麦时电脑声音会暂停" else "开麦时也会外放（可能有回声，建议戴耳机）")
        }

        // 手柄：按键震动开关 / 震动时长 / L3·R3 判定时长 —— 三组都是「点哪档就是哪档」
        val hapticChips = intArrayOf(R.id.chipHaptic0, R.id.chipHaptic1)
        val strengthChips = intArrayOf(R.id.chipStrength0, R.id.chipStrength1, R.id.chipStrength2)
        val vibeMsChips = intArrayOf(R.id.chipVibeMs0, R.id.chipVibeMs1, R.id.chipVibeMs2)
        val clickMsChips = intArrayOf(R.id.chipClickMs0, R.id.chipClickMs1, R.id.chipClickMs2)
        val strengthValues = intArrayOf(100, 170, 255)
        val vibeMsValues = intArrayOf(30, 60, 150)
        val clickMsValues = intArrayOf(300, 500, 800)

        fun paintGroup(ids: IntArray, selected: Int) {
            ids.forEachIndexed { i, id ->
                val c = v.findViewById<TextView>(id)
                val on = i == selected
                c.setBackgroundResource(if (on) R.drawable.bg_key_on else R.drawable.bg_key)
                c.setTextColor(if (on) accent else dim)
            }
        }
        fun idxOf(values: IntArray, value: Int) = values.indexOf(value).let { if (it < 0) 1 else it }
        fun paintGamepad() {
            // 每次打开设置都从 Prefs 现读一遍，所以关掉再进、甚至杀进程重开都是上次的值
            Diag.log("PAD", "设置页读手柄参数：震动=" + prefs.padHaptic +
                " 强度=" + prefs.padVibeStrength + " 时长=" + prefs.padHapticMs +
                " 判定=" + prefs.padClickMs)
            paintGroup(hapticChips, if (prefs.padHaptic) 1 else 0)
            paintGroup(strengthChips, idxOf(strengthValues, prefs.padVibeStrength))
            paintGroup(vibeMsChips, idxOf(vibeMsValues, prefs.padHapticMs))
            paintGroup(clickMsChips, idxOf(clickMsValues, prefs.padClickMs))
        }
        hapticChips.forEachIndexed { i, id ->
            v.findViewById<TextView>(id).setOnClickListener {
                val on = i == 1
                if (prefs.padHaptic != on) {
                    prefs.padHaptic = on
                    paintGamepad()
                    toast(if (on) "按手柄键时会震一下" else "按键震动已关")
                    if (on) pulseVibe()   // 打开时马上震一下，先让人感受到
                }
            }
        }
        strengthChips.forEachIndexed { i, id ->
            v.findViewById<TextView>(id).setOnClickListener {
                if (prefs.padVibeStrength != strengthValues[i]) {
                    prefs.padVibeStrength = strengthValues[i]
                    paintGamepad()
                    toast("震动强度：" + arrayOf("弱", "中", "强")[i])
                    pulseVibe()           // 换档就按当前强度震一下
                }
            }
        }
        vibeMsChips.forEachIndexed { i, id ->
            v.findViewById<TextView>(id).setOnClickListener {
                if (prefs.padHapticMs != vibeMsValues[i]) {
                    prefs.padHapticMs = vibeMsValues[i]
                    paintGamepad()
                    toast("按键震动 " + vibeMsValues[i] + "ms")
                    pulseVibe()           // 换档就按当前时长震一下
                }
            }
        }
        clickMsChips.forEachIndexed { i, id ->
            v.findViewById<TextView>(id).setOnClickListener {
                if (prefs.padClickMs != clickMsValues[i]) {
                    prefs.padClickMs = clickMsValues[i]
                    padView.setClickDelay(prefs.padClickMs)
                    paintGamepad()
                    toast("摇杆按住 " + clickMsValues[i] + "ms 算按下")
                }
            }
        }
        paintGamepad()

        v.findViewById<View>(R.id.rowReset).setOnClickListener {
            sheet.dismiss()
            confirmReset()
        }

        // 版本号从 BuildConfig 拿不到（没开 buildConfig），直接读 PackageManager
        v.findViewById<TextView>(R.id.sheetVersion).text = "陀螺仪鼠标 " + versionLabel()

        sheet.show()
    }

    /** 界面上只显示版本名（如 1.0.4），版本码只留给诊断日志 */
    private fun versionLabel(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
    } catch (e: Exception) {
        "1.0"
    }

    /** 调试用：走一遍「设置 → 检查更新」的完整逻辑（让 --ez updatecheck 也能弹出真实提示） */
    private fun checkUpdateForDebug() {
        Updater.checkNow(this) { r ->
            val info = r.info
            if (info == null) {
                toast("检查失败：" + (r.error ?: "网络不通"))
            } else if (info.versionCode.toLong() <= currentVersionCode()) {
                toast("已是最新版本 " + versionLabel())
            } else {
                toast("发现新版本 " + info.versionName)
            }
        }
    }
    /** 诊断日志用：版本名 + 版本码 */
    private fun versionLabelFull(): String = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        pi.versionName + " · " + pi.longVersionCode
    } catch (e: Exception) {
        "1.0"
    }

    private fun currentVersionCode(): Long = try {
        packageManager.getPackageInfo(packageName, 0).longVersionCode
    } catch (e: Exception) {
        0L
    }

    /** 诊断日志：给用户看的「一键交给作者」的出口 */
    private fun showDiag() {
        val sheet = BottomSheetDialog(this)
        val v = layoutInflater.inflate(R.layout.sheet_diag, null)
        sheet.setContentView(v)
        sheet.setOnShowListener {
            val bottom: View? = sheet.findViewById(com.google.android.material.R.id.design_bottom_sheet)
            if (bottom != null) {
                bottom.setBackgroundColor(Color.TRANSPARENT)
                val beh: BottomSheetBehavior<View> = BottomSheetBehavior.from(bottom)
                beh.state = BottomSheetBehavior.STATE_EXPANDED
                beh.skipCollapsed = true
            }
        }

        val tv = v.findViewById<TextView>(R.id.diagText)
        val scroll = v.findViewById<ScrollView>(R.id.diagScroll)
        fun refresh() {
            tv.text = Diag.dump()
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
        refresh()

        v.findViewById<View>(R.id.diagClose).setOnClickListener { sheet.dismiss() }
        v.findViewById<View>(R.id.diagCopy).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("AirMouse 诊断日志", Diag.dump()))
            toast("已复制，直接粘给对方就行")
        }
        v.findViewById<View>(R.id.diagSave).setOnClickListener {
            toast(Diag.saveToDownloads(this, Diag.dump()))
        }
        v.findViewById<View>(R.id.diagClear).setOnClickListener {
            Diag.clear()
            refresh()
            toast("已清空")
        }
        sheet.show()
    }

    /** 按偏好套用深/浅色；跟随系统就交还给系统（AppCompat 的默认行为） */
    private fun applyAppearance() {
        val a = Prefs(this).appearance
        AppCompatDelegate.setDefaultNightMode(
            when (a) {
                Prefs.APPEARANCE_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                Prefs.APPEARANCE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }


    /** 全部重置是不可撤销动作，先问一句 */
    private fun confirmReset() {
        showSheet(
            title = "全部重置",
            message = "会清掉电脑 IP、灵敏度、滚轮惯性、打字方式、手柄震动参数等偏好，" +
                "连接方式回到「蓝牙」，并关掉顶部的启用开关（不再自动重连）。" +
                "手柄布局不会被清掉。应用本身不会被卸载。",
            ok = "重置",
            onOk = { doReset() }
        )
    }

    /** 真正执行重置：停掉连接 → 清偏好 → 同步内存态 → 界面复位 */
    private fun doReset() {
        // 1) 先彻底停掉：否则内存里还留着旧地址，重置完会继续重连
        setEnabled(false, false)
        net.stop()
        hid.close()

        // 2) 清偏好
        prefs.host = ""
        prefs.port = NetInput.DEFAULT_PORT
        prefs.mode = Prefs.MODE_BT
        prefs.sensitivity = 1f
        prefs.flingLevel = Prefs.FLING_MID
        prefs.typingMode = Prefs.TYPE_KEYS

        // 3) 手柄的四个参数回默认值；手柄布局留着 —— 那是用户自己一格格摆出来的
        prefs.padHaptic = true
        prefs.padVibeStrength = 170
        prefs.padHapticMs = 60
        prefs.padClickMs = 500
        padView.setClickDelay(prefs.padClickMs)

        // 4) 同步内存里那份连接参数
        mode = Prefs.MODE_BT
        net.host = ""
        net.hosts = emptyList()
        net.port = NetInput.DEFAULT_PORT
        net.usbMode = false
        // 重置后别再把陀螺仪自动接回来
        gyroRestorePending = GYRO_OFF
        // 重置后重新给一次「自动连回上次电脑」的机会，否则开关一次就再也不自动连了
        autoConnectTried = false
        // 忘掉上次那台电脑，重置后从「重新配对」开始
        prefs.lastAddress = ""
        prefs.btHistory = ""

        // 4) 界面回到初始
        seekSens.progress = 70
        keyboard.imeMode = false
        applyFlingSetting()
        paintSensLabel()
        applyMode()
        toast("已重置：IP 已清空，连接方式回到蓝牙")
    }

    private fun flingHint(level: Int): String = when (level) {
        Prefs.FLING_OFF -> "：甩了也不会继续滚"
        Prefs.FLING_WEAK -> "：甩一下滚一小段"
        Prefs.FLING_MID -> "：甩一下滚半屏左右"
        else -> "：甩一下滚很远"
    }

    /** 使用说明：把散在界面各处的操作集中一页，随时能查 */
    /**
     * 使用说明：底部抽屉 + 两列排版（左「手势/名词」、右「说明」）。
     * 之前是 AlertDialog.setMessage 的一大坨纯文本，扫起来累；现在按组切开，每行一眼看完。
     */
    private fun showHelp() {
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_help, null)
        sheet.setContentView(view)
        sheet.setOnShowListener {
            val dlg = it as BottomSheetDialog
            val bottom: View? = dlg.findViewById(com.google.android.material.R.id.design_bottom_sheet)
            if (bottom != null) {
                bottom.setBackgroundColor(Color.TRANSPARENT)
                val beh: BottomSheetBehavior<View> = BottomSheetBehavior.from(bottom)
                beh.state = BottomSheetBehavior.STATE_EXPANDED
                beh.skipCollapsed = true
            }
        }
        view.findViewById<View>(R.id.helpClose).setOnClickListener { sheet.dismiss() }

        val body = view.findViewById<LinearLayout>(R.id.helpBody)
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        fun section(title: String) {
            val tv = TextView(this)
            tv.text = title
            tv.setTextColor(ContextCompat.getColor(this, R.color.accent))
            tv.textSize = 11.5f
            tv.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            tv.letterSpacing = 0.06f
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(18)
            lp.bottomMargin = dp(2)
            tv.layoutParams = lp
            body.addView(tv)
        }

        fun row(left: String, right: String) {
            val r = LinearLayout(this)
            r.orientation = LinearLayout.HORIZONTAL
            r.setPadding(0, dp(7), 0, dp(7))
            val l = TextView(this)
            l.text = left
            l.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
            l.textSize = 13f
            r.addView(l, LinearLayout.LayoutParams(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT))
            val t = TextView(this)
            t.text = right
            t.setTextColor(ContextCompat.getColor(this, R.color.dialog_text))
            t.textSize = 14f
            t.setLineSpacing(dp(3).toFloat(), 1f)
            r.addView(
                t,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.weight = 1f }
            )
            body.addView(r)
        }

        section("一、开机流程")
        row("①", "打开右上角开关，手机才开始接管电脑")
        row("②", "左边下拉选连接方式：蓝牙 / WiFi / USB")
        row("③", "用完关掉开关，鼠标立刻交还给真鼠标")

        section("二、触摸板")
        row("单指拖动", "移动光标")
        row("轻点", "左键单击")
        row("长按拖动", "按住左键拖选，松手松开")
        row("双指上下", "滚轮")
        row("双指轻点", "右键")
        row("上方竖条", "一格一格细滚")

        section("三、陀螺仪")
        row("射线", "手机顶端就是射线，指哪打哪；这时触摸板整块变成滚轮")
        row("相对", "转手腕累积移动，不用对着屏幕，躺着能用")
        row("校准", "单击对准屏幕中心；长按做两点校准（最准）")
        row("前提", "要连着电脑才能开，断了会自动暂停")

        section("四、键盘")
        row("直通键码", "一个键 = 一个真实按键")
        row("手机输入法", "用手机输入法打好，整段发给电脑")
        row("中文", "只有 WiFi / USB 能打，蓝牙协议只有键码")

        section("五、小技巧")
        row("复位", "点「灵敏度」三个字回到默认")
        row("躺着用", "选「相对」模式，射线需要手机大致朝着屏幕")

        sheet.show()
    }

    /**
     * 把用户粘进来的地址拆成列表：允许空格 / 逗号 / 分号 / 顿号 / 斜杠分隔，
     * 也允许直接粘电脑端那行「手机里填这个 IP（★ 是首选）：172.30.254.103  /  192.168.1.51 ★ …」——
     * 里面的中文和星号会被自然过滤掉，只留下像 IP 的片段。
     */
    private fun splitHosts(raw: String): List<String> {
        val out = ArrayList<String>()
        for (piece in raw.split(' ', ',', '，', ';', '；', '/', '、', '\n', '\t', '|')) {
            val s = piece.trim().trim('★').trim()
            if (s.isEmpty()) continue
            if (!s.matches(Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$")) &&
                !s.matches(Regex("^[A-Za-z0-9._-]*[A-Za-z][A-Za-z0-9._-]*$"))) continue
            if (!out.contains(s)) out.add(s)
        }
        return out
    }

    private fun localIp(): String {
        try {
            val all = NetworkInterface.getNetworkInterfaces()
            for (nif in all) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: ""
                    }
                }
            }
        } catch (e: Exception) {
        }
        return "未知"
    }

    // ---------------- 权限 / 生命周期 ----------------

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val need = arrayOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (need.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, need.toTypedArray(), REQ_BT)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT) {
            if (mode == Prefs.MODE_BT) hid.start()
        } else if (requestCode == REQ_AUDIO) {
            val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (ok && pendingMicEnable) {
                pendingMicEnable = false
                prefs.audioMic = true
                syncAudioLink()
                repaintAudioSheet?.invoke()
                toast("麦克风已开：电脑里把输入设备选成「CABLE Output」")
            } else if (!ok) {
                pendingMicEnable = false
                prefs.audioMic = false
                repaintAudioSheet?.invoke()
                toast("没给录音权限，麦克风没法用")
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // 快照要在「停掉陀螺仪」之前拍：onSaveInstanceState 在 onPause 之后跑，拿到的已是关
        gyroModeAtPause = gyroMode
        if (gyro.running || ray.running) {
            gyroBeforeKeyboard = GYRO_OFF   // 回前台不自动恢复，避免拿着手机乱切
            setGyroMode(GYRO_OFF)
        }
    }

    /**
     * 切主题会走 recreate()，这里把「总开关」和「陀螺仪模式」带过去：
     * 不带的话用户每换一次外观，手机就从「在控制电脑」变回「已停用」，陀螺仪也回到关。
     * 注意只对「Activity 重建」有效——冷启动 savedInstanceState 是 null，仍然默认停用。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_UI_ENABLED, enabled)
        outState.putInt(KEY_UI_GYRO, if (gyroMode != GYRO_OFF) gyroMode else gyroModeAtPause)
        outState.putInt(KEY_UI_GYRO_SUSPENDED, gyroSuspendedByLandscape)
    }

    override fun onResume() {
        super.onResume()
        if (mode == Prefs.MODE_BT) hid.start()
    }

    /**
     * 转屏。清单里把 orientation/screenSize 接了下来，所以系统不会再帮我们重建 Activity ——
     * 这件事对手柄模式是必须的：一重建就会断线，电脑端的虚拟手柄跟着「拔掉→插入」闪一下，
     * 游戏里就是「手柄断开」。手柄自己按尺寸排版，转屏只要重新量一遍就够。
     *
     * 其它模式反过来：竖屏/横屏是两套布局（layout / layout-land），不重建换不过来，
     * 所以这里手动 recreate 一次，行为跟以前交给系统做完全一样。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (mode == Prefs.MODE_PAD) {
            padLayer.visibility = if (enabled) View.VISIBLE else View.GONE
        } else {
            recreate()
        }
    }

    /** 已经在跑的时候再用 am start 送调试参数（不用重启 App，避免反复重连把蓝牙 HID 搞乱）。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyDebugConfig(intent)
        val gm = intent.getIntExtra("gyromode", -1)
        if (gm in 0..2) setGyroMode(gm)
        // 调试用：--es abspoint "0.25,0.75" 直接把绝对指针摆到那个比例位置
        intent.getStringExtra("abspoint")?.let { s ->
            val p = s.split(",")
            if (p.size == 2) {
                val u = p[0].trim().toFloatOrNull()
                val v = p[1].trim().toFloatOrNull()
                if (u != null && v != null) {
                    hid.setAbsolute(true)
                    sink.pointerAbs(u, v)
                    Log.i("AirMouse", "abspoint -> $u,$v via ${sink.label}")
                }
            }
        }
        // 调试用：--ez autotext true --es imetext "文字"（onNewIntent 也要能用，不然得重启 App）
        val nlText = intent.getStringExtra("imetext")
        if (intent.getBooleanExtra("autotext", false) && !nlText.isNullOrEmpty()) {
            main.postDelayed({ sendComposedText(nlText) }, 900)
        }
        val f = intent.getIntExtra("flushms", 0)
        if (f > 0) {
            HidInput.flushMs = f.toLong()
            Log.i("AirMouse", "flushMs -> $f")
        }
        if (intent.getBooleanExtra("nudge", false) == true) {
            Log.i("AirMouse", "nudge begin: ${hid.debugState()}")
            main.postDelayed({
                for (i in 0 until 20) {
                    hid.mouseMove(5, 0)
                    Thread.sleep(30)
                }
                Log.i("AirMouse", "nudge end: ${hid.debugState()}")
            }, 300)
        }
        if (intent.getBooleanExtra("autodrag", false) == true) {
            val dragMs = intent.getIntExtra("dragms", 3000)
            val startDelay = intent.getIntExtra("dragdelay", 2000)
            main.postDelayed({ startSyntheticDrag(dragMs) }, startDelay.toLong())
        }
        // 调试用：--ez retake true（已在跑的时候也能用，不用重启 App）
        if (intent.getBooleanExtra("retake", false) == true) {
            main.postDelayed({ net.retryNow() }, 300)
        }
        applyCornerExtras(intent)
    }

    /** 调试用：--es corners "u1,v1,u2,v2" 直接写入两点校准；--ez clearcorners true 取消 */
    private fun applyCornerExtras(i: Intent?) {
        i ?: return
        if (i.getBooleanExtra("clearcorners", false)) {
            ray.clearCorners()
            paintSensLabel()
            Log.i("AirMouse", "clearcorners")
        }
        i.getStringExtra("corners")?.let { s ->
            val p = s.split(",").map { it.trim().toFloatOrNull() }
            if (p.size == 4 && p.all { it != null }) {
                val ok = ray.applyCorners(p[0]!!, p[1]!!, p[2]!!, p[3]!!)
                paintSensLabel()
                Log.i("AirMouse", "corners -> $ok")
            }
        }
    }

    override fun onBackPressed() {
        if (keyboard.visibility == View.VISIBLE) {
            hideKeyboardPanel()
            return
        }
        // 手柄模式下「返回」＝退出手柄模式：右上角那个小「退出」万一被手势区/刘海挡住点不到，
        // 这是条一定能走的路（用户反馈过点了没反应）
        if (mode == Prefs.MODE_PAD) {
            exitPadMode()
            return
        }
        super.onBackPressed()
    }

    /** 退出手柄模式，回到 WiFi 控鼠标。点「退出」和按返回键都走这里 */
    private fun exitPadMode() {
        if (mode != Prefs.MODE_PAD) return
        Diag.log("PAD", "退出手柄模式：mode=$mode enabled=$enabled")
        // 先让「拔手柄」这条报文飞出去，再切模式（切模式会关 socket）
        // 把 intent 里的调试参数擦掉：退出会改方向 → 系统重建 Activity → onCreate 会把
        // 上一次 am start 带的 --ei mode 3 / --ez padexit 再执行一遍，把人又拽回手柄模式
        intent?.removeExtra("mode")
        intent?.removeExtra("padexit")
        net.sendPadOff()
        // 不再延迟切模式：切模式会 closeSocket，但 push() 是把字节交给系统缓冲，拔手柄那条已经发出去了。
        // （之前用 150ms 延迟，转屏重建会把这条 Runnable 一起丢掉，表现就是「点了退出没反应」）
        mode = Prefs.MODE_WIFI
        prefs.mode = mode
        applyMode()
        Diag.log("PAD", "退出完成：mode=$mode padLayer=" + padLayer.visibility)
        toast("已退出手柄模式")
    }

    override fun onDestroy() {
        gyro.stop()
        ray.stop()
        hid.close()
        net.stop()
        // 音频也一起收掉：不留一条后台在收声音的连接
        AudioLink.setMic(false, this)
        AudioLink.setMedia(false)
        super.onDestroy()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }


    /** 应用内下载 APK（带进度），下完直接交给系统安装器 */
    private fun startApkDownload(info: Updater.Info) {
        val url = info.apkUrl
        if (url.isNullOrEmpty()) { toast("这个版本没有提供下载地址"); return }
        val name = "AirMouse-" + info.versionName + ".apk"

        Downloader.existing(this, name, 0L)?.let { f ->
            toast("已经下载好了：" + Downloader.sizeText(f.length()))
            askInstall(f)
            return
        }

        val d = resources.displayMetrics.density
        val px = { v: Int -> (v * d).toInt() }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, px(2), 0, 0)
        }
        val tvLine = TextView(this).apply {
            textSize = 14f
            text = "正在连接…"
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(-1, px(10)).apply { topMargin = px(10) }
        }
        val tvHint = TextView(this).apply {
            textSize = 12f
            alpha = 0.65f
            setPadding(0, px(10), 0, 0)
            text = "4 MB 左右，按现在的网速大约半分钟。点「后台」可以边下边用手机，下完会提示安装。"
        }
        box.addView(tvLine)
        box.addView(bar)
        box.addView(tvHint)

        val sheet = showSheet(
            "下载 " + info.versionName,
            content = box,
            ok = "后台",
            cancel = "取消",
            onOk = { toast("继续在后台下载，完成会提示你安装") }
        )

        var task: Downloader.Task? = null
        task = Downloader.start(
            this, url, name, 0L,
            onProgress = { p ->
                if (sheet.isShowing) {
                    bar.progress = p.percent
                    tvLine.text = "已下载 " + Downloader.sizeText(p.bytes) + " / " + Downloader.sizeText(p.total) +
                        " · " + p.percent + "%" +
                        (if (p.bytesPerSec > 0) " · " + Downloader.speedText(p.bytesPerSec) else "")
                }
            },
            onDone = { f ->
                if (sheet.isShowing) sheet.dismiss()
                askInstall(f)
            },
            onError = { why ->
                if (sheet.isShowing) {
                    bar.progress = 0
                    tvLine.text = "下载失败：" + why
                } else {
                    toast("下载失败：" + why)
                }
            }
        )
        sheet.findViewById<Button>(R.id.dlgCancel)?.setOnClickListener {
            task?.cancel()
            sheet.dismiss()
        }
    }

    /** 问一句「装吗」，顺带处理「允许安装未知应用」 */
    private fun askInstall(file: java.io.File) {
        if (!Updater.canInstallApk(this)) {
            showSheet(
                "还要允许一次安装",
                "系统默认不许应用自己装 APK。点「去设置」找到「陀螺仪鼠标」→ 打开「允许安装未知应用」，回来再点一次安装就行（只需一次）。",
                ok = "去设置",
                cancel = "以后再说",
                onOk = { Updater.openInstallSettings(this) }
            )
            return
        }
        showSheet(
            "下载完成",
            file.name + " · " + Downloader.sizeText(file.length()),
            ok = "安装",
            cancel = "以后再说",
            onOk = {
                Updater.installApk(this, file)?.let { why -> toast("打不开安装器：" + why) }
            }
        )
    }
}
