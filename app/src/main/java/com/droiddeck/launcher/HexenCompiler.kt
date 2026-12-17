package com.droiddeck.launcher

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.system.Os
import android.util.Log
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** HTP needs the app classloader's FastRPC namespace. Keep compilation
 * independent of the session's QNN version and discard its native heap afterwards. */
@androidx.annotation.Keep
class HexenCompiler : Service() {
    private external fun compile(bridge: String, model: String): Int

    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            val work = File(noBackupFilesDir, "hexen-build")
            val rc = runCatching {
                val path = "$work;/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/dsp"
                Os.setenv("ADSP_LIBRARY_PATH", path, true)
                Os.setenv("DSP_LIBRARY_PATH", path, true)
                // The installer has verified each archive and library range before extraction.
                for (name in listOf("QnnSystem", HexenPack.stub, "QnnHtp", "QnnHtpPrepare", "hexpreview"))
                    System.load(File(work, "lib$name.so").absolutePath)
                System.loadLibrary("hexcompiler")
                compile(File(work, "libhexpreview.so").path, File(work, "model").path)
            }.getOrElse {
                Log.e("HexEn", "Cannot initialize compiler", it)
                -1
            }
            reply!!.writeInt(rc)
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder = endpoint

    override fun onDestroy() {
        super.onDestroy()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    companion object {
        fun build(app: Context) {
            val ready = ArrayBlockingQueue<IBinder>(1)
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) { ready.offer(service) }
                override fun onServiceDisconnected(name: ComponentName) {}
            }
            check(app.bindService(Intent(app, HexenCompiler::class.java), connection, Context.BIND_AUTO_CREATE))
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                val remote = checkNotNull(ready.poll(30, TimeUnit.SECONDS))
                check(remote.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0))
                val rc = reply.readInt()
                check(rc == 0) { "HTP compiler returned $rc" }
            } finally {
                data.recycle()
                reply.recycle()
                app.unbindService(connection)
            }
        }
    }
}
