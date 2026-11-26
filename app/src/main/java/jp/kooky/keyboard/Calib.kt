package jp.kooky.keyboard

import android.content.Context
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.roundToInt

// 片手タイピングの精度テスト
//  ・テスト中（設定の「精度テスト」ページを開いている間）だけ、キーボードがタッチの記録をファイルに残す
//  ・終わったら、お手本の文と記録を突き合わせて、どんなミスが多いかを調べ、調整値を出す
// 記録の行（タブ区切り）：
//  M  左端 右端 密度 扇形の角度 向き(right/left) 今のずらしX(dp) 今のずらしY(dp) 回転(度) しきい値(dp)
//  K  キーの文字(|区切り) 中心X 中心Y 幅 高さ        ← キーの位置（画面座標px）
//  S  文の番号                                       ← 設定画面が書く
//  E  キーの文字 向き 出た文字 触れたX 触れたY 中心X 中心Y 払いX 払いY 回転(度) 倍率
//  B                                                 ← ⌫
object Calib {
    const val PREF_ON = "calib_on"

    // テストの文：濁点・小さい文字なし（どのキーのどの向きか、ひとつに決まるように）
    val SENTENCES = listOf(
        "あしたのよていをおしらせします。",
        "いまからむかいます。",
        "わからないことはいつもききにきてね。",
        "やまのうえにしろいくもとあおいそら。",
        "ひるねのあとはぬるめのおゆにはいる。",
        "みんなのことをおもうふゆのよる。"
    )

    private fun file(ctx: Context) = File(ctx.filesDir, "calib.tsv")

    fun clear(ctx: Context) { file(ctx).writeText("") }

    fun add(ctx: Context, vararg cols: Any) {
        try {
            file(ctx).appendText(cols.joinToString("\t") + "\n")
        } catch (e: Exception) {
        }
    }

    fun on(ctx: Context) = ctx.getSharedPreferences("kooky_keyboard", Context.MODE_PRIVATE).getBoolean(PREF_ON, false)

    // ---------- 分析 ----------

    class Result(
        val total: Int,          // お手本の文字に対して打った回数
        val ok: Int,             // そのうち正しかった回数
        val keyMiss: Int,        // となりのキーを押した
        val flickDir: Int,       // フリックの向きちがい
        val flickShort: Int,     // フリックのつもりがタップになった
        val flickAccident: Int,  // タップのつもりがフリックになった
        val missDirText: String, // 押し間違いが多い向き（例：右下）
        val lines: List<String>, // 調整の説明
        val newValues: Map<String, Int> // 変える設定（キー → 新しい値）
    ) {
        val accuracy: Int get() = if (total == 0) 0 else (ok * 100f / total).roundToInt()
    }

    private class Key(val chars: List<String>, val cx: Float, val cy: Float, val w: Float, val h: Float)
    private class Ev(val chars: List<String>, val d: Int, val out: String, val tx: Float, val ty: Float,
                     val kcx: Float, val kcy: Float, val rx: Float, val ry: Float, val ang: Float, val scale: Float)
    private class Att(val expect: String?, val ev: Ev)

    // 向きの角度（画面の座標：右=0°、下=90°）
    private fun dirAngle(d: Int) = when (d) { 1 -> 180.0; 2 -> -90.0; 3 -> 0.0; 4 -> 90.0; else -> 0.0 }

    private fun wrap(a: Double): Double { var x = a; while (x > 180) x -= 360; while (x < -180) x += 360; return x }

    private fun pct(xs: List<Float>, p: Float): Float {
        if (xs.isEmpty()) return 0f
        val s = xs.sorted()
        return s[((s.size - 1) * p).roundToInt().coerceIn(0, s.size - 1)]
    }

