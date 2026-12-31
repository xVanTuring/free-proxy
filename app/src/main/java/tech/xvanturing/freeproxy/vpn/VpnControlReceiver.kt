package tech.xvanturing.freeproxy.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import tech.xvanturing.freeproxy.vpn.share.LanShareService

/** 处理通知栏上的「断开 / 停止」动作。 */
class VpnControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_STOP -> FreeProxyVpnService.stop(context)
            ACTION_STOP_LAN_SHARE -> LanShareService.stop(context)
        }
    }

    companion object {
        const val ACTION_STOP = "tech.xvanturing.freeproxy.action.NOTIFICATION_STOP"
        const val ACTION_STOP_LAN_SHARE = "tech.xvanturing.freeproxy.action.NOTIFICATION_STOP_LAN_SHARE"
    }
}
