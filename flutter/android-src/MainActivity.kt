package org.tsv.bench.flutter

import android.content.Context
import android.os.Build
import android.util.Log
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/**
 * Creates the engine itself so the renderer can be chosen per run from the launch intent
 * (`--es renderer impeller|skia`, optional `--es impeller_backend opengles|vulkan`): the manifest
 * switch is all-or-nothing, and engine flags only take effect in a fresh process (the runner
 * force-stops the app before every run). Same approach as Kiosk Satellite's RendererGuard.
 */
class MainActivity : FlutterActivity() {
    private fun engineArgs(): Array<String> {
        val a = mutableListOf<String>()
        when (intent.getStringExtra("renderer")) {
            "skia" -> a += "--enable-impeller=false"
            "impeller" -> a += "--enable-impeller=true"
        }
        intent.getStringExtra("impeller_backend")?.let { a += "--impeller-backend=$it" }
        // any other engine switches, space separated (e.g. --es engine_args "--impeller-use-sdfs")
        intent.getStringExtra("engine_args")?.split(' ')?.filter { it.isNotBlank() }?.let { a += it }
        return a.toTypedArray()
    }

    override fun provideFlutterEngine(context: Context): FlutterEngine {
        val args = engineArgs()
        Log.i(TAG, "engine args: ${args.joinToString(" ").ifEmpty { "(defaults)" }}")
        return FlutterEngine(context, args)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "tsvbench").setMethodCallHandler { call, result ->
            when (call.method) {
                "log" -> { Log.i(TAG, call.arguments as String); result.success(null) }
                "args" -> {
                    val i = intent
                    val dm = resources.displayMetrics
                    @Suppress("DEPRECATION")
                    val hz = windowManager.defaultDisplay.refreshRate
                    result.success(mapOf(
                        "autorun" to i.getBooleanExtra("autorun", false),
                        "label" to i.getStringExtra("label"),
                        "runid" to i.getStringExtra("runid"),
                        "scenes" to i.getStringExtra("scenes"),
                        "duration" to i.getIntExtra("duration", 15),
                        "warmup" to i.getIntExtra("warmup", 2),
                        "orientation" to i.getStringExtra("orientation"),
                        "webview_mode" to (i.getStringExtra("webview_mode") ?: "hc"),
                        "renderer" to (i.getStringExtra("renderer") ?: "default"),
                        "impeller_backend" to (i.getStringExtra("impeller_backend") ?: "default"),
                        "engine_args" to engineArgs().joinToString(" "),
                        "files_dir" to getExternalFilesDir(null)!!.absolutePath,
                        "refresh_hz" to hz.toDouble(),
                        "density_dpi" to dm.densityDpi,
                        "build" to mapOf(
                            "display" to Build.DISPLAY, "fingerprint" to Build.FINGERPRINT,
                            "model" to Build.MODEL, "sdk" to Build.VERSION.SDK_INT,
                        ),
                    ))
                }
                else -> result.notImplemented()
            }
        }
    }

    companion object { const val TAG = "TsvBench" }
}