    fun analyze(ctx: Context): Result? {
        val lines = try { file(ctx).readLines() } catch (e: Exception) { return null }
        val pr = ctx.getSharedPreferences("kooky_keyboard", Context.MODE_PRIVATE)
        var left = 0f; var right = 0f; var density = ctx.resources.displayMetrics.density
        var deg = 0; var dirRight = true
        val keys = LinkedHashMap<String, Key>()
        val atts = ArrayList<Att>()
        var target = ""; var pos = 0
        val stack = ArrayList<Att>()
        fun flush() { atts.addAll(stack); stack.clear() }
        for (ln in lines) {
            val c = ln.split("\t")
            when (c.getOrNull(0)) {
                "M" -> {
                    left = c[1].toFloat(); right = c[2].toFloat(); density = c[3].toFloat()
                    deg = c[4].toInt(); dirRight = c[5] != "left"
                }
                "K" -> keys[c[1]] = Key(c[1].split("|"), c[2].toFloat(), c[3].toFloat(), c[4].toFloat(), c[5].toFloat())
                "S" -> { flush(); target = SENTENCES.getOrNull(c[1].toInt()) ?: ""; pos = 0 }
                "E" -> {
                    val ev = Ev(c[1].split("|"), c[2].toInt(), c[3], c[4].toFloat(), c[5].toFloat(), c[6].toFloat(),
                        c[7].toFloat(), c[8].toFloat(), c[9].toFloat(), c[10].toFloat(), c.getOrNull(11)?.toFloatOrNull() ?: 1f)
                    val e = target.getOrNull(pos)?.toString()
                    stack.add(Att(e, ev)); pos++
                }
                "B" -> if (stack.isNotEmpty()) {
                    // 消された打鍵も「打った」記録として残す（ミスを直したものを数えるため）
                    atts.add(stack.removeAt(stack.size - 1)); pos = max(0, pos - 1)
                }
            }
        }
        flush()

        // お手本の文字 → どのキーのどの向きか
        fun where(ch: String): Pair<Key, Int>? {
            for (k in keys.values) { val i = k.chars.indexOf(ch); if (i >= 0) return k to i }
            return null
        }

        var total = 0; var ok = 0; var keyMiss = 0; var flickDir = 0; var flickShort = 0; var flickAcc = 0
        val offX = ArrayList<Float>(); val offY = ArrayList<Float>(); val dist = ArrayList<Float>()
        val missX = ArrayList<Float>(); val missY = ArrayList<Float>()
        val angErr = ArrayList<Float>()
        val tapLen = ArrayList<Float>(); val flickLen = ArrayList<Float>()
        val seen = HashSet<Att>()
        for (a in atts) {
            if (!seen.add(a)) continue
            val exp = a.expect ?: continue
            val (ke, de) = where(exp) ?: continue
            val ev = a.ev
            total++
            val sameKey = ev.chars == ke.chars
            if (ev.out == exp) ok++
            else if (!sameKey) keyMiss++
            else if (de != 0 && ev.d == 0) flickShort++
            else if (de == 0 && ev.d != 0) flickAcc++
            else flickDir++
            // 触れた場所のずれ（お手本のキーの中心から）。遠すぎるもの（キー1.6個分以上）は狙い外れではないので除く
            val ox = (ev.tx - ke.cx) / density; val oy = (ev.ty - ke.cy) / density
            if (abs(ox) < ke.w / density * 1.6f && abs(oy) < ke.h / density * 1.6f) {
                offX.add(ox); offY.add(oy)
                val span = max(1f, right - left)
                dist.add(if (dirRight) (right - ke.cx) / span else (ke.cx - left) / span)
                if (!sameKey) { missX.add(ox); missY.add(oy) }
            }
            if (!sameKey) continue
            // 払いの長さ（キーの向きに合わせた座標で、上下左右のうち大きいほう）・向き
            val a0 = Math.toRadians(ev.ang.toDouble())
            val dx = (ev.rx * Math.cos(a0) + ev.ry * Math.sin(a0)).toFloat()
            val dy = (-ev.rx * Math.sin(a0) + ev.ry * Math.cos(a0)).toFloat()
            val len = max(abs(dx), abs(dy)) * ev.scale / density
            if (de == 0) tapLen.add(len) else {
                flickLen.add(len)
                if (len > 6f) angErr.add(wrap(Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) - dirAngle(de)).toFloat())
            }
        }
        if (total == 0) return null

        // ---------- 調整 ----------
        val out = ArrayList<String>()
        val nv = LinkedHashMap<String, Int>()

