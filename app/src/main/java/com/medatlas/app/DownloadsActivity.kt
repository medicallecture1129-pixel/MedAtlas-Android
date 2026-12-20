package com.medatlas.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Offline Downloads: internet/website ছাড়াই downloaded class play/delete। */
class DownloadsActivity : Activity() {
    private lateinit var listBox: LinearLayout
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#020617")
        window.navigationBarColor = Color.parseColor("#020617")
        val root = LinearLayout(this); root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.parseColor("#020617"))
        val head = LinearLayout(this); head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.setPadding(dp(8), dp(12), dp(16), dp(12))
        val back = ImageButton(this); back.setImageResource(R.drawable.ic_arrow_back)
        back.background = null; back.setColorFilter(Color.WHITE)
        back.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        back.setOnClickListener { finish() }
        val title = TextView(this); title.text = "Downloads"
        title.textSize = 22f; title.setTextColor(Color.WHITE)
        title.typeface = Typeface.DEFAULT_BOLD
        val sub = TextView(this); sub.text = "Internet ছাড়াই চলবে"
        sub.textSize = 13f; sub.setTextColor(Color.parseColor("#94A3B8"))
        val texts = LinearLayout(this); texts.orientation = LinearLayout.VERTICAL
        texts.addView(title); texts.addView(sub)
        head.addView(back); head.addView(texts); root.addView(head)
        val scroll = ScrollView(this)
        scroll.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        listBox = LinearLayout(this); listBox.orientation = LinearLayout.VERTICAL
        listBox.setPadding(dp(16), dp(4), dp(16), dp(24))
        scroll.addView(listBox); root.addView(scroll)
        setContentView(root)
        refresh()
    }

    override fun onResume() { super.onResume(); if (::listBox.isInitialized) refresh() }

    private fun refresh() {
        listBox.removeAllViews()
        val items = DownloadManager.list(this)
        val actives = DownloadManager.activeList()
        if (items.isEmpty() && actives.isEmpty()) {
            val tv = TextView(this)
            tv.text = "কোনো download নেই।\n\nClass চালিয়ে gear → Download থেকে নামালে\nএখানে offline দেখা যাবে।"
            tv.textSize = 16f; tv.setTextColor(Color.parseColor("#CBD5E1"))
            tv.gravity = Gravity.CENTER; tv.setPadding(dp(16), dp(64), dp(16), 0)
            listBox.addView(tv); return
        }
        actives.forEach { job ->
            listBox.addView(row(job.title.ifBlank { job.videoId },
                "Download হচ্ছে… ${job.percent}%  •  ${job.height}p", null, null))
        }
        items.forEach { d ->
            val mb = d.sizeBytes / (1024.0 * 1024.0)
            listBox.addView(row(d.title.ifBlank { d.videoId },
                "${d.height}p  •  ${"%.0f".format(mb)} MB  •  Offline",
                {
                    startActivity(Intent(this, PlayerActivity::class.java)
                        .putExtra("videoId", d.videoId)
                        .putExtra("title", d.title)
                        .putExtra("playlist", "[]"))
                },
                {
                    DownloadManager.delete(this, d.videoId)
                    Toast.makeText(this, "Download মুছে ফেলা হয়েছে", Toast.LENGTH_SHORT).show()
                    refresh()
                }))
        }
    }

    private fun row(title: String, meta: String,
                    onPlay: (() -> Unit)?, onDelete: (() -> Unit)?): LinearLayout {
        val card = LinearLayout(this); card.orientation = LinearLayout.HORIZONTAL
        card.gravity = Gravity.CENTER_VERTICAL
        val bg = GradientDrawable(); bg.cornerRadius = dp(16).toFloat()
        bg.setColor(Color.parseColor("#0F172A")); card.background = bg
        card.setPadding(dp(16), dp(14), dp(8), dp(14))
        card.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
        val texts = LinearLayout(this); texts.orientation = LinearLayout.VERTICAL
        texts.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        val t = TextView(this); t.text = title; t.textSize = 16f
        t.setTextColor(Color.WHITE); t.maxLines = 2
        val m = TextView(this); m.text = meta; m.textSize = 13f
        m.setTextColor(Color.parseColor("#94A3B8")); m.setPadding(0, dp(4), 0, 0)
        texts.addView(t); texts.addView(m); card.addView(texts)
        if (onPlay != null) {
            val play = Button(this); play.text = "▶ Play"
            play.setTextColor(Color.parseColor("#06130C")); play.textSize = 14f
            val pb = GradientDrawable(); pb.cornerRadius = dp(999).toFloat()
            pb.setColor(Color.parseColor("#22C55E")); play.background = pb
            play.setPadding(dp(16), dp(8), dp(16), dp(8))
            play.setOnClickListener { onPlay() }; card.addView(play)
        }
        if (onDelete != null) {
            val del = ImageButton(this); del.setImageResource(R.drawable.ic_delete)
            del.background = null; del.setColorFilter(Color.parseColor("#F87171"))
            del.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            del.setOnClickListener { onDelete() }; card.addView(del)
        }
        return card
    }
}
