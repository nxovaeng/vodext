package nxovaeng

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class IPTVPlugin : Plugin() {
    override fun load(context: Context) {
        MiguSettings.init(context)
        M3uSettings.init(context)
        registerMainAPI(M3uProvider())
        registerMainAPI(YangshipinProvider())
        registerMainAPI(MiguProvider())

        openSettings = {
            showSettings(context)
        }
    }

    /**
     * 咪咕账号设置：不填按游客 720p 播放；填本人账号 ID + Token 后按所选
     * 画质取流（蓝光/原画/4K 需 VIP，超出权益自动降档）。
     * Token 获取方式与上游项目相同：咪咕登录后从请求头里取 UserId / UserToken。
     */
    private fun showSettings(context: Context) {
        val padding = (16 * context.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, 0)
        }

        fun label(text: String) = TextView(context).apply { this.text = text }
        fun field(hint: String, value: String, password: Boolean = false) =
            EditText(context).apply {
                this.hint = hint
                setText(value)
                if (password) {
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
            }

        val m3uField = field("m3u 订阅地址（默认本机后端）", M3uSettings.subscriptionUrl)
        val userIdField = field("咪咕账号 ID（不填为游客）", MiguSettings.userId)
        val tokenField = field("咪咕 Token", MiguSettings.token, password = true)

        val rateOptions = listOf(
            2 to "标清 540p",
            3 to "高清 720p",
            4 to "蓝光 1080p（需 VIP）",
            7 to "原画 1080p+（需 VIP）",
            9 to "4K（需 VIP）",
        )
        val rateSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                rateOptions.map { it.second }
            )
            setSelection(
                rateOptions.indexOfFirst { it.first == MiguSettings.rateType }
                    .coerceAtLeast(0)
            )
        }

        val h265Box = CheckBox(context).apply {
            text = "启用 H.265（老电视盒子解不了就关）"
            isChecked = MiguSettings.enableH265
        }

        layout.addView(label("直播订阅"))
        layout.addView(m3uField)
        layout.addView(label(MiguSettings.statusText()))
        if (YangshipinApi.lastError.isNotEmpty()) {
            layout.addView(label("央视频最近错误：${YangshipinApi.lastError}"))
        }
        layout.addView(label("账号 ID"))
        layout.addView(userIdField)
        layout.addView(label("Token"))
        layout.addView(tokenField)
        layout.addView(label("画质"))
        layout.addView(rateSpinner)
        layout.addView(h265Box)

        AlertDialog.Builder(context)
            .setTitle("咪咕视频设置")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                M3uSettings.subscriptionUrl = m3uField.text.toString()
                MiguSettings.userId = userIdField.text.toString()
                MiguSettings.token = tokenField.text.toString()
                MiguSettings.rateType =
                    rateOptions[rateSpinner.selectedItemPosition].first
                MiguSettings.enableH265 = h265Box.isChecked
                MiguApi.clearUrlCache()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
