package org.w09.linux

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.card.MaterialCardView

/**
 * 一套颜色：墨底、灰绿字、暖赭强调。
 *
 * 值从资源读（values / values-night），所以深色浅色两套是同一份代码。
 * load() 必须在建任何控件之前调一次 —— 控件构造时就把颜色取走了。
 */
object Palette {
    var ink = Color.BLACK
    var ink2 = Color.BLACK
    var ink3 = Color.BLACK
    var line = Color.DKGRAY
    var text = Color.WHITE
    var textDim = Color.GRAY
    var accent = Color.WHITE
    var ok = Color.GREEN
    var warn = Color.YELLOW
    var bad = Color.RED
    var onBad = Color.WHITE
    var badDim = Color.DKGRAY
    var idle = Color.GRAY

    fun load(c: Context) {
        ink = c.getColor(R.color.ink)
        ink2 = c.getColor(R.color.ink_2)
        ink3 = c.getColor(R.color.ink_3)
        line = c.getColor(R.color.line)
        text = c.getColor(R.color.text)
        textDim = c.getColor(R.color.text_dim)
        accent = c.getColor(R.color.accent)
        ok = c.getColor(R.color.ok)
        warn = c.getColor(R.color.warn)
        bad = c.getColor(R.color.bad)
        idle = textDim
    }

    fun of(s: State): Int = when (s) {
        State.OK -> ok
        State.WARN -> warn
        State.BAD -> bad
        State.IDLE -> idle
    }

    /** 同色降低透明度，用来做 pill 底、徽标底这类「淡色块」。 */
    fun tint(color: Int, alpha: Float): Int = Color.argb(
        (alpha.coerceIn(0f, 1f) * 255).toInt(),
        Color.red(color), Color.green(color), Color.blue(color),
    )
}

enum class State { OK, WARN, BAD, IDLE }

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

fun Context.themeColor(attr: Int): Int =
    com.google.android.material.color.MaterialColors.getColor(this, attr, Color.BLACK)

fun Context.roundBg(color: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = dp(radiusDp).toFloat()
    setColor(color)
}

fun Context.circleBg(color: Int): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setColor(color)
}

/**
 * 一个步骤卡：编号 + 标题 + 状态胶囊，下面是随状态整块换的内容。
 *
 * 不用 XML：五张卡的 body 各有四五种形态（未选/已选/进行中/完成/失败），
 * 写 XML 是四五套 visibility 加一堆「切走了忘记隐藏」的坑。
 */
class Section(ctx: Context, index: Int, title: String, tappable: Boolean = false) {

    val view = MaterialCardView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = ctx.dp(14) }
        // 16 而不是 20：卡片是最大的圆角容器，再大就接近胶囊。
        // 令牌刻度定为 12（卡内控件）/16（卡片）/999（状态胶囊）三档，
        // 12 与 16 的差值在真机上能看出「包含关系」，20 与 12 相差太多，
        // 控件像是浮在卡片外面。
        radius = ctx.dp(16).toFloat()
        strokeWidth = ctx.dp(1)
        setStrokeColor(Palette.line)
        setCardBackgroundColor(Palette.ink2)
        cardElevation = 0f
        isClickable = tappable
        isFocusable = tappable
        if (tappable) rippleColor = ColorStateList.valueOf(Palette.tint(Palette.accent, 0.10f))
    }

    private val badge = TextView(ctx).apply {
        text = String.format("%02d", index)
        textSize = 12f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(Palette.accent)
        background = ctx.circleBg(Palette.tint(Palette.accent, 0.16f))
        layoutParams = LinearLayout.LayoutParams(ctx.dp(34), ctx.dp(34))
    }

    private val titleView = TextView(ctx).apply {
        text = title
        textSize = 18f
        setTextColor(Palette.text)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val pill = TextView(ctx).apply {
        textSize = 11f
        gravity = Gravity.CENTER
        setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(10), ctx.dp(5))
    }

    private val bodyView = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(16) }
    }

    init {
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(badge)
            addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = ctx.dp(12) })
            addView(pill)
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(22), ctx.dp(20), ctx.dp(22), ctx.dp(22))
            addView(head)
            addView(bodyView)
        }
        view.addView(col)
        status("", State.IDLE)
    }

    fun status(text: String, state: State) {
        val c = Palette.of(state)
        pill.text = text
        pill.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        pill.setTextColor(c)
        pill.background = ctx().roundBg(Palette.tint(c, if (state == State.IDLE) 0.08f else 0.14f), 100)

        // 编号跟着状态走：正常一档淡强调，出问题立刻变红变黄，扫一眼就知道哪一步卡住
        val badgeColor = if (state == State.IDLE) Palette.accent else c
        badge.setTextColor(badgeColor)
        badge.background = ctx().circleBg(Palette.tint(badgeColor, 0.16f))
    }

    fun body(vararg children: View) {
        bodyView.removeAllViews()
        children.forEach { bodyView.addView(it) }
    }

    fun onTap(f: () -> Unit) {
        view.setOnClickListener { f() }
    }

    private fun ctx(): Context = view.context
}

