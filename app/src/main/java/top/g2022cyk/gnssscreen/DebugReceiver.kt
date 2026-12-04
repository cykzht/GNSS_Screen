package top.g2022cyk.gnssscreen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.core.content.ContextCompat
import top.g2022cyk.gnssscreen.cast.H264Encoder

/**
 * 只在 debug 包里生效的调试口：在桌面上空跑一遍投屏流水线。
 *
 * 车库里有车机，桌面上没有。改完渲染或 RGB→YUV 这类底层代码，要验收就得看真实编码结果，
 * 而这个版本没有 CarLife 那套调试入口，所以自己留一个最小口子。
 *
 * ```
 * # 空跑投屏：把 host 写进配置、打开码流落盘、起投屏服务（App 要在前台，后台广播
 * # 拉起前台服务会被系统拦）。host 指向不存在的地址即可 —— UDP 无连接，写不出去也不抛。
 * adb shell am broadcast -n top.g2022cyk.gnssscreen/.DebugReceiver \
 *   -a gnssscreen.DEBUG_CAST --es op cast --es host 127.0.0.1
 *
 * adb shell am broadcast ... -a gnssscreen.DEBUG_CAST --es op caststop
 *
 * # 取回落盘的裸流，ffmpeg 解一帧就能看出偏色 / 错位
 * adb exec-out run-as top.g2022cyk.gnssscreen cat files/enc.h264 > x.h264
 * ffmpeg -f h264 -i x.h264 -frames:v 1 -vf "select=gte(n\,20)" frame.png
 * ```
 *
 * release 包里 `FLAG_DEBUGGABLE == 0`，整段直接返回，不会成为外部可触发的入口。
 */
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