        // 1. 触れる場所のずれ → タッチ位置の補正
        val curDx = pr.getInt("touch_dx", 0); val curDy = pr.getInt("touch_dy", 0)
        if (offX.size >= 15) {
            val mx = offX.average().toFloat(); val my = offY.average().toFloat()
            val ndx = (curDx - mx).roundToInt().coerceIn(-12, 12)
            val ndy = (curDy - my).roundToInt().coerceIn(-12, 12)
            if (abs(mx) >= 1.5f || abs(my) >= 1.5f) {
                if (ndx != curDx) nv["touch_dx"] = ndx
                if (ndy != curDy) nv["touch_dy"] = ndy
                out.add("タッチ位置の補正：キーの中心から平均で${side(mx, my)}に約${max(abs(mx), abs(my)).roundToInt()}dpずれていたので、" +
                    "左右 ${signed(curDx)}→${signed(ndx)}dp・上下 ${signed(curDy)}→${signed(ndy)}dp に")
            } else out.add("タッチ位置：ほぼ中心を押せていたので、そのまま")
        } else out.add("タッチ位置：打った数が少ないので、今回は変えない")

        // 2. フリックの向き → フリックの回転
        val curRot = pr.getInt("flick_rot", 0)
        if (angErr.size >= 8) {
            val me = angErr.average().toFloat()
            val nr = (curRot + me).roundToInt().coerceIn(-30, 30)
            if (abs(me) >= 3f && nr != curRot) {
                nv["flick_rot"] = nr
                out.add("フリックの回転：払う向きが平均${abs(me).roundToInt()}°${if (me > 0) "時計回り" else "反時計回り"}にずれていたので、${signed(curRot)}°→${signed(nr)}° に")
            } else out.add("フリックの向き：ずれは${abs(me).roundToInt()}°ほどなので、そのまま")
        } else out.add("フリックの向き：フリックの数が少ないので、今回は変えない")

        // 3. 払いの長さ → フリックと判定する距離
        val curTh = pr.getInt("flick_th", 18)
        if (tapLen.size >= 8 && flickLen.size >= 8) {
            val tapMax = pct(tapLen, 0.9f); val flickMin = pct(flickLen, 0.1f)
            val nt = ((tapMax + flickMin) / 2f).roundToInt().coerceIn(10, 32)
            if (abs(nt - curTh) >= 2) {
                nv["flick_th"] = nt
                out.add("フリックの距離：タップは${tapMax.roundToInt()}dpまで動き、フリックは${flickMin.roundToInt()}dp以上払っていたので、${curTh}→${nt}dp に")
            } else out.add("フリックの距離：今の${curTh}dpで合っているので、そのまま")
        } else out.add("フリックの距離：数が少ないので、今回は変えない")

        // 4. 扇形の角度：親指から遠い列ほど下（上）を押していたら、角度を増やす（減らす）
        val tiltOn = pr.getBoolean("tilt_on", true) && deg > 0
        if (tiltOn && offY.size >= 25 && right > left) {
            val n = offY.size
            val md = dist.average(); val my = offY.average()
            var sxy = 0.0; var sxx = 0.0
            for (i in 0 until n) { sxy += (dist[i] - md) * (offY[i] - my); sxx += (dist[i] - md) * (dist[i] - md) }
            if (sxx > 0.01) {
                val slope = sxy / sxx                       // 端から端までで何dp下を押しているか
                val wdp = (right - left) / density
                val dDeg = Math.toDegrees(slope / wdp).coerceIn(-4.0, 4.0)
                val nd = (deg + dDeg).roundToInt().coerceIn(0, 12)
                if (abs(dDeg) >= 1.0 && nd != deg) {
                    nv["tilt_deg"] = nd
                    out.add("扇形の角度：親指から遠いキーほど${if (slope > 0) "下" else "上"}を押していたので、${deg}°→${nd}° に")
                } else out.add("扇形の角度：今の${deg}°で合っているので、そのまま")
            }
        } else if (!tiltOn) out.add("扇形の角度：扇形がオフなので、変えない")

        val missDir = if (missX.size >= 3) side(missX.average().toFloat(), missY.average().toFloat()) else ""
        return Result(total, ok, keyMiss, flickDir, flickShort, flickAcc, missDir, out, nv)
    }

    private fun signed(v: Int) = if (v > 0) "+$v" else "$v"

    private fun side(x: Float, y: Float): String {
        val h = when { x > 1.5f -> "右"; x < -1.5f -> "左"; else -> "" }
        val v = when { y > 1.5f -> "下"; y < -1.5f -> "上"; else -> "" }
        return when {
            h.isEmpty() && v.isEmpty() -> "中心"
            h.isEmpty() -> v
            v.isEmpty() -> h
            else -> h + v
        }
    }
}
