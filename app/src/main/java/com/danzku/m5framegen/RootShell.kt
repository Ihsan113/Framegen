package com.danzku.m5framegen

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class ShellResult(val code: Int, val stdout: String, val stderr: String)

object RootShell {

    fun exec(command: String, timeoutSec: Long = 8): ShellResult {
        return try {
            val pb = ProcessBuilder("su", "-c", command)
            val proc = pb.start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()

            val tOut = Thread {
                BufferedReader(InputStreamReader(proc.inputStream)).use { r ->
                    var line = r.readLine()
                    while (line != null) {
                        outBuf.append(line).append('\n')
                        line = r.readLine()
                    }
                }
            }
            val tErr = Thread {
                BufferedReader(InputStreamReader(proc.errorStream)).use { r ->
                    var line = r.readLine()
                    while (line != null) {
                        errBuf.append(line).append('\n')
                        line = r.readLine()
                    }
                }
            }
            tOut.start()
            tErr.start()
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return ShellResult(124, outBuf.toString().trim(), "Timeout")
            }
            tOut.join(1000)
            tErr.join(1000)
            ShellResult(proc.exitValue(), outBuf.toString().trim(), errBuf.toString().trim())
        } catch (e: Exception) {
            ShellResult(-1, "", e.message ?: "su not available")
        }
    }

    fun isRooted(): Boolean {
        val r = exec("id -u", 3)
        return r.code == 0 && r.stdout.trim() == "0"
    }

    private fun ensureScript(ctx: Context): File {
        val dst = File(ctx.filesDir, "m5_opt.sh")
        ctx.assets.open("scripts/m5_opt.sh").use { input ->
            dst.outputStream().use { output -> input.copyTo(output) }
        }
        dst.setExecutable(true, false)
        return dst
    }

    fun runOpt(ctx: Context, args: String): ShellResult {
        val script = ensureScript(ctx)
        return exec("sh '${script.absolutePath}' $args")
    }
}
