package org.w09.linux

import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import androidx.activity.OnBackPressedCallback
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.util.concurrent.Executors

/**
 * 装机向导。
 *
 * 顺序是刻意的：**先证明「这台机器 + 这张卡 + 这个镜像」三样都对，再让按钮亮**。
 * 写卡是 dd 到块设备，错了没有撤销，所以界面上的每一次「禁用」都不是装饰：
 *
 * 1. 机型不对 → 分区表与固件路径全按 DBY-W09 写死，换机必错；
 * 2. 没有 root → 写到一半权限没了；
 * 3. 没选卡/没选镜像 → 不知道往哪写什么。
 *
 * 界面状态只有四个：探测中 / 待选 / 写入中 / 完成。所有 UI 都从 render() 出去，
 * 不做增量更新 —— 增量更新在「取消」「失败」「重来」这些路径上一定会留下脏状态。
 */
class MainActivity : AppCompatActivity() {

    private val bg = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    /**
     * 界面状态的落盘处。
     *
     * 为什么要有这东西：填账号、选卡、选包这一串在横屏大屏上要花好几分钟，
     * 而 Activity 被系统回收之后再回来是**全空**的 —— 实测中真发生过一次
     * （界面自己跳回顶部、账号清空），当时还在写卡流程里。
     *
     * 存的都是「已经填好、用户不想再填一遍」的东西，而且都是本 App 私有目录：
     * 密码在这里只是明文多了一份，而它在 misc 分区本来就是明文（App 写的就是
     * `password=xxx`），所以没有引入新的暴露面。
     */
    private val prefs by lazy { getSharedPreferences("snowpath", MODE_PRIVATE) }

    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var sections: LinearLayout
    private lateinit var chip: TextView
    private lateinit var railSteps: LinearLayout
    private var railItems: List<RailItem> = emptyList()
    private var activeStep = 0

    private lateinit var primary: MaterialButton
    private lateinit var secondary: MaterialButton
    private lateinit var note: TextView

    private lateinit var secDevice: Section
    private lateinit var secCard: Section
    private lateinit var secImage: Section
    private lateinit var secAccount: Section
    private lateinit var secRun: Section

    private lateinit var editUser: EditText
    private lateinit var editPass: EditText
    private lateinit var editPass2: EditText
    private lateinit var editHost: EditText
    private lateinit var editFull: EditText
    private lateinit var editTz: EditText
    private lateinit var accountHint: TextView

    /**
     * 锁定后唯一的撤销入口，纯文字链。
     *
     * 之前这里是一枚 MaterialButton：未锁时是「确认账号」（填充强调色），
     * 锁定时变成「修改账号」（描边）。它和底栏主按钮同时处于最高亮度，
     * 一屏两个主操作，所以整个界面看起来「割裂」。
     * 现在确认动作只在底栏，卡内只留一条文字链用于撤销。
     */
    private lateinit var unlockLink: TextView

    /**
     * 账号确认锁。true = 六个输入框转只读，写入前只能点「修改账号」显式解开。
     *
     * 为什么需要这道锁：账号是卡里那套系统唯一的入口，用户名或密码打错，
     * 只能整卡重写再等十几分钟。锁定后仍然能改，但必须是一次有意的点击，
     * 不会被滚屏或误触顺手改掉。
     */
    private var accountLocked = false

    private var cardList: List<Cards.Card> = emptyList()
    private var imageList: List<Images.Image> = emptyList()
    private var selCard: Cards.Card? = null
    private var selImage: Images.Image? = null

    private var devItem: Probe.Item? = null
    private var sysItem: Probe.Item? = null
    private var rootItem: Probe.Item? = null
    private var panelItem: Probe.Item? = null
    private var bootTarget: String = "?"
    private var recovery: Recovery.Info? = null

    private var probing = true
    private var busy = false
    private var finished = false
    /** 完成后那张卡说的是哪件事：写卡还是刷 recovery。 */
    private var finishedUboot = false
    private var lastError: String? = null

    /**
     * 当前在跑哪一类长任务。三类共用同一套进度界面与取消逻辑，
     * 只是底部按钮和卡片标题不同 —— 分开写三套会漏掉「取消后状态没复位」。
     */
    private enum class Job { NONE, DOWNLOAD, WRITE, UBOOT }

    private var job = Job.NONE
    private var cancelHook: (() -> Unit)? = null

    /** 上次成功取到的在线清单（含断网时缓存的那份）。只用来显示版本，不自动联网。 */
    private var catalog: Catalog.Snapshot? = null

    private var pBar: LinearProgressIndicator? = null
    private var pText: TextView? = null
    private var stepView: TextView? = null
    private var logView: TextView? = null
    private val logLines = ArrayDeque<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Palette.load(this)
        setContentView(R.layout.activity_main)

        scroll = findViewById(R.id.scroll)
        content = findViewById(R.id.content)
        sections = findViewById(R.id.sections)
        chip = findViewById(R.id.chip)
        railSteps = findViewById(R.id.railSteps)
        primary = findViewById(R.id.primary)
        secondary = findViewById(R.id.secondary)
        note = findViewById(R.id.note)

        // 默认上下各留 6dp 内缩，按钮会比给定高度矮一截；高度是设计里定死的，删掉内缩。
        primary.insetTop = 0
        primary.insetBottom = 0
        secondary.insetTop = 0
        secondary.insetBottom = 0

        // 板上 1280dp 宽：左栏 288，剩下的给内容，内容本身再限到 900dp。
        // 不加这一层，一行正文会横跨一千多 dp，读起来要左右摇头。
        val screenW = resources.displayMetrics.widthPixels
        val railW = dp(288)
        val narrow = screenW < dp(760)
        findViewById<View>(R.id.rail).visibility = if (narrow) View.GONE else View.VISIBLE
        val maxWidth = if (narrow) screenW else minOf(screenW - railW - dp(96), dp(900))
        content.layoutParams = (content.layoutParams as FrameLayout.LayoutParams).apply { width = maxWidth }

        // 底栏内层跟内容列用同一个宽度、同一组 40dp 内边距，右缘才会对齐。
        // 旧版底栏铺满整屏再内缩 28dp，卡片右缘 1116.5dp、按钮右缘 1176.5dp，
        // 那 60dp 的错位就是「右下角按钮看着割裂」的全部来源。
        //
        // 只给同宽还不够：bottomInner 居中于整屏，而 content 居中于「左栏右侧」
        // 那块区域，两者左缘差 (railW + 1 - (screenW - maxWidth) 的一半)。实测
        // 差 144.5dp，按钮跑到卡片右缘左边去，右缘照样对不上。所以起始外边距
        // 要自己补上，算法与 content 的居中一致。
        //
        // 同时必须把 gravity 从 center_horizontal 改成 START：FrameLayout 的
        // 居中偏移与外边距是相加的，留着居中会得到 (父宽-子宽)/2 + marginStart，
        // 实测底栏被推到 1123px，右缘还被裁掉一截。
        val bottomInner = findViewById<View>(R.id.bottomInner)
        val gutter = if (narrow) 0 else railW + dp(1) + (screenW - railW - dp(1) - maxWidth) / 2
        bottomInner.layoutParams = (bottomInner.layoutParams as FrameLayout.LayoutParams).apply {
            width = maxWidth
            marginStart = gutter
            gravity = Gravity.START
        }

        // 只留版本号。这行原来是「装机工具 0.7.0」—— 名字已经在上面 17sp 那行里了，
        // 再自报家门一次既重复又掉价。
        findViewById<TextView>(R.id.version).text = runCatching {
            "v" + packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("")

        secDevice = Section(this, 1, "设备")
        secImage = Section(this, 2, "系统包", tappable = true)
        secCard = Section(this, 3, "SD 卡", tappable = true)
        secAccount = Section(this, 4, "账号")
        secRun = Section(this, 5, "执行")
        listOf(secDevice, secImage, secCard, secAccount, secRun).forEach { sections.addView(it.view) }

        secCard.onTap { if (!busy && !probing) pickCard() }
        secImage.onTap { if (!busy && !probing) pickImage() }
        buildRail()
        // 锁定态要在 buildAccount 之前读回来：那个函数末尾会调 renderAccount()，
        // 晚一步就是「框里字在、锁没了」，用户以为能改，点进去发现改不了（或者反过来）。
        //
        // 但「上次锁过」不足以说明这次还能锁：密钥可能已经不在了（清过 keystore、
        // 换机恢复备份）。那时密文解不开，输入框却仍被锁着，人会卡在
        // 「填不了、也写不出」的死角。所以锁定态必须同时要求两个字段确实能解开。
        val lockedBefore = prefs.getBoolean("locked", false)
        accountLocked = lockedBefore &&
            Secret.readable(prefs, "user") && Secret.readable(prefs, "pass")
        if (lockedBefore && !accountLocked) {
            val e = Secret.put(prefs.edit(), "user", "")
            Secret.put(e, "pass", "").putBoolean("locked", false).apply()
        }
        buildAccount()

        scroll.setOnScrollChangeListener { _, _, y, _, _ -> applyActive(y) }
        // 写卡要跑几分钟。屏幕一灭，系统可能把进程挂起，dd 的管道也就断了
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        primary.setOnClickListener {
            when {
                busy -> confirmCancel()
                finished -> confirmReboot(toUboot = finishedUboot)
                // 账号未确认时，这个按钮只做一件事：确认。确认完状态立刻变成
                // 「写入 SD 卡」，同一颗按钮换了意思 —— 所以确认之后要滚到执行卡，
                // 并且换文案，否则会被当成「点了没反应」。
                !accountLocked -> onLockTap()
                else -> confirmWrite()
            }
        }
        secondary.setOnClickListener { confirmBackToHarmony() }

        wireBack()
        probe()
    }

