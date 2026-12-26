package im.angry.openeuicc.util

import android.content.Context
import im.angry.openeuicc.common.R

object LocalizedError {
    fun text(context: Context, message: String?): String {
        val msg = message ?: return ""
        val mapped = when {
            msg.startsWith("shell 辅助进程启动失败") ->
                context.getString(R.string.err_shell_start_failed, msg.substringAfter("：", msg.substringAfter(":", "")))
            msg.startsWith("所有读卡通道均无法打开 eSIM") ->
                context.getString(R.string.err_shell_all_failed, msg.substringAfter("：", ""))
            msg == "shell 辅助进程未响应" -> context.getString(R.string.err_shell_no_response)
            msg == "shell 辅助进程已退出" -> context.getString(R.string.err_shell_exited)
            msg.contains("密码") -> context.getString(R.string.err_ble_password)
            msg.contains("上电失败") || msg.contains("未检测到 SIM") -> context.getString(R.string.err_ble_card)
            msg.contains("超时") -> context.getString(R.string.err_ble_timeout)
            msg.contains("已断开") -> context.getString(R.string.err_ble_disconnected)
            msg.contains("未连接") -> context.getString(R.string.err_ble_not_connected)
            msg.contains("写入") -> context.getString(R.string.err_ble_write)
            msg.contains("服务") -> context.getString(R.string.err_ble_service)
            msg.contains("特征") -> context.getString(R.string.err_ble_char)
            msg.contains("认证") || msg.contains("校验") || msg.contains("身份") -> context.getString(R.string.err_ble_auth)
            msg.contains("响应") || msg.contains("会话") || msg.contains("握手") -> context.getString(R.string.err_ble_response)
            msg.any { it in '\u4e00'..'\u9fff' } -> context.getString(R.string.err_ble_generic)
            else -> msg
        }
        return mapped
    }
}