/**
 * 左栏的一行：序号、标题、实时状态。点它跳到对应的卡。
 *
 * 状态用「小圆点 + 一行小字」表达，不用颜色编码整个条目 ——
 * 整条染色会盖掉当前选中行的底色。
 */
class RailItem(ctx: Context, index: Int, private val title: String, initial: String) {

    val view = FrameLayout(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = ctx.dp(3) }
        isClickable = true
        isFocusable = true
    }

    private val bar = View(ctx).apply {
        layoutParams = FrameLayout.LayoutParams(ctx.dp(3), ctx.dp(18)).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        background = ctx.roundBg(Palette.accent, 2)
        visibility = View.GONE
    }

    private val num = TextView(ctx).apply {
        text = String.format("%02d", index)
        textSize = 10f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(Palette.textDim)
        background = ctx.circleBg(Palette.tint(Palette.textDim, 0.12f))
        layoutParams = LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22))
    }

    private val titleView = TextView(ctx).apply {
        text = title
        textSize = 14f
        setTextColor(Palette.textDim)
    }

    private val subView = TextView(ctx).apply {
        text = initial
        textSize = 11f
        setTextColor(Palette.textDim)
        alpha = 0.75f
        setPadding(0, ctx.dp(1), 0, 0)
    }

    private val dot = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ctx.dp(7), ctx.dp(7)).apply { marginStart = ctx.dp(8) }
        background = ctx.circleBg(Palette.tint(Palette.textDim, 0.4f))
    }

    init {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(16), ctx.dp(9), ctx.dp(12), ctx.dp(9))
            addView(num)
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(ctx.dp(10), 0, 0, 0)
                    addView(titleView)
                    addView(subView)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(dot)
        }
        view.addView(row)
        view.addView(bar)
    }

    fun state(label: String, state: State) {
        subView.text = label
        subView.alpha = if (state == State.IDLE) 0.75f else 1f
        val c = Palette.tint(Palette.of(state), if (state == State.IDLE) 0.35f else 1f)
        (dot.background as GradientDrawable).setColor(c)
    }

    fun active(on: Boolean) {
        view.background = if (on) view.context.roundBg(Palette.accent, 13) else null
        if (on) {
            view.background = GradientDrawable().apply {
                cornerRadius = view.context.dp(13).toFloat()
                setColor(Palette.tint(Palette.accent, 0.09f))
            }
        }
        bar.visibility = if (on) View.VISIBLE else View.GONE
        titleView.setTextColor(if (on) Palette.text else Palette.textDim)
        num.setTextColor(if (on) Palette.accent else Palette.textDim)
    }

    fun onTap(f: () -> Unit) {
        view.setOnClickListener { f() }
    }
}