    /** 左栏五步。点一下滚到对应的卡 —— 五张卡叠起来有一屏多，索引比滚动条有用。 */
    private fun buildRail() {
        val defs = listOf(
            "设备" to "机型 · 权限 · U-Boot",
            "系统包" to "下载或本机",
            "SD 卡" to "目标设备",
            "账号" to "登录信息",
            "执行" to "写入与收尾",
        )
        railItems = defs.mapIndexed { i, (title, sub) ->
            RailItem(this, i + 1, title, sub).also { item ->
                railSteps.addView(item.view)
                item.onTap { scrollToSection(i) }
            }
        }
    }

    private fun sectionsOf(): List<Section> = listOf(secDevice, secImage, secCard, secAccount, secRun)

    private fun offsetInContent(v: View): Int {
        var y = 0
        var cur: View = v
        while (cur !== content) {
            y += cur.top
            cur = cur.parent as? View ?: break
        }
        return y
    }

    /** 内容顶端划过哪张卡，左栏就高亮哪一步。判据是位置，不是「点过谁」。 */
    private fun applyActive(scrollY: Int) {
        var idx = activeStep
        sectionsOf().forEachIndexed { i, s ->
            if (s.view.visibility == View.VISIBLE && scrollY + dp(150) >= offsetInContent(s.view)) idx = i
        }
        activeStep = idx
        railItems.forEachIndexed { i, item -> item.active(i == idx) }
    }

    private fun scrollToSection(i: Int) {
        val s = sectionsOf().getOrNull(i) ?: return
        if (s.view.visibility != View.VISIBLE) return
        scroll.smoothScrollTo(0, (offsetInContent(s.view) - dp(20)).coerceAtLeast(0))
    }


    // ------------------------------------------------------------------ 账号

