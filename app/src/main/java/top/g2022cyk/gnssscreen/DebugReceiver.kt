package top.g2022cyk.gnssscreen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.core.content.ContextCompat
import top.g2022cyk.gnssscreen.cast.H264Encoder

class DebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val op = intent.getStringExtra("op") ?: return
        Log.i("DebugCast", "op=$op")
        when (op) {
            "cast" -> {
                val host = intent.getStringExtra("host") ?: "127.0.0.1"
                Prefs.setCastHost(host)
                H264Encoder.dumpTo = java.io.File(context.filesDir, "enc.h264")
                runCatching {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, CastService::class.java).setAction(CastService.ACTION_START),
                    )
                }.onFailure { Log.w("DebugCast", "起投屏失败：${it.javaClass.simpleName}") }
            }

            "caststop" -> {
                H264Encoder.dumpTo = null
                runCatching { context.stopService(Intent(context, CastService::class.java)) }
            }
        }
    }
}
