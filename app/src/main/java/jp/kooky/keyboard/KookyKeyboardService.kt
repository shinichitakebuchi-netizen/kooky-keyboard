package jp.kooky.keyboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlin.math.abs

class KookyKeyboardService : InputMethodService() {

    companion object {
        const val TAB_JA = 0
        const val TAB_EN = 1
        const val TAB_NUM = 2
        const val TAB_PHRASE = 3 // ここから定型文カテゴリ
        const val TAB_CLIP = 4   // コピーした文の履歴
    }

    private lateinit var store: PhraseStore
    private lateinit var dict: Dict
    private var categories: MutableList<Category> = mutableListOf()

    private var tab = TAB_JA
    private var userTab = TAB_JA

    // 入力切替キーで あ→A→1 を順に切り替える（定型文から戻るときはこのモードへ）
    private var inputMode = TAB_JA
    private var modeKey: TextView? = null

    // サイズ設定（％）。設定画面で変わったら作り直す
    private var heightPct = 100
    private var oneHandPct = 78

    // 配色と背景の透過率（％）
    private var pal: Palette = Themes.SUMI
    private var bgTrans = 0

    // 背景色に透過率をかけたもの（キー自体は透過しない）
    private fun bgColor(): Int {
        val alpha = (255 * (100 - bgTrans) / 100).coerceIn(0, 255)
        return (alpha shl 24) or (pal.bg and 0x00FFFFFF)
    }

    // 今の見た目の設定（変わっていたらキーボードを作り直す）
    private fun lookKey(): String {
        val pr = prefs()
        return listOf(
            pr.getInt("height_pct", 100).coerceIn(70, 150),
            pr.getInt("onehand_pct", 78).coerceIn(55, 95),
            pr.getString("theme", Themes.DEFAULT),
            pr.getInt("touch_dx", 0), pr.getInt("touch_dy", 0), pr.getInt("flick_rot", 0), pr.getInt("flick_th", 18),
            pr.getBoolean(Calib.PREF_ON, false),
            listOf("phrase", "clip", "selall", "float", "tilt", "hand", "mic").joinToString("") { if (toolOn(it)) "1" else "0" },
            // 移ろいのときは、今の色（墨／白練）も比べる。日の出・日の入りを過ぎたら次に開いたときに切り替わる
            Themes.current(this).name,
            pr.getInt("accent", 0), pr.getInt("accent_i", 0), pr.getInt("glass", 60),
            pr.getInt("bg_trans", 0).coerceIn(0, 90),
            pr.getInt("key_trans", 0).coerceIn(0, 90),
            pr.getLong("bg_image", 0L),
            pr.getString("bg_crop", ""),
            pr.getBoolean("floating", false),
            pr.getInt("float_pct", 88).coerceIn(50, 100),
            pr.getString("nav_mode", "color"),
            pr.getInt("tilt_deg", 0).coerceIn(0, 12),
            pr.getBoolean("tilt_on", true),
            pr.getInt("flick_pct", 100),
            pr.getString("tilt_dir", "right")
        ).joinToString("|")
    }

    private var builtLook = ""

    // 動く背景（GIF）。キーボードが見えている間だけ動かす（電池のため）
    private var bgAnim: Drawable? = null

    private fun startBgAnim() {
        val a = bgAnim
        if (Build.VERSION.SDK_INT >= 28 && a is android.graphics.drawable.AnimatedImageDrawable && !a.isRunning) a.start()
    }

    private fun stopBgAnim() {
        val a = bgAnim
        if (Build.VERSION.SDK_INT >= 28 && a is android.graphics.drawable.AnimatedImageDrawable && a.isRunning) a.stop()
    }

    // ---------- 音声入力 ----------
    private var voicePanel: View? = null
    private var voiceStatus: TextView? = null
    private var voiceBody: TextView? = null
    private var voiceMainBtn: TextView? = null
    private var voiceSubBtn: TextView? = null
    private var recognizer: SpeechRecognizer? = null
    private val voiceBuf = StringBuilder()
    private var voiceListening = false
    private var voiceStopping = false
    private var voiceFinished = false
    private var lastRaw = ""
    private var lastInserted = ""
    private var voiceStage = 0 // 0=非表示 1=聞き取り中 2=添削中 3=入力済み 4=お知らせ
    private var voiceToken = 0 // キャンセル後に古い結果が入らないようにする番号
    private var voiceAi = false // true＝AI添削モード（長押しで開始）

    // 押したときの波紋（ライトは暗め、それ以外は明るめ）
    private fun press(color: Int, radius: Float): Drawable {
        val light = pal.light
        val rip = if (light) 0x22000000 else 0x33FFFFFF
        if (pal.apple) return applePress(color, rip)
        if (!pal.wa) return Ui.pressable(keyColor(color), radius, rip)
        // 和の配色：角はほぼ四角、キーには細い罫線（朱・透明のものは線なし）
        val d = GradientDrawable().apply {
            setColor(keyColor(color))
            cornerRadius = minOf(radius, dp(3).toFloat())
            if (color == pal.key || color == pal.card) setStroke(maxOf(1, dp(1) / 2), keyColor(pal.line))
        }
        return RippleDrawable(ColorStateList.valueOf(rip), d, null)
    }