/** 「标签 —— 值」的一行。标签定宽，几行之间值能对齐。 */
fun Context.kvRow(label: String, value: String, valueColor: Int? = null): View {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(4), 0, dp(4))
    }
    row.addView(TextView(this).apply {
        text = label
        textSize = 12f
        setTextColor(Palette.textDim)
    }, LinearLayout.LayoutParams(dp(78), ViewGroup.LayoutParams.WRAP_CONTENT))
    row.addView(TextView(this).apply {
        text = value
        textSize = 14f
        setTextColor(valueColor ?: Palette.text)
        setLineSpacing(dp(2).toFloat(), 1f)
    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    return row
}

/** 正文一段。 */
fun Context.para(text: String, size: Float = 13f, color: Int? = null): TextView = TextView(this).apply {
    this.text = text
    textSize = size
    setLineSpacing(dp(3).toFloat(), 1f)
    setTextColor(color ?: Palette.textDim)
}

/** 卡片里的「主答案」：型号、文件名。 */
fun Context.headline(text: String, size: Float = 19f): TextView = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(Palette.text)
    setLineSpacing(dp(2).toFloat(), 1f)
}

/** 技术值（节点名、容量、版本号）一律等宽，眼球不用重排。 */
fun Context.mono(text: String, size: Float = 12.5f, color: Int? = null): TextView = TextView(this).apply {
    this.text = text
    textSize = size
    typeface = Typeface.MONOSPACE
    setTextColor(color ?: Palette.textDim)
    setLineSpacing(dp(3).toFloat(), 1f)
}

/** 一个状态胶囊，跟卡片标题右边那个同款。 */
fun Context.pillView(text: String, state: State): TextView = TextView(this).apply {
    this.text = text
    textSize = 11f
    gravity = Gravity.CENTER
    setPadding(dp(10), dp(5), dp(10), dp(5))
    setTextColor(Palette.of(state))
    background = roundBg(Palette.tint(Palette.of(state), 0.14f), 100)
}

/**
 * 卡内次级动作：36 高、12 圆角、1px 描边。
 *
 * 尺寸不是随手定的：同一个控件在 44dp 高时会被读成「和底栏按钮一样的主操作」。
 * 36 只比输入框（40）矮一点，属于「字段级」而不是「页面级」。
 * danger 只把描边和字色换成 bad，不加底色 —— 一上底色就回到主操作的重量。
 */
fun Context.smallAction(text: String, danger: Boolean = false, f: () -> Unit) =
    com.google.android.material.button.MaterialButton(
        this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        this.text = text
        textSize = 13f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        insetTop = 0
        insetBottom = 0
        setPadding(dp(16), 0, dp(16), 0)
        cornerRadius = dp(12)
        strokeWidth = dp(1)
        val c = if (danger) Palette.bad else Palette.textDim
        setTextColor(c)
        strokeColor = android.content.res.ColorStateList.valueOf(
            if (danger) Palette.tint(Palette.bad, 0.42f) else Palette.line
        )
        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.TRANSPARENT)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
        setOnClickListener { f() }
    }

/** 纯文字链。没有底色、没有描边，只靠字色表示可点。 */
fun Context.linkAction(text: String, f: () -> Unit): TextView = TextView(this).apply {
    this.text = text
    textSize = 13f
    setTextColor(Palette.accent)
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(4), dp(6), dp(4), dp(6))
    isClickable = true
    isFocusable = true
    setOnClickListener { f() }
}

/**
 * 行内动作：左侧「标题 + 一句后果」，右侧一个动作控件。
 *
 * 两个动作改成行内之后，标题本身承担了区分职责 —— 一个说「写哪个分区」，
 * 一个说「重启去哪里」。旧版两个都是「U-Boot」，只差一个字，靠颜色区分不可靠。
 */
fun Context.actionRow(title: String, desc: String, action: View): View {
    val txt = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(this@actionRow).apply {
            text = title
            textSize = 14f
            setTextColor(Palette.text)
        })
        addView(TextView(this@actionRow).apply {
            text = desc
            textSize = 11.5f
            setTextColor(Palette.textDim)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(3), 0, 0)
        })
    }
    return LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(11), 0, dp(11))
        addView(txt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(16)
        })
        addView(action)
    }
}

/** 卡片内一条细分隔线，用在两段之间。 */
fun Context.hairline(): View = View(this).apply {
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, dp(1),
    )
    setBackgroundColor(Palette.tint(Palette.line, 0.72f))
}

fun Context.sp(v: Float): Float = TypedValue.applyDimension(
    TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics
)