    /**
     * 账号这一节的 body 只建一次。
     *
     * 别处的卡片每次都整块重建，是因为内容随状态整块换；这里不行 —— 三个输入框里
     * 有用户正在打的字和光标位置，`removeAllViews` 会把它们一起清掉（打到一半
     * 触发一次 render 就前功尽弃）。所以这里只更新状态文字，body 永远不动。
     */
    private fun buildAccount() {
        // 标签在上、输入框在下。不用 TextInputLayout 的浮动 label：
        // 那套的描边必须喂 ColorStateList 才画得出来，喂单色会静默退化成一条下划线，
        // 真机上就是九十年代的表单。框的描边在 bg_input.xml 里按 state_focused 换色。
        fun field(label: String, hint: String, type: Int, value: String = ""): Pair<View, EditText> {
            val et = EditText(this).apply {
                // id 是 nextFocusForward 的落点，必须有。
                id = View.generateViewId()
                inputType = type
                textSize = 15f
                setSingleLine(true)
                setText(value)
                setTextColor(Palette.text)
                this.hint = hint
                setHintTextColor(Palette.tint(Palette.textDim, 0.72f))
                background = getDrawable(R.drawable.bg_input)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                includeFontPadding = false
                minHeight = dp(46)
                // 键盘右下角那颗键：中间几格是「下一个」，最后一格才是「完成」。
                // 不设的话全是回车换行/收起，用户只能拿手指去点下一格。
                imeOptions = EditorInfo.IME_ACTION_NEXT
            }
            et.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) = renderAccount()
            })
            // 密码框要单独钉一次 transformationMethod，而且必须在 setSingleLine 之后。
            // setSingleLine 内部会换成 SingleLineTransformationMethod，正好把
            // setInputType(PASSWORD) 装上的 PasswordTransformationMethod 顶掉，
            // 结果是密码明文显示。顺序只能是：先 inputType，最后钉 transformationMethod。
            if (type and InputType.TYPE_TEXT_VARIATION_PASSWORD != 0) {
                et.inputType = type
                et.transformationMethod = PasswordTransformationMethod.getInstance()
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = label
                    textSize = 12f
                    setTextColor(Palette.textDim)
                })
                addView(et, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) })
            }
            return col to et
        }

        // hint 不能写成一个具体用户名。上一版这里是 "alice"，结果灰字看着像已经填好，
        // 实际字段是空的 —— 报错说「用户名只能用 2–32 个小写字母」，用户盯着框里的
        // alice 完全不知道哪里错了（我自己也在这上面绕了半小时）。
        //
        // 第四参数是初值，统一从 prefs 取：Activity 被回收重建后接着上次填的来，
        // 而不是让用户从头再敲一遍。用户名与密码经 Secret 走 keystore 加密，
        // 明文密码不落盘。
        val (uBox, uEt) = field("用户名", "小写字母开头，2–32 位", InputType.TYPE_CLASS_TEXT, Secret.get(prefs, "user"))
        val (pBox, pEt) = field(
            "密码",
            "至少 8 位",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            Secret.get(prefs, "pass"),
        )
        // 密码打错在这类工具里是灾难：账号是唯一入口，写错了卡能开机但登不进去，
        // 而且错误只有等第一次输密码时才会暴露。所以必须二次输入。
        //
        // 确认值只在本次输入时用一次，没有保留意义 —— 存两份等于把泄露面翻倍。
        val (p2Box, p2Et) = field(
            "确认密码",
            "再输一遍",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            "",
        )
        val (hBox, hEt) = field("主机名", "matepad", InputType.TYPE_CLASS_TEXT, prefs.getString("host", "matepad")!!)
        val (fBox, fEt) = field("全名", "可留空", InputType.TYPE_CLASS_TEXT, prefs.getString("full", "")!!)
        val (tBox, tEt) = field("时区", "Asia/Shanghai", InputType.TYPE_CLASS_TEXT, prefs.getString("tz", "Asia/Shanghai")!!)
        editUser = uEt
        editPass = pEt
        editPass2 = p2Et
        editHost = hEt
        editFull = fEt
        editTz = tEt

        // 「下一项」的顺序必须按视觉走：用户名 → 密码 → 确认密码 → 主机名 → 全名 → 时区。
        // 不显式指定的话，系统按几何位置找最近的下一格 —— 从第一行右格往下，
        // 它会先看到正下方的「主机名」，于是密码还没确认就跑去做主机名了。
        uEt.nextFocusForwardId = pEt.id
        pEt.nextFocusForwardId = p2Et.id
        p2Et.nextFocusForwardId = hEt.id
        hEt.nextFocusForwardId = fEt.id
        fEt.nextFocusForwardId = tEt.id
        tEt.imeOptions = EditorInfo.IME_ACTION_DONE

        accountHint = para("", 12f).apply { setPadding(0, dp(8), 0, dp(16)) }

        // 两列。六个框竖着排会拉出一米长，横向空间在这里是白送的。
        fun row(a: View, b: View?): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(12))
            addView(a, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(14) })
            addView(
                b ?: View(this@MainActivity),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }

        // 撤销入口：无底色、无描边，跟 hint 同一行（hint 在左、链接在右）。
        unlockLink = linkAction("修改 →") { onLockTap() }
        unlockLink.visibility = View.GONE

        secAccount.body(
            para("账号随 SD 卡一起写入，开机直接登录。root 保持锁定，日常用这个账号加 sudo。", 12.5f)
                .apply { setPadding(0, 0, 0, dp(4)) },
            // 校验提示放最上面：放底部的话，软键盘一弹起来就把它盖住 ——
            // 用户看到卡片变红，却看不见为什么红。
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(accountHint, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(unlockLink)
            },
            row(uBox, pBox),
            row(p2Box, hBox),
            row(fBox, tBox),
        )
        renderAccount()
    }


    private fun accountFields(): Account.Fields = Account.Fields(
        editUser.text.toString().trim(),
        editPass.text.toString(),
        editHost.text.toString().trim(),
        editFull.text.toString().trim(),
        "zh_CN.UTF-8",
        editTz.text.toString().trim(),
    )

    /**
     * 账号能不能用。空串 = 可以。
     *
     * 两次密码比对放在这里而不是 Account.validate：校验器只认「一条密码」，
     * 二次确认是界面层的概念，塞进去会让写卡端也跟着多一个用不上的字段。
     */
    private fun accountError(): String {
        val base = Account.validate(accountFields())
        if (base.isNotEmpty()) return base
        if (!::editPass2.isInitialized) return "再输一遍密码确认。"
        val again = editPass2.text.toString()
        if (again.isEmpty()) return "再输一遍密码确认。"
        if (again != editPass.text.toString()) return "两次输入的密码不一样。"
        return ""
    }

    private fun renderAccount() {
        if (!::editUser.isInitialized) return
        val f = accountFields()
        val err = accountError()
        val passTyped = editPass.text.isNotEmpty()
        val againTyped = editPass2.text.isNotEmpty()

        applyLockVisuals()

        if (accountLocked) {
            secAccount.status("已确认", State.OK)
            accountHint.text = "${f.user} @ ${f.host} · 写入前不可修改"
            accountHint.setTextColor(Palette.ok)
            // 账号一变底部按钮就得跟着变。TextWatcher 只走到这里，不经过 render()，
            // 所以必须自己刷一次 —— 漏了就是「账号已锁定、按钮还是灰的」。
            renderBottom()
            return
        }

        when {
            f.user.isEmpty() && !passTyped -> {
                secAccount.status("待填", State.WARN)
                accountHint.text = "系统包里不带账号，这几项会直接写进 SD 卡。"
                accountHint.setTextColor(Palette.textDim)
            }
            passTyped && !againTyped -> {
                // 只填了一遍密码就不算「就绪」——这正是打错字最容易漏掉的时刻。
                secAccount.status("待确认", State.WARN)
                accountHint.text = "再把密码输一遍，确认没有打错。"
                accountHint.setTextColor(Palette.warn)
            }
            err.isEmpty() -> {
                // 校验通过不等于可以写：还要人再看一眼、按下「确认账号」。
                secAccount.status("待确认", State.WARN)
                accountHint.text = "核对无误后点「确认账号」，之后到写入前都改不了。"
                accountHint.setTextColor(Palette.textDim)
            }
            else -> {
                secAccount.status("待改", State.BAD)
                accountHint.text = err
                accountHint.setTextColor(Palette.bad)
            }
        }
        renderBottom()
    }

    /** 锁定态外观。每次刷账号都调一次，避免「锁了但控件还亮着」。 */
    private fun applyLockVisuals() {
        if (!::unlockLink.isInitialized) return
        val locked = accountLocked
        for (e in listOf(editUser, editPass, editPass2, editHost, editFull, editTz)) {
            // 不用 isEnabled=false：那会让系统把文字压成灰色，语义是「不可用」，
            // 而这里的意思是「已定稿」。改成撤掉焦点能力，字色与描边按只读态换一套。
            e.isFocusable = !locked
            e.isFocusableInTouchMode = !locked
            e.isCursorVisible = !locked
            e.isLongClickable = !locked
            e.background = getDrawable(if (locked) R.drawable.bg_input_ro else R.drawable.bg_input)
            if (locked) e.clearFocus()
        }
        unlockLink.visibility = if (locked) View.VISIBLE else View.GONE
    }

    private fun onLockTap() {
        if (accountLocked) {
            MaterialAlertDialogBuilder(this)
                .setTitle("修改账号")
                .setMessage("此前的确认作废。改完需要重新确认才能写入。")
                .setNegativeButton("不改了", null)
                .setPositiveButton("去修改") { _, _ ->
                    accountLocked = false
                    renderAccount()
                }
                .show()
            return
        }
        val err = accountError()
        if (err.isNotEmpty()) {
            toast(err)
            return
        }
        accountLocked = true
        renderAccount()
        // 从底栏按下的确认，人在屏幕底部，看不到账号卡变绿。
        // 滚回去让结果可见，否则按钮换了文字也会被当成「点了没反应」。
        scrollToSection(3)
        toast("账号已确认")
    }

    /**
     * 界面状态落盘。
     *
     * 放在 onPause 而不是每个 TextWatcher 里：敲一个字写一次磁盘既浪费，
     * 又盖不住「只选了卡、一个字没填」这种情况。onPause 在切后台、锁屏、
     * 以及 Activity 被系统回收之前都会走，是唯一稳定的时机。
     */
    override fun onPause() {
        super.onPause()
        if (!::editUser.isInitialized) return
        // 用户名与密码走 keystore 加密；confirm 值不落盘，尤其别留下上一版
        // 已经写进去的那一份。
        val e = Secret.put(prefs.edit(), "user", editUser.text.toString())
        Secret.put(e, "pass", editPass.text.toString())
        e.remove("pass2")
            .putString("host", editHost.text.toString())
            .putString("full", editFull.text.toString())
            .putString("tz", editTz.text.toString())
            .putBoolean("locked", accountLocked)
            .putString("cardNode", selCard?.node)
            .putString("imagePath", selImage?.path)
            .apply()
    }

    // ------------------------------------------------------------------ 探测

    private fun probe() {
        probing = true
        render()
        bg.execute {
            val d = Probe.device()
            val s = Probe.system()
            val r = Probe.root()
            val hasRoot = r.state != State.BAD

            // 面板型号要 root 才能读；没有 root 时留空，不拿「读不到」吓人 ——
            // 屏型不影响写入，内核开机自己认。
            val pn = if (hasRoot) Probe.panel() else null

            val cs = if (hasRoot) Cards.scan() else emptyList()
            val im = if (hasRoot) Images.scan() else emptyList()
            val boot = if (hasRoot) Bcb.current(cacheDir) else "?"
            val rec = if (hasRoot) Recovery.inspect(cacheDir) else null
            val cat = Catalog.cached(this)

            ui.post {
                devItem = d
                sysItem = s
                rootItem = r
                panelItem = pn
                cardList = cs
                imageList = im
                bootTarget = boot
                recovery = rec
                catalog = cat
                // 之前选中的卡已经不在列表里（比如被拔了），要清掉，不能留着旧对象去写。
                // 再兜一层 prefs：Activity 被回收重建时 selCard 是 null，从上次选的恢复，
                // 否则用户选完卡去填账号、回来发现卡又「未选」。
                selCard = selCard?.let { old -> cs.firstOrNull { it.node == old.node } }
                    ?: prefs.getString("cardNode", null)?.let { n -> cs.firstOrNull { it.node == n } }
                selImage = selImage?.let { old -> im.firstOrNull { it.path == old.path } }
                    ?: prefs.getString("imagePath", null)?.let { p -> im.firstOrNull { it.path == p } }
                // 判据和选卡/选包那处共用 doneMatches()，只在这里读一次 uboot 标记。
                // 刷 recovery 不依赖卡和包（设备卡里就能刷），所以那一支只认操作本身。
                finishedUboot = prefs.getBoolean("done", false) && prefs.getBoolean("doneUboot", false)
                finished = if (finishedUboot) true else doneMatches()
                probing = false
                render()
            }
        }
    }

    // ------------------------------------------------------------------ 渲染

    private fun render() {
        renderDevice()
        renderImage()
        renderCard()
        renderAccount()
        renderRun()
        renderBottom()
        renderRail()
        scroll.post { applyActive(scroll.scrollY) }
    }

    /**
     * 左栏与右上角那颗总体状态。都只是把已有状态翻译成一句话，
     * 不加新的判断 —— 两处判据一旦分叉，就会出现左栏绿、按钮灰。
     */
    private fun renderRail() {
        if (railItems.isEmpty()) return
        val devOk = devItem?.state == State.OK && rootItem?.state == State.OK
        railItems[0].state(
            when {
                probing -> "检测中"
                devOk -> "就绪"
                else -> "待处理"
            },
            when {
                probing -> State.IDLE
                devOk -> State.OK
                else -> State.BAD
            },
        )
        railItems[1].state(
            when {
                selImage != null -> "已选"
                imageList.isEmpty() -> "待下载"
                else -> "待选"
            },
            if (selImage != null) State.OK else State.WARN,
        )
        railItems[2].state(
            if (selCard != null) Fmt.gib(selCard!!.sizeBytes) else "未选",
            if (selCard != null) State.OK else State.WARN,
        )
        val accOk = accountError().isEmpty() && accountFields().user.isNotEmpty()
        railItems[3].state(if (accOk) "就绪" else "待填", if (accOk) State.OK else State.WARN)
        railItems[4].state(
            when {
                busy -> "进行中"
                finished -> "完成"
                lastError != null -> "失败"
                else -> "未开始"
            },
            when {
                busy -> State.WARN
                finished -> State.OK
                lastError != null -> State.BAD
                else -> State.IDLE
            },
        )

        val (label, st) = when {
            probing -> "检测中" to State.IDLE
            busy -> "写入中" to State.WARN
            finished -> "已完成" to State.OK
            devOk && selCard != null && selImage?.kind == Images.Kind.ZST && accOk -> "可以写入" to State.OK
            else -> "未就绪" to State.WARN
        }
        chip.text = label
        chip.setTextColor(Palette.of(st))
        chip.background = roundBg(Palette.tint(Palette.of(st), 0.13f), 100)
        // 左栏底部原来还有一行「下次开机 HarmonyOS」，删了 ——
        // 「下次开机」在设备卡里已经有一行 kvRow，左栏再抄一遍只是噪音。
    }

    private fun renderDevice() {
        if (probing) {
            secDevice.status("检测中", State.IDLE)
            secDevice.body(para("正在读取机型、权限与分区。"))
            return
        }
        val d = devItem ?: return
        val allOk = d.state == State.OK && rootItem?.state == State.OK
        val rec = recovery

        val children = mutableListOf<View>()
        children += kvRow("机型", d.value, Palette.of(d.state))
        children += kvRow("系统", sysItem?.value ?: "-")
        // 有 root 才有这一行；读到型号是常态，读不到只是信息缺失，不参与「能不能写」。
        panelItem?.let { children += kvRow("屏幕", it.value, Palette.of(it.state)) }
        children += kvRow("Root", rootItem?.value ?: "-", rootItem?.let { Palette.of(it.state) })
        children += kvRow("下次开机", bootLabel(bootTarget), bootColor(bootTarget))
        if (rec != null) {
            children += kvRow(
                "U-Boot",
                rec.label,
                when (rec.kind) {
                    Recovery.Kind.OURS -> Palette.ok
                    Recovery.Kind.STOCK -> Palette.warn
                    else -> Palette.idle
                },
            )
            // 这行必须写全：用户看到「引导」两个字不知道是什么，也不知道刷它是干什么用的。
            when (rec.kind) {
                Recovery.Kind.OURS ->
                    children += para(
                        "recovery 分区里是 dby-w09 的 U-Boot：开机先跑它，再由它从 SD 卡加载 Linux 内核。",
                        12f, Palette.idle,
                    ).apply { setPadding(0, dp(6), 0, 0) }
                Recovery.Kind.STOCK ->
                    children += para(
                        "recovery 分区里是原厂引导。写入照常，但刷坏系统后没有救砖入口，只能重刷整机。",
                        12f, Palette.warn,
                    ).apply { setPadding(0, dp(6), 0, 0) }
                Recovery.Kind.UNKNOWN ->
                    children += para(rec.message, 12f, Palette.idle)
                        .apply { setPadding(0, dp(6), 0, 0) }
                else -> Unit
            }
        }
        if (d.state != State.OK) {
            children += para(d.hint, 12f, Palette.bad).apply { setPadding(0, dp(6), 0, 0) }
        } else if (rootItem?.state == State.WARN) {
            children += para(rootItem!!.hint, 12f, Palette.warn).apply { setPadding(0, dp(6), 0, 0) }
        }

        // 刷 U-Boot 的入口挂在设备卡里：能不能点完全由上面几行决定，
        // 单独一张卡会让人以为它跟设备检查无关。
        if (rootItem?.state == State.OK && d.state == State.OK && rec?.kind != Recovery.Kind.NO_ROOT) {
            val ub = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            ub.addView(View(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                    .apply { topMargin = dp(14) }
                setBackgroundColor(Palette.tint(Palette.line, 0.72f))
            })
            ub.addView(mono("U-BOOT", 10f).apply {
                letterSpacing = 0.16f
                setPadding(0, dp(12), 0, dp(2))
            })

            // 两个动作都放在行内，标题说清各自改的是什么。
            // 旧版并排两个同权重描边按钮，「重刷 U-Boot」和「重启到 U-Boot」只差一个字，
            // 而一个会改写分区、另一个只是重启 —— 视觉上看不出这个差别。
            ub.addView(
                actionRow(
                    "重写 recovery 分区",
                    when (rec?.kind) {
                        Recovery.Kind.OURS -> "把 U-Boot 重新写进 recovery。写坏要用 fastboot 救回。"
                        else -> "把 U-Boot 写进 recovery，替换掉原厂引导。写坏要用 fastboot 救回。"
                    },
                    smallAction("重写", danger = true) { confirmUboot() },
                )
            )
            // 「重启进入启动菜单」只在 recovery 里真是我们的 U-Boot 时才给。
            // 原厂 recovery 进去是一屏英文菜单，对用户没有任何用处。
            if (rec?.kind == Recovery.Kind.OURS) {
                ub.addView(View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                    setBackgroundColor(Palette.tint(Palette.line, 0.55f))
                })
                ub.addView(
                    actionRow(
                        "重启进入启动菜单",
                        "只重启，不改任何分区。菜单停 10 秒，默认进 Linux。",
                        linkAction("重启 →") { confirmReboot(toUboot = true) },
                    )
                )
            }
            children += ub
        }

        secDevice.status(if (allOk) "就绪" else "需处理", if (allOk) State.OK else State.BAD)
        secDevice.body(*children.toTypedArray())
    }

    /** 只返回目标名。前面那层「下次开机进」由调用方按语境加 —— 写在这里的话，
     *  「开机进入：下次开机进 Linux」这种重复句一定会出现在某张卡上。 */
    private fun bootLabel(raw: String): String = when {
        raw == "linux" -> "Linux"
        raw == "harmonyos" -> "HarmonyOS"
        raw.startsWith("other:") -> raw.removePrefix("other:")
        else -> "读不到"
    }

    private fun bootColor(raw: String): Int = when (raw) {
        "linux" -> Palette.ok
        "harmonyos" -> Palette.idle
        else -> Palette.warn
    }

    private fun renderCard() {
        if (probing) {
            secCard.status("检测中", State.IDLE)
            secCard.body(para("等设备检查完成。"))
            return
        }
        if (rootItem?.state == State.BAD) {
            secCard.status("需 root", State.BAD)
            secCard.body(para("没有 root 读不到块设备。"))
            return
        }
        val c = selCard
        if (c == null) {
            val none = cardList.isEmpty()
            secCard.status(if (none) "未找到" else "待选", if (none) State.BAD else State.WARN)
            secCard.body(
                para(if (none) "插一张 SD 卡" else "选择目标 SD 卡", 16f, Palette.text),
                para(
                    if (none) "只列外置 SD 卡，内置存储不会出现。"
                    else "本机 ${cardList.size} 张 SD 卡。点这里选。"
                ),
            )
            return
        }

        val kids = mutableListOf<View>()
        kids += headline("${c.model}  ·  ${Fmt.gib(c.sizeBytes)}", 18f)
        kids += mono("${c.node}  ·  ${c.type}")
        if (c.parts.isEmpty()) {
            kids += mono("无分区表")
        } else {
            c.parts.forEach { p -> kids += mono("${p.desc}  ·  ${Fmt.gib(p.sizeBytes)}") }
        }

        if (c.hasW09) {
            kids += para("这张 SD 卡里是现役系统，会被一并擦除。", 12f, Palette.bad)
                .apply { setPadding(0, dp(8), 0, 0) }
        } else {
            kids += para("写入会重分区整张 SD 卡。", 12f, Palette.warn)
                .apply { setPadding(0, dp(8), 0, 0) }
        }

        secCard.status("已选", State.OK)
        secCard.body(*kids.toTypedArray())
    }

    private fun renderImage() {
        if (probing) {
            secImage.status("检测中", State.IDLE)
            secImage.body(para("等设备检查完成。"))
            return
        }
        val im = selImage
        if (im == null) {
            val none = imageList.isEmpty()
            secImage.status(if (none) "待下载" else "待选", State.WARN)
            secImage.body(
                para(if (none) "还没有系统包" else "选择系统包", 16f, Palette.text),
                para(
                    if (none) "可以线上下载，也可以用本机文件。"
                    else "本机 ${imageList.size} 个。"
                ),
                para(
                    "只认 dby-w09 适配包。通用镜像装得上，但触摸、声音、传感器全无。",
                    12f, Palette.warn,
                ).apply { setPadding(0, dp(10), 0, 0) },
                sourceRow(),
            )
            return
        }

        val kids = mutableListOf<View>()
        kids += headline(im.name, 17f)
        kids += mono("${Fmt.bytes(im.sizeBytes)}  ·  解压后约 ${Fmt.bytes(im.estimatedBytes)}")
        // 同名同大的副本可能同时在列表里（一份是 App 下的、一份是自己拷进来的），
        // 文件名与大小都不足以区分，只有路径能说明这是哪一份。
        kids += mono(im.path, 11f)
        // 来源要写出来：同名同大小的两份，一份是 App 下的（下完核过 sha256），
        // 一份是外部拷进来的（只有写卡前的整包校验）。这两者出问题的概率差得远。
        kids += para(
            if (im.verified) "App 下载 · 下载时已核对 sha256"
            else "外部文件 · 未经下载校验，写卡前整包校验并与清单核对",
            12f,
            if (im.verified) Palette.textDim else Palette.warn,
        ).apply { setPadding(0, dp(6), 0, 0) }
        val c = selCard
        if (c != null && im.estimatedBytes > c.sizeBytes) {
            kids += para("比 SD 卡容量大，写不下。", 12f, Palette.bad).apply { setPadding(0, dp(8), 0, 0) }
        }
        if (im.kind != Images.Kind.ZST) {
            kids += para("只接受 .tar.zst。img 系列会丢 capability 与 ACL。", 12f, Palette.bad)
                .apply { setPadding(0, dp(8), 0, 0) }
        }
        kids += sourceRow()
        secImage.status("已选", State.OK)
        secImage.body(*kids.toTypedArray())
    }

    /** 两个来源：线上不用先下 1.5 GB，所以排前面。 */
    private fun sourceRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        row.addView(
            outlined("线上下载") { openCatalog() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) },
        )
        row.addView(
            outlined("本机文件") { pickImage() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        return row
    }

    private fun outlined(text: String, f: () -> Unit): MaterialButton =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            this.text = text
            textSize = 13f
            isAllCaps = false
            setTextColor(Palette.text)
            strokeColor = android.content.res.ColorStateList.valueOf(Palette.line)
            strokeWidth = dp(1)
            cornerRadius = dp(13)
            insetTop = 0
            insetBottom = 0
            setOnClickListener { if (!busy && !probing) f() }
        }

    private fun renderRun() {
        val ready = selCard != null && selImage?.kind == Images.Kind.ZST &&
            accountError().isEmpty() && !probing
        val show = ready || busy || finished || lastError != null
        secRun.view.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return

        when {
            busy -> {
                secRun.status(
                    when (job) {
                        Job.DOWNLOAD -> "下载中"
                        Job.UBOOT -> "刷写中"
                        else -> "写入中"
                    },
                    State.WARN,
                )
                // 进度控件是复用的：每 200 ms 重建一次 body 会丢滚动位置和焦点
                val kids = runChildren()
                if (kids[0].parent == null) secRun.body(*kids)
            }
            lastError != null -> {
                secRun.status("失败", State.BAD)
                secRun.body(
                    para(lastError!!, 13f, Palette.bad),
                    makeLogView().apply { setPadding(dp(12), dp(10), dp(12), dp(10)) },
                )
            }
            finished -> {
                secRun.status("完成", State.OK)
                val kids = mutableListOf<View>()
                if (finishedUboot || job == Job.UBOOT) {
                    kids += doneRow("U-Boot 已写入 recovery 分区")
                    kids += doneRow("原分区已备份到 /data/local/tmp/w09")
                    kids += doneRow("回读 sha256 一致")
                    kids += para("点下面的「重启进入启动菜单」。菜单停 10 秒，默认从 SD 卡进 Linux。", 13f)
                        .apply { setPadding(0, dp(12), 0, 0) }
                } else {
                    kids += doneRow("系统包写入 ${selCard?.model ?: ""}")
                    kids += doneRow("分区按 SD 卡容量一次建好")
                    kids += doneRow("启动标志已写，下次开机进 Linux")
                    kids += para(
                        "点下面的「重启进 Linux」直接进系统。" +
                            "首次启动会扩满文件系统、建 swap、生成 SSH 主机密钥，" +
                            "然后用 ${accountFields().user}@${accountFields().host} 登录。",
                        13f,
                    ).apply { setPadding(0, dp(12), 0, 0) }
                }
                // 「再写一张卡」放卡里不放底栏：装完之后底栏只该有一个主要动作，
                // 摆两个一样大的按钮，用户会愣一下该按哪个。
                val again = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(14), 0, 0)
                }
                again.addView(outlined("再写一张 SD 卡") { restart() })
                kids += again
                secRun.body(*kids.toTypedArray())
            }
            else -> {
                secRun.status("待开始", State.IDLE)
                secRun.body(
                    para(
                        "建分区表 → mkfs.ext4 → 解包 ${Fmt.bytes(selImage?.estimatedBytes ?: 0)} → 写启动标志",
                        13f,
                    ),
                    para("通常十几分钟，看 SD 卡速度。解包用内置静态 tar 与 zstd，capability 与 ACL 原样保留。", 12f)
                        .apply { setPadding(0, dp(6), 0, 0) },
                )
            }
        }
    }

    private fun doneRow(text: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
        }
        row.addView(TextView(this).apply {
            this.text = "✓"
            textSize = 13f
            setTextColor(Palette.ok)
        }, LinearLayout.LayoutParams(dp(24), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(Palette.text)
        })
        return row
    }
    /** 执行卡的控件是复用的：写入过程中每 200 ms 刷一次，重建 View 会丢滚动位置。 */
    private fun runChildren(): Array<View> {
        if (pBar == null) {
            pBar = LinearProgressIndicator(this).apply {
                isIndeterminate = false
                max = 100
                trackThickness = dp(5)
                setIndicatorColor(Palette.accent)
                trackColor = Palette.tint(Palette.accent, 0.14f)
            }
            pText = TextView(this).apply {
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(Palette.textDim)
                setPadding(0, dp(10), 0, 0)
            }
            stepView = TextView(this).apply {
                textSize = 14f
                setTextColor(Palette.text)
                setPadding(0, 0, 0, dp(12))
            }
            logView = makeLogView()
        }
        return arrayOf(
            stepView!!,
            pBar!!,
            pText!!,
            logView!!,
        )
    }

    /** 日志面板。失败时也用它 —— 那时 logView 可能已经从卡片上摘下来了。 */
    private fun makeLogView(): TextView = TextView(this).apply {
        text = logLines.joinToString("\n")
        textSize = 10.5f
        typeface = android.graphics.Typeface.MONOSPACE
        setTextColor(Palette.textDim)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = roundBg(Palette.tint(Palette.ink3, 0.7f), 12)
        maxLines = 6
        ellipsize = android.text.TextUtils.TruncateAt.START
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        lp.topMargin = dp(12)
        layoutParams = lp
    }

    private fun renderBottom() {
        secondary.visibility = if (finished && !finishedUboot) View.VISIBLE else View.GONE
        when {
            probing -> {
                primary.text = "检测中"
                primary.isEnabled = false
                note.text = "正在读取机型、权限与分区。"
            }
            busy -> {
                primary.text = when (job) {
                    Job.DOWNLOAD -> "暂停下载"
                    Job.UBOOT -> "取消刷写"
                    else -> "取消写入"
                }
                primary.isEnabled = true
                note.text = when (job) {
                    Job.DOWNLOAD -> "可续传，之后从断点接着下。"
                    Job.UBOOT -> "取消会让分区内容不完整，重刷一次即可。"
                    // 「别切到别的应用」不是废话：写入跑在本进程里，没有前台服务，
                    // 真被系统回收就是半张卡。写清楚比事后解释省事。
                    else -> "写入期间别拔 SD 卡、别切到别的应用。取消会留下半套系统。"
                }
            }
            finished -> {
                primary.text = if (finishedUboot) "重启进启动菜单" else "重启进 Linux"
                primary.isEnabled = true
                note.text = "直接重启，不用关机再按电源键。"
            }
            rootItem?.state == State.BAD -> {
                primary.text = "需要 root"
                primary.isEnabled = false
                note.text = "写块设备必须有 root。"
            }
            devItem?.state != State.OK -> {
                primary.text = "机型不符"
                primary.isEnabled = false
                note.text = "只支持 DBY-W09。"
            }
            selCard == null -> {
                primary.text = "先选 SD 卡"
                primary.isEnabled = false
                note.text = "只能写外置 SD 卡。"
            }
            selImage == null -> {
                primary.text = "先选系统包"
                primary.isEnabled = false
                note.text = "线上或本机，二选一。"
            }
            selImage?.kind != Images.Kind.ZST -> {
                primary.text = "格式不符"
                primary.isEnabled = false
                note.text = "只接受 .tar.zst。"
            }
            accountError().isNotEmpty() -> {
                val f = accountFields()
                val twice = f.password.isNotEmpty() && editPass2.text.isEmpty()
                primary.text = if (twice) "再输一遍密码" else "先填账号"
                primary.isEnabled = false
                note.text = if (twice) "密码要输两遍，确认没打错。" else "系统包不带账号。"
            }
            !accountLocked -> {
                // 确认账号这件事由底栏承担，卡内不再放第二个强调控件。
                // 按钮文字必须说清它按下去会发生什么：先前是「先确认账号」，
                // 读起来像一句提示而不是一个动作。
                primary.text = "确认账号"
                primary.isEnabled = true
                note.text = "确认后账号写进系统，写入开始前不能再改。"
            }
            else -> {
                primary.text = "写入 SD 卡"
                primary.isEnabled = true
                note.text = "整张 SD 卡会被重建，无法撤销。"
            }
        }
    }

    // ------------------------------------------------------------------ 选择

    private fun pickCard() {
        if (cardList.isEmpty()) {
            toast("没有可写的 SD 卡")
            probe()
            return
        }
        val labels = cardList.map { c ->
            buildString {
                append(c.model).append("  ·  ").append(Fmt.gib(c.sizeBytes))
                append('\n').append(c.node)
                if (c.parts.isNotEmpty()) {
                    append("  ·  ").append(c.parts.joinToString("/") { it.label.ifEmpty { it.fs.ifEmpty { "?" } } })
                }
            }
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("选择目标 SD 卡")
            .setItems(labels) { _, i ->
                selCard = cardList[i]
                refreshFinished()
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 本机文件。列表里只放**能写**的格式和放得下的包，选一个不能写的比不给选更糟。
     *
     * 第一项永远是「线上下载」：1.5 GB 的包不该逼人先用电脑下好再拷进平板，
     * 而本地文件这条路留着 —— 有人就是会用别的工具加速下载。
     */
    private fun pickImage() {
        val labels = ArrayList<String>()
        labels += "线上下载"
        imageList.forEach { im ->
            labels += buildString {
                append(im.name)
                append("  ·  ").append(Fmt.bytes(im.sizeBytes))
                if (im.kind != Images.Kind.RAW) append("（解压后约 ").append(Fmt.bytes(im.estimatedBytes)).append("）")
                // 同名同大小的副本可能有两份，路径是唯一能区分的东西
                append("\n").append(im.path.substringBeforeLast('/'))
                append("  ·  ").append(android.text.format.DateFormat.format("MM-dd HH:mm", im.mtime * 1000))
                if (im.kind != Images.Kind.ZST) append("  ·  不能写")
            }
        }
        if (imageList.isEmpty()) labels += "本机没有 .tar.zst"

        MaterialAlertDialogBuilder(this)
            .setTitle("选择来源")
            .setItems(labels.toTypedArray()) { _, i ->
                if (i == 0) {
                    openCatalog()
                } else if (imageList.isNotEmpty()) {
                    selImage = imageList[i - 1]
                    refreshFinished()
                    render()
                }
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("重新扫描") { _, _ -> probe() }
            .show()
    }

    // ------------------------------------------------------------------ 线上源

    /**
     * 下载源可改。这不是「高级选项」——包放在哪个域名下是运营问题，
     * 换源不该逼用户重装 App。留空回落到内置源。
     */
    private fun editSource() {
        val input = EditText(this).apply {
            setText(Config.manifest(this@MainActivity))
            hint = "gh:owner/repo 或 https://…/manifest.json"
            setSingleLine()
            setTextSize(14f)
            setTextColor(Palette.text)
            background = getDrawable(R.drawable.bg_input)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        // 加速前缀单独一格：它跟「清单在哪」是两件事，混在一格里用户没法只换其中一个。
        val mirror = EditText(this).apply {
            setText(Config.mirror(this@MainActivity))
            hint = "加速前缀，留空=直连"
            setSingleLine()
            setTextSize(14f)
            setTextColor(Palette.text)
            background = getDrawable(R.drawable.bg_input)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), 0)
        }
        box.addView(
            para("清单地址", 12f, Palette.textDim).apply { setPadding(0, 0, 0, dp(6)) },
        )
        box.addView(
            input,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        box.addView(
            para("下载加速", 12f, Palette.textDim).apply { setPadding(0, dp(14), 0, dp(6)) },
        )
        box.addView(
            mirror,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        box.addView(
            para("国内直连 GitHub 约 450 KB/s，加速约 6 MB/s。加速站挂了会自动退回直连。", 11.5f, Palette.textDim)
                .apply { setPadding(0, dp(8), 0, 0) },
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("下载源")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                Config.setManifest(this, input.text.toString().trim())
                Config.setMirror(this, mirror.text.toString().trim())
                toast("已保存")
            }
            .show()
    }

    private fun openCatalog() {
        if (probing) return
        val url = Config.manifest(this)
        if (url.isBlank()) {
            toast("这一版没有配下载源")
            editSource()
            return
        }
        val wait = MaterialAlertDialogBuilder(this)
            .setTitle("线上系统包")
            .setMessage("正在读取清单")
            .setNegativeButton("取消", null)
            .create()
        wait.show()

        bg.execute {
            val (snap, err) = Catalog.fetchAndCache(this, url)
            ui.post done@{
                runCatching { wait.dismiss() }
                if (snap == null) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle("读不到清单")
                        .setMessage("$err\n\n源：$url")
                        .setNegativeButton("改下载源") { _, _ -> editSource() }
                        .setPositiveButton("知道了", null)
                        .show()
                    return@done
                }
                catalog = snap
                val list = snap.rootfs
                if (list.isEmpty()) {
                    toast("清单里没有系统包")
                    return@done
                }
                showOnlineList(list)
            }
        }
    }

    /**
     * 线上包列表。
     *
     * 原来用 `setItems`，Material 把它渲染成一坨没有分隔、没有按压缩放的文字块 ——
     * 我在真机上第一眼也以为那是「清单内容」，点了两次才明白它就是选项。
     * 改成卡片：每份一个圆角框、版本字号大、sha256 用颜色标出有没有校验值。
     */
    private fun showOnlineList(list: List<Catalog.Artifact>) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("线上系统包")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("取消", null)
            .setNeutralButton("改下载源") { _, _ -> editSource() }
            .create()

        list.forEach { a ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = getDrawable(R.drawable.bg_input)
                isClickable = true
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }
            row.addView(para(a.version.ifEmpty { a.name }, 16f, Palette.text))
            row.addView(
                para(
                    a.name + "  ·  " + (if (a.size > 0) Fmt.bytes(a.size) else "大小未知"),
                    12f, Palette.textDim,
                ).apply { setPadding(0, dp(5), 0, 0) },
            )
            row.addView(
                para(
                    if (a.sha256.isEmpty()) "没有校验值" else "sha256 " + a.sha256.take(12) + "…",
                    11.5f,
                    if (a.sha256.isEmpty()) Palette.warn else Palette.ok,
                ).apply { setPadding(0, dp(5), 0, 0) },
            )
            row.setOnClickListener {
                dlg.dismiss()
                confirmDownload(a)
            }
            box.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10) },
            )
        }
        dlg.show()
    }

    private fun confirmDownload(a: Catalog.Artifact) {
        val msg = buildString {
            append(a.name).append('\n')
            append(if (a.size > 0) Fmt.bytes(a.size) else "大小未知")
            append("\n\n存到 /data/local/tmp/w09，会核对 sha256。")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("下载 ${a.version.ifEmpty { "系统包" }}")
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始下载") { _, _ -> startDownload(a) }
            .show()
    }

    private fun startDownload(a: Catalog.Artifact) {
        if (busy) return
        val dest = "${Config.WORK}/${a.name}"
        beginJob(Job.DOWNLOAD, "包 ${a.name}", "来源 ${a.url.substringBefore('?')}")

        bg.execute {
            val d = Downloader(Config.downloadUrls(this, a.url), dest, a.sha256, a.size) { ev ->
                handle(ev) { ok, msg ->
                    if (!ok) {
                        failJob(msg)
                    } else {
                        val size = Shell.run("stat -c %s ${Shell.q(dest)} 2>/dev/null || echo 0", 15)
                            .text.trim().toLongOrNull() ?: 0L
                        val im = Images.Image(dest, size, System.currentTimeMillis() / 1000)
                        ui.post {
                            selImage = im
                            appendLog("已选中 ${im.name}")
                            endJob()
                            note.text = "已下载 ${Fmt.bytes(size)}。选好 SD 卡和账号就能写。"
                            scrollToBottom()
                        }
                    }
                }
            }
            cancelHook = { d.cancel() }
            runCatching { d.run() }.onFailure { ui.post { failJob("下载出错：${it.message}") } }
        }
    }

    // ------------------------------------------------------------------ recovery

    /**
     * 刷 recovery 前的确认。这一步写的是 eMMC 上的引导分区，不动 SD 卡、不动鸿蒙系统分区。
     *
     * 为什么要给「当前是什么」：刷过的机器再刷一次和从原厂刷第一次，风险完全不同；
     * 用户看不到分区里的内容，只能靠这一行。
     */
    private fun confirmUboot() {
        if (busy || probing) return
        if (!hasAsset(RECOVERY_ASSET)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("安装包里没有 U-Boot")
                .setMessage("assets 里缺 recovery.img，这一份刷不了。换一份完整的安装包。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        val cur = recovery
        val msg = buildString {
            append("要刷的是 U-Boot，写进机器的 recovery 分区。\n\n")
            append("它是什么：开机后鸿蒙最先跳过去的一段引导程序。装完 Linux 后，")
            append("由它负责显示启动菜单、从 SD 卡读出内核并启动。没有它，SD 卡插着也进不了 Linux。\n\n")
            append("现在的：").append(cur?.label ?: "读不到").append('\n')
            if (cur?.kind == Recovery.Kind.OURS) append("\n已经是同一份，重刷等于覆盖。\n")
            append("\n会先整段备份到 /data/local/tmp/w09/recovery-prev.img，再写入并回读校验。")
            append("不动 SD 卡，也不动鸿蒙的系统分区。刷完要手动关机再开机。")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("重写 recovery 分区")
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setPositiveButton("刷入") { _, _ -> startUbootFlash() }
            .show()
    }

    private fun startUbootFlash() {
        beginJob(Job.UBOOT, "内置 U-Boot ${Fmt.bytes(assetSize(RECOVERY_ASSET))}")
        bg.execute {
            val err = stageAsset(RECOVERY_ASSET, UBOOT_SRC)
            if (err != null) {
                ui.post { failJob(err) }
                return@execute
            }
            val ok = runCatching {
                Recovery.flash(UBOOT_SRC, cacheDir) { ev ->
                    handle(ev) { good, msg ->
                        if (good) {
                            finishedUboot = true
                            ui.post { finishJob("recovery 已刷入。关机，再按一次电源键。") }
                        } else {
                            failJob(msg)
                        }
                    }
                }
            }.getOrElse {
                ui.post { failJob("刷写过程中出错：${it.message}") }
                false
            }
            if (!ok) appendLogThreadSafe("刷写没有成功")
        }
    }

    private fun hasAsset(name: String): Boolean = runCatching { assets.open(name).close() }.isSuccess

    /**
     * assets 里这一份多大。
     *
     * 不能只靠 openFd：AGP 会把能压的 assets 压进 APK，压缩过的条目没有独立的 fd，
     * openFd 直接抛 FileNotFoundException —— 而这就变成界面上「内置 U-Boot 0 B」，
     * 看着像包坏了。open().available() 对压缩条目同样有效。
     */
    private fun assetSize(name: String): Long = try {
        assets.openFd(name).use { it.length }
    } catch (e: Exception) {
        runCatching { assets.open(name).use { it.available().toLong() } }.getOrDefault(0L)
    }

    /**
     * 把 assets 里的二进制摊到 root 能读的地方。
     *
     * 为什么走 `su cat >`：App 对 /data/local/tmp 没有写权限，而 root 子进程读不了
     * App 私有目录（app_data_file 对它 EACCES，报错长得像「文件不存在」）。
     * 只有这条路两边都能过。
     */
    private fun stageAsset(asset: String, dest: String): String? {
        Shell.run("mkdir -p ${Shell.q(dest.substringBeforeLast('/'))} 2>&1", 20)
        val p = try {
            ProcessBuilder("su", "-c", "cat > ${Shell.q(dest)}; chmod 644 ${Shell.q(dest)}")
                .redirectErrorStream(true).start()
        } catch (e: Exception) {
            return "起不了 su：${e.message}"
        }
        try {
            assets.open(asset).use { input -> p.outputStream.use { input.copyTo(it) } }
        } catch (e: Exception) {
            p.destroyForcibly()
            return "读不到内置 $asset：${e.message}"
        }
        return if (p.waitFor(180L, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0) {
            null
        } else {
            p.destroyForcibly()
            "写不进 $dest（磁盘满了，或者 su 被拒）"
        }
    }

    // ------------------------------------------------------------------ 写卡

    private fun confirmWrite() {
        if (!accountLocked) {
            toast("先在账号栏点「确认账号」")
            scrollToSection(3)
            return
        }
        val c = selCard ?: return
        val im = selImage ?: return

        val msg = buildString {
            append("SD 卡   ").append(c.model).append("  ").append(Fmt.gib(c.sizeBytes)).append('\n')
            append("        ").append(c.node).append('\n')
            append("系统包  ").append(im.name).append('\n')
            append("        ").append(Fmt.bytes(im.sizeBytes)).append('\n')
            append("账号    ").append(accountFields().user).append(" @ ").append(accountFields().host)
                .append("（开机用这个登录）").append('\n')
            if (c.hasW09) append("\nSD 卡内是现役系统，会一起擦掉。")
            append("\n整张 SD 卡会重新分区并格式化，无法撤销。")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("写入 ${c.model}")
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setPositiveButton("写入") { _, _ -> doWrite(c, im) }
            .show()
    }

    private fun doWrite(c: Cards.Card, im: Images.Image) {
        beginJob(
            Job.WRITE,
            "目标 ${c.node}（${c.model}，${Fmt.gib(c.sizeBytes)}）",
            "系统包 ${im.name}，${Fmt.bytes(im.sizeBytes)}",
        )

        bg.execute {
            var fl: Flasher? = null
            val f = Flasher(this, c, im, accountFields(), catalog) { ev ->
                handle(ev) { ok, msg ->
                    if (ok) {
                        afterWrite(c)
                    } else {
                        // 预检已经定性出「这份副本坏了、官方那份在清单里」
                        val re = fl?.redownload
                        failJob(msg, if (re != null) ({ startDownload(re) }) else null)
                    }
                }
            }
            fl = f
            cancelHook = { f.cancel() }
            runCatching { f.run() }
                .onFailure { ui.post { failJob("写入过程中出错：${it.message}") } }
        }
    }

    // ── 长任务的公共外壳 ───────────────────────────────────────────

    private fun beginJob(k: Job, vararg openingLines: String) {
        busy = true
        job = k
        finished = false
        finishedUboot = false
        clearDone()
        lastError = null
        logLines.clear()
        pBar?.setProgressCompat(0, false)
        pText?.text = ""
        stepView?.text = ""
        logView?.text = ""
        openingLines.forEach { appendLog(it) }
        render()
        scrollToBottom()
    }

    /**
     * 三类任务共用的事件出口。Done 交给调用方处理 —— 每类任务收尾要做的事不一样
     * （写卡要接着写启动标志，下载要把文件选中，刷 recovery 只是结束）。
     *
     * 这里全走 ui.post：事件来自后台线程，直接碰 View 会抛
     * "Only the original thread that created a view hierarchy can touch its views"，
     * 而那行崩溃在日志里看着跟任务失败一模一样。
     *
     * **onDone 也必须 post**。收尾动作（failJob 弹对话框、afterWrite 改按钮）全都在
     * 碰 View；漏了这一步，第一次真机写卡就是：dd 早失败了 → fail() 回调 → 在后台线程
     * 弹窗 → 抛 IllegalStateException → 异常冒泡到 doWrite 的 runCatching →
     * 用户看到的是「写入过程中出错：Only the original thread…」，而**真正的原因
     * （mkfs 还是 mount 挂了）被这层异常彻底盖掉**。查了一小时才发现底下没东西可看。
     */
    private fun handle(ev: Event, onDone: (Boolean, String) -> Unit) {
        when (ev) {
            is Event.Step -> ui.post { stepView?.text = ev.text }
            is Event.Log -> ui.post { appendLog(ev.line) }
            is Event.Progress -> ui.post {
                pBar?.setProgressCompat(ev.percent, true)
                pText?.text = buildString {
                    append(ev.percent).append("%   ")
                    append(Fmt.bytes(ev.written))
                    if (ev.bps > 0) append(" · ").append(Fmt.speed(ev.bps))
                    if (ev.secsLeft > 0) append(" · 剩 ").append(Fmt.duration(ev.secsLeft))
                }
            }
            is Event.Done -> {
                if (!ev.ok && ev.message.isNotBlank()) ui.post { appendLog(ev.message) }
                ui.post { runCatching { onDone(ev.ok, ev.message) } }
            }
        }
    }

    private fun failJob(msg: String, redo: (() -> Unit)? = null) {
        busy = false
        job = Job.NONE
        cancelHook = null
        finished = false
        // 重写失败说明这张卡现在状态不明，之前那条「已写好」的记录必须作废，
        // 否则底栏还挂着「重启进 Linux」，用户真去重启就进了一个写了一半的系统。
        clearDone()
        lastError = msg
        render()
        val b = MaterialAlertDialogBuilder(this)
            .setTitle("未完成")
            .setMessage(msg)
            .setPositiveButton("知道了", null)
        // 包坏了这一支有确定的下一步：官方那份就在清单里，让 App 自己下。
        // 让人回到浏览器再下一次 1.6 GB，是这条链上唯一没必要重复的劳动。
        if (redo != null) b.setNegativeButton("重新下载") { _, _ -> redo() }
        b.show()
    }

    private fun finishJob(noteText: String) {
        busy = false
        job = Job.NONE
        cancelHook = null
        finished = true
        markDone(finishedUboot)
        render()
        // render() 会按 finished 分支重写 note，这里再覆盖一次 ——
        // 调用方给的文案更具体（带版本号 / 下一步该按什么键）。
        note.text = noteText
        scrollToBottom()
    }

    /**
     * 把「这张卡已经写好」落盘。
     *
     * 为什么必须存：写卡状态原本只在内存里，App 被系统回收、或者用户手动清掉之后重开，
     * 界面会退回「未开始」、底栏变回「写入 SD 卡」。用户看着刚写完的卡被问「要不要写」，
     * 十有八九会再点一次，白等十几分钟 —— 而这十几分钟完全没意义。
     *
     * 存的是「包路径 + 卡节点」而不是一个布尔：换卡或换包之后必须失效，
     * 否则新卡还空着，App 却说已经写好了。
     */
    private fun markDone(uboot: Boolean) {
        prefs.edit()
            .putBoolean("done", true)
            .putBoolean("doneUboot", uboot)
            .putString("doneImage", selImage?.path)
            .putString("doneCard", selCard?.node)
            .apply()
    }

    private fun clearDone() {
        prefs.edit().remove("done").apply()
    }

    /** 「上次写好」这条记录，是不是正好对应现在选中的这张卡和这个包。 */
    private fun doneMatches(): Boolean =
        selCard != null && selImage != null &&
            prefs.getBoolean("done", false) &&
            prefs.getString("doneImage", null) == selImage?.path &&
            prefs.getString("doneCard", null) == selCard?.node

    /**
     * 选卡或选包之后重算「完成」。
     *
     * 写完之后底栏是「重启进 Linux」，这时候用户换一张空卡、或者换一个包，
     * 按钮还挂在那儿就是骗人 —— 点下去进的是没写过的卡。判据只有一处（doneMatches），
     * 和 probe() 共用，免得两边哪天分叉。
     */
    private fun refreshFinished() {
        // 刷 recovery 的完成态跟卡、包都无关，不该被选卡选包碰掉。
        if (!finished || finishedUboot) return
        if (!doneMatches()) {
            finished = false
            finishedUboot = false
        }
    }

    /** 收尾但不算「完成」：下载结束就属这一类 —— 卡还没写，不该把按钮换成「重新写卡」。 */
    private fun endJob() {
        busy = false
        job = Job.NONE
        cancelHook = null
        finished = false
        render()
    }

    /**
     * 写完之后只剩一步：写启动标志。
     *
     * 账号不在这里 —— Flasher 在卸载卡之前就把它写进 misc 了（那时卡还挂着，
     * 写失败能当场报出来）。这里再写一遍会覆盖同一块区域，没有意义。
     *
     * 分区表也不用重建 —— 新流程是「先按卡容量建分区、再 mkfs」，一次到位；
     * 旧流程（dd 整镜像 + 事后扩 GPT）那一步已经不存在了。
     *
     * 全程 runCatching：这里跑在后台线程，抛出去的异常会直接杀进程，
     * 用户只会看到 App 自己消失。第一版就是这么崩的（写 GPT 的临时文件被 root 占了，EACCES）。
     */
    private fun afterWrite(c: Cards.Card) {
        ui.post { stepView?.text = "写启动标志" }
        val b = runCatching { Bcb.setLinux(cacheDir) }
            .getOrElse { Bcb.Result(false, "写启动标志时出错：${it.message}") }
        appendLogThreadSafe(b.message)
        if (!b.ok) {
            ui.post {
                failJob(
                    "启动标志没写进去：${b.message}\n\n" +
                        "SD 卡上的系统本身是完整的，但开机会仍然进鸿蒙。重新写一遍即可，不用换卡。",
                )
            }
            return
        }
        // 读回来再刷新左栏。不刷的话写完还挂着「下次开机 HarmonyOS」，
        // 跟下面那句「启动标志已写」自相矛盾 —— 用户第一反应是「到底写进去没有」。
        val now = runCatching { Bcb.current(cacheDir) }.getOrDefault("linux")
        ui.post {
            bootTarget = now
            appendLog("完成：SD 卡已就绪，下次开机进 Linux")
            finishJob("SD 卡已写好。点重启就能进 Linux，不用关机。")
        }
    }

    private fun appendLog(line: String) {
        logLines.addLast(line)
        while (logLines.size > 60) logLines.removeFirst()
        logView?.text = logLines.joinToString("\n")
    }

    /** 长任务回调在后台线程，日志也要从后台线程写 —— 统一转主线程，避免两条路径各写一份。 */
    private fun appendLogThreadSafe(line: String) {
        line.lineSequence().filter { it.isNotBlank() }.forEach { l ->
            ui.post { appendLog(l) }
        }
    }

    private fun confirmCancel() {
        val title: String
        val body: String
        val danger: String
        val safe: String
        when (job) {
            Job.DOWNLOAD -> {
                title = "暂停下载"
                body = "已下载的部分保留在本机，下次从断点续传。"
                danger = "暂停下载"
                safe = "继续下载"
            }
            Job.UBOOT -> {
                title = "取消刷写？"
                body = "分区里会留下半截内容，重刷一次即可，设备不会变砖。"
                danger = "确认取消"
                safe = "继续刷写"
            }
            else -> {
                title = "确认取消写入？"
                body = "SD 卡上会留下不完整的系统，只能重写这张 SD 卡。"
                danger = "确认取消"
                safe = "继续写入"
            }
        }
        destructiveDialog(title, body, safe, danger) { cancelHook?.invoke() }
    }

    /**
     * 破坏性操作的确认框：安全操作在上、危险操作在下，不用系统默认的左右两颗。
     *
     * 触发它的按钮就在屏幕右下角，系统默认布局会把危险操作摆回同一个位置 ——
     * 手指连点两下，第二次正好落在「取消」上。竖排之后，拇指的自然落点是上方的
     * 「继续」，想取消必须刻意下移一格。
     */
    private fun destructiveDialog(
        title: String,
        body: String,
        safe: String,
        danger: String,
        onDanger: () -> Unit,
    ) {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(6))
        }
        col.addView(
            para(body, 13f, Palette.textDim).apply {
                setPadding(0, 0, 0, dp(18))
            },
        )
        val bSafe = MaterialButton(this).apply {
            text = safe
            textSize = 14f
            isAllCaps = false
            cornerRadius = dp(13)
            insetTop = dp(8)
            insetBottom = dp(8)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Palette.accent)
            setTextColor(Palette.ink)
        }
        val bDanger = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = danger
            textSize = 14f
            isAllCaps = false
            cornerRadius = dp(13)
            insetTop = dp(8)
            insetBottom = dp(8)
            setTextColor(Palette.bad)
            strokeWidth = dp(1)
            strokeColor = android.content.res.ColorStateList.valueOf(Palette.bad)
        }
        col.addView(
            bSafe,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        col.addView(
            bDanger,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        val d = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(col)
            .create()
        bSafe.setOnClickListener { d.dismiss() }
        bDanger.setOnClickListener {
            d.dismiss()
            onDanger()
        }
        d.show()
    }

    private fun restart() {
        finished = false
        finishedUboot = false
        clearDone()
        busy = false
        job = Job.NONE
        lastError = null
        pBar?.setProgressCompat(0, false)
        pText?.text = ""
        stepView?.text = ""
        logLines.clear()
        logView?.text = ""
        selImage = null
        render()
        probe()
    }

    /**
     * 立刻重启，并且保证落到 U-Boot。
     *
     * 为什么不只是一条 `reboot`：ABL 是按 misc 里的 BCB 决定进哪边的，BCB 空着就直接回鸿蒙。
     * 所以先把 BCB 写成 boot-recovery 再重启，才是「一定进 U-Boot」。
     * 这一步和「关机再按电源键」完全等价，只是少一次按键，也不会按错键。
     *
     * toUboot 只影响标题：写卡完是「现在就试」，在设备卡里是「我要进 U-Boot」，
     * 动作一模一样，说的不该是两句不同的话。
     */
    private fun confirmReboot(toUboot: Boolean = false) {
        MaterialAlertDialogBuilder(this)
            .setTitle(if (toUboot) "重启进入启动菜单" else "现在重启")
            .setMessage(
                "屏幕会黑一下，接着出启动菜单，停 10 秒后从 SD 卡启动 Linux。\n\n" +
                    "SD 卡没写好的话会停在菜单里：长按电源键关机，再开机就回鸿蒙。"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("重启") { _, _ -> rebootNow() }
            .show()
    }

    private fun rebootNow() {
        bg.execute {
            val r = runCatching { Bcb.setLinux(cacheDir) }
                .getOrElse { Bcb.Result(false, it.message ?: "写启动标志时出错") }
            if (!r.ok) {
                ui.post { toast("没重启：${r.message}") }
                return@execute
            }
            // sync 之后再 reboot：reboot 自己会 sync，但卡刚写完，早一点落盘少一分赌
            Shell.run("sync 2>&1", 60L)
            ui.post { toast("正在重启…") }
            Shell.run("reboot 2>&1", 20L)
        }
    }

    private fun confirmBackToHarmony() {
        MaterialAlertDialogBuilder(this)
            .setTitle("改回 HarmonyOS 启动")
            .setMessage("只清 misc 里的启动标志，SD 卡上数据不动。下次开机会进鸿蒙。")
            .setNegativeButton("取消", null)
            .setPositiveButton("改回") { _, _ ->
                bg.execute {
                    val r = Bcb.setHarmony(cacheDir)
                    ui.post {
                        toast(r.message)
                        bootTarget = Bcb.current(cacheDir)
                        render()
                    }
                }
            }
            .show()
    }

    // ------------------------------------------------------------------ 杂项

    private fun scrollToBottom() {
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun toast(s: String) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show()
    }

    // onBackPressed() 在 API 33 废弃了；用 dispatcher 才能和「写入中先确认」这一层配合
    private fun wireBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (busy) confirmCancel() else finish()
            }
        })
    }

    override fun onDestroy() {
        cancelHook?.invoke()
        bg.shutdownNow()
        super.onDestroy()
    }

    companion object {
        /** 内置的 U-Boot：assets 里这一份是「开箱就能刷」的兜底，不需要联网。 */
        private const val RECOVERY_ASSET = "recovery.img"

        /** 摊开后的位置。放 /data/local/tmp 是因为 App 与 root 只有这一个共同可写处。 */
        private const val UBOOT_SRC = "/data/local/tmp/w09/recovery-new.img"
    }
}