    // Apple風（Spell）のキー：iOS 26〜27 の Liquid Glass に寄せる
    // ・角丸を大きく（9dp）、下の影はなし
    // ・ふちに薄い暗い線（iOS 27 の「ふちを暗く」）、上側に明るい光（スペキュラ）
    // ・「ガラスの濃さ」（glass）で面の不透明さが変わる（0＝クリア、100＝ティント）
    private var glass = 60
    private fun applePress(color: Int, rip: Int): Drawable {
        val r = dp(9).toFloat()
        if (color == pal.bg || color == pal.card || color == Color.TRANSPARENT) {
            return RippleDrawable(ColorStateList.valueOf(rip), null,
                GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = r })
        }
        val light = pal.light
        val a = (110 + glass * 145 / 100).coerceIn(0, 255)
        val base = keyColor(color)
        val faceA = Color.alpha(base) * a / 255
        val top = blend(base, Color.WHITE, if (light) 0f else 0.10f)
        val face = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
            (faceA shl 24) or (top and 0xFFFFFF), (faceA shl 24) or (base and 0xFFFFFF))).apply {
            cornerRadius = r
            setStroke(maxOf(1, dp(1) / 2), if (light) 0x24000000 else 0x55000000)
        }
        val shine = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
            if (light) 0x66FFFFFF else 0x30FFFFFF, 0x00FFFFFF, 0x00FFFFFF)).apply { cornerRadius = r }
        val ld = LayerDrawable(arrayOf(face, shine))
        val hl = maxOf(1, dp(1) / 2)
        ld.setLayerInset(1, hl, hl, hl, hl)
        return RippleDrawable(ColorStateList.valueOf(rip), ld, null)
    }

    private fun blend(c1: Int, c2: Int, t: Float): Int {
        fun ch(sh: Int) = (((c1 shr sh) and 0xFF) * (1 - t) + ((c2 shr sh) and 0xFF) * t).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    // Spell の地：上の角を丸めたガラスの板（上のふちに細い光）
    private fun appleBoard(): Drawable {
        val r = dp(26).toFloat()
        val c = bgColor()
        val board = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
            blendA(c, Color.WHITE, if (pal.light) 0.25f else 0.06f), c)).apply {
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val edge = GradientDrawable().apply {
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(Color.TRANSPARENT)
            setStroke(maxOf(1, dp(1) / 2), if (pal.light) 0x99FFFFFF.toInt() else 0x33FFFFFF)
        }
        return LayerDrawable(arrayOf(board, edge))
    }
    private fun blendA(c: Int, w: Int, t: Float) = (Color.alpha(c) shl 24) or (blend(c, w, t) and 0xFFFFFF)

    // キーボードの文字は端末の標準（ゴシック）。設定の「文字」は設定画面だけに効く
    private fun tf(bold: Boolean): Typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

    // 手作りアイコンを背景の真ん中に重ねる（押したときの波紋もそのまま）
    private fun iconBg(color: Int, radius: Float, icon: Int, tint: Int, sizeDp: Int = 22): Drawable {
        val bg = press(color, radius)
        val d = getDrawable(icon)?.mutate() ?: return bg
        d.setTint(tint)
        val ld = LayerDrawable(arrayOf(bg, d))
        ld.setLayerGravity(1, Gravity.CENTER)
        ld.setLayerSize(1, dp(sizeDp), dp(sizeDp))
        return ld
    }

    // キーの透過率をかけた色（文字は透けない）
    private var keyTrans = 0
    private fun keyColor(color: Int): Int {
        if (keyTrans == 0 || color == Color.TRANSPARENT) return color
        val a = (Color.alpha(color) * (100 - keyTrans) / 100).coerceIn(0, 255)
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    // 片手モード 0=通常 1=右寄せ 2=左寄せ
    private var oneHand = 0

    // フローティングモード（キーボードを画面に浮かせて、指で動かせる）
    private var floating = false
    private var floatPanel: View? = null
    private var floatArea: View? = null

    // ---------- 日本語入力の状態 ----------
    private val composing = StringBuilder()
    private var cands: List<Cand> = emptyList()
    private var sel = -1

    // 同じキー連続タップで文字を切り替える（日本語・英語）
    private var toggleKey: Array<String>? = null
    private var toggleIdx = 0
    private var toggleTime = 0L
    private var toggleUpper = false

    // ---------- 英語の大文字 0=小文字 1=次の1文字だけ大文字 2=ずっと大文字 ----------
    private var shift = 0
    private val enLabelKeys = ArrayList<TextView>()
    private var caseKey: TextView? = null

    // ---------- ビュー ----------
    private var leftStrip: View? = null
    private var rightStrip: View? = null
    private val topIcons = ArrayList<View>()

    // ツールバーに出すボタン（設定の「ツールバー」で選ぶ）。⚙はいつも出す。音声入力は初期で出さない
    private fun toolOn(name: String) = prefs().getString("tb_$name", if (name == "mic") "off" else "on") == "on"
    private fun showTool(v: View, name: String) {
        if (toolOn(name)) topIcons.add(v) else v.visibility = View.GONE
    }
    private var tabScroll: View? = null
    private var tabsRow: LinearLayout? = null
    private var candScroll: HorizontalScrollView? = null
    private var candRow: LinearLayout? = null
    private var listBox: LinearLayout? = null
    private var listScroll: ScrollView? = null
    private var jaGrid: View? = null
    private var enGrid: View? = null
    private var numGrid: View? = null
    private var spaceKey: TextView? = null
    private var phraseBtn: TextView? = null
    private var clipBtn: TextView? = null

    // ---------- コピーした文の履歴 ----------
    private lateinit var clips: ClipHistory
    // 長押しで「固定・削除」を出している文
    private var clipEdit: String? = null
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { recordClip() }
    private var keysRow: View? = null
    private val enterKeys = ArrayList<TextView>()

    // 「元に戻す」用：直前にこのキーボードで確定した文字（読みがあれば変換前に戻せる）
    private var lastCommit = ""
    private var lastReading: String? = null

    // ---------- 長押しリピート（⌫・カーソル移動） ----------
    // 押しているキーが「押下中」かつ「画面に出ている」間だけ繰り返す
    private val handler = Handler(Looper.getMainLooper())
    private var repeatKey: View? = null
    private var repeatAction: (() -> Unit)? = null
    private val repeater = object : Runnable {
        override fun run() {
            val k = repeatKey
            val a = repeatAction
            if (k == null || a == null || !k.isPressed || !k.isAttachedToWindow || !k.isShown) {
                stopRepeat()
                return
            }
            a()
            handler.postDelayed(this, 60)
        }
    }

    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun prefs() = getSharedPreferences("kooky_keyboard", Context.MODE_PRIVATE)

    override fun onCreate() {
        super.onCreate()
        store = PhraseStore(this)
        dict = Dict(this)
        dict.prepare()
        prefs().registerOnSharedPreferenceChangeListener(lookListener)
        clips = ClipHistory(this)
        clipboard().addPrimaryClipChangedListener(clipListener)
    }

    // 見た目の設定（高さ・色・透過など）が変わったら、表示中のキーボードをすぐ作り直す
    private val lookKeys = setOf("height_pct", "onehand_pct", "theme", "bg_trans", "key_trans", "bg_image", "bg_crop", "float_pct", "nav_mode", "tilt_deg", "tilt_dir", "tilt_on", "flick_pct", "accent", "accent_i", "glass", "tb_phrase", "tb_clip", "tb_selall", "tb_float", "tb_tilt", "tb_hand", "tb_mic", "touch_dx", "touch_dy", "flick_rot", "flick_th", Calib.PREF_ON)
    private val rebuildLook = Runnable {
        if (isInputViewShown && lookKey() != builtLook) {
            stopRepeat()
            cancelVoice()
            commitAll()
            setInputView(onCreateInputView())
        }
    }
    private val lookListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // 傾きで寄せる 入／切：キーボードを出したままでも、すぐにセンサーを付け外し
        if (key == "auto_hand_s" && isInputViewShown) startAutoHand()
        if (key != null && key in lookKeys) {
            handler.removeCallbacks(rebuildLook)
            handler.postDelayed(rebuildLook, 120)
        }
    }

    override fun onCreateInputView(): View {
        calibKeys.clear()
        calibDumped = false
        stopRepeat()
        categories = store.load()
        oneHand = prefs().getInt("one_hand", 0)
        floating = prefs().getBoolean("floating", false)
        floatPanel = null
        floatArea = null
        heightPct = prefs().getInt("height_pct", 100).coerceIn(70, 150)
        oneHandPct = prefs().getInt("onehand_pct", 78).coerceIn(55, 95)
        // 配色＋差し色（綴：伝統色の差し色／Spell：アクセントカラー・外観は端末のダークモードに合わせることもできる）
        pal = Themes.current(this)
        bgTrans = prefs().getInt("bg_trans", 0).coerceIn(0, 90)
        keyTrans = prefs().getInt("key_trans", 0).coerceIn(0, 90)
        glass = prefs().getInt("glass", 60).coerceIn(0, 100)
        builtLook = lookKey()
        // 透過したときに後ろが見えるよう、キーボードの窓自体の背景を消す
        window?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        applyNavBarColor()
        enLabelKeys.clear()
        enterKeys.clear()
        topIcons.clear()

        // 外枠：[左の操作パネル][キーボード本体][右の操作パネル]（片手モードの空いた側に出る）
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            // 背景画像があれば、画像の上に背景色（透過率つき）を重ねる（GIFは動かす）
            stopBgAnim()
            val anim = loadAnimatedBg(this@KookyKeyboardService)
            val img = if (anim == null) BgImage.load(this@KookyKeyboardService) else null
            background = when {
                anim != null -> {
                    bgAnim = anim
                    LayerDrawable(arrayOf(CropAnimDrawable(anim, BgImage.crop(this@KookyKeyboardService)), ColorDrawable(bgColor())))
                }
                img != null -> LayerDrawable(arrayOf(CropDrawable(img, BgImage.crop(this@KookyKeyboardService)), ColorDrawable(bgColor())))
                pal.apple && !floating -> appleBoard()
                else -> ColorDrawable(bgColor())
            }
            startBgAnim()
        }
        val stripWidth = (resources.displayMetrics.widthPixels * (100 - oneHandPct) / 100f).toInt()

        val ls = stripPanel(true)
        root.addView(ls, LinearLayout.LayoutParams(stripWidth, match))
        leftStrip = ls

        val p = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        root.addView(p, LinearLayout.LayoutParams(0, wrap, 1f))

        val rs = stripPanel(false)
        root.addView(rs, LinearLayout.LayoutParams(stripWidth, match))
        rightStrip = rs

        // 上段（ツールバー）：[⚙][空き or 変換候補][定型文][貼り付け][浮く][扇形][片手][🎤]
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // ⚙ タップ：設定画面 / 長押し：キーボードの切り替え
        val gear = toolKey(R.drawable.ic_kb_gear) { openSettings() }
        gear.setOnLongClickListener {
            commitAll()
            imm().showInputMethodPicker()
            true
        }
        top.addView(gear, LinearLayout.LayoutParams(dp(36), match).apply { rightMargin = dp(3) })
        topIcons.add(gear)

        // 空き（変換中はここに変換候補が出る）
        val ts = View(this)
        top.addView(ts, LinearLayout.LayoutParams(0, match, 1f))
        tabScroll = ts

        val cs = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
        }
        val cr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        cs.addView(cr)
        top.addView(cs, LinearLayout.LayoutParams(0, match, 1f))
        candScroll = cs
        candRow = cr

        // 定型文パネルの開閉
        val phr = toolKey(R.drawable.ic_kb_phrase) { togglePhrases() }
        top.addView(phr, LinearLayout.LayoutParams(dp(36), match).apply { leftMargin = dp(3) })
        showTool(phr, "phrase")
        phraseBtn = phr

        // 貼り付け：タップで今コピーしてある文をそのまま貼り付け、長押しでクリップボード（履歴）を開く
        val clp = toolKey(R.drawable.ic_kb_clip) { if (tab == TAB_CLIP) backToKeyboard() else pasteNow() }
        clp.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (tab != TAB_CLIP) toggleClips()
            true
        }
        top.addView(clp, LinearLayout.LayoutParams(dp(36), match).apply { leftMargin = dp(3) })
        showTool(clp, "clip")

        // 全て選択：入力欄の文をまるごと選ぶ（入力中の文字は確定してから）
        val sla = toolKey(R.drawable.ic_kb_selall) {
            commitAll()
            resetToggle()
            currentInputConnection?.performContextMenuAction(android.R.id.selectAll)
        }
        top.addView(sla, LinearLayout.LayoutParams(dp(36), match).apply { leftMargin = dp(3) })
        showTool(sla, "selall")
        clipBtn = clp

        // フローティングのオン・オフ
        val flt = toolKey(R.drawable.ic_kb_float) { setFloating(!floating) }
        if (floating) flt.background = iconBg(pal.accent, dp(8).toFloat(), R.drawable.ic_kb_float, pal.onAccent)
        top.addView(flt, LinearLayout.LayoutParams(dp(36), match).apply { leftMargin = dp(3) })
        showTool(flt, "float")

        // キーの角度（扇形）のオン・オフ。オンの間はオレンジ
        val tiltOn = prefs().getBoolean("tilt_on", true) && prefs().getInt("tilt_deg", 0) > 0
        val tlt = toolKey(R.drawable.ic_kb_tilt) { toggleTilt() }
        if (tiltOn) tlt.background = iconBg(pal.accent, dp(8).toFloat(), R.drawable.ic_kb_tilt, pal.onAccent)
        top.addView(tlt, LinearLayout.LayoutParams(dp(36), match).apply { leftMargin = dp(3) })
        showTool(tlt, "tilt")

        // 片手モードの切り替え（通常 ⇔ 右寄せ）。フローティング中は使わない
        val hand = toolKey(R.drawable.ic_kb_hand) { setOneHand(if (oneHand == 0) 1 else 0) }
        top.addView(hand, LinearLayout.LayoutParams(dp(36), match).apply { leftMargin = dp(3) })
        if (!floating) showTool(hand, "hand") else hand.visibility = View.GONE

        // 🎤 音声入力 → AIでビジネス敬語に添削 → 自動で入力
        // タップ：ふつうの音声入力 ／ 長押し：AIでビジネス敬語に添削して入力
        val mic = toolKey(R.drawable.ic_kb_mic) { startVoice(false) }
        mic.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            startVoice(true)
            true
        }
        top.addView(mic, LinearLayout.LayoutParams(dp(36), match).apply { leftMargin = dp(3) })
        showTool(mic, "mic")

        p.addView(top, LinearLayout.LayoutParams(match, sz(38)))

        // 本体（12キー配置）：[左列 ↶ ◀ @ あA1][中央：あ/A/1][右列 ⌫ ▶ ␣ ↵]
        val bodyFrame = FrameLayout(this)
        val body = FanLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        body.addView(leftColumn(), LinearLayout.LayoutParams(0, match, 1f))

        val area = FrameLayout(this)

        val jg = buildJaGrid()
        area.addView(jg, FrameLayout.LayoutParams(match, match))
        jaGrid = jg

        val eg = buildEnGrid()
        area.addView(eg, FrameLayout.LayoutParams(match, match))
        enGrid = eg

        val ng = buildNumGrid()
        area.addView(ng, FrameLayout.LayoutParams(match, match))
        numGrid = ng

        // 定型文パネル（中央の文字キーの場所に出す。左右の列 ↶◀@あA1 / ⌫▶␣↵ はそのまま使える）
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(1), 0, dp(1), dp(6))
        }
        scroll.addView(box)
        area.addView(scroll, FrameLayout.LayoutParams(match, match))
        listBox = box
        listScroll = scroll

        // 音声入力中に上にかぶせるパネル
        area.addView(buildSymPanel(), FrameLayout.LayoutParams(match, match))
        area.addView(buildVoicePanel(), FrameLayout.LayoutParams(match, match))

        body.addView(area, LinearLayout.LayoutParams(0, match, 3f))
        body.addView(rightColumn(), LinearLayout.LayoutParams(0, match, 1f))
        bodyFrame.addView(body, FrameLayout.LayoutParams(match, match))
        keysRow = body
        // 扇形のときは、見た目どおりの位置でキーにタッチを渡す（キーの端まで反応させる）
        body.active = { flickAngle.isNotEmpty() }
        body.keys = { tiltKeys(body) }
        body.overlays = { listOfNotNull(voicePanel, listScroll, symPanel) }
        // タッチ位置の補正（精度テストで決まる。dp → px。マイナスは左・上へずらして判定する）
        val sdx = prefs().getInt("touch_dx", 0) * resources.displayMetrics.density
        val sdy = prefs().getInt("touch_dy", 0) * resources.displayMetrics.density
        body.shift = { sdx to sdy }
        applyTilt(body)

        p.addView(bodyFrame, LinearLayout.LayoutParams(match, sz(208)).apply { topMargin = dp(2) })

        applyOneHand()
        render()
        refreshCandBar()
        updateCaseLabels()
        if (floating) return buildFloating(root)
        // ナビゲーションバーを透明にするときは、キーボードの背景をバーの裏まで伸ばす
        // （キーはバーの上に収まるように、バーの高さぶん下に余白を足す）
        if (navClear()) {
            // Androidからバーの高さが届かない端末があるので、端末に登録されている高さも見て大きい方を使う
            val fallback = navBarHeight()
            root.setPadding(root.paddingLeft, root.paddingTop, root.paddingRight, fallback)
            root.setOnApplyWindowInsetsListener { v, insets ->
                val got = if (Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetBottom
                }
                v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, maxOf(got, fallback))
                insets
            }
        }
        return root
    }

    // ---------- キーの角度（扇形） ----------
    // 親指の付け根を中心にした扇形に並べる（手書きの図に合わせた形）
    //  ・中心は右下の角の下（右手用。左手用は左下）
    //  ・親指側の端の列はまっすぐ、そこから離れる列ほど下がって段違いになる
    //  ・各列は、下の段ほど親指側へずれる（キー自体は傾けない）
    //  ・最後に、はみ出す分だけ全体を縮めて枠に収める（縮みは最小限）
    // ツールバーのボタン：角度をつける ⇔ 元に戻す
    // 角度が「なし」のままなら、8°にしてオンにする
    private fun toggleTilt() {
        val pr = prefs()
        val on = pr.getBoolean("tilt_on", true) && pr.getInt("tilt_deg", 0) > 0
        val ed = pr.edit()
        if (on) {
            ed.putBoolean("tilt_on", false)
        } else {
            ed.putBoolean("tilt_on", true)
            if (pr.getInt("tilt_deg", 0) == 0) ed.putInt("tilt_deg", 8)
        }
        ed.apply()
        stopRepeat()
        cancelVoice()
        commitAll()
        builtLook = lookKey()
        setInputView(onCreateInputView())
    }

    // 扇形にしたときの、キーごとの列の向き（度）。フリックの方向判定に使う
    private val flickAngle = HashMap<View, Float>()

    // ---------- 精度テストで決まる調整値（設定の「精度テスト」） ----------
    // flick_th：フリックと判定する距離(dp)　flick_rot：フリックの向きの回転(度)　touch_dx/dy：タッチ位置の補正(dp)
    private fun flickTh() = dp(prefs().getInt("flick_th", 18).coerceIn(10, 32)).toFloat()
    private fun flickRot() = prefs().getInt("flick_rot", 0).coerceIn(-30, 30).toFloat()

    // テスト中の記録：キーの位置の一覧（キーボードを作るたびに作り直す）
    private val calibKeys = ArrayList<Pair<View, Array<String>>>()
    private var calibDumped = false
    private fun calibOn() = Calib.on(this)

    private fun dumpCalibMap() {
        if (calibDumped) return
        calibDumped = true
        val body = keysRow ?: return
        val loc = IntArray(2)
        body.getLocationOnScreen(loc)
        val leftHand = when (oneHand) { 2 -> true; 1 -> false; else -> prefs().getString("tilt_dir", "right") == "left" }
        Calib.add(this, "M", loc[0], loc[0] + body.width, resources.displayMetrics.density,
            if (flickAngle.isEmpty()) 0 else prefs().getInt("tilt_deg", 0), if (leftHand) "left" else "right",
            prefs().getInt("touch_dx", 0), prefs().getInt("touch_dy", 0), prefs().getInt("flick_rot", 0), prefs().getInt("flick_th", 18))
        for ((k, chars) in calibKeys) {
            if (!k.isShown) continue
            k.getLocationOnScreen(loc)
            val w = k.width * k.scaleX; val h = k.height * k.scaleY
            Calib.add(this, "K", chars.joinToString("|"), loc[0] + w / 2, loc[1] + h / 2, w, h)
        }
    }

    private fun applyTilt(body: LinearLayout) {
        flickAngle.clear()
        val deg = prefs().getInt("tilt_deg", 0).coerceIn(0, 12)
        if (deg == 0 || !prefs().getBoolean("tilt_on", true)) return
        body.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            // 片手モードで左に寄せているときは左手用、右に寄せているときは右手用に自動で切り替える
            val left = when (oneHand) {
                2 -> true
                1 -> false
                else -> prefs().getString("tilt_dir", "right") == "left"
            }
            val flickPct = prefs().getInt("flick_pct", 100).coerceIn(0, 200) / 100f
            val w = (r - l).toFloat()
            val h = (b - t).toFloat()
            if (w <= 0 || h <= 0) return@addOnLayoutChangeListener
            // 定型文・記号パネルを開いている間は扇形をやめて、まっすぐの並びに戻す（パネルにキーが重ならないように）
            if (tab >= TAB_PHRASE || symOpen) {
                flickAngle.clear()
                for (k in tiltKeys(body)) {
                    k.translationX = 0f
                    k.translationY = 0f
                    k.scaleX = 1f
                    k.scaleY = 1f
                    k.rotation = 0f
                }
                return@addOnLayoutChangeListener
            }
            unclip(body)
            val px = if (left) 0f else w
            val py = h * 1.6f
            val span = w
            val keys = tiltKeys(body).filter { it.width > 0 }
            val rect = android.graphics.Rect()
            data class P(val k: View, val ox: Float, val oy: Float, val nx: Float, val ny: Float, val rot: Float)
            val ps = ArrayList<P>()
            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (k in keys) {
                rect.set(0, 0, k.width, k.height)
                body.offsetDescendantRectToMyCoords(k, rect)
                val cx = rect.exactCenterX()
                val cy = rect.exactCenterY()
                // 中心より左のキーは左へ、右のキーは右へ倒す（離れるほど大きく）
                val a = deg * ((cx - px) / span).coerceIn(-1.4f, 1.4f)
                val th = Math.toRadians(a.toDouble())
                val vx = cx - px
                val vy = cy - py
                val nx = (px + vx * Math.cos(th) - vy * Math.sin(th)).toFloat()
                val ny = (py + vx * Math.sin(th) + vy * Math.cos(th)).toFloat()
                ps.add(P(k, cx, cy, nx, ny, a))
                val hw = k.width / 2f
                val hh = k.height / 2f
                minX = minOf(minX, nx - hw); maxX = maxOf(maxX, nx + hw)
                minY = minOf(minY, ny - hh); maxY = maxOf(maxY, ny + hh)
            }
            if (ps.isEmpty()) return@addOnLayoutChangeListener
            val sc = minOf(1f, h / (maxY - minY), (w + dp(6)) / (maxX - minX)).coerceIn(0.8f, 1f)
            val midX = (minX + maxX) / 2
            val midY = (minY + maxY) / 2
            for (q in ps) {
                q.k.pivotX = q.k.width / 2f
                q.k.pivotY = q.k.height / 2f
                // キー自体はまっすぐのまま。並び（列が段違いに下がり、下の段ほど親指側へずれる）だけ扇形にする
                q.k.rotation = 0f
                flickAngle[q.k] = q.rot * flickPct
                q.k.scaleX = sc
                q.k.scaleY = sc
                q.k.translationX = (w / 2 + (q.nx - midX) * sc) - q.ox
                q.k.translationY = (h / 2 + (q.ny - midY) * sc) - q.oy
            }
        }
    }

    // 扇形にするキー（左右の列と、あ/A/1 の文字キー）
    private fun tiltKeys(body: LinearLayout): List<View> {
        val out = ArrayList<View>()
        fun kids(g: View?) {
            val vg = g as? android.view.ViewGroup ?: return
            for (i in 0 until vg.childCount) out.add(vg.getChildAt(i))
        }
        kids(body.getChildAt(0))
        kids(body.getChildAt(2))
        for (grid in listOf(jaGrid, enGrid, numGrid)) {
            val g = grid as? android.view.ViewGroup ?: continue
            for (i in 0 until g.childCount) kids(g.getChildAt(i))
        }
        return out
    }

    // 傾けたキーが枠で切れないように、親の切り取りを外す
    private fun unclip(v: View) {
        val vg = v as? android.view.ViewGroup ?: return
        vg.clipChildren = false
        vg.clipToPadding = false
        for (i in 0 until vg.childCount) {
            val c = vg.getChildAt(i)
            // スクロールする部品や記号パネルの中は切り取りを残す（はみ出して重ならないように）
            if (c !is ScrollView && c !is HorizontalScrollView && c !== symPanel) unclip(c)
        }
    }

    // ---------- ナビゲーションバー（画面下の ⌨ ∨ のバー）の色 ----------
    // キーボードの背景色に合わせて一体に見せる。ライト配色のときはボタンを濃い色に
    // フローティング中は後ろのアプリが見えるように透明にする
    // 端末に登録されているナビゲーションバーの高さ（キーボード表示中の ⌨ ∨ のバー）
    private fun navBarHeight(): Int {
        var h = 0
        for (name in listOf("navigation_bar_frame_height", "navigation_bar_height")) {
            val id = resources.getIdentifier(name, "dimen", "android")
            if (id != 0) h = maxOf(h, resources.getDimensionPixelSize(id))
        }
        return if (h > 0) h else dp(48)
    }

    private fun navClear() = !floating && prefs().getString("nav_mode", "color") == "clear"

    private fun applyNavBarColor() {
        val w = window?.window ?: return
        try {
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            val clear = navClear()
            // 透明のときは、キーボードの窓をバーの裏まで広げる
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(!clear)
            } else {
                @Suppress("DEPRECATION")
                val f = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                @Suppress("DEPRECATION")
                val v = w.decorView.systemUiVisibility
                @Suppress("DEPRECATION")
                w.decorView.systemUiVisibility = if (clear) v or f else v and f.inv()
            }
            w.navigationBarColor = if (floating || clear) Color.TRANSPARENT else (0xFF shl 24) or (pal.bg and 0x00FFFFFF)
            if (Build.VERSION.SDK_INT >= 29) w.isNavigationBarContrastEnforced = false
            val light = !floating && pal.light
            if (Build.VERSION.SDK_INT >= 30) {
                val flag = android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                w.insetsController?.setSystemBarsAppearance(if (light) flag else 0, flag)
            } else {
                @Suppress("DEPRECATION")
                val v = w.decorView.systemUiVisibility
                @Suppress("DEPRECATION")
                w.decorView.systemUiVisibility = if (light) v or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                else v and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            }
        } catch (e: Exception) {
        }
    }

    // ---------- フローティングモード ----------

    private fun setFloating(on: Boolean) {
        stopRepeat()
        cancelVoice()
        commitAll()
        prefs().edit().putBoolean("floating", on).apply()
        builtLook = lookKey()
        setInputView(onCreateInputView())
    }

    // 画面いっぱいの透明な枠の中に、キーボードを浮かせて置く
    // 上のつまみ（二本線）をドラッグで移動、オレンジのボタンで通常のキーボードに戻す
    private fun buildFloating(inner: LinearLayout): View {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val panelW = (screenW * prefs().getInt("float_pct", 88).coerceIn(50, 100) / 100f).toInt()

        // 中身の背景（色・画像）をパネル全体に移して、角を丸める
        val bg = inner.background
        inner.background = null
        leftStrip?.visibility = View.GONE
        rightStrip?.visibility = View.GONE

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            elevation = dp(10).toFloat()
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                }
            }
        }

        // つまみの段：[ 移動のつまみ ][ 通常に戻す ]
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(6), 0)
        }
        val grip = TextView(this).apply {
            background = iconBg(Color.TRANSPARENT, dp(8).toFloat(), R.drawable.ic_kb_drag, pal.sub, 26)
            contentDescription = "ドラッグで移動"
        }
        bar.addView(grip, LinearLayout.LayoutParams(0, dp(26), 1f))
        val dock = TextView(this).apply {
            background = iconBg(pal.accent, dp(13).toFloat(), R.drawable.ic_kb_expand, pal.onAccent, 18)
            contentDescription = "通常のキーボードに戻す"
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                setFloating(false)
            }
        }
        bar.addView(dock, LinearLayout.LayoutParams(dp(40), dp(26)))
        panel.addView(bar, LinearLayout.LayoutParams(match, wrap))
        panel.addView(inner, LinearLayout.LayoutParams(match, wrap))

        val area = FrameLayout(this)
        val lp = FrameLayout.LayoutParams(panelW, wrap).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            leftMargin = prefs().getInt("float_left", (screenW - panelW) / 2).coerceIn(0, maxOf(0, screenW - panelW))
            bottomMargin = prefs().getInt("float_bottom", dp(24)).coerceIn(0, maxOf(0, screenH - dp(120)))
        }
        area.addView(panel, lp)

        // つまみをドラッグして移動（画面からはみ出さないように）
        var downX = 0f
        var downY = 0f
        var startLeft = 0
        var startBottom = 0
        grip.setOnTouchListener { _, e ->
            val plp = panel.layoutParams as FrameLayout.LayoutParams
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startLeft = plp.leftMargin
                    startBottom = plp.bottomMargin
                    panel.animate().scaleX(1.02f).scaleY(1.02f).setDuration(100).start()
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxLeft = maxOf(0, area.width - panel.width)
                    val maxBottom = maxOf(0, area.height - panel.height)
                    plp.leftMargin = (startLeft + (e.rawX - downX)).toInt().coerceIn(0, maxLeft)
                    plp.bottomMargin = (startBottom - (e.rawY - downY)).toInt().coerceIn(0, maxBottom)
                    panel.layoutParams = plp
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    panel.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
                    prefs().edit()
                        .putInt("float_left", plp.leftMargin)
                        .putInt("float_bottom", plp.bottomMargin)
                        .apply()
                }
            }
            true
        }

        floatPanel = panel
        floatArea = area
        val wrapper = FrameLayout(this)
        wrapper.addView(area, FrameLayout.LayoutParams(match, screenH))
        return wrapper
    }

    // フローティング中：アプリの画面は縮めず、キーボードの部分だけタッチを受け取る
    override fun onComputeInsets(outInsets: InputMethodService.Insets) {
        super.onComputeInsets(outInsets)
        val panel = floatPanel ?: return
        if (!floating || !panel.isShown) return
        val decor = window?.window?.decorView ?: return
        val h = decor.height
        outInsets.contentTopInsets = h
        outInsets.visibleTopInsets = h
        val loc = IntArray(2)
        panel.getLocationInWindow(loc)
        outInsets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(loc[0], loc[1], loc[0] + panel.width, loc[1] + panel.height)
    }

    // 高さ設定を反映したサイズ
    private fun sz(v: Int): Int = dp(v * heightPct / 100)

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        stopRepeat()
        clearComposingState()
        dict.prepare()
        if (dict.ready) dict.reloadUserIfChanged()
        // サイズ・色・透過率が変わっていたらキーボードを作り直す
        if (lookKey() != builtLook) setInputView(onCreateInputView())
        // 設定画面で編集した内容を毎回読み直す
        categories = store.load()
        if (!restarting) tab = startTab(info)
        if (tab > TAB_PHRASE) tab = inputMode
        shift = 0
        applyOneHand()
        render()
        refreshCandBar()
        updateCaseLabels()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopRepeat()
        cancelVoice()
        commitAll()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        stopRepeat()
        clearComposingState()
        super.onFinishInput()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        startBgAnim()
        startAutoHand()
    }

    override fun onWindowHidden() {
        handSensor.stop()
        stopBgAnim()
        stopRepeat()
        super.onWindowHidden()
    }

    override fun onDestroy() {
        handSensor.stop()
        stopBgAnim()
        bgAnim = null
        prefs().unregisterOnSharedPreferenceChangeListener(lookListener)
        clipboard().removePrimaryClipChangedListener(clipListener)
        handler.removeCallbacks(rebuildLook)
        stopRepeat()
        cancelVoice()
        super.onDestroy()
    }

    // ユーザーが入力欄の別の場所をタップしたら変換中の状態を捨てる
    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int,
        newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        lastEditAt = SystemClock.uptimeMillis()
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (composing.isNotEmpty() && candidatesEnd != -1 &&
            (newSelStart != candidatesEnd || newSelEnd != candidatesEnd)
        ) {
            currentInputConnection?.finishComposingText()
            clearComposingState()
            refreshCandBar()
        }
    }

    // 数字・電話番号欄は「1」、メール・URL・パスワード欄は「A」で開く
    // 入力欄を開いたときのモード：基本は日本語。メール・パスワードは英語、数字・電話番号は数字
    // （ブラウザの検索バー・URL欄も日本語で開く）
    private fun startTab(info: EditorInfo?): Int {
        val t = forcedTab(info) ?: TAB_JA
        inputMode = t
        userTab = t
        return t
    }

    private fun forcedTab(info: EditorInfo?): Int? {
        val type = info?.inputType ?: return null
        val cls = type and InputType.TYPE_MASK_CLASS
        val v = type and InputType.TYPE_MASK_VARIATION
        if (cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE) return TAB_NUM
        if (cls == InputType.TYPE_CLASS_TEXT && (
                v == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                    v == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                    v == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                )
        ) return TAB_EN
        return null
    }

    // ---------- 片手モード ----------

    // ボタンで切り替えたとき：自動（傾き）はキーボードを閉じるまでお休み
    private fun setOneHand(mode: Int) {
        autoPaused = true
        moveHand(mode)
    }

    private fun moveHand(mode: Int) {
        if (mode == oneHand) return
        oneHand = mode
        prefs().edit().putInt("one_hand", oneHand).apply()
        applyOneHand()
        keysRow?.requestLayout()
    }

    // ---------- 傾きで片手モードに自動で寄せる ----------
    // 右側が下がる（右に傾く）と右寄せ、左側が下がると左寄せ（設定で反対にもできる）
    // 同じ向きに約1秒傾いたままのときだけ動かす。左右のどちらかに寄せるだけで、全幅（真ん中）には自動で戻さない
    // 打っている途中（直前0.8秒）は動かさない
    private var autoPaused = false
    private var lastEditAt = 0L
    private var pendingHand = -1
    private var pendingSince = 0L
    private val handSensor by lazy { HandSensor(this) { roll -> onRoll(roll) } }

    private fun autoHandOn() = prefs().getString("auto_hand_s", "off") == "on"

    private fun startAutoHand() {
        autoPaused = false
        pendingHand = -1
        if (autoHandOn()) handSensor.start() else handSensor.stop()
    }

    private fun onRoll(roll: Float) {
        if (autoPaused || floating || !autoHandOn()) return
        if (resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_PORTRAIT) return
        val deg = prefs().getInt("auto_hand_deg", 8).coerceIn(3, 20).toFloat()
        val reverse = prefs().getString("auto_hand_dir", "same") == "reverse"
        // 行きたい側（角度より傾いていなければ今のまま）
        val want = when {
            roll >= deg -> if (reverse) 2 else 1
            roll <= -deg -> if (reverse) 1 else 2
            else -> oneHand
        }
        val now = SystemClock.uptimeMillis()
        if (want == oneHand) { pendingHand = -1; return }
        if (want != pendingHand) { pendingHand = want; pendingSince = now; return }
        if (now - pendingSince < 1000 || now - lastEditAt < 800) return
        pendingHand = -1
        moveHand(want)
    }

    // 0=通常 1=右寄せ（左に操作パネル） 2=左寄せ（右に操作パネル）
    private fun applyOneHand() {
        leftStrip?.visibility = if (!floating && oneHand == 1) View.VISIBLE else View.GONE
        rightStrip?.visibility = if (!floating && oneHand == 2) View.VISIBLE else View.GONE
    }

    // 片手モードの空いた側：⤢ 全幅に戻す ／ ‹ › 反対側へ寄せる
    private fun stripPanel(isLeft: Boolean): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        col.addView(roundBtn(R.drawable.ic_kb_expand, true) { setOneHand(0) },
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { bottomMargin = dp(20) })
        col.addView(roundBtn(if (isLeft) R.drawable.ic_kb_left else R.drawable.ic_kb_right, true) {
            setOneHand(if (isLeft) 2 else 1)
        },
            LinearLayout.LayoutParams(dp(48), dp(48)))
        return col
    }

    // 丸ボタン（strong=true はオレンジ：透過時でも見つけやすく）
    // 片手モードの操作ボタン：丸い枠は付けず、記号だけ（全幅に戻す・寄せボタンともオレンジ）
    private fun roundBtn(icon: Int, strong: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        background = iconBg(Color.TRANSPARENT, dp(24).toFloat(), icon, if (strong) pal.accent else pal.text, 32)
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
    }

    // ツールバーのアイコン
    private fun toolKey(icon: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        background = iconBg(pal.card, dp(8).toFloat(), icon, pal.sub)
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
    }

    // 左列：↶ 元に戻す ／ ◀ ／ @ ／ あA1（入力切替）
    private fun leftColumn(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        col.addView(key("", pal.fnKey).apply {
            background = iconBg(pal.fnKey, dp(8).toFloat(), R.drawable.ic_kb_undo, pal.text)
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                undo()
            }
        }, colParams())

        col.addView(key("", pal.fnKey).apply {
            background = iconBg(pal.fnKey, dp(8).toFloat(), R.drawable.ic_kb_left, pal.text)
            repeatable(this) { cursor(KeyEvent.KEYCODE_DPAD_LEFT) }
        }, colParams())

        col.addView(key("@", pal.fnKey).apply {
            textSize = 19f
            setOnClickListener {
                commitAll()
                resetToggle()
                type(it, "@")
            }
        }, colParams())

        // 入力切替：あ → A → 1 → あ…（定型文を表示中なら直前の入力モードに戻る）
        // 長押し：キーボードの切り替え
        val mk = key("", pal.fnKey).apply {
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                switchMode()
            }
            // 長押し：記号・絵文字パネル
            setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                openSymbols()
                true
            }
        }
        col.addView(mk, colParams())
        modeKey = mk
        updateModeKey()

        return col
    }

    // 右列：⌫ ／ ▶ ／ ␣（変換中は「変換」）／ ↵（変換中は「確定」）
    private fun rightColumn(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        col.addView(key("", pal.fnKey).apply {
            background = iconBg(pal.fnKey, dp(8).toFloat(), R.drawable.ic_kb_back, pal.text)
            repeatable(this) { backspace() }
        }, colParams())

        col.addView(key("", pal.fnKey).apply {
            background = iconBg(pal.fnKey, dp(8).toFloat(), R.drawable.ic_kb_right, pal.text)
            repeatable(this) { cursor(KeyEvent.KEYCODE_DPAD_RIGHT) }
        }, colParams())

        val sp = key("", pal.fnKey).apply {
            setOnClickListener { space(it) }
        }
        col.addView(sp, colParams())
        spaceKey = sp

        val ek = key("", pal.accent).apply {
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                enterPressed()
            }
        }
        col.addView(ek, colParams())
        enterKeys.add(ek)

        return col
    }

    private fun colParams() = LinearLayout.LayoutParams(match, 0, 1f).apply {
        setMargins(dp(2), dp(2), dp(2), dp(2))
    }

    // ↶ 元に戻す：入力中なら取り消し、確定直後なら確定を取り消し（変換なら読みに戻す）、
    // それ以外はアプリ側の「元に戻す」（Ctrl+Z）を送る
    private fun undo() {
        stopRepeat()
        if (composing.isNotEmpty()) {
            if (sel >= 0) {
                sel = -1
                showComposing()
                refreshCandBar()
            } else {
                composing.clear()
                resetToggle()
                updateComposing()
            }
            return
        }
        resetToggle()
        val ic = currentInputConnection ?: return
        val last = lastCommit
        val reading = lastReading
        lastCommit = ""
        lastReading = null
        if (last.isNotEmpty() && ic.getTextBeforeCursor(last.length, 0)?.toString() == last) {
            ic.deleteSurroundingText(last.length, 0)
            if (reading != null && tab == TAB_JA) {
                composing.append(reading)
                updateComposing()
            }
            return
        }
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Z, 0, meta))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Z, 0, meta))
    }

    // ---------- タブと入力エリア ----------

    private fun render() {
        val box = listBox ?: return
        updateModeKey()
        keysRow?.requestLayout()

        val phrasesOpen = tab == TAB_PHRASE
        val clipsOpen = tab == TAB_CLIP
        keysRow?.visibility = View.VISIBLE
        listScroll?.visibility = if (phrasesOpen || clipsOpen) View.VISIBLE else View.GONE
        jaGrid?.visibility = if (tab == TAB_JA) View.VISIBLE else View.GONE
        enGrid?.visibility = if (tab == TAB_EN) View.VISIBLE else View.GONE
        numGrid?.visibility = if (tab == TAB_NUM) View.VISIBLE else View.GONE
        phraseBtn?.background = if (phrasesOpen) {
            iconBg(pal.accent, dp(8).toFloat(), R.drawable.ic_kb_phrase, pal.onAccent)
        } else {
            iconBg(pal.card, dp(8).toFloat(), R.drawable.ic_kb_phrase, pal.sub)
        }
        clipBtn?.background = if (clipsOpen) {
            iconBg(pal.accent, dp(8).toFloat(), R.drawable.ic_kb_clip, pal.onAccent)
        } else {
            iconBg(pal.card, dp(8).toFloat(), R.drawable.ic_kb_clip, pal.sub)
        }

        box.removeAllViews()
        if (clipsOpen) {
            renderClips(box)
            return
        }
        if (!phrasesOpen) return

        if (categories.all { it.phrases.isEmpty() }) {
            box.addView(TextView(this).apply {
                text = "定型文がまだないよ。⚙ から追加してね"
                setTextColor(pal.sub)
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(0, dp(40), 0, 0)
            })
            return
        }

        // 全カテゴリを見出し付きで、1本の縦スクロールに並べる（定型文は2列）
        for (c in categories) {
            if (c.phrases.isEmpty()) continue
            box.addView(TextView(this).apply {
                text = c.name
                setTextColor(pal.accent)
                textSize = 12f
                typeface = tf(true)
                setPadding(dp(4), dp(8), 0, dp(4))
            })
            c.phrases.chunked(2).forEach { pair ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEach { ph -> row.addView(phraseCell(ph), cellParams()) }
                if (pair.size == 1) row.addView(View(this), cellParams())
                box.addView(row, LinearLayout.LayoutParams(match, wrap).apply { bottomMargin = dp(4) })
            }
        }
    }

    // ---------- コピーした文の履歴（クリップボード） ----------
    private fun clipboard() = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    // 今クリップボードに入っている文を履歴に足す
    // （キーボードが表示されていない間のコピーも、開いたときに拾えるように）
    // パスワードなど「見せない」印の付いたコピーは残さない
    private fun recordClip() {
        try {
            val clip = clipboard().primaryClip ?: return
            if (clip.itemCount == 0) return
            val ex = clip.description?.extras
            if (ex != null && ex.getBoolean("android.content.extra.IS_SENSITIVE", false)) return
            val text = clip.getItemAt(0).coerceToText(this)?.toString() ?: return
            if (text.isBlank()) return
            clips.add(text)
            if (tab == TAB_CLIP) render()
        } catch (e: Exception) {
            // 読めないときは何もしない
        }
    }

    // 今コピーしてある文を貼り付ける。クリップボードが空なら、履歴のいちばん新しい文。それもなければ履歴を開く
    private fun pasteNow() {
        recordClip()
        val text = try {
            clipboard().primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (e: Exception) {
            null
        }?.takeIf { it.isNotBlank() } ?: clips.load().firstOrNull { !it.pinned }?.text ?: clips.load().firstOrNull()?.text
        if (text == null) {
            toggleClips()
            return
        }
        commitAll()
        resetToggle()
        currentInputConnection?.commitText(text, 1)
        lastCommit = text
        lastReading = null
    }

    private fun toggleClips() {
        closeBrackets()
        closeSymbols()
        if (tab == TAB_CLIP) {
            backToKeyboard()
            return
        }
        commitAll()
        resetToggle()
        cancelVoice()
        recordClip()
        clipEdit = null
        tab = TAB_CLIP
        render()
        listScroll?.scrollTo(0, 0)
    }

    private fun renderClips(box: LinearLayout) {
        val list = clips.load()
        // 見出し：クリップボード ……… すべて消す
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        head.addView(TextView(this).apply {
            text = "クリップボード"
            setTextColor(pal.accent)
            textSize = 12f
            typeface = tf(true)
        }, LinearLayout.LayoutParams(0, wrap, 1f))
        if (list.any { !it.pinned }) {
            head.addView(TextView(this).apply {
                text = "すべて消す"
                setTextColor(pal.sub)
                textSize = 11f
                setPadding(dp(8), dp(2), dp(4), dp(2))
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    clips.clearUnpinned()
                    clipEdit = null
                    render()
                }
            })
        }
        box.addView(head)

        if (list.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "コピーした文がここにたまるよ。\nタップで貼り付け、長押しで固定・削除"
                setTextColor(pal.sub)
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(0, dp(28), 0, 0)
            })
            return
        }
        list.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEach { c -> row.addView(clipCell(c), LinearLayout.LayoutParams(0, wrap, 1f).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }) }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            box.addView(row, LinearLayout.LayoutParams(match, wrap).apply { bottomMargin = dp(4) })
        }
    }

    private fun clipCell(c: ClipHistory.Item): View {
        // 長押し中：固定 ／ 削除 のボタン
        if (clipEdit == c.text) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                minimumHeight = dp(52)
            }
            val pin = key(if (c.pinned) "固定をはずす" else "固定する", pal.key).apply {
                textSize = 12f
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    clips.togglePin(c.text)
                    clipEdit = null
                    render()
                }
            }
            val del = key("削除", pal.accent).apply {
                textSize = 12f
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    clips.remove(c.text)
                    clipEdit = null
                    render()
                }
            }
            row.addView(pin, LinearLayout.LayoutParams(0, dp(52), 1.4f).apply { rightMargin = dp(2) })
            row.addView(del, LinearLayout.LayoutParams(0, dp(52), 1f).apply { leftMargin = dp(2) })
            return row
        }
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = press(pal.key, dp(8).toFloat())
        }
        if (c.pinned) {
            cell.addView(TextView(this).apply {
                text = "固定"
                setTextColor(pal.accent)
                textSize = 9f
                typeface = tf(true)
            })
        }
        cell.addView(TextView(this).apply {
            text = c.text.replace("\n", " ")
            setTextColor(pal.text)
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            typeface = tf(false)
        })
        // タップ：貼り付け
        cell.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (clipEdit != null) {
                clipEdit = null
                render()
                return@setOnClickListener
            }
            commitAll()
            resetToggle()
            currentInputConnection?.commitText(c.text, 1)
            lastCommit = c.text
            lastReading = null
        }
        // 長押し：固定・削除
        cell.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            clipEdit = c.text
            render()
            true
        }
        return cell
    }

    // 定型文パネルの開閉（開くときは入力中の文字を確定してから）
    private fun togglePhrases() {
        closeBrackets()
        closeSymbols()
        if (tab == TAB_PHRASE) {
            backToKeyboard()
            return
        }
        commitAll()
        resetToggle()
        cancelVoice()
        tab = TAB_PHRASE
        render()
        listScroll?.scrollTo(0, 0)
    }

    private fun cellParams() = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
        leftMargin = dp(2)
        rightMargin = dp(2)
    }

    private fun phraseCell(p: Phrase): View {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = press(pal.key, dp(8).toFloat())
        }
        cell.addView(TextView(this).apply {
            text = p.label()
            setTextColor(pal.text)
            textSize = 13f
            typeface = tf(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (p.title.isNotBlank()) {
            cell.addView(TextView(this).apply {
                text = p.body.replace("\n", " ")
                setTextColor(pal.sub)
                textSize = 10f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        // タップ：入力欄に直接入れる
        cell.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            commitAll()
            resetToggle()
            currentInputConnection?.commitText(p.body, 1)
            lastCommit = p.body
            lastReading = null
        }
        // 長押し：クリップボードにコピー
        cell.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            copy(p.body)
            true
        }
        return cell
    }

    // ---------- フリックキー（共通） ----------
    // タップ＝[0]、左＝[1]、上＝[2]、右＝[3]、下＝[4]
    private fun flickKey(
        chars: Array<String>,
        labelFn: () -> String,
        show: (String) -> String = { it },
        onLong: (() -> Unit)? = null,
        onInput: (String, Boolean) -> Unit
    ): TextView {
        val first = labelFn()
        val k = key(first, pal.key).apply { textSize = if (first.length > 1) 14f else 20f }
        var x0 = 0f
        var y0 = 0f
        var longFired = false
        val longRun = Runnable {
            longFired = true
            k.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            k.text = labelFn()
            onLong?.invoke()
        }
        calibKeys.add(k to chars)
        val th = flickTh()
        var tx = 0f
        var ty = 0f
        fun angDeg() = (flickAngle[k] ?: 0f) + flickRot()
        fun dir(x: Float, y: Float): Int {
            // 扇形のときは、キーの列の向きに合わせてフリックの上下左右も回す（精度テストで決まった回転も足す）
            val ang = Math.toRadians(angDeg().toDouble())
            val rx = x - x0
            val ry = y - y0
            val dx = (rx * Math.cos(ang) + ry * Math.sin(ang)).toFloat()
            val dy = (-rx * Math.sin(ang) + ry * Math.cos(ang)).toFloat()
            // フリック入力がオフなら、どの向きに払ってもタップ扱い
            if (!flickOn()) return 0
            if (abs(dx) < th && abs(dy) < th) return 0
            return if (abs(dx) > abs(dy)) {
                if (dx < 0) 1 else 3
            } else {
                if (dy < 0) 2 else 4
            }
        }
        k.setOnTouchListener { v, e ->
            val tv = v as TextView
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x0 = e.x
                    y0 = e.y
                    // 精度テスト中：触れた場所を画面の座標で覚えておく
                    if (calibOn()) {
                        dumpCalibMap()
                        val loc = IntArray(2)
                        k.getLocationOnScreen(loc)
                        tx = loc[0] + e.x * k.scaleX
                        ty = loc[1] + e.y * k.scaleY
                    }
                    longFired = false
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (onLong != null) handler.postDelayed(longRun, 450)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longFired) return@setOnTouchListener true
                    // フリック中は入る文字をキーに表示
                    val d = dir(e.x, e.y)
                    if (d != 0) handler.removeCallbacks(longRun)
                    val c = chars[d]
                    tv.text = if (d == 0 || c.isEmpty()) labelFn() else show(c)
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longRun)
                    v.isPressed = false
                    tv.text = labelFn()
                    if (longFired) return@setOnTouchListener true
                    val d = dir(e.x, e.y)
                    val c = chars[d]
                    if (calibOn()) {
                        val loc = IntArray(2)
                        k.getLocationOnScreen(loc)
                        Calib.add(this, "E", chars.joinToString("|"), d, c, tx, ty,
                            loc[0] + k.width * k.scaleX / 2, loc[1] + k.height * k.scaleY / 2,
                            e.x - x0, e.y - y0, angDeg(), k.scaleX)
                    }
                    if (c.isNotEmpty()) onInput(c, d == 0)
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longRun)
                    v.isPressed = false
                    tv.text = labelFn()
                }
            }
            true
        }
        return k
    }

    private fun gridKeyParams() = LinearLayout.LayoutParams(0, match, 1f).apply {
        setMargins(dp(2), dp(2), dp(2), dp(2))
    }

    // ---------- 日本語フリック ----------

    private fun buildJaGrid(): View {
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rows = listOf(
            listOf(Kana.A, Kana.KA, Kana.SA),
            listOf(Kana.TA, Kana.NA, Kana.HA),
            listOf(Kana.MA, Kana.YA, Kana.RA)
        )
        for (r in rows) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (chars in r) {
                val k = if (chars === Kana.YA) {
                    flickKey(chars, { chars[0] }, onLong = { openBrackets() }) { s, isTap -> inputKana(s, isTap, chars) }
                } else jaKey(chars, chars[0])
                row.addView(k, gridKeyParams())
            }
            grid.addView(row, LinearLayout.LayoutParams(match, 0, 1f))
        }
        val last = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        last.addView(key("小゛゜", pal.key).apply {
            textSize = 14f
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                modifyLast()
            }
        }, gridKeyParams())
        last.addView(jaKey(Kana.WA, "わ"), gridKeyParams())
        last.addView(jaKey(Kana.PUNCT, "、。?!"), gridKeyParams())
        grid.addView(last, LinearLayout.LayoutParams(match, 0, 1f))
        return grid
    }

    private fun jaKey(chars: Array<String>, label: String): TextView =
        flickKey(chars, { label }) { s, isTap -> inputKana(s, isTap, chars) }

    private fun inputKana(s: String, isTap: Boolean, chars: Array<String>) {
        if (sel >= 0) choose(sel)
        val now = SystemClock.uptimeMillis()
        val opts = chars.filter { it.isNotEmpty() }
        // 同じキーを1秒以内に続けてタップしたら文字を切り替える（あ→い→う…）
        if (toggleOn() && isTap && toggleKey === chars && now - toggleTime < 1000 && composing.isNotEmpty()) {
            toggleIdx = (toggleIdx + 1) % opts.size
            composing.setLength(composing.length - 1)
            composing.append(opts[toggleIdx])
        } else {
            composing.append(s)
            toggleIdx = 0
        }
        toggleKey = if (isTap) chars else null
        toggleTime = now
        updateComposing()
    }

    // 小゛゜：最後の文字を 濁点→半濁点→小文字 の順に切り替え
    private fun modifyLast() {
        if (sel >= 0) {
            sel = -1
            showComposing()
        }
        if (composing.isEmpty()) return
        val m = Kana.modify(composing[composing.length - 1]) ?: return
        composing.setCharAt(composing.length - 1, m)
        resetToggle()
        updateComposing()
    }

    private fun resetToggle() {
        toggleKey = null
        toggleIdx = 0
    }

    private fun updateComposing() {
        sel = -1
        cands = if (composing.isEmpty()) emptyList() else dict.candidates(composing.toString())
        showComposing()
        refreshCandBar()
    }

    // 入力欄の下線つき文字を更新（候補選択中は候補＋残りを表示）
    // 入力のしかた（設定）：フリック入力／同じキーの連続タップで文字を切り替える（あ→い→う）
    // 精度テスト中は、フリックで打つ（同じキーを続けてタップしても文字は切り替えない）
    private fun flickOn() = calibOn() || prefs().getBoolean("flick_on", true)
    private fun toggleOn() = !calibOn() && prefs().getBoolean("toggle_on", true)

    // ライブ変換：打っている途中から、読み全体を変換した結果を入力欄に出す
    private fun liveOn() = prefs().getBoolean("live_conv", true)

    // ライブ変換で今出している候補（読み全体を変換したもののうち先頭）。オフなら -1
    private fun liveIdx(): Int {
        if (!liveOn() || composing.isEmpty()) return -1
        return cands.indexOfFirst { it.len == composing.length }
    }

    // 入力欄・候補バーで「選ばれている」候補（自分で選んだもの、なければライブ変換の候補）
    private fun curIdx(): Int = if (sel >= 0) sel else liveIdx()

    private fun showComposing() {
        val ic = currentInputConnection ?: return
        if (composing.isEmpty()) {
            ic.setComposingText("", 1)
            ic.finishComposingText()
            return
        }
        val c = cands.getOrNull(curIdx())
        if (c != null) {
            ic.setComposingText(c.word + composing.substring(c.len), 1)
        } else {
            ic.setComposingText(composing, 1)
        }
    }

    private fun choose(i: Int, learn: Boolean = true) {
        val c = cands.getOrNull(i) ?: return
        val ic = currentInputConnection ?: return
        val reading = composing.substring(0, c.len)
        ic.commitText(c.word, 1)
        lastCommit = c.word
        lastReading = reading
        // ライブ変換の候補をそのまま確定したときは学習しない（自分で選んだときだけ覚える）
        if (learn) dict.learn(reading, c.word, c.segs)
        composing.delete(0, c.len)
        resetToggle()
        updateComposing()
    }

    // 変換中の文字をそのまま確定（候補を選んでいればその候補で）
    private fun commitAll() {
        if (composing.isEmpty()) return
        if (sel >= 0) choose(sel)
        if (composing.isEmpty()) return
        val li = liveIdx()
        if (li >= 0) {
            choose(li, learn = false)
            if (composing.isEmpty()) return
        }
        val raw = composing.toString()
        currentInputConnection?.commitText(raw, 1)
        lastCommit = raw
        lastReading = raw
        composing.clear()
        resetToggle()
        updateComposing()
    }

    private fun clearComposingState() {
        closeSymbols()
        bracketOpen = false
        composing.clear()
        cands = emptyList()
        sel = -1
        resetToggle()
    }

    // ---------- 括弧の一覧（「や」キーの長押し） ----------
    private val BRACKETS = listOf(
        "「" to "」", "『" to "』", "（" to "）", "【" to "】", "〈" to "〉", "《" to "》",
        "〔" to "〕", "［" to "］", "｛" to "｝", "“" to "”", "‘" to "’",
        "(" to ")", "[" to "]", "{" to "}", "<" to ">"
    )
    private var bracketOpen = false

    private fun openBrackets() {
        commitAll()
        resetToggle()
        bracketOpen = true
        refreshCandBar()
        candScroll?.scrollTo(0, 0)
    }

    private fun closeBrackets() {
        if (!bracketOpen) return
        bracketOpen = false
        refreshCandBar()
    }

    // 左右セットで入れて、カーソルを括弧の間に置く
    private fun insertBracket(open: String, close: String) {
        val ic = currentInputConnection ?: return
        ic.beginBatchEdit()
        ic.commitText(open, 1)
        ic.commitText(close, 0)
        ic.endBatchEdit()
        lastCommit = ""
        lastReading = null
        closeBrackets()
    }

    private fun showBracketBar(row: LinearLayout) {
        row.addView(TextView(this).apply {
            text = "×"
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            setTextColor(pal.sub)
            background = press(pal.card, dp(4).toFloat())
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                closeBrackets()
            }
        }, LinearLayout.LayoutParams(wrap, match).apply { rightMargin = dp(4) })
        for ((o, c) in BRACKETS) {
            row.addView(TextView(this).apply {
                text = o + c
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(dp(10), 0, dp(10), 0)
                setTextColor(pal.text)
                background = press(pal.card, dp(4).toFloat())
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    insertBracket(o, c)
                }
            }, LinearLayout.LayoutParams(wrap, match).apply { rightMargin = dp(4) })
        }
    }

    private fun refreshCandBar() {
        val cs = candScroll ?: return
        val row = candRow ?: return
        val active = composing.isNotEmpty()
        if (active) bracketOpen = false
        val barShown = active || bracketOpen
        cs.visibility = if (barShown) View.VISIBLE else View.GONE
        tabScroll?.visibility = if (barShown) View.GONE else View.VISIBLE
        for (v in topIcons) v.visibility = if (barShown) View.GONE else View.VISIBLE

        spaceKey?.apply {
            text = if (active) "変換" else ""
            textSize = 14f
            background = if (active) press(pal.fnKey, dp(8).toFloat())
            else iconBg(pal.fnKey, dp(8).toFloat(), R.drawable.ic_kb_space, pal.text)
        }
        for (ek in enterKeys) {
            ek.text = if (active) "確定" else ""
            ek.textSize = 15f
            ek.background = if (active) press(pal.accent, dp(22).toFloat())
            else iconBg(pal.accent, dp(22).toFloat(), R.drawable.ic_kb_enter, pal.onAccent, 24)
        }

        row.removeAllViews()
        if (bracketOpen) {
            showBracketBar(row)
            return
        }
        if (!active) return
        if (!dict.ready && cands.size <= 2) {
            row.addView(TextView(this).apply {
                text = "辞書を準備中…"
                textSize = 11f
                setTextColor(pal.sub)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), 0, dp(10), 0)
            }, LinearLayout.LayoutParams(wrap, match))
        }
        val shown = cands.take(40)
        shown.forEachIndexed { i, c ->
            val on = i == curIdx()
            val partial = c.len < composing.length
            val chip = TextView(this).apply {
                text = if (partial) c.word + "…" else c.word
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(10), 0, dp(10), 0)
                setTextColor(if (on) pal.onAccent else pal.text)
                typeface = tf(on)
                background = press(if (on) pal.accent else pal.card, dp(4).toFloat())
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    choose(i)
                }
            }
            row.addView(chip, LinearLayout.LayoutParams(wrap, match).apply { rightMargin = dp(4) })
        }
        if (sel >= 0) {
            val v = row.getChildAt(row.childCount - shown.size + sel)
            if (v != null) cs.post { cs.smoothScrollTo(maxOf(0, v.left - dp(40)), 0) }
        } else {
            cs.scrollTo(0, 0)
        }
    }

    // ---------- 英語フリック ----------

    private fun buildEnGrid(): View {
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (r in Kana.EN_ROWS) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((label, chars) in r) row.addView(enKey(chars, label), gridKeyParams())
            grid.addView(row, LinearLayout.LayoutParams(match, 0, 1f))
        }
        val last = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // a/A タップ：直前に打った文字の大文字・小文字を切り替え（a → A → a）
        //     長押し：ずっと大文字（CAPS）のオン・オフ
        val ck = key("a/A", pal.key).apply {
            textSize = 16f
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                toggleLastCase()
            }
            setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                resetToggle()
                shift = if (shift == 2) 0 else 2
                updateCaseLabels()
                true
            }
        }
        last.addView(ck, gridKeyParams())
        caseKey = ck
        last.addView(enKey(Kana.EN_QUOTE.second, Kana.EN_QUOTE.first), gridKeyParams())
        last.addView(enKey(Kana.EN_PUNCT.second, Kana.EN_PUNCT.first), gridKeyParams())
        grid.addView(last, LinearLayout.LayoutParams(match, 0, 1f))
        return grid
    }

    private fun enKey(chars: Array<String>, label: String): TextView {
        val k = flickKey(
            chars,
            { if (shift > 0) label.uppercase() else label },
            { if (shift > 0) it.uppercase() else it }
        ) { s, isTap -> inputDirect(s, isTap, chars, true) }
        enLabelKeys.add(k)
        k.tag = label
        k.textSize = if (label.length <= 3) 19f else 17f
        return k
    }

    // 直前の1文字が英字なら、大文字・小文字を入れ替える
    private fun toggleLastCase() {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(1, 0)?.toString() ?: return
        if (before.isEmpty()) return
        val ch = before[0]
        if (!ch.isLetter()) return
        val sw = if (ch.isUpperCase()) ch.lowercaseChar() else ch.uppercaseChar()
        if (sw == ch) return
        ic.deleteSurroundingText(1, 0)
        ic.commitText(sw.toString(), 1)
        // 同じキーの連打切り替え中なら、続きもこの大文字・小文字で
        toggleUpper = sw.isUpperCase()
    }

    private fun updateCaseLabels() {
        for (k in enLabelKeys) {
            val base = k.tag as? String ?: continue
            k.text = if (shift > 0) base.uppercase() else base
        }
        caseKey?.apply {
            text = if (shift == 2) "CAPS" else "a/A"
            setTextColor(if (shift > 0) pal.onAccent else pal.text)
            background = press(if (shift > 0) pal.accent else pal.key, dp(8).toFloat())
        }
    }

    // ---------- 数字フリック ----------

    private fun buildNumGrid(): View {
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (r in Kana.NUM_ROWS) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((label, chars) in r) {
                // 数字は「11」なども打てるように連続タップの切り替えはしない
                row.addView(flickKey(chars, { label }) { s, _ -> inputDirect(s, false, chars, false) }, gridKeyParams())
            }
            grid.addView(row, LinearLayout.LayoutParams(match, 0, 1f))
        }
        return grid
    }

    // 英語・数字：変換なしでそのまま入力
    private fun inputDirect(s: String, isTap: Boolean, chars: Array<String>, caseAware: Boolean) {
        closeBrackets()
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        val opts = chars.filter { it.isNotEmpty() }
        if (toggleOn() && isTap && toggleKey === chars && now - toggleTime < 1000) {
            // 同じキーの連続タップ：直前の1文字を次の文字に置き換える（a→b→c）
            toggleIdx = (toggleIdx + 1) % opts.size
            val next = opts[toggleIdx]
            ic.deleteSurroundingText(1, 0)
            ic.commitText(if (toggleUpper) next.uppercase() else next, 1)
        } else {
            val upper = caseAware && shift > 0
            ic.commitText(if (upper) s.uppercase() else s, 1)
            toggleIdx = 0
            toggleUpper = upper
        }
        toggleKey = if (isTap) chars else null
        toggleTime = now
    }

    // 定型文から、直前の入力モード（あ/A/1）のキーボードに戻る
    private fun backToKeyboard() {
        tab = inputMode
        userTab = inputMode
        render()
        tabScroll?.scrollTo(0, 0)
    }

    private fun switchMode() {
        if (symOpen) {
            closeSymbols()
            return
        }
        closeBrackets()
        commitAll()
        resetToggle()
        tab = if (tab >= TAB_PHRASE) inputMode else (tab + 1) % TAB_PHRASE
        inputMode = tab
        userTab = tab
        shift = 0
        updateCaseLabels()
        render()
    }

    // ---------- 記号・絵文字パネル（あA1の長押し） ----------
    private var symPanel: View? = null
    private var symTabs: LinearLayout? = null
    private var symGrid: LinearLayout? = null
    private var symScroll: ScrollView? = null
    private var symOpen = false
    private var symCat = 0 // 0＝最近使ったもの、1〜＝Symbols.CATEGORIES

    private fun recentSyms(): List<String> =
        (prefs().getString("sym_recent", "") ?: "").split("\u0001").filter { it.isNotEmpty() }

    private fun pushRecent(sym: String) {
        val list = (listOf(sym) + recentSyms().filter { it != sym }).take(30)
        prefs().edit().putString("sym_recent", list.joinToString("\u0001")).apply()
    }

    private fun buildSymPanel(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            setPadding(dp(1), 0, dp(1), 0)
        }
        val ts = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ts.addView(tabs)
        panel.addView(ts, LinearLayout.LayoutParams(match, dp(28)))
        val sv = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sv.addView(grid)
        panel.addView(sv, LinearLayout.LayoutParams(match, 0, 1f).apply { topMargin = dp(3) })
        symPanel = panel
        symTabs = tabs
        symGrid = grid
        symScroll = sv
        return panel
    }

    private fun openSymbols() {
        commitAll()
        resetToggle()
        closeBrackets()
        cancelVoice()
        if (tab >= TAB_PHRASE) backToKeyboard()
        symOpen = true
        if (symCat == 0 && recentSyms().isEmpty()) symCat = 1
        // 後ろの文字キーは隠す（扇形のときに記号の間から透けて二重に見えないように）
        for (g in listOf(jaGrid, enGrid, numGrid)) g?.visibility = View.INVISIBLE
        symPanel?.visibility = View.VISIBLE
        keysRow?.requestLayout()
        renderSymbols()
    }

    private fun closeSymbols() {
        if (!symOpen) return
        symOpen = false
        symPanel?.visibility = View.GONE
        render()
    }

    private fun renderSymbols() {
        val tabs = symTabs ?: return
        val grid = symGrid ?: return
        tabs.removeAllViews()
        val names = listOf("最近") + Symbols.CATEGORIES.map { it.first }
        names.forEachIndexed { i, name ->
            val on = i == symCat
            tabs.addView(TextView(this).apply {
                text = name
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(10), 0, dp(10), 0)
                setTextColor(if (on) pal.onAccent else pal.text)
                typeface = tf(on)
                background = press(if (on) pal.accent else pal.card, dp(4).toFloat())
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    symCat = i
                    renderSymbols()
                    symScroll?.scrollTo(0, 0)
                }
            }, LinearLayout.LayoutParams(wrap, match).apply { rightMargin = dp(4) })
        }

        grid.removeAllViews()
        val items = if (symCat == 0) recentSyms() else Symbols.CATEGORIES.getOrNull(symCat - 1)?.second ?: emptyList()
        if (items.isEmpty()) {
            grid.addView(TextView(this).apply {
                text = "使った記号・絵文字がここに出るよ"
                textSize = 12f
                setTextColor(pal.sub)
                gravity = Gravity.CENTER
                setPadding(0, dp(30), 0, 0)
            })
            return
        }
        val perRow = 6
        items.chunked(perRow).forEach { rowItems ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (sym in rowItems) {
                row.addView(TextView(this).apply {
                    text = sym
                    textSize = 20f
                    gravity = Gravity.CENTER
                    setTextColor(pal.text)
                    background = press(pal.key, dp(6).toFloat())
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        currentInputConnection?.commitText(sym, 1)
                        lastCommit = sym
                        lastReading = null
                        pushRecent(sym)
                    }
                }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { setMargins(dp(1), dp(1), dp(1), dp(1)) })
            }
            repeat(perRow - rowItems.size) {
                row.addView(View(this), LinearLayout.LayoutParams(0, dp(38), 1f))
            }
            grid.addView(row)
        }
    }

    // 「あ A 1」を並べて、今のモードだけオレンジで表示
    private fun updateModeKey() {
        val mk = modeKey ?: return
        val labels = listOf("あ", "A", "1")
        val sb = SpannableStringBuilder()
        labels.forEachIndexed { i, s ->
            if (i > 0) sb.append(" ")
            val start = sb.length
            sb.append(s)
            val on = i == inputMode
            sb.setSpan(
                ForegroundColorSpan(if (on) pal.accent else pal.sub),
                start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sb.setSpan(
                RelativeSizeSpan(if (on) 1.25f else 0.85f),
                start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (on) sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        mk.textSize = 14f
        mk.text = sb
    }

    private fun key(label: String, color: Int): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(if (color == pal.accent) pal.onAccent else pal.text)
        background = press(color, dp(8).toFloat())
        typeface = tf(false)
    }

    private fun keyParams(weight: Float) = LinearLayout.LayoutParams(0, match, weight).apply {
        leftMargin = dp(2)
        rightMargin = dp(2)
    }

    // 押した瞬間に1回、0.4秒押し続けたら連続実行
    private fun repeatable(v: View, action: () -> Unit) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopRepeat()
                    view.isPressed = true
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    action()
                    repeatKey = view
                    repeatAction = action
                    handler.postDelayed(repeater, 400)
                }
                MotionEvent.ACTION_MOVE -> {
                    // 指がキーの外に出たら止める
                    if (e.x < 0 || e.y < 0 || e.x > view.width || e.y > view.height) stopRepeat()
                }
                else -> stopRepeat()
            }
            true
        }
    }

    private fun stopRepeat() {
        handler.removeCallbacks(repeater)
        repeatKey?.isPressed = false
        repeatKey = null
        repeatAction = null
    }

    // ---------- 音声入力 → AI添削 → 自動入力 ----------

    private fun buildVoicePanel(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = Ui.round(pal.card, dp(8).toFloat())
            visibility = View.GONE
            isClickable = true // 下のキーに触れないようにする
        }
        val st = TextView(this).apply {
            textSize = 13f
            setTextColor(pal.accent)
            typeface = tf(true)
        }
        panel.addView(st)
        val sv = ScrollView(this)
        val body = TextView(this).apply {
            textSize = 14f
            setTextColor(pal.text)
            setPadding(0, dp(4), 0, dp(4))
        }
        sv.addView(body)
        panel.addView(sv, LinearLayout.LayoutParams(match, 0, 1f))

        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val sub = key("キャンセル", pal.key).apply {
            textSize = 13f
            setOnClickListener { onVoiceSub() }
        }
        val main = key("完了", pal.accent).apply {
            textSize = 14f
            setOnClickListener { onVoiceMain() }
        }
        btns.addView(sub, LinearLayout.LayoutParams(0, match, 1f).apply { rightMargin = dp(4) })
        btns.addView(main, LinearLayout.LayoutParams(0, match, 1.6f).apply { leftMargin = dp(4) })
        panel.addView(btns, LinearLayout.LayoutParams(match, dp(36)))

        voicePanel = panel
        voiceStatus = st
        voiceBody = body
        voiceMainBtn = main
        voiceSubBtn = sub
        return panel
    }

    private fun setStage(stage: Int, status: String, body: String?) {
        voiceStage = stage
        voicePanel?.visibility = if (stage == 0) View.GONE else View.VISIBLE
        voiceStatus?.text = status
        if (body != null) voiceBody?.text = body
        val main = voiceMainBtn ?: return
        val sub = voiceSubBtn ?: return
        when (stage) {
            1 -> {
                main.text = if (voiceAi) "添削して入力" else "入力"; main.visibility = View.VISIBLE
                sub.text = "キャンセル"; sub.visibility = View.VISIBLE
            }
            2 -> {
                main.text = "添削中…"; main.visibility = View.VISIBLE
                sub.text = "キャンセル"; sub.visibility = View.VISIBLE
            }
            3 -> {
                main.text = "閉じる"; main.visibility = View.VISIBLE
                sub.text = "元の文に戻す"; sub.visibility = View.VISIBLE
            }
            else -> {
                main.text = "閉じる"; main.visibility = View.VISIBLE
                sub.visibility = View.GONE
            }
        }
    }

    private fun onVoiceMain() {
        when (voiceStage) {
            1 -> stopVoice()
            2 -> {}
            else -> setStage(0, "", "")
        }
    }

    private fun onVoiceSub() {
        when (voiceStage) {
            1, 2 -> cancelVoice()
            3 -> revertVoice()
            else -> setStage(0, "", "")
        }
    }

    private fun startVoice(ai: Boolean) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("マイクが許可されてないよ。⚙の設定画面で許可してね")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("この端末では音声認識が使えないみたい")
            return
        }
        commitAll()
        resetToggle()
        cancelVoice()
        voiceBuf.clear()
        voiceStopping = false
        voiceFinished = false
        voiceAi = ai
        setStage(1, if (ai) "✨ 準備中…（AI添削）" else "🎤 準備中…", "")
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        r.setRecognitionListener(voiceListener)
        recognizer = r
        listen()
    }

    private fun recogIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
    }

    private fun listen() {
        val r = recognizer ?: return
        voiceListening = true
        try {
            r.startListening(recogIntent())
        } catch (e: Exception) {
            voiceListening = false
            voiceFail("音声認識を開始できなかったよ")
        }
    }

    private fun best(b: Bundle?): String =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""

    // 区切りで認識が止まっても「完了」を押すまで聞き続ける
    private val voiceListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (voiceStage == 1 && !voiceStopping) voiceStatus?.text =
                if (voiceAi) "✨ 聞いています…（AI添削モード）" else "🎤 聞いています…（話し終わったら「入力」）"
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (voiceStage != 1) return
            voiceBody?.text = voiceBuf.toString() + best(partialResults)
        }

        override fun onResults(results: Bundle?) {
            voiceListening = false
            voiceBuf.append(best(results))
            if (voiceStage == 1) voiceBody?.text = voiceBuf.toString()
            if (voiceStopping) {
                finishVoice()
            } else {
                handler.post { if (voiceStage == 1 && !voiceStopping) listen() }
            }
        }

        override fun onError(error: Int) {
            voiceListening = false
            if (voiceStage != 1) return
            if (voiceStopping) {
                finishVoice()
                return
            }
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                    handler.postDelayed({ if (voiceStage == 1 && !voiceStopping) listen() }, 250)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    voiceFail("マイクの許可がないよ。⚙の設定画面で許可してね")
                else ->
                    if (voiceBuf.isNotBlank()) finishVoice() else voiceFail("音声認識エラー（$error）")
            }
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    // 「完了」：聞き取りを止めて添削へ
    private fun stopVoice() {
        voiceStopping = true
        voiceStatus?.text = "🎤 聞き取りを終了中…"
        if (voiceListening) {
            try {
                recognizer?.stopListening()
            } catch (e: Exception) {
            }
            // 結果が返ってこないときの保険（キャンセル・やり直し後は何もしない）
            val t = voiceToken
            handler.postDelayed({ if (t == voiceToken) finishVoice() }, 2500)
        } else {
            finishVoice()
        }
    }

    private fun finishVoice() {
        if (voiceFinished || voiceStage != 1) return
        voiceFinished = true
        destroyRecognizer()
        val raw = voiceBuf.toString().trim()
        if (raw.isEmpty()) {
            setStage(4, "聞き取れなかったよ", "")
            return
        }
        // ふつうの音声入力：聞き取った文をそのまま入れて閉じる
        if (!voiceAi) {
            insertVoice(raw, raw)
            setStage(0, "", "")
            return
        }
        val apiKey = prefs().getString("gemini_key", "") ?: ""
        if (apiKey.isBlank()) {
            insertVoice(raw, raw)
            setStage(4, "APIキーが未設定なので、そのまま入力したよ（⚙で設定）", raw)
            return
        }
        val model = prefs().getString("gemini_model", Gemini.DEFAULT_MODEL) ?: Gemini.DEFAULT_MODEL
        val token = ++voiceToken
        setStage(2, "✨ AIで添削中…", raw)
        Thread {
            val result = try {
                Result.success(Gemini.correct(apiKey, model, raw))
            } catch (e: Exception) {
                Result.failure<Gemini.Result>(e)
            }
            handler.post {
                if (token != voiceToken || voiceStage != 2) return@post
                result.fold(
                    onSuccess = { r ->
                        insertVoice(r.text, raw)
                        val note = if (r.model != model.trim().ifEmpty { Gemini.DEFAULT_MODEL }) "（混雑のため ${r.model} で添削）" else ""
                        setStage(3, "✅ 添削して入力したよ$note", r.text)
                    },
                    onFailure = { e ->
                        insertVoice(raw, raw)
                        setStage(4, "⚠ ${e.message ?: "AIの添削に失敗"}\n元の文をそのまま入力したよ", raw)
                    }
                )
            }
        }.start()
    }

    private fun insertVoice(text: String, raw: String) {
        currentInputConnection?.commitText(text, 1)
        lastCommit = text
        lastReading = null
        lastInserted = text
        lastRaw = raw
    }

    // 「元の文に戻す」：直前に入れた添削後の文を、添削前の文に置き換える
    private fun revertVoice() {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(lastInserted.length, 0)?.toString()
        if (lastInserted.isNotEmpty() && before == lastInserted) {
            ic.deleteSurroundingText(lastInserted.length, 0)
            ic.commitText(lastRaw, 1)
            lastInserted = lastRaw
            setStage(4, "元の文に戻したよ", lastRaw)
        } else {
            toast("戻せなかったよ（カーソルが動いたかも）")
        }
    }

    private fun voiceFail(msg: String) {
        destroyRecognizer()
        voiceFinished = true
        setStage(4, "⚠ $msg", null)
    }

    private fun cancelVoice() {
        voiceToken++
        destroyRecognizer()
        voiceListening = false
        voiceStopping = false
        if (voiceStage != 0) setStage(0, "", "")
    }

    private fun destroyRecognizer() {
        val r = recognizer ?: return
        recognizer = null
        try {
            r.cancel()
            r.destroy()
        } catch (e: Exception) {
        }
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    // ---------- 動作 ----------

    private fun type(v: View, s: String) {
        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        currentInputConnection?.commitText(s, 1)
    }

    private fun space(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (composing.isNotEmpty()) {
            if (cands.isEmpty()) return
            sel = (curIdx() + 1) % minOf(cands.size, 40)
            resetToggle()
            showComposing()
            refreshCandBar()
        } else {
            resetToggle()
            currentInputConnection?.commitText(" ", 1)
        }
    }

    private fun enterPressed() {
        if (composing.isNotEmpty()) {
            if (sel >= 0) choose(sel) else commitAll()
            return
        }
        resetToggle()
        enter()
    }

    private fun backspace() {
        if (calibOn()) Calib.add(this, "B")
        if (composing.isNotEmpty()) {
            if (sel >= 0) {
                sel = -1
                showComposing()
                refreshCandBar()
            } else {
                composing.setLength(composing.length - 1)
                resetToggle()
                updateComposing()
            }
            return
        }
        resetToggle()
        deleteOne()
    }

    private fun cursor(keyCode: Int) {
        // 同じキー連打中の → は「次の文字へ進む」だけ（日本語・英語）
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && toggleKey != null && sel < 0 &&
            (composing.isNotEmpty() || tab == TAB_EN)
        ) {
            resetToggle()
            return
        }
        resetToggle()
        if (composing.isNotEmpty()) commitAll()
        sendDownUpKeyEvents(keyCode)
    }

    private fun imm(): InputMethodManager =
        getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

    private fun openSettings() {
        stopRepeat()
        commitAll()
        requestHideSelf(0)
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun deleteOne() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        }
    }

    private fun enter() {
        val ic = currentInputConnection ?: return
        val ei = currentInputEditorInfo
        val action = (ei?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val noAction = ((ei?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (!noAction && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(action)
        } else {
            ic.commitText("\n", 1)
        }
    }

    private fun copy(text: String) {
        clipboard().setPrimaryClip(ClipData.newPlainText("定型文", text))
        // Android 13以降はOS側でコピー通知が出るので重ねない
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, "コピーしたよ", Toast.LENGTH_SHORT).show()
        }
    }
}
